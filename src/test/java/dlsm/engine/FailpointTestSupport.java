package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Zajednički scenariji za testove hook-ova: za SVAKO ime iz odeljka 26.1 jedna operacija koja produkcionim tokom
 * dolazi do tog hook-a, i pomoćnik koji je drži na PAUSE dok test ne pregleda disk.
 */
abstract class FailpointTestSupport extends CompactionTestSupport {

    interface Op {
        void run() throws Exception;
    }

    static final RequestContext REQ = RequestContext.unbounded("req-1");

    static Stream<String> allNames() {
        return FailpointRegistryTest.SPEC_NAMES.stream();
    }

    static Stream<String> ioNames() {
        return new TreeSet<>(FailpointRegistryTest.SPEC_IO_ERROR).stream();
    }

    /**
     * Priprema stanje diska i vraća operaciju čije izvršavanje dolazi do hook-a {@code hook}. Pripremni koraci
     * (seed upisi, flush-evi) ne prolaze kroz hook koji se ispituje, pa se pravilo sme naoružati pre ili posle priprema.
     */
    Op prepare(String hook, Path dir, FailpointRegistry fp) throws Exception {
        DataLayout layout = new DataLayout(dir);
        switch (hook) {
            case Failpoints.WAL_BEFORE_APPEND, Failpoints.WAL_AFTER_RECORD_PREFIX,
                 Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE,
                 Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE -> {
                Engine engine = open(cfgAt(dir), fp);
                engine.put("seed", b("S"));
                return () -> engine.put("k", b("v"), REQ);
            }
            case Failpoints.ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH, Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH -> {
                Engine engine = open(cfgAt(dir).withMemtableMaxBytes(100), fp);
                engine.put("a", filled(100));          // 133 logičkih bajtova >= 100: sledeća mutacija rotira
                return () -> engine.put("k", b("v"), REQ);
            }
            case Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE -> {
                Engine engine = open(cfgAt(dir), fp);
                engine.put("k", b("v"));
                return () -> engine.scan("a", "z", 10, REQ);
            }
            case Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME,
                 Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME,
                 Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC,
                 Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST,
                 Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE -> {
                Engine engine = open(cfgAt(dir), fp);
                engine.put("k", b("v"));
                return engine::flush;
            }
            case Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, Failpoints.COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST,
                 Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE -> {
                Engine engine = open(cfgAt(dir), fp);
                buildFourTables(engine);
                return engine::compact;
            }
            case Failpoints.RECOVERY_AFTER_MANIFEST_LOAD, Failpoints.RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY -> {
                try (Engine first = Engine.open(cfgAt(dir))) {
                    first.put("seed", b("S"));
                }
                return () -> open(cfgAt(dir), fp);
            }
            case Failpoints.RECOVERY_AFTER_WAL_TAIL_TRUNCATE -> {
                try (Engine first = Engine.open(cfgAt(dir))) {
                    first.put("seed", b("S"));
                }
                TestWal.append(layout.walFile(1), Arrays.copyOf(TestWal.frame(TestWal.put("zz", 99, "tail-value")), 20));
                return () -> open(cfgAt(dir), fp);
            }
            default -> throw new IllegalArgumentException("no scenario for " + hook);
        }
    }

    /** Operacija zaustavljena na hook-u: test pregleda disk, pa {@link #finish()}. */
    final class Held {
        final FailpointRegistry fp;
        final Path dir;
        final DataLayout layout;
        final CompletableFuture<Void> future;

        Held(FailpointRegistry fp, Path dir, CompletableFuture<Void> future) {
            this.fp = fp;
            this.dir = dir;
            this.layout = new DataLayout(dir);
            this.future = future;
        }

        void finish() throws Exception {
            assertTrue(fp.release("hold"));
            future.get(30, TimeUnit.SECONDS);
        }
    }

    /** Priprema, naoružava PAUSE (token {@code hold}), pokreće operaciju u drugoj niti i čeka dokaz TRIGGERED. */
    Held hold(String hook, String dirName) throws Exception {
        return hold(hook, dirName, Rule.of(hook, FailpointAction.PAUSE));
    }

    Held hold(String hook, String dirName, Rule rule) throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Path dir = dataDir.resolve(dirName);
        Op op = prepare(hook, dir, fp);
        fp.arm("hold", rule);
        CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
            try {
                op.run();
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 20_000), hook + ": the hook must be reached");
        return new Held(fp, dir, future);
    }

    /** Pokreće operaciju sinhrono i vraća bačeni izuzetak ({@code null} ako je uspela); ograničen rok. */
    static Throwable outcome(Op op) throws Exception {
        CompletableFuture<Throwable> f = CompletableFuture.supplyAsync(() -> {
            try {
                op.run();
                return null;
            } catch (Throwable t) {
                return t;
            }
        });
        return f.get(60, TimeUnit.SECONDS);
    }

    static boolean chainContains(Throwable t, Class<? extends Throwable> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) {
                return true;
            }
        }
        return false;
    }
}
