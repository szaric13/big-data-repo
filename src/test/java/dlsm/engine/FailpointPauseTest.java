package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/**
 * PAUSE na svakom od imena iz odeljka 26.1 (CP1 26.1, 26.4; Project_Info 21.1) i dokaz POLOŽAJA hook-a: šta je na
 * disku u trenutku TRIGGERED. Test čeka vidljivo stanje, nikad fiksno spavanje.
 */
class FailpointPauseTest extends FailpointTestSupport {

    private static final List<String> HARMLESS_AFTER_PUBLICATION = List.of(
            Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE,
            Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE);

    @ParameterizedTest
    @MethodSource("allNames")
    void pauseReachesTriggeredBlocksTheOperationAndReleaseContinuesIt(String hook) throws Exception {
        Held held = hold(hook, "pause");
        assertFalse(held.future.isDone(), hook + ": the operation is blocked at the hook");
        FailpointRegistry.State s = held.fp.state("hold");
        assertEquals(Status.TRIGGERED, s.status());
        assertEquals(1, s.hits());
        assertEquals(1, s.triggers());
        assertEquals(1, s.paused());

        held.finish();                                     // nastavlja i uspeva

        FailpointRegistry.State after = held.fp.state("hold");
        assertEquals(Status.RELEASED, after.status(), hook);
        assertEquals(1, after.released());
        assertEquals(0, after.paused());
    }

    @ParameterizedTest
    @MethodSource("allNames")
    void aPauseTimeoutGivesADeterministicErrorAndNeverBlocksForever(String hook) throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Op op = prepare(hook, dataDir.resolve("timeout"), fp);
        fp.arm("hold", Rule.of(hook, FailpointAction.PAUSE).pauseTimeoutMs(200));

        Throwable thrown = outcome(op);                    // ograničen rok: ako bi blokirao zauvek, test pada

        FailpointRegistry.State s = fp.state("hold");
        assertEquals(1, s.timedOut(), hook);
        assertEquals(Status.EXHAUSTED, s.status(), hook);
        if (HARMLESS_AFTER_PUBLICATION.contains(hook)) {
            assertNull(thrown, hook + ": after publication the same branch as a failed cleanup: only a warning");
        } else {
            assertNotNull(thrown, hook);
            assertTrue(chainContains(thrown, FailpointTimeoutException.class), hook + ": " + thrown);
        }
    }

    @Test
    void afterHitsMaxTriggersAndRequestIdFilterWorkOnARealEngine() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine engine = open(cfgAt(dataDir), fp);
        fp.arm("only-second", Rule.of(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, FailpointAction.PAUSE)
                .filter("requestId", "put-002"));

        engine.put("a", b("1"), RequestContext.unbounded("put-001"));        // ne pogađa filter
        assertEquals(0, fp.state("only-second").hits());
        CompletableFuture<Void> second = CompletableFuture.runAsync(
                () -> engine.put("b", b("2"), RequestContext.unbounded("put-002")));
        assertTrue(awaitStatus(fp, "only-second", Status.TRIGGERED, 10_000));
        assertFalse(second.isDone());
        assertTrue(fp.release("only-second"));
        second.get(10, TimeUnit.SECONDS);
        engine.put("c", b("3"), RequestContext.unbounded("put-002"));        // maxTriggers=1: iscrpljeno, ne zaustavlja
        assertEquals(Status.RELEASED, fp.state("only-second").status());
        assertEquals(2, fp.state("only-second").hits());
        assertEquals(Map.of("a", "1", "b", "2", "c", "3"), contents(engine));

        fp.arm("third-hit", Rule.of(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, FailpointAction.RETURN_ERROR).afterHits(2));
        engine.put("d", b("4"));
        engine.put("e", b("5"));
        assertEquals(Status.ARMED, fp.state("third-hit").status());
        FailpointException e = org.junit.jupiter.api.Assertions.assertThrows(FailpointException.class,
                () -> engine.put("f", b("6")));
        assertEquals("INJECTED_ERROR", e.errorCode());
        assertEquals(3, fp.state("third-hit").hits());
    }

    // ---------- položaj hook-ova: šta je na disku kada je hook dostignut ----------

    private static long size(Path p) throws Exception {
        return Files.size(p);
    }

    private static String manifestSummary(DataLayout l) throws Exception {
        Manifest m = ManifestStore.load(l);
        return "generation=" + m.generation() + " tables=" + m.sstables().size();
    }

    @Test
    void walBeforeAppendIsReachedWithNoByteOfTheNewRecordWritten() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Path dir = dataDir.resolve("pos");
        Op op = prepare(Failpoints.WAL_BEFORE_APPEND, dir, fp);
        long before = size(new DataLayout(dir).walFile(1));
        fp.arm("hold", Rule.of(Failpoints.WAL_BEFORE_APPEND, FailpointAction.PAUSE));
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> run(op));
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 20_000));

        assertEquals(before, size(new DataLayout(dir).walFile(1)), "no byte of the new frame");

        fp.release("hold");
        f.get(15, TimeUnit.SECONDS);
        assertTrue(size(new DataLayout(dir).walFile(1)) > before);
    }

    @Test
    void walAfterAppendBeforeSyncIsReachedWithTheCompleteFrameWritten() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Path dir = dataDir.resolve("pos");
        Op op = prepare(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, dir, fp);
        long before = size(new DataLayout(dir).walFile(1));
        fp.arm("hold", Rule.of(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, FailpointAction.PAUSE));
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> run(op));
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 20_000));

        long expectedFrame = TestWal.frame(TestWal.put("k", 2, "v")).length;
        assertEquals(before + expectedFrame, size(new DataLayout(dir).walFile(1)), "the whole frame is in the file");

        fp.release("hold");
        f.get(15, TimeUnit.SECONDS);
    }

    @Test
    void walAfterSyncBeforeMemtableIsReachedWithTheRecordDurableOnDisk() throws Exception {
        Held held = hold(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, "pos");
        long expectedFrame = TestWal.frame(TestWal.put("k", 2, "v")).length;
        long seedFrame = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        assertEquals(WalFormat.HEADER_LENGTH + seedFrame + expectedFrame, size(held.layout.walFile(1)));
        held.finish();
        assertEquals("v", str(engines().get(0).get("k")), "visible only after the release");
    }

    @Test
    void flushHooksAndSstableHooksAreReachedAtTheirExactDurabilityBoundaries() throws Exception {
        Held tmpWritten = hold(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, "p1");
        assertEquals(1, names(tmpWritten.layout.tmpDir()).size(), "the temporary output exists");
        assertEquals(List.of(), names(tmpWritten.layout.sstDir()));
        tmpWritten.finish();

        Held synced = hold(Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME, "p2");
        assertEquals(1, names(synced.layout.tmpDir()).size());
        assertEquals(List.of(), names(synced.layout.sstDir()), "still under the temporary name");
        synced.finish();

        Held renamed = hold(Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, "p3");
        assertEquals(sstNames(1), names(renamed.layout.sstDir()), "the final name exists");
        assertEquals(List.of(), names(renamed.layout.tmpDir()));
        assertEquals("generation=0 tables=0", manifestSummary(renamed.layout), "no manifest references it");
        renamed.finish();

        Held finalized = hold(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, "p4");
        assertEquals(sstNames(1), names(finalized.layout.sstDir()));
        assertEquals("generation=0 tables=0", manifestSummary(finalized.layout));
        finalized.finish();

        Held published = hold(Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE, "p5");
        assertEquals("generation=1 tables=1", manifestSummary(published.layout));
        assertTrue(Files.exists(published.layout.walFile(1)), "the covered WAL segment is still there");
        published.finish();
        assertFalse(Files.exists(published.layout.walFile(1)), "and removed only after the release");
    }

    @Test
    void manifestHooksAreReachedBeforeAndAfterTheAtomicReplacement() throws Exception {
        Held beforeRename = hold(Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, "m1");
        assertEquals("generation=0 tables=0", manifestSummary(beforeRename.layout), "the old manifest is the only authority");
        assertEquals(List.of("MANIFEST-1.tmp"), names(beforeRename.layout.tmpDir()));
        beforeRename.finish();

        Held afterRename = hold(Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, "m2");
        assertEquals("generation=1 tables=1", manifestSummary(afterRename.layout), "the new manifest is already in place");
        assertEquals(List.of(), names(afterRename.layout.tmpDir()));
        afterRename.finish();
    }

    @Test
    void rotationHooksAreReachedAroundTheSwitch() throws Exception {
        Held beforeSwitch = hold(Failpoints.ROTATION_AFTER_NEW_WAL_SYNC_BEFORE_SWITCH, "r1");
        assertEquals(List.of(1L, 2L), beforeSwitch.layout.walIds(), "the new segment is durable, the old one still active");
        assertEquals(WalFormat.HEADER_LENGTH, size(beforeSwitch.layout.walFile(2)), "valid and empty");
        beforeSwitch.finish();

        Held afterSwitch = hold(Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH, "r2");
        assertEquals(List.of(), names(afterSwitch.layout.sstDir()), "no SSTable has been built yet");
        afterSwitch.finish();
    }

    @Test
    void compactionHooksAreReachedAtTheirBoundaries() throws Exception {
        Held selected = hold(Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, "c1");
        assertEquals(sstNames(1, 2, 3, 4), names(selected.layout.sstDir()), "the output has not been built");
        assertEquals("generation=4 tables=4", manifestSummary(selected.layout));
        selected.finish();

        Held finalized = hold(Failpoints.COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST, "c2");
        assertEquals(sstNames(1, 2, 3, 4, 5), names(finalized.layout.sstDir()));
        assertEquals("generation=4 tables=4", manifestSummary(finalized.layout), "the inputs are still referenced");
        finalized.finish();

        Held published = hold(Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE, "c3");
        assertEquals("generation=5 tables=1", manifestSummary(published.layout));
        assertEquals(sstNames(1, 2, 3, 4, 5), names(published.layout.sstDir()), "the replaced inputs are still on disk");
        published.finish();
        assertEquals(sstNames(5), names(published.layout.sstDir()));
    }

    @Test
    void scanHookIsReachedAfterTheSnapshotWhileOtherReadsStillRun() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Op op = prepare(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, dataDir.resolve("scan"), fp);
        Engine engine = engines().get(0);
        fp.arm("hold", Rule.of(Failpoints.SCAN_AFTER_SNAPSHOT_BEFORE_MERGE, FailpointAction.PAUSE).filter("requestId", "req-1"));
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> run(op));
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 20_000));

        assertEquals("v", str(engine.get("k")), "the scan holds only the read lock: other reads proceed");
        assertFalse(f.isDone());
        fp.release("hold");
        f.get(15, TimeUnit.SECONDS);
    }

    @Test
    void recoveryHooksAreReachedBeforeCleanupAfterTheTailRepairAndBeforeReady() throws Exception {
        // recovery.after-manifest-load: zaostali privremeni i orphan fajlovi još nisu očišćeni
        FailpointRegistry fp = FailpointRegistry.enabled();
        Path dir = dataDir.resolve("rec1");
        Op op = prepare(Failpoints.RECOVERY_AFTER_MANIFEST_LOAD, dir, fp);
        DataLayout layout = new DataLayout(dir);
        Files.writeString(layout.tmpDir().resolve("stale.tmp"), "x");
        fp.arm("hold", Rule.of(Failpoints.RECOVERY_AFTER_MANIFEST_LOAD, FailpointAction.PAUSE));
        CompletableFuture<Void> f = CompletableFuture.runAsync(() -> run(op));
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 20_000));
        assertEquals(List.of("stale.tmp"), names(layout.tmpDir()), "cleanup has not run yet");
        assertEquals(List.of(1L), layout.walIds(), "no new WAL segment yet");
        fp.release("hold");
        f.get(15, TimeUnit.SECONDS);
        assertEquals(List.of(), names(layout.tmpDir()));

        // recovery.after-wal-tail-truncate: prekinut završetak je već odsečen i forsiran
        FailpointRegistry fp2 = FailpointRegistry.enabled();
        Path dir2 = dataDir.resolve("rec2");
        Op op2 = prepare(Failpoints.RECOVERY_AFTER_WAL_TAIL_TRUNCATE, dir2, fp2);
        DataLayout l2 = new DataLayout(dir2);
        long withTail = size(l2.walFile(1));
        fp2.arm("hold", Rule.of(Failpoints.RECOVERY_AFTER_WAL_TAIL_TRUNCATE, FailpointAction.PAUSE));
        CompletableFuture<Void> f2 = CompletableFuture.runAsync(() -> run(op2));
        assertTrue(awaitStatus(fp2, "hold", Status.TRIGGERED, 20_000));
        long seedFrame = TestWal.frame(TestWal.put("seed", 1, "S")).length;
        assertEquals(WalFormat.HEADER_LENGTH + seedFrame, size(l2.walFile(1)), "truncated to the valid prefix");
        assertEquals(withTail - 20, size(l2.walFile(1)));
        fp2.release("hold");
        f2.get(15, TimeUnit.SECONDS);

        // recovery.after-wal-replay.before-ready: nov aktivni segment postoji, spremnost još nije objavljena
        FailpointRegistry fp3 = FailpointRegistry.enabled();
        Path dir3 = dataDir.resolve("rec3");
        Op op3 = prepare(Failpoints.RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY, dir3, fp3);
        fp3.arm("hold", Rule.of(Failpoints.RECOVERY_AFTER_WAL_REPLAY_BEFORE_READY, FailpointAction.PAUSE));
        CompletableFuture<Void> f3 = CompletableFuture.runAsync(() -> run(op3));
        assertTrue(awaitStatus(fp3, "hold", Status.TRIGGERED, 20_000));
        assertEquals(2, new DataLayout(dir3).walIds().size(), "recovered segment plus the new active one");
        assertFalse(f3.isDone(), "open() has not returned: the engine is not READY");
        fp3.release("hold");
        f3.get(15, TimeUnit.SECONDS);
    }

    private static void run(Op op) {
        try {
            op.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new java.util.concurrent.CompletionException(e);
        }
    }
}
