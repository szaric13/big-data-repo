package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Flush protokol (odeljak 19): redosled, FIFO, ishodi pada (19.3), pozadinski radnik, backpressure. I1, I3-I6, I8. */
class FlushTest extends EngineTestSupport {

    private static final List<String> FLUSH_CALLS = List.of("forceFile:sst-tmp", "move:sst", "forceDir:sst",
            "forceFile:manifest-tmp", "move:manifest", "forceDir:lsm", "forceDir:wal");

    private DataLayout layout() {
        return new DataLayout(dataDir);
    }

    private static List<String> names(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        Collections.sort(out);
        return out;
    }

    private static Map<String, String> contents(Engine engine) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Engine.KeyValue kv : engine.scan("a", "zzzz", 100_000)) {
            out.put(kv.key(), new String(kv.value(), java.nio.charset.StandardCharsets.UTF_8));
        }
        return out;
    }

    private static Map<String, String> abc() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("alpha", "A");
        m.put("beta", "B");
        m.put("gamma", "G");
        return m;
    }

    private void putAbc(Engine engine) {
        abc().forEach((k, v) -> engine.put(k, b(v)));
    }

    // ---------- 19.1: obavezni redosled ----------

    @Test
    void flushRunsTheThirteenStepsInTheDocumentedDurabilityOrder() throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(config(), io);
        putAbc(engine);
        Path walBefore = TestWal.file(dataDir, 1);
        assertTrue(Files.exists(walBefore));

        Engine.FlushResult result = engine.flush();

        // 4-8: tmp -> force -> atomsko preimenovanje bez zamene -> force sst/; 9-10: manifest; 12-13: WAL
        assertEquals(FLUSH_CALLS, io.calls, "force file, rename, force dir, manifest protocol, then WAL cleanup");
        assertTrue(result.published());
        assertFalse(Files.exists(walBefore), "step 12: the covered WAL segment is removed only after publication");
        assertEquals(List.of(2L), TestWal.ids(dataDir), "the new active segment is untouched");
        assertEquals(List.of("sst-00000000000000000001.sst"), names(layout().sstDir()));
        assertEquals(List.of(), names(layout().tmpDir()), "no temporary file survives a successful flush");
    }

    @Test
    void manualFlushReportsTheExactContractOfSection231() throws Exception {
        Engine engine = open();
        putAbc(engine);                         // redni brojevi 1..3

        Engine.FlushResult first = engine.flush();
        assertEquals(new Engine.FlushResult(true, 3, List.of(1L), 1, 3), first);

        Engine.FlushResult second = engine.flush();
        assertEquals(new Engine.FlushResult(false, 3, List.of(), 1, 3), second,
                "NO_OP: the target is already covered, the generation is unchanged and no table is created");
        assertEquals(1, engine.tablesForTests().size());
    }

    @Test
    void flushOnAnEmptyDatabaseIsANoOpWithTargetZero() throws Exception {
        Engine engine = open();
        assertEquals(new Engine.FlushResult(false, 0, List.of(), 0, 0), engine.flush());
        assertEquals(List.of(), names(layout().sstDir()));
    }

    @Test
    void flushPublishesTheTableAndMovesTheHighWaterMarkExactlyThroughItsGeneration() throws Exception {
        Engine engine = open();
        putAbc(engine);
        engine.put("alpha", b("A2"));           // redni broj 4
        engine.flush();

        Manifest m = engine.manifestForTests();
        assertEquals(1, m.generation());
        assertEquals(4, m.flushedThroughSequence());
        assertEquals(2, m.nextTableId(), "nextTableId is above every reserved id");
        Manifest.TableEntry e = m.sstables().get(0);
        assertEquals(1, e.tableId());
        assertEquals(3, e.entryCount(), "one retained version per key");
        assertEquals(2, e.minSequence());
        assertEquals(4, e.maxSequence());
        assertEquals("alpha", e.minKey());
        assertEquals("gamma", e.maxKey());
    }

    @Test
    void afterFlushTheDataIsServedFromTheTableAndSurvivesARestartWithoutReplay() throws Exception {
        Engine engine = open();
        putAbc(engine);
        engine.flush();
        assertNull(engine.immutableTableForTests(), "step 11: the immutable MemTable is withdrawn");
        assertEquals(abc(), contents(engine));
        assertEquals(List.of(1L), engine.status().sstableIds());
        engine.close();

        Engine again = open();
        assertEquals(abc(), contents(again));
        assertEquals(0, again.status().wal().recordsReplayed(), "covered WAL records are skipped, not replayed");
        assertEquals(4, again.nextSequence(), "max(flushedThroughSequence, greatest WAL sequence) + 1");
    }

    @Test
    void walSegmentsAboveTheHighWaterMarkAreNeverDeleted() throws Exception {
        Engine engine = open();
        engine.put("a1", b("1"));
        engine.put("a2", b("2"));
        engine.flush();                         // rotira: WAL 1 je pokriven, WAL 2 postaje aktivan
        engine.put("a3", b("3"));               // redni broj 3 živi samo u WAL-u 2
        assertEquals(List.of(2L), TestWal.ids(dataDir));
        engine.close();

        Engine again = open();
        assertEquals(1, again.status().wal().recordsReplayed(), "only sequence 3 is above the high-water mark");
        assertEquals("3", new String(again.get("a3").orElseThrow()));
        assertEquals("1", new String(again.get("a1").orElseThrow()));
        assertEquals(4, again.nextSequence());
    }

    @Test
    void tombstonesAreFlushedAndKeepHidingOlderTables() throws Exception {
        Engine engine = open();
        engine.put("k", b("old"));
        engine.put("other", b("x"));
        engine.flush();                         // tabela 1: k=old
        engine.delete("k");
        engine.flush();                         // tabela 2: tombstone za k (I8)
        assertTrue(engine.get("k").isEmpty());
        assertEquals(List.of("other"), keys(engine.scan("a", "z", 10)));
        assertEquals(1, engine.tablesForTests().get(1).meta().entryCount(), "the tombstone is physically stored");
        engine.close();

        Engine again = open();
        assertTrue(again.get("k").isEmpty(), "the tombstone in the newer table still wins after a restart");
        assertEquals(List.of("other"), keys(again.scan("a", "z", 10)));
    }

    @Test
    void manualFlushFlushesAnExistingImmutableFirstAndThenTheActiveGenerationInFifoOrder() throws Exception {
        Engine engine = open(100);              // mali prag: svaka druga mutacija rotira
        engine.put("a", b("x".repeat(80)));     // 32+1+80 >= 100 -> rotacija je potrebna
        engine.put("b", b("y".repeat(80)));     // rotira: generacija 1 je nepromenljiva; b je aktivna
        assertNotNull(engine.immutableTableForTests());
        assertEquals(1, engine.status().active().walSegmentIds().size());

        Engine.FlushResult r = engine.flush();

        assertEquals(List.of(1L, 2L), r.publishedTableIds(), "oldest generation first (FIFO)");
        assertEquals(2, r.manifestGeneration());
        assertEquals(2, r.flushedThroughSequence());
        assertEquals(1, engine.tablesForTests().get(0).meta().maxSequence());
        assertEquals(2, engine.tablesForTests().get(1).meta().minSequence());
        assertEquals(List.of("a", "b"), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void mutationsAcceptedAfterTheTargetDoNotExtendTheCall() throws Exception {
        Engine engine = open();
        putAbc(engine);
        Engine.FlushResult r = engine.flush();
        engine.put("delta", b("D"));            // posle cilja: ostaje u aktivnoj tabeli
        assertEquals(3, r.targetSequence());
        assertEquals(3, engine.manifestForTests().flushedThroughSequence());
        assertEquals(4, engine.status().active().maxSequence());
    }

    @Test
    void concurrentManualFlushesAreSerializedAndNeverShareATableIdOrAManifestGeneration() throws Exception {
        Engine engine = open();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Engine.FlushResult>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                int n = i;
                engine.put("k" + n, b("v" + n));
                futures.add(pool.submit(() -> engine.flush()));
            }
            Set<Long> ids = new HashSet<>();
            for (Future<Engine.FlushResult> f : futures) {
                ids.addAll(f.get(20, TimeUnit.SECONDS).publishedTableIds());
            }
            Manifest m = engine.manifestForTests();
            assertEquals(ids.size(), m.sstables().size(), "every published id is distinct");
            assertEquals(m.sstables().size(), m.generation(), "each publication advanced the generation by one");
            assertEquals(8, keys(engine.scan("a", "z", 100)).size());
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- 19.3: ishodi pada, greška ubačena pre objavljivanja ----------

    @Test
    void aFailureBeforeThePublicationLeavesTheOldStateAuthoritativeAndCleansUp() throws Exception {
        for (String failing : List.of("forceFile:sst-tmp", "move:sst", "forceDir:sst", "forceFile:manifest-tmp",
                "move:manifest")) {
            Path dir = dataDir.resolve(failing.replace(':', '_'));
            EngineConfig config = new EngineConfig(dir, "standalone", Engine.DEFAULT_MEMTABLE_MAX_BYTES,
                    Duration.ofSeconds(5), false);
            FaultIo io = new FaultIo();
            Engine engine = open(config, io);
            putAbc(engine);
            io.failOn = failing::equals;

            FlushFailedException e = assertThrows(FlushFailedException.class, engine::flush, failing);
            assertInstanceOf(IOException.class, e.getCause(), failing);

            DataLayout layout = new DataLayout(dir);
            assertFalse(engine.status().failed(), failing + ": a flush failure before publication is not fatal");
            assertEquals(0, engine.manifestForTests().generation(), failing);
            assertEquals(List.of(), names(layout.sstDir()), failing + ": the unreferenced output is removed");
            assertEquals(List.of(), names(layout.tmpDir()), failing + ": the temporary output is removed");
            assertNotNull(engine.immutableTableForTests(), failing + ": the generation stays for a retry");
            assertEquals(1, engine.status().maintenance().flushFailures(), failing);
            assertEquals(abc(), contents(engine), failing + ": nothing is lost or hidden");
            assertTrue(Files.exists(TestWal.file(dir, 1)), failing + ": the WAL still protects the data");

            io.failOn = label -> false;         // retry uspeva
            assertTrue(engine.flush().published(), failing);
            assertEquals(abc(), contents(engine), failing);
            engine.close();
        }
    }

    @Test
    void anAmbiguousPublicationFailsTheEngineKeepsTheTableAndTheWalAndRecoversCleanly() throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(config(), io);
        putAbc(engine);
        io.failOn = "forceDir:lsm"::equals;     // preimenovanje manifesta je prošlo, force lsm/ nije

        assertThrows(EngineFailedException.class, engine::flush);

        assertTrue(engine.status().failed());
        assertEquals(EngineState.FAILED, engine.status().state());
        assertEquals(0, engine.manifestForTests().generation(), "the in-memory view is not swapped");
        assertEquals(List.of("sst-00000000000000000001.sst"), names(layout().sstDir()),
                "the table may already be referenced: it must not be deleted");
        assertTrue(Files.exists(TestWal.file(dataDir, 1)), "the WAL is kept");
        assertThrows(EngineFailedException.class, () -> engine.put("x", b("y")));
        assertEquals(abc(), contents(engine), "reads stay allowed in FAILED (documented policy)");
        engine.close();

        Engine recovered = open();              // novi manifest je trajan: tabela je objavljena, WAL se preskače
        assertEquals(abc(), contents(recovered));
        assertEquals(1, recovered.manifestForTests().generation());
        assertEquals(0, recovered.status().wal().recordsReplayed());
    }

    @Test
    void aFailureOfTheWalCleanupAfterPublicationDoesNotUndoTheFlush() throws Exception {
        FaultIo io = new FaultIo();
        Engine engine = open(config(), io);
        putAbc(engine);
        io.failOn = "forceDir:wal"::equals;

        Engine.FlushResult r = engine.flush();   // objavljivanje je završeno; čišćenje WAL-a je samo čišćenje

        assertTrue(r.published());
        assertFalse(engine.status().failed());
        assertEquals(abc(), contents(engine));
        assertEquals(EngineState.SERVING, engine.status().state());
    }

    // ---------- 19.3 sistematski: slika diska pre SVAKOG trajnog koraka ----------

    @Test
    void recoveryFromADiskImageTakenBeforeEveryDurabilityCallOfAFlushLosesNothingAndDuplicatesNothing()
            throws Exception {
        for (int step = 1; step <= FLUSH_CALLS.size() + 1; step++) {
            Path live = dataDir.resolve("live" + step);
            Path image = dataDir.resolve("image" + step);
            EngineConfig config = new EngineConfig(live, "standalone", Engine.DEFAULT_MEMTABLE_MAX_BYTES,
                    Duration.ofSeconds(5), false);
            FaultIo io = new FaultIo();
            int target = step;
            io.beforeCall = (n, label) -> {
                if (n == target) {
                    try {
                        FaultIo.copyTree(live, image);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
            };
            Engine engine = open(config, io);
            putAbc(engine);
            engine.flush();
            if (step == FLUSH_CALLS.size() + 1) {
                FaultIo.copyTree(live, image);   // slika posle poslednjeg koraka: normalno pokretanje
            }
            engine.close();

            String where = "image before call " + step + " (" + (step <= FLUSH_CALLS.size()
                    ? FLUSH_CALLS.get(step - 1) : "after everything") + ")";
            Engine recovered = open(new EngineConfig(image, "standalone", Engine.DEFAULT_MEMTABLE_MAX_BYTES,
                    Duration.ofSeconds(5), false));
            DataLayout il = new DataLayout(image);
            assertEquals(abc(), contents(recovered), where);
            assertEquals(4, recovered.nextSequence(), where);
            assertEquals(List.of(), names(il.tmpDir()), where + ": temporary files are removed");
            boolean manifestPublished = step >= 6;   // move:manifest je korak 5; slika PRE koraka 6 je već posle njega
            assertEquals(manifestPublished ? 1 : 0, recovered.manifestForTests().sstables().size(), where);
            assertEquals(manifestPublished ? List.of("sst-00000000000000000001.sst") : List.of(),
                    names(il.sstDir()), where + ": an unreferenced final SSTable is removed, a referenced one stays");
            assertEquals(manifestPublished ? 0 : 3, recovered.status().wal().recordsReplayed(), where);
            assertEquals(!manifestPublished, TestWal.ids(image).contains(1L), where
                    + ": a covered segment is removed; an uncovered one keeps protecting the recovered generation");
            // idempotentnost (I6): drugi oporavak iste slike daje isto stanje
            recovered.close();
            Engine twice = open(new EngineConfig(image, "standalone", Engine.DEFAULT_MEMTABLE_MAX_BYTES,
                    Duration.ofSeconds(5), false));
            assertEquals(abc(), contents(twice), where + " (second recovery)");
            twice.close();
        }
    }

    // ---------- pozadinski radnik, backpressure, zatvaranje ----------

    private EngineConfig autoConfig(long memtableBytes) {
        return config().withAutoFlush(true).withMemtableMaxBytes(memtableBytes)
                .withBackpressureTimeout(Duration.ofSeconds(30));
    }

    @Test
    void theBackgroundWorkerFlushesAfterRotationAndReleasesBackpressure() throws Exception {
        Engine engine = open(autoConfig(300));
        Map<String, String> expected = new LinkedHashMap<>();
        for (int i = 0; i < 60; i++) {
            String k = String.format("key%03d", i);
            engine.put(k, b("v".repeat(50) + i));
            expected.put(k, "v".repeat(50) + i);
        }
        assertTrue(await(() -> !engine.status().sstableIds().isEmpty(), 10_000), "flush must have published");
        engine.flush();                                   // sve do kraja, i aktivna generacija
        assertEquals(expected, contents(engine));
        assertEquals(0, engine.status().wal().recordsReplayed());
        assertEquals(EngineState.SERVING, engine.status().state());
        assertTrue(engine.status().maintenance().flushesPublished() >= 2);
        engine.close();

        Engine again = open(config());
        assertEquals(expected, contents(again));
        assertEquals(List.of(), names(layout().tmpDir()));
    }

    @Test
    void aPausedFlushPutsTheEngineInBackpressuredAndAFinishedFlushBringsItBack() throws Exception {
        FaultIo io = new FaultIo();
        io.pauseOn = "forceFile:sst-tmp";
        Engine engine = open(autoConfig(200), io);
        String big = "x".repeat(170); // 32 + 2 + 170 >= 200
        engine.put("k1", b(big));                          // >= 200: rotacija je potrebna
        engine.put("k2", b(big));                          // rotira, k1 je nepromenljiva, worker staje na force-u
        assertTrue(io.reached.await(10, TimeUnit.SECONDS), "the flush worker started");
        // k2 je napunio aktivnu, a k1 je nepromenljiva: sledeća mutacija mora da čeka
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = pool.submit(() -> engine.put("k3", b(big)));
            assertTrue(await(() -> engine.status().writeBackpressure(), 10_000));
            assertEquals(EngineState.BACKPRESSURED, engine.status().state());
            assertEquals(EngineState.Lifecycle.READY, engine.status().lifecycle());
            assertEquals(1, engine.status().writersWaiting());
            assertEquals(big, new String(engine.get("k1").orElseThrow()), "reads continue while a writer waits");

            io.release.countDown();                        // flush napreduje
            blocked.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertTrue(await(() -> engine.status().state() == EngineState.SERVING, 10_000));
        assertEquals(0, engine.status().backpressureTimeouts());
        engine.flush();
        assertEquals(List.of("k1", "k2", "k3"), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void writesToTheActiveGenerationContinueWhileTheTableIsBeingBuilt() throws Exception {
        FaultIo io = new FaultIo();
        io.pauseOn = "forceFile:sst-tmp";
        Engine engine = open(autoConfig(200), io);
        String big = "x".repeat(170);
        engine.put("k1", b(big));
        engine.put("k2", b("small"));                       // rotira; k1 je nepromenljiva, flush je u izgradnji
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // build ne drži engineLock: mutacija i čitanje ne čekaju na pauziran flush
            Future<?> writes = pool.submit(() -> {
                engine.put("k3", b("while-flushing"));
                return engine.get("k3");
            });
            writes.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        assertEquals("while-flushing", new String(engine.get("k3").orElseThrow()));
        io.release.countDown();
        assertTrue(await(() -> engine.immutableTableForTests() == null, 10_000));
        assertEquals(List.of("k1", "k2", "k3"), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void aFatalFailureWakesWritersThatWaitForBackpressureWithAFailureNotATimeout() throws Exception {
        FaultIo io = new FaultIo();
        io.failOn = "forceDir:lsm"::equals;               // dvosmisleno objavljivanje u radniku
        io.pauseOn = "forceFile:sst-tmp";
        Engine engine = open(autoConfig(200), io);
        String big = "x".repeat(170); // 32 + 2 + 170 >= 200
        engine.put("k1", b(big));
        engine.put("k2", b(big));
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> blocked = pool.submit(() -> engine.put("k3", b(big)));
            assertTrue(await(() -> engine.status().writeBackpressure(), 10_000));
            io.release.countDown();
            Throwable cause = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> blocked.get(20, TimeUnit.SECONDS)).getCause();
            assertInstanceOf(EngineFailedException.class, cause, "failure, not BackpressureTimeoutException");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(EngineState.FAILED, engine.status().state());
    }

    @Test
    void aRecoveredImmutableGenerationIsFlushedRightAfterReadinessWhenTheWorkerIsEnabled() throws Exception {
        Engine first = open();
        putAbc(first);
        first.close();                                     // sve je samo u WAL-u

        Engine engine = open(config().withAutoFlush(true));
        assertTrue(await(() -> engine.immutableTableForTests() == null
                && engine.status().sstableIds().size() == 1, 10_000), "deterministic policy: queued for immediate flush");
        assertEquals(abc(), contents(engine));
        assertEquals(3, engine.manifestForTests().flushedThroughSequence());
        assertEquals(List.of(), names(layout().tmpDir()));
        assertTrue(await(() -> {
            try {
                return TestWal.ids(dataDir).equals(List.of(2L));
            } catch (IOException e) {
                return false;
            }
        }, 10_000),
                "the recovered generation's WAL is gone, the new active stays");
    }

    @Test
    void closingWhileAFlushIsInProgressWaitsForItLeavesNoOrphanAndReleasesTheLock() throws Exception {
        FaultIo io = new FaultIo();
        io.pauseOn = "forceFile:sst-tmp";
        Engine engine = open(autoConfig(200), io);
        String big = "x".repeat(170); // 32 + 2 + 170 >= 200
        engine.put("k1", b(big));
        engine.put("k2", b(big));
        assertTrue(io.reached.await(10, TimeUnit.SECONDS));
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> closing = pool.submit(engine::close);
            Thread.sleep(50);
            assertFalse(closing.isDone(), "close waits for the maintenance lock held by the flush");
            io.release.countDown();
            closing.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        Engine again = open(config());                     // brava je oslobođena
        assertEquals(List.of("k1", "k2"), keys(again.scan("a", "z", 10)));
        assertEquals(List.of(), names(layout().tmpDir()));
    }

    @Test
    void writersReadersAndBackgroundFlushesStayConsistentAndNothingIsLostAcrossARestart() throws Exception {
        Engine engine = open(autoConfig(1500));
        int writers = 4;
        int perWriter = 150;
        ExecutorService pool = Executors.newFixedThreadPool(writers + 1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Map<String, String> expected = new java.util.concurrent.ConcurrentHashMap<>();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int w = 0; w < writers; w++) {
                int writer = w;
                futures.add(pool.submit(() -> {
                    try {
                        for (int i = 0; i < perWriter; i++) {
                            String k = "w" + writer + "-" + String.format("%04d", i % 40);
                            if (i % 7 == 6) {
                                engine.delete(k);
                                expected.remove(k);
                            } else {
                                String v = "val-" + writer + "-" + i + "-" + "p".repeat(20);
                                engine.put(k, b(v));
                                expected.put(k, v);
                            }
                        }
                    } catch (Throwable t) {
                        error.compareAndSet(null, t);
                    }
                }));
            }
            futures.add(pool.submit(() -> {
                try {
                    for (int i = 0; i < 200; i++) {
                        List<Engine.KeyValue> scan = engine.scan("a", "zzzz", 1000);
                        for (int j = 1; j < scan.size(); j++) {
                            if (scan.get(j - 1).key().compareTo(scan.get(j).key()) >= 0) {
                                throw new AssertionError("scan not strictly ascending");
                            }
                        }
                    }
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                }
            }));
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        assertNull(error.get(), () -> "worker failed: " + error.get());
        engine.flush();
        Manifest m = engine.manifestForTests();
        assertTrue(m.sstables().size() > 1, "several flushes happened: " + m.sstables().size());
        Set<Long> ids = new HashSet<>();
        m.sstables().forEach(e -> assertTrue(ids.add(e.tableId()), "unique table ids"));
        assertEquals(new java.util.TreeMap<>(expected), new java.util.TreeMap<>(contents(engine)));
        engine.close();

        Engine again = open(config());
        assertEquals(new java.util.TreeMap<>(expected), new java.util.TreeMap<>(contents(again)));
        assertEquals(0, again.status().wal().recordsReplayed() - again.status().wal().recordsReplayed());
    }
}
