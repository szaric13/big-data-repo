package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import dlsm.engine.StorageStatus.MaintenanceOperation;
import dlsm.engine.StorageStatus.MaintenancePhase;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;

/**
 * Status odgovara bez {@code engineLock}-a i {@code maintenanceLock}-a (odeljak 24, DESIGN.md odeljak 9), i faze
 * održavanja prate stvaran napredak. Dokaz da je brava stvarno držana: čitanje pod read lock-om ostaje blokirano.
 */
class StatusNoEngineLockTest extends FailpointTestSupport {

    private static final long SEED_FRAME = 30 + "seed".length() + 1;

    /** Poziv koji mora da se završi brzo; da je status čekao bravu zaglavljenog pisca, ovo bi palo. */
    private static <T> T within5s(Supplier<T> call) throws Exception {
        return CompletableFuture.supplyAsync(call).get(5, TimeUnit.SECONDS);
    }

    private Engine lastEngine() {
        return engines().get(engines().size() - 1);
    }

    private void assertEngineLockIsHeld(Engine e) {
        CompletableFuture<Long> probe = CompletableFuture.supplyAsync(e::activeMemtableLogicalBytes);
        assertThrows(TimeoutException.class, () -> probe.get(300, TimeUnit.MILLISECONDS),
                "the read-locked call must be blocked behind the paused writer, otherwise the test proves nothing");
    }

    // ---------- upis na PAUSE ----------

    @Test
    void statusAnswersWhileAWriterIsPausedBeforeTheForce() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("seed", b("S"));
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, FailpointAction.PAUSE));
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> e.put("k", b("v")));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));
        assertEngineLockIsHeld(e);

        StorageStatus s = within5s(e::storageStatus);
        NodeStatus n = within5s(e::nodeStatus);

        assertEquals(3L, s.nextSequence(), "the number 2 is allocated");
        assertEquals(1, n.partitions().get(0).lastAcceptedSequence(), "not visible before the force");
        assertEquals(1, n.partitions().get(0).lastDurableSequence(), "force has not finished: never counted as durable");
        assertEquals(1, s.activeMemtable().entryCount());
        StorageStatus.WalSegment w = s.walSegments().get(0);
        assertEquals(2L, w.maxSequence(), "the segment describes the file: the frame is already appended");
        assertEquals(WalFormat.HEADER_LENGTH + SEED_FRAME + (30 + 1 + 1), w.sizeBytes());
        assertEquals(EngineState.SERVING, s.engineMode());

        assertTrue(fp.release("t"));
        writer.get(10, TimeUnit.SECONDS);
        NodeStatus after = e.nodeStatus();
        assertEquals(2, after.partitions().get(0).lastAcceptedSequence());
        assertEquals(2, after.partitions().get(0).lastDurableSequence());
    }

    @Test
    void statusAnswersWhileAWriterIsPausedAfterTheMemtableApply() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("seed", b("S"));
        fp.arm("t", Rule.of(Failpoints.MEMTABLE_AFTER_APPLY_BEFORE_RESPONSE, FailpointAction.PAUSE));
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> e.put("k", b("v")));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));
        assertEngineLockIsHeld(e);

        StorageStatus s = within5s(e::storageStatus);
        NodeStatus n = within5s(e::nodeStatus);

        assertEquals(3L, s.nextSequence());
        assertEquals(2, n.partitions().get(0).lastAcceptedSequence(), "applied: visible");
        assertEquals(2, n.partitions().get(0).lastDurableSequence());
        assertEquals(2, s.activeMemtable().entryCount());
        assertEquals(2L, s.activeMemtable().maxSequence());
        assertEquals(2L, s.stats().walForcesSucceeded(), "two forces so far");
        fp.release("t");
        writer.get(10, TimeUnit.SECONDS);
    }

    @Test
    void statusAnswersWhileARotationIsPausedInsideAMutation() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config().withMemtableMaxBytes(100), fp);
        e.put("a", filled(100));
        fp.arm("t", Rule.of(Failpoints.ROTATION_AFTER_SWITCH_BEFORE_FLUSH, FailpointAction.PAUSE));
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> e.put("b", b("v")));
        assertTrue(awaitStatus(fp, "t", Status.TRIGGERED, 10_000));
        assertEngineLockIsHeld(e);

        StorageStatus s = within5s(e::storageStatus);
        assertEquals(1, s.immutableMemtable().generation(), "the switch is already visible, atomically");
        assertEquals(2, s.activeMemtable().generation());
        assertEquals(2L, s.activeMemtable().walSegmentId());
        assertEquals(2, s.walSegments().size());
        assertFalse(s.activeMemtable().rotationRequired());
        fp.release("t");
        writer.get(10, TimeUnit.SECONDS);
    }

    // ---------- faze održavanja ----------

    record Expect(String hook, MaintenancePhase phase) {
    }

    static Stream<Expect> flushHooks() {
        return Stream.of(
                new Expect(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, MaintenancePhase.SYNC_OUTPUT),
                new Expect(Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME, MaintenancePhase.FINALIZE_OUTPUT),
                new Expect(Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, MaintenancePhase.FINALIZE_OUTPUT),
                new Expect(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, MaintenancePhase.PUBLISH_MANIFEST),
                new Expect(Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, MaintenancePhase.PUBLISH_MANIFEST),
                new Expect(Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, MaintenancePhase.PUBLISH_MANIFEST),
                new Expect(Failpoints.FLUSH_AFTER_MANIFEST_PUBLISH_BEFORE_WAL_DELETE, MaintenancePhase.RETIRE_INPUTS));
    }

    static Stream<Expect> compactionHooks() {
        return Stream.of(
                new Expect(Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, MaintenancePhase.WRITE_OUTPUT),
                new Expect(Failpoints.SSTABLE_AFTER_WRITE_BEFORE_SYNC, MaintenancePhase.SYNC_OUTPUT),
                new Expect(Failpoints.SSTABLE_AFTER_SYNC_BEFORE_RENAME, MaintenancePhase.FINALIZE_OUTPUT),
                new Expect(Failpoints.SSTABLE_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, MaintenancePhase.FINALIZE_OUTPUT),
                new Expect(Failpoints.COMPACTION_AFTER_OUTPUT_FINALIZE_BEFORE_MANIFEST, MaintenancePhase.PUBLISH_MANIFEST),
                new Expect(Failpoints.MANIFEST_AFTER_TEMP_SYNC_BEFORE_RENAME, MaintenancePhase.PUBLISH_MANIFEST),
                new Expect(Failpoints.MANIFEST_AFTER_RENAME_BEFORE_DIRECTORY_SYNC, MaintenancePhase.PUBLISH_MANIFEST),
                new Expect(Failpoints.COMPACTION_AFTER_MANIFEST_PUBLISH_BEFORE_INPUT_DELETE, MaintenancePhase.RETIRE_INPUTS));
    }

    @ParameterizedTest
    @MethodSource("flushHooks")
    void flushPhaseFollowsTheHookBoundary(Expect x) throws Exception {
        Held held = hold(x.hook(), "flush-" + x.hook());
        Engine e = lastEngine();
        StorageStatus s = within5s(e::storageStatus);

        assertEquals(MaintenanceOperation.FLUSH, s.maintenance().operation(), x.hook());
        assertEquals(x.phase(), s.maintenance().phase(), x.hook());
        assertEquals(1L, s.maintenance().targetSequence(), x.hook());
        assertEquals(List.of(), s.maintenance().inputTableIds());
        if (x.phase() == MaintenancePhase.RETIRE_INPUTS) {
            assertNull(s.immutableMemtable(), "published: the immutable generation is gone");
            assertEquals(1, s.manifest().generation());
            assertEquals(1, s.sstables().size());
            assertEquals(StorageStatus.WalRole.COVERED_PENDING_DELETE, s.walSegments().get(0).role());
            assertEquals(1L, s.walSegments().get(0).segmentId());
        } else {
            assertEquals(1, s.immutableMemtable().generation(), x.hook());
            assertEquals(0, s.manifest().generation(), x.hook() + ": nothing published yet");
            assertEquals(0, s.sstables().size());
            assertEquals(StorageStatus.WalRole.IMMUTABLE, s.walSegments().get(0).role());
        }
        held.finish();
        StorageStatus done = e.storageStatus();
        assertEquals(MaintenanceOperation.NONE, done.maintenance().operation());
        assertEquals(MaintenancePhase.IDLE, done.maintenance().phase());
        assertNull(done.maintenance().targetSequence());
        assertEquals(1, done.walSegments().size(), "the covered segment is deleted");
    }

    @ParameterizedTest
    @MethodSource("compactionHooks")
    void compactionPhaseFollowsTheHookBoundary(Expect x) throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(cfgAt(dataDir.resolve("c-" + x.hook())), fp);
        buildFourTables(e);
        fp.arm("hold", Rule.of(x.hook(), FailpointAction.PAUSE));
        CompletableFuture<Void> job = CompletableFuture.runAsync(e::compact);
        assertTrue(awaitStatus(fp, "hold", Status.TRIGGERED, 20_000), x.hook());

        StorageStatus s = within5s(e::storageStatus);

        assertEquals(MaintenanceOperation.COMPACTION, s.maintenance().operation(), x.hook());
        assertEquals(x.phase(), s.maintenance().phase(), x.hook());
        assertNull(s.maintenance().targetSequence(), "targetSequence is only for flush");
        assertEquals(List.of(1L, 2L, 3L, 4L), s.maintenance().inputTableIds());
        if (x.phase() == MaintenancePhase.RETIRE_INPUTS) {
            assertEquals(List.of(5L), s.sstables().stream().map(StorageStatus.SstableInfo::tableId).toList());
            assertEquals(5, s.manifest().generation());
        } else {
            assertEquals(4, s.sstables().size(), x.hook() + ": the old set is authoritative until the publication");
            assertEquals(4, s.manifest().generation());
        }
        assertTrue(fp.release("hold"));
        job.get(30, TimeUnit.SECONDS);
        StorageStatus done = e.storageStatus();
        assertEquals(MaintenanceOperation.NONE, done.maintenance().operation());
        assertEquals(List.of(), done.maintenance().inputTableIds());
    }

    @Test
    void aFailedFlushReturnsTheMaintenanceStateToIdle() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("k", b("v"));
        fp.arm("t", Rule.of(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, FailpointAction.RETURN_ERROR));
        assertThrows(FlushFailedException.class, e::flush);
        assertEquals(MaintenancePhase.IDLE, e.storageStatus().maintenance().phase());
        assertEquals(MaintenanceOperation.NONE, e.storageStatus().maintenance().operation());
    }

    @Test
    void noOpMaintenanceNeverLeavesIdle() throws Exception {
        Engine e = open();
        e.flush();
        e.compact();
        assertEquals(StorageStatus.MaintenanceInfo.IDLE, e.storageStatus().maintenance());
    }
}
