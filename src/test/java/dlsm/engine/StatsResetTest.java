package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import dlsm.engine.FailpointRegistry.Status;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Resetovanje brojača (odeljak 24.1): atomska granica, resetEpoch raste, sve ostalo netaknuto. */
class StatsResetTest extends CompactionTestSupport {

    private static void assertAllCountersZero(StorageStatus.Stats s) {
        assertEquals(0, s.walAppendAttempts());
        assertEquals(0, s.walAppendsCompleted());
        assertEquals(0, s.walForceAttempts());
        assertEquals(0, s.walForcesSucceeded());
        assertEquals(0, s.walBytesWritten());
        assertEquals(0, s.flushAttempts());
        assertEquals(0, s.flushPublications());
        assertEquals(0, s.compactionAttempts());
        assertEquals(0, s.compactionPublications());
        assertEquals(0, s.sstableDataBlocksRead());
        assertEquals(0, s.sstableDataBytesRead());
        assertEquals(0, s.bloomNegativeSkips());
        assertEquals(0, s.bloomPositiveProbes());
        assertEquals(0, s.rangeScanBlocksRead());
        assertEquals(0, s.orphanFilesRemoved());
        assertEquals(0, s.temporaryFilesRemoved());
        assertEquals(0, s.walRecordsReplayed());
        assertEquals(0, s.walTornTailsTruncated());
    }

    @Test
    void resetEpochGrowsByOnePerCallAndEveryCounterGoesToZero() throws Exception {
        Engine e = open();
        assertEquals(0, e.storageStatus().stats().resetEpoch());
        buildFourTables(e);
        e.get("alpha");
        e.scan("a", "z", 10);
        e.compact();
        assertTrue(e.storageStatus().stats().walAppendAttempts() > 0);
        assertTrue(e.storageStatus().stats().sstableDataBlocksRead() > 0);

        assertEquals(1, e.resetStats());
        StorageStatus.Stats s = e.storageStatus().stats();
        assertEquals(1, s.resetEpoch());
        assertAllCountersZero(s);
        assertEquals(2, e.resetStats());
        assertEquals(3, e.resetStats());
        assertEquals(3, e.storageStatus().stats().resetEpoch());

        e.put("n", b("1"));                          // posle granice brojanje se nastavlja
        assertEquals(1, e.storageStatus().stats().walAppendAttempts());
        assertEquals(3, e.storageStatus().stats().resetEpoch());
    }

    @Test
    void resetLeavesContentManifestSequencesFileIdsAndFailpointCountsUntouched() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        Map<String, String> model = buildFourTables(e);
        fp.arm("watch", Rule.of(Failpoints.WAL_AFTER_SYNC_BEFORE_MEMTABLE, FailpointAction.PAUSE).afterHits(1000));
        e.put("p", b("1"));
        e.put("q", b("2"));
        model.put("p", "1");
        model.put("q", "2");
        long hits = fp.state("watch").hits();
        assertEquals(2, hits);
        StorageStatus before = e.storageStatus();
        String contentBefore = fingerprint(e, UNIVERSE);
        long nextTableId = e.nextTableIdForTests();

        e.resetStats();

        StorageStatus after = e.storageStatus();
        assertEquals(before.manifest(), after.manifest());
        assertEquals(before.sstables(), after.sstables());
        assertEquals(before.nextSequence(), after.nextSequence());
        assertEquals(before.activeMemtable(), after.activeMemtable());
        assertEquals(before.walSegments(), after.walSegments());
        assertEquals(nextTableId, e.nextTableIdForTests());
        assertEquals(hits, fp.state("watch").hits(), "failpoint activation counts are not reset");
        assertEquals(Status.ARMED, fp.state("watch").status());
        assertEquals(contentBefore, fingerprint(e, UNIVERSE), "content is identical");
        assertEquals(model, contents(e));
        assertEquals(before.stats().resetEpoch() + 1, after.stats().resetEpoch());
    }

    @Test
    void theEpochIsProcessLocalAndStartsAtZeroAfterARestart() throws Exception {
        Engine e = open();
        e.resetStats();
        e.resetStats();
        e.close();
        assertEquals(0, open().storageStatus().stats().resetEpoch());
    }

    /**
     * Atomska granica pod opterećenjem: pisci, čitaoci, flush i compaction rade dok se resetStats() ponavlja; U SVAKOM
     * statusu moraju važiti parne nejednakosti (pokušaj >= završetak), a resetEpoch ne sme da opadne.
     */
    @Test
    void invariantsHoldInEveryStatusWhileResetsRaceWithWritersReadersFlushAndCompaction() throws Exception {
        Engine e = open(config().withMemtableMaxBytes(2_000));
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicBoolean stop = new AtomicBoolean();
        java.util.List<Thread> threads = new java.util.ArrayList<>();
        java.util.function.Consumer<Runnable> loop = body -> {
            Thread t = new Thread(() -> {
                try {
                    while (!stop.get()) {
                        body.run();
                    }
                } catch (BackpressureTimeoutException | CompactionFailedException | FlushFailedException expected) {
                    // dozvoljeno pod opterećenjem; ne utiče na invarijante
                } catch (Throwable error) {
                    failure.compareAndSet(null, error);
                }
            });
            t.setDaemon(true);
            threads.add(t);
        };
        AtomicLong n = new AtomicLong();
        for (int w = 0; w < 3; w++) {
            loop.accept(() -> e.put("k" + (n.incrementAndGet() % 64), b("v" + n.get())));
        }
        for (int r = 0; r < 2; r++) {
            loop.accept(() -> {
                e.get("k" + (n.get() % 64));
                e.scan("a", "z", 20);
            });
        }
        loop.accept(e::flush);
        loop.accept(e::compact);
        AtomicLong lastReset = new AtomicLong();
        loop.accept(() -> lastReset.set(e.resetStats()));
        threads.forEach(Thread::start);

        long previousEpoch = 0;
        long statuses = 0;
        long distinctEpochs = 0;
        long end = System.nanoTime() + 2_000_000_000L;
        while (System.nanoTime() < end && failure.get() == null) {
            StorageStatus.Stats s = e.storageStatus().stats();
            statuses++;
            assertTrue(s.walAppendsCompleted() <= s.walAppendAttempts(), "append: " + s);
            assertTrue(s.walForcesSucceeded() <= s.walForceAttempts(), "force: " + s);
            assertTrue(s.flushPublications() <= s.flushAttempts(), "flush: " + s);
            assertTrue(s.compactionPublications() <= s.compactionAttempts(), "compaction: " + s);
            assertTrue(s.rangeScanBlocksRead() <= s.sstableDataBlocksRead(), "scan blocks are part of data blocks: " + s);
            assertTrue(s.resetEpoch() >= previousEpoch, "resetEpoch never decreases");
            if (s.resetEpoch() > previousEpoch) {
                distinctEpochs++;
            }
            previousEpoch = s.resetEpoch();
        }
        stop.set(true);
        for (Thread t : threads) {
            t.join(30_000);
        }
        assertEquals(null, failure.get(), "no worker failed");
        assertTrue(statuses > 100, "enough statuses were sampled: " + statuses);
        assertTrue(distinctEpochs > 5, "resets really raced with the sampler: " + distinctEpochs);
        assertEquals(lastReset.get(), e.storageStatus().stats().resetEpoch());
    }
}
