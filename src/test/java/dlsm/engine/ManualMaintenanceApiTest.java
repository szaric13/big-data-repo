package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Ručni flush/compact sa RequestContext (odeljci 23, 23.1, 23.2): rok, serijalizacija, NODE_NOT_READY, mapa grešaka. */
class ManualMaintenanceApiTest extends FailpointTestSupport {

    private static RequestContext in(long ms) {
        return RequestContext.after("req", Duration.ofMillis(ms));
    }

    private static boolean await(FailpointRegistry fp, String token, Status wanted) throws InterruptedException {
        long end = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < end) {
            if (fp.state(token).status() == wanted) {
                return true;
            }
            Thread.sleep(5);
        }
        return false;
    }

    @Test
    void flushWithAContextReportsTheContractAndNoOpWhenThereIsNothing() throws Exception {
        Engine e = open();
        Engine.FlushResult none = e.flush(RequestContext.unbounded("a"));
        assertEquals(false, none.published());
        assertEquals(0, none.targetSequence());
        assertEquals(List.of(), none.publishedTableIds());
        e.put("k", b("v"));
        Engine.FlushResult r = e.flush(in(10_000));
        assertTrue(r.published());
        assertEquals(1, r.targetSequence());
        assertEquals(1, r.publishedTableIds().size());
        assertEquals(1, r.flushedThroughSequence());
        assertEquals(e.storageStatus().manifest().generation(), r.manifestGeneration());
    }

    @Test
    void compactWithAContextMergesAndReportsNoOpWithoutOutput() throws Exception {
        Engine e = open();
        Engine.CompactionResult none = e.compact(in(10_000));
        assertEquals(false, none.published());
        assertTrue(none.outputTableId().isEmpty());
        buildFourTables(e);
        Engine.CompactionResult r = e.compact(in(10_000));
        assertTrue(r.published());
        assertEquals(4, r.inputTableIds().size());
        assertTrue(r.outputTableId().isPresent());
        assertEquals(1, e.storageStatus().manifest().sstableCount());
    }

    @Test
    void anAlreadyExpiredDeadlineStartsNothing() throws Exception {
        Engine e = open();
        e.put("k", b("v"));
        long attempts = e.storageStatus().stats().flushAttempts();
        assertThrows(DeadlineExceededException.class, () -> e.flush(in(-1)));
        assertThrows(DeadlineExceededException.class, () -> e.compact(in(-1)));
        assertEquals(attempts, e.storageStatus().stats().flushAttempts());
        assertEquals(0, e.storageStatus().manifest().sstableCount());
    }

    @Test
    void aDeadlineThatPassesWhileTheJobRunsThrowsButTheJobStillCompletes() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("k", b("v"));
        fp.arm("p", Rule.of(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, FailpointAction.PAUSE));
        assertThrows(DeadlineExceededException.class, () -> e.flush(in(300)));
        assertTrue(await(fp, "p", Status.TRIGGERED));
        assertEquals(0, e.storageStatus().manifest().sstableCount(), "the job is still paused before the manifest");
        fp.release("p");
        long end = System.nanoTime() + 10_000_000_000L;
        while (e.storageStatus().manifest().sstableCount() == 0 && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertEquals(1, e.storageStatus().manifest().sstableCount(), "the caller must check the status: it did finish");
        assertEquals(1, e.storageStatus().stats().flushPublications());
    }

    @Test
    void aQueuedCallWhoseDeadlinePassedWhileWaitingForTheLockNeverStarts() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        buildFourTables(e);
        e.put("k", b("v"));
        fp.arm("p", Rule.of(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, FailpointAction.PAUSE));
        CompletableFuture<Engine.FlushResult> first = CompletableFuture.supplyAsync(() -> e.flush(in(60_000)));
        assertTrue(await(fp, "p", Status.TRIGGERED));
        long compactionAttempts = e.storageStatus().stats().compactionAttempts();

        assertThrows(DeadlineExceededException.class, () -> e.compact(in(200)));   // waits behind the paused flush
        fp.release("p");
        assertTrue(first.get(10, TimeUnit.SECONDS).published());
        Thread.sleep(200);
        assertEquals(compactionAttempts, e.storageStatus().stats().compactionAttempts(),
                "the compaction whose deadline expired in the queue was never started");
        assertEquals(5, e.storageStatus().manifest().sstableCount());
    }

    @Test
    void concurrentManualCallsAreSerializedAndEveryResultHasADistinctGeneration() throws Exception {
        Engine e = open();
        buildFourTables(e);
        e.put("x", b("1"));
        List<CompletableFuture<Long>> calls = new java.util.ArrayList<>();
        calls.add(CompletableFuture.supplyAsync(() -> e.flush(in(60_000)).manifestGeneration()));
        calls.add(CompletableFuture.supplyAsync(() -> e.compact(in(60_000)).manifestGeneration()));
        calls.add(CompletableFuture.supplyAsync(() -> e.flush(in(60_000)).manifestGeneration()));
        long distinct = calls.stream().map(CompletableFuture::join).distinct().count();
        assertTrue(distinct >= 2, "publications never share a generation: " + distinct);
        StorageStatus s = e.storageStatus();
        assertEquals(StorageStatus.MaintenanceOperation.NONE, s.maintenance().operation());
    }

    @Test
    void aFailedEngineRefusesManualMaintenanceAsNodeNotReady() throws Exception {
        FaultIo io = new FaultIo();
        Engine e = open(config(), io);
        e.put("a", b("1"));
        io.failOn = "forceDir:lsm"::equals;
        assertThrows(EngineFailedException.class, e::flush);
        EngineFailedException f = assertThrows(EngineFailedException.class, () -> e.flush(in(1000)));
        assertThrows(EngineFailedException.class, () -> e.compact(in(1000)));
        assertEquals(EngineErrorCode.NODE_NOT_READY, EngineErrorCode.of(f));
    }

    @Test
    void theErrorMapNamesTheDocumentedCodesAndHttpStatuses() {
        assertEquals(400, EngineErrorCode.INVALID_REQUEST.httpStatus());
        assertEquals(409, EngineErrorCode.MAINTENANCE_CONFLICT.httpStatus());
        assertEquals(500, EngineErrorCode.STORAGE_IO.httpStatus());
        assertEquals(500, EngineErrorCode.INTERNAL_ERROR.httpStatus());
        assertEquals(503, EngineErrorCode.NODE_NOT_READY.httpStatus());
        assertEquals(504, EngineErrorCode.DEADLINE_EXCEEDED.httpStatus());
        assertEquals(EngineErrorCode.DEADLINE_EXCEEDED, EngineErrorCode.of(new DeadlineExceededException("x")));
        assertEquals(EngineErrorCode.INVALID_REQUEST, EngineErrorCode.of(new IllegalArgumentException("x")));
        assertEquals(EngineErrorCode.STORAGE_IO,
                EngineErrorCode.of(new FlushFailedException("x", new java.io.IOException())));
        assertEquals(EngineErrorCode.NODE_NOT_READY, EngineErrorCode.of(new EngineFailedException("x")));
        assertEquals(EngineErrorCode.INTERNAL_ERROR, EngineErrorCode.of(new ArithmeticException()));
    }
}
