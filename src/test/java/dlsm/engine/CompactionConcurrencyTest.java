package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Čitaoci i pisci tokom compaction-a (odeljci 20.3 koraci 8-9, 20.5): životni vek čitalaca, backpressure. I3, I5. */
class CompactionConcurrencyTest extends CompactionTestSupport {


    @Test
    void concurrentReadersNeverSeeAMissingFileOrAnInconsistentResultWhilePublishingAndDeleting() throws Exception {
        Engine engine = open();
        int keys = 300;
        TreeMap<String, String> expected = new TreeMap<>();
        for (int i = 0; i < keys; i++) {
            if (i % 7 != 0) {
                expected.put(String.format("key%03d", i), "value-" + i);
            }
        }
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong reads = new AtomicLong();
        AtomicLong scans = new AtomicLong();

        Runnable round = () -> {                     // isti logički sadržaj, nove verzije: svaka runda je nova tabela
            for (int i = 0; i < keys; i++) {
                String k = String.format("key%03d", i);
                if (i % 7 == 0) {
                    engine.delete(k);
                } else {
                    engine.put(k, b("value-" + i));
                }
            }
            engine.flush();
        };
        round.run();

        List<Thread> readers = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            int id = t;
            Thread th = new Thread(() -> {
                java.util.Random rnd = new java.util.Random(id);
                try {
                    while (!stop.get()) {
                        int i = rnd.nextInt(keys);
                        String k = String.format("key%03d", i);
                        assertEquals(expected.get(k), str(engine.get(k)), "GET " + k);
                        reads.incrementAndGet();
                        if (rnd.nextInt(20) == 0) {
                            assertEquals(expected, new TreeMap<>(contents(engine)), "SCAN");
                            scans.incrementAndGet();
                        }
                    }
                } catch (Throwable e) {
                    errors.add(e);
                }
            }, "reader-" + t);
            th.start();
            readers.add(th);
        }

        SSTable firstGenerationReader = null;
        int compactions = 0;
        for (int cycle = 0; cycle < 8 && errors.isEmpty(); cycle++) {
            for (int r = 0; r < 3; r++) {
                round.run();
            }
            if (cycle == 0) {
                firstGenerationReader = engine.tablesForTests().get(0);
            }
            assertTrue(engine.compact().published());
            compactions++;
        }
        stop.set(true);
        for (Thread th : readers) {
            th.join(20_000);
        }

        assertEquals(List.of(), new ArrayList<>(errors).stream().map(Throwable::toString).toList());
        assertTrue(reads.get() > 100 && scans.get() > 0, "the readers really ran: " + reads + " GETs, " + scans + " SCANs");
        assertEquals(8, compactions);
        assertEquals(1, engine.status().sstableIds().size());
        assertEquals(1, names(new DataLayout(dataDir).sstDir()).size(), "every replaced table was deleted");
        SSTable old = firstGenerationReader;
        assertThrows(RuntimeException.class, () -> old.all(), "the handle of a removed table is closed");
        assertEquals(expected, new TreeMap<>(contents(engine)));
    }

    @Test
    void writesAndReadsProceedWhileACompactionIsRunningAndBackpressureResolvesAfterIt() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        fp.arm("hold", FailpointRegistry.Rule.of(Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, FailpointAction.PAUSE));
        // compaction stoji na failpoint-u i drži maintenanceLock
        EngineConfig config = cfgAt(dataDir).withAutoFlush(true).withCompactionThreshold(2)
                .withMemtableMaxBytes(300).withBackpressureTimeout(Duration.ofSeconds(60));
        Engine engine = open(config, fp);
        engine.put("t1", b("one"));
        engine.flush();
        engine.put("t2", b("two"));
        engine.flush();                    // dve tabele: automatski compaction počinje i staje na tački
        assertTrue(awaitStatus(fp, "hold", FailpointRegistry.Status.TRIGGERED, 10_000));
        assertTrue(engine.status().maintenance().compactionRunning());
        long markBefore = engine.status().flushedThroughSequence();

        AtomicInteger done = new AtomicInteger();
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();
        int total = 60;
        Thread writer = new Thread(() -> {
            try {
                for (int i = 0; i < total; i++) {
                    engine.put(String.format("w%03d", i), b("value-number-" + i));
                    done.incrementAndGet();
                }
            } catch (Throwable e) {
                errors.add(e);
            }
        }, "writer");
        writer.start();

        // mutacija nikad ne uzima maintenanceLock: piše se dok compaction stoji, sve dok backpressure ne zaustavi pisca
        assertTrue(await(() -> engine.status().state() == EngineState.BACKPRESSURED, 10_000), "the writer is held back");
        assertTrue(done.get() >= 8, "writes were accepted while the compaction held the maintenance lock: " + done);
        assertEquals(1, engine.status().writersWaiting());
        assertEquals("one", str(engine.get("t1")), "reads continue under backpressure");
        assertTrue(engine.status().immutable().isPresent());
        assertEquals(markBefore, engine.status().flushedThroughSequence(), "no flush could publish yet");

        assertTrue(fp.release("hold"));
        writer.join(30_000);
        assertEquals(List.of(), new ArrayList<>(errors).stream().map(Throwable::toString).toList());
        assertEquals(total, done.get());
        assertTrue(await(() -> engine.status().sstableIds().size() == 1 && !engine.status().maintenance().compactionRunning()
                && !engine.status().maintenance().compactionQueued() && engine.status().immutable().isEmpty()
                && engine.status().state() == EngineState.SERVING, 20_000), "everything settles: " + engine.status());

        Map<String, String> expected = new TreeMap<>(Map.of("t1", "one", "t2", "two"));
        for (int i = 0; i < total; i++) {
            expected.put(String.format("w%03d", i), "value-number-" + i);
        }
        assertEquals(expected, new TreeMap<>(contents(engine)));
        assertTrue(engine.status().maintenance().compactionsPublished() >= 1);
        assertFalse(engine.status().failed());
    }
}
