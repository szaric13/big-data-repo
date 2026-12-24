package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * IO_ERROR (CP1 26.1, tabela mapiranja; 26.4): ubrizgan otkaz mora proći ISTOM produkcionom granom greške kao STVARAN
 * {@link IOException} istog poziva. Dokaz: ista operacija se izvede jednom sa failpoint-om, a jednom sa stvarnim
 * otkazom ubačenim kroz postojeće šavove ({@link WalChannelDecorator}, {@link FaultIo}); sva uočljiva stanja moraju
 * biti jednaka, i pre i posle restarta. Uz to, svaki red tabele ima svoje izričite provere.
 */
class FailpointIoErrorTest extends FailpointTestSupport {

    private static final int PREFIX = 17;

    /** WAL kanal koji, kada je naoružan, vraća stvaran I/O otkaz tačno kao što bi ga vratio fajl sistem. */
    private static final class ScriptedChannel implements WalChannel {
        enum Mode { BEFORE_APPEND, AFTER_PREFIX, FORCE }

        private final WalChannel real;
        private final Mode mode;
        private final AtomicBoolean armed;
        private boolean prefixWritten;

        ScriptedChannel(WalChannel real, Mode mode, AtomicBoolean armed) {
            this.real = real;
            this.mode = mode;
            this.armed = armed;
        }

        @Override
        public int write(ByteBuffer src) throws IOException {
            if (armed.get() && mode == Mode.BEFORE_APPEND) {
                throw new IOException("real failure: write");
            }
            if (armed.get() && mode == Mode.AFTER_PREFIX) {
                if (prefixWritten) {
                    throw new IOException("real failure: write after the prefix");
                }
                prefixWritten = true;
                ByteBuffer head = src.duplicate();
                head.limit(head.position() + PREFIX);
                int n = real.write(head);                       // kratak upis: tačno PREFIX bajtova
                src.position(src.position() + n);
                return n;
            }
            return real.write(src);
        }

        @Override
        public void force() throws IOException {
            if (armed.get() && mode == Mode.FORCE) {
                throw new IOException("real failure: force");
            }
            real.force();
        }

        @Override
        public void close() throws IOException {
            real.close();
        }
    }

    /** Sve uočljivo posle jedne neuspele mutacije/flush-a; poredi se po vrednosti. */
    private record Observation(String exception, boolean ioCause, String state, boolean failed, long appendAttempts,
                               long appendsCompleted, long forceAttempts, long forceSuccesses, long bytesWritten,
                               Map<String, String> walFiles, boolean kVisible, String nextMutation, long flushFailures,
                               boolean lastFlushError, long manifestGeneration, List<Long> tableIds,
                               boolean immutablePresent, List<String> sstFiles, int tmpFiles, String manifestJson,
                               Map<String, String> afterRestart) {
    }

    private Observation observe(Engine engine, Throwable thrown, Path dir) throws Exception {
        DataLayout layout = new DataLayout(dir);
        EngineStatus st = engine.status();
        Map<String, String> wal = new java.util.TreeMap<>();
        for (long id : layout.walIds()) {
            wal.put(layout.walFile(id).getFileName().toString(), HexFormat.of().formatHex(Files.readAllBytes(layout.walFile(id))));
        }
        String next;
        try {
            engine.put("next", b("x"));
            next = "accepted";
        } catch (RuntimeException e) {
            next = e.getClass().getSimpleName();
        }
        boolean kVisible = engine.get("k").isPresent();
        EngineStatus st2 = engine.status();
        String manifest = Files.readString(layout.manifest());
        List<String> sst = names(layout.sstDir());
        int tmp = names(layout.tmpDir()).size();
        List<Long> walIdsBefore = layout.walIds();
        engine.close();
        Engine reopened = open(cfgAt(dir));
        Map<String, String> after = new java.util.TreeMap<>(contents(reopened));
        after.put("#tables", String.valueOf(reopened.status().sstableIds()));
        after.put("#truncatedTails", String.valueOf(reopened.status().wal().truncatedTails()));
        after.put("#sst", String.valueOf(names(layout.sstDir())));
        after.put("#tmp", String.valueOf(names(layout.tmpDir())));
        after.put("#walSegmentsBefore", String.valueOf(walIdsBefore.size()));
        return new Observation(thrown == null ? "none" : thrown.getClass().getSimpleName(),
                thrown != null && chainContains(thrown, IOException.class), st.state().name(), st.failed(),
                st.wal().appendAttempts(), st.wal().appendsCompleted(), st.wal().forceAttempts(),
                st.wal().forceSuccesses(), st.wal().bytesWritten(), wal, kVisible, next,
                st.maintenance().flushFailures(), st.maintenance().lastFlushError().isPresent(),
                st.manifestGeneration(), st.sstableIds(), st.immutable().isPresent(), sst, tmp, manifest, after);
    }

    // ---------- WAL ----------

    private ScriptedChannel.Mode walMode(String hook) {
        return switch (hook) {
            case Failpoints.WAL_BEFORE_APPEND -> ScriptedChannel.Mode.BEFORE_APPEND;
            case Failpoints.WAL_AFTER_RECORD_PREFIX -> ScriptedChannel.Mode.AFTER_PREFIX;
            default -> ScriptedChannel.Mode.FORCE;
        };
    }

    private Observation walViaFailpoint(String hook, Path dir) throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(cfgAt(dir), fp);
        engine.put("seed", b("S"));
        Rule rule = Rule.of(hook, FailpointAction.IO_ERROR);
        if (hook.equals(Failpoints.WAL_AFTER_RECORD_PREFIX)) {
            rule = rule.parameter("prefixBytes", PREFIX);
        }
        fp.arm("io", rule);
        Throwable t = outcome(() -> engine.put("k", b("value-of-k"), REQ));
        assertEquals(1, fp.state("io").triggers(), hook);
        return observe(engine, t, dir);
    }

    private Observation walViaRealFailure(String hook, Path dir) throws Exception {
        AtomicBoolean armed = new AtomicBoolean();
        Engine engine = open(cfgAt(dir), (real, id) -> new ScriptedChannel(real, walMode(hook), armed));
        engine.put("seed", b("S"));
        armed.set(true);
        Throwable t = outcome(() -> engine.put("k", b("value-of-k"), REQ));
        return observe(engine, t, dir);
    }

    @ParameterizedTest
    @MethodSource("walHooks")
    void walIoErrorTakesTheSameBranchAsARealFailureAndFailsTheWritePath(String hook) throws Exception {
        Observation viaFailpoint = walViaFailpoint(hook, dataDir.resolve("fp"));
        Observation viaReal = walViaRealFailure(hook, dataDir.resolve("real"));

        assertEquals(viaReal, viaFailpoint, hook + ": the injected failure must be indistinguishable from a real one");
        assertEquals("EngineFailedException", viaFailpoint.exception(), "the mutation is not confirmed");
        assertTrue(viaFailpoint.ioCause());
        assertTrue(viaFailpoint.failed(), "the write path goes to FAILED");
        assertEquals("FAILED", viaFailpoint.state());
        assertFalse(viaFailpoint.kVisible(), "never visible after the failure");
        assertEquals("EngineFailedException", viaFailpoint.nextMutation());
        assertTrue(viaFailpoint.afterRestart().get("seed") != null, "earlier confirmed writes survive a restart");
    }

    static java.util.stream.Stream<String> walHooks() {
        return java.util.stream.Stream.of(Failpoints.WAL_BEFORE_APPEND, Failpoints.WAL_AFTER_RECORD_PREFIX,
                Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC);
    }

    @Test
    void walBeforeAppendWritesNoByteOfTheNewRecord() throws Exception {
        Observation o = walViaFailpoint(Failpoints.WAL_BEFORE_APPEND, dataDir.resolve("fp"));
        long seedFrame = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        assertEquals(seedFrame, o.bytesWritten());
        assertEquals(WalFormat.HEADER_LENGTH + seedFrame, Files.size(new DataLayout(dataDir.resolve("fp")).walFile(1)));
        assertEquals(null, o.afterRestart().get("k"), "the new mutation is absent after restart");
        assertEquals("0", o.afterRestart().get("#truncatedTails"), "nothing to truncate");
    }

    @Test
    void walAfterRecordPrefixLeavesExactlyThePrefixAsAnUncertainEndingForRecovery() throws Exception {
        Observation o = walViaFailpoint(Failpoints.WAL_AFTER_RECORD_PREFIX, dataDir.resolve("fp"));
        long seedFrame = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        assertEquals(seedFrame + PREFIX, o.bytesWritten());
        assertEquals(o.appendAttempts(), o.appendsCompleted() + 1, "the append did not complete");
        assertEquals("1", o.afterRestart().get("#truncatedTails"), "recovery truncates the strict prefix");
        assertEquals("S", o.afterRestart().get("seed"), "the earlier frame is preserved");
        assertEquals(null, o.afterRestart().get("k"));
    }

    @Test
    void walAfterAppendBeforeSyncMakesForceFailAndNothingVisibleOrConfirmed() throws Exception {
        Observation o = walViaFailpoint(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, dataDir.resolve("fp"));
        assertEquals(o.forceAttempts(), o.forceSuccesses() + 1, "the force of the new frame did not succeed");
        assertFalse(o.kVisible());
        // bez odgovora: posle restarta mutacija sme biti prisutna ili odsutna, ali ranije potvrđeno mora ostati
        assertEquals("S", o.afterRestart().get("seed"));
    }

    // ---------- SSTable i manifest ----------

    private static String realLabel(String hook) {
        return switch (hook) {
            case Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC -> "forceFile:sst-tmp";
            case Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME -> "move:sst";
            case Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC -> "forceDir:sst";
            case Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME -> "move:manifest";
            case Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC -> "forceDir:lsm";
            default -> throw new IllegalArgumentException(hook);
        };
    }

    private Observation storageViaFailpoint(String hook, Path dir) throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(cfgAt(dir), fp);
        engine.put("k", b("value-of-k"));
        fp.arm("io", Rule.of(hook, FailpointAction.IO_ERROR));
        Throwable t = outcome(engine::flush);
        assertEquals(1, fp.state("io").triggers(), hook);
        return observe(engine, t, dir);
    }

    private Observation storageViaRealFailure(String hook, Path dir) throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(cfgAt(dir), io);
        engine.put("k", b("value-of-k"));
        String label = realLabel(hook);
        io.failOn = label::equals;
        Throwable t = outcome(engine::flush);
        return observe(engine, t, dir);
    }

    static java.util.stream.Stream<String> storageHooks() {
        return java.util.stream.Stream.of(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME,
                Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME,
                Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC);
    }

    @ParameterizedTest
    @MethodSource("storageHooks")
    void storageIoErrorTakesTheSameBranchAsARealFailureOfTheSameCall(String hook) throws Exception {
        Observation viaFailpoint = storageViaFailpoint(hook, dataDir.resolve("fp"));
        Observation viaReal = storageViaRealFailure(hook, dataDir.resolve("real"));

        assertEquals(viaReal, viaFailpoint, hook + ": the injected failure must be indistinguishable from a real one");
        assertTrue(viaFailpoint.ioCause(), hook);
    }

    @ParameterizedTest
    @MethodSource("maintenanceFailureHooks")
    void aStorageFailureBeforeTheManifestIsReplacedFailsTheAttemptAndKeepsTheOldAuthority(String hook) throws Exception {
        Observation o = storageViaFailpoint(hook, dataDir.resolve("fp"));

        assertEquals("FlushFailedException", o.exception(), hook);
        assertFalse(o.failed(), hook + ": the engine stays healthy");
        assertEquals("SERVING", o.state());
        assertEquals(1, o.flushFailures());
        assertTrue(o.lastFlushError());
        assertEquals(0, o.manifestGeneration(), "the old manifest stays authoritative");
        assertEquals(List.of(), o.tableIds());
        assertTrue(o.immutablePresent(), "the generation is kept in memory, the old WAL is still authoritative");
        assertTrue(o.kVisible(), "nothing is lost or hidden");
        assertEquals("accepted", o.nextMutation(), "the engine keeps accepting mutations");
        assertEquals("value-of-k", o.afterRestart().get("k"), "the old WAL restores the data");
        assertEquals("[]", o.afterRestart().get("#tables"));
        assertEquals("[]", o.afterRestart().get("#tmp"), "nothing temporary survives recovery");
        assertEquals("[]", o.afterRestart().get("#sst"), "an unreferenced output is only cleanup material");
    }

    static java.util.stream.Stream<String> maintenanceFailureHooks() {
        return java.util.stream.Stream.of(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME,
                Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME);
    }

    @Test
    void sstableFailuresLeaveOnlyCleanupSafeOutputAndTheManifestNeverReferencesIt() throws Exception {
        for (String hook : List.of(Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME,
                Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC)) {
            Observation o = storageViaFailpoint(hook, dataDir.resolve("x-" + hook));
            assertEquals(0, o.manifestJson().length() - o.manifestJson().replace("\"tableId\"", "").length(), hook
                    + ": the manifest references no table");
            assertEquals(0, o.tmpFiles(), hook + ": the failed attempt removed its temporary file");
        }
    }

    @Test
    void manifestDirectorySyncFailureFailsTheEngineDeletesNothingAndAsksForARestart() throws Exception {
        Path dir = dataDir.resolve("fp");
        Observation o = storageViaFailpoint(Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, dir);

        assertEquals("EngineFailedException", o.exception());
        assertTrue(o.failed());
        assertEquals("FAILED", o.state());
        assertEquals(0, o.manifestGeneration(), "the in-memory view is not swapped");
        assertTrue(o.manifestJson().contains("\"generation\": 1") || o.manifestJson().contains("\"generation\":1"),
                "the replacement already happened on disk: " + o.manifestJson());
        assertEquals(sstNames(1), o.sstFiles(), "the input of the new manifest is not deleted");
        assertTrue(o.walFiles().containsKey(new DataLayout(dir).walFile(1).getFileName().toString()),
                "the covered WAL is not deleted");
        assertEquals("EngineFailedException", o.nextMutation(), "a restart is required");
        assertEquals("[1]", o.afterRestart().get("#tables"), "the complete new manifest is chosen by recovery");
        assertEquals("value-of-k", o.afterRestart().get("k"), "no duplicate and nothing lost");
    }

    @Test
    void injectedIoErrorReachesTheCallerAsTheCauseOfTheProductionException() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(cfgAt(dataDir), fp);
        engine.put("k", b("v"));
        fp.arm("io", Rule.of(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, FailpointAction.IO_ERROR).errorCode("DISK_FULL"));
        FlushFailedException e = assertThrows(FlushFailedException.class, engine::flush);
        InjectedIoException cause = assertInstanceOf(InjectedIoException.class, e.getCause());
        assertEquals("DISK_FULL", cause.errorCode());
        assertNotNull(engine.status().maintenance().lastFlushError().orElse(null));
        assertTrue(engine.status().maintenance().lastFlushError().get().contains("DISK_FULL"));
    }
}
