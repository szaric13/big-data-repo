package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** Pisci, čitaoci i "flush" nit koja uklanja nepromenljive tabele, uz česte rotacije: bez deadlock-a i duplikata. */
class EngineConcurrencyTest extends EngineTestSupport {

    private static final int WRITERS = 4;
    private static final int READERS = 4;
    private static final int ITERATIONS = 150;
    private static final int KEYS_PER_WRITER = 20;

    private static String s(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static String ownKey(int writer, int iteration) {
        return "w" + writer + "-" + (iteration % KEYS_PER_WRITER);
    }

    private static boolean isDelete(int iteration) {
        return iteration % 10 == 9;
    }

    @Test
    void writersReadersAndRotationsNeitherDeadlockNorDuplicateSequences() throws Exception {
        // mali prag: desetine rotacija; dug rok backpressure-a: isteći sme samo ako je nešto zaglavljeno
        EngineConfig config = config().withMemtableMaxBytes(1500).withBackpressureTimeout(Duration.ofSeconds(30));
        Engine engine = open(config);
        ExecutorService pool = Executors.newFixedThreadPool(WRITERS + READERS + 1);
        CountDownLatch start = new CountDownLatch(1);
        AtomicBoolean writersDone = new AtomicBoolean(false);
        AtomicLong readsWhileWriting = new AtomicLong();
        AtomicLong immutablesRemoved = new AtomicLong();
        ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<>();

        try {
            List<Future<?>> writerFutures = new ArrayList<>();
            for (int w = 0; w < WRITERS; w++) {
                int writer = w;
                writerFutures.add(pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < ITERATIONS; i++) {
                            engine.put("shared", b("w" + writer + ":" + i));        // mutacija 1
                            String key = ownKey(writer, i);
                            if (isDelete(i)) {                                       // mutacija 2
                                engine.delete(key);
                            } else {
                                engine.put(key, b(key + ":" + i));
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }

            // "flush": povremeno uklanja nepromenljivu tabelu da rotacije mogu da teku
            Future<?> flusher = pool.submit(() -> {
                try {
                    start.await();
                    while (!writersDone.get()) {
                        if (engine.status().immutable().isPresent()) {
                            engine.removeImmutableForTests();
                            immutablesRemoved.incrementAndGet();
                        }
                        Thread.sleep(20); // spor "flush": pisci moraju povremeno da čekaju backpressure
                    }
                } catch (Throwable t) {
                    errors.add(t);
                }
            });

            List<Future<?>> readerFutures = new ArrayList<>();
            for (int r = 0; r < READERS; r++) {
                readerFutures.add(pool.submit(() -> {
                    Map<String, Integer> lastSeen = new HashMap<>();
                    try {
                        start.await();
                        do {
                            boolean duringWrites = !writersDone.get();
                            checkSharedKey(engine);
                            checkScanSnapshot(engine, lastSeen);
                            if (duringWrites) {
                                readsWhileWriting.incrementAndGet();
                            }
                        } while (!writersDone.get());
                    } catch (Throwable t) {
                        errors.add(t);
                    }
                }));
            }

            start.countDown();
            for (Future<?> f : writerFutures) {
                f.get(90, TimeUnit.SECONDS); // timeout = deadlock/izgladnjivanje = pad testa
            }
            writersDone.set(true);
            flusher.get(30, TimeUnit.SECONDS);
            for (Future<?> f : readerFutures) {
                f.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(errors.isEmpty(), () -> "worker failed: " + errors.peek());

        // Svaka mutacija je dobila tačno jedan redni broj: bez izgubljenih i bez dupliranih.
        long totalMutations = (long) WRITERS * ITERATIONS * 2;
        assertEquals(1 + totalMutations, engine.nextSequence());
        EngineStatus status = engine.status();
        assertTrue(!status.failed());
        assertEquals(totalMutations, status.wal().appendsCompleted());
        assertEquals(totalMutations, status.wal().forceSuccesses());
        assertTrue(status.active().generation() > 3, "rotations must have happened: generation "
                + status.active().generation());

        Map<String, String> expected = expectedFinalState();
        assertLiveState(engine, expected);

        // Dokaz trajnosti i jedinstvenosti rednih brojeva: skener primorava STROGO rastuće brojeve kroz sve
        // segmente, a oporavak mora da pronađe svaku potvrđenu mutaciju tačno jednom.
        engine.close();
        Engine recovered = open(config);
        assertEquals(totalMutations, recovered.status().wal().recordsReplayed());
        assertEquals(1 + totalMutations, recovered.nextSequence());
        assertRecoveredState(recovered, expected);

        System.out.println("[concurrency] generations=" + status.active().generation()
                + " immutablesRemoved=" + immutablesRemoved.get()
                + " readsWhileWriting=" + readsWhileWriting.get()
                + " backpressureWaits=" + status.backpressureWaits()
                + " walSegments=" + TestWal.ids(dataDir).size());
    }

    private static Map<String, String> expectedFinalState() {
        Map<String, String> expected = new HashMap<>();
        for (int w = 0; w < WRITERS; w++) {
            for (int i = 0; i < ITERATIONS; i++) {
                String key = ownKey(w, i);
                expected.put(key, isDelete(i) ? null : key + ":" + i);
            }
        }
        return expected;
    }

    /**
     * Živo stanje posle simuliranog "flush-a": SSTable-a još nema, pa ključ čija je najnovija verzija bila samo u
     * uklonjenoj nepromenljivoj tabeli sme da nestane iz memorije (ostaje u WAL-u). Ono što JESTE vidljivo mora
     * biti tačno krajnja vrednost: najstarije verzije se gube prve, nikad nova ispred stare.
     */
    private static void assertLiveState(Engine engine, Map<String, String> expected) {
        expected.forEach((key, value) -> {
            var actual = engine.get(key);
            if (value == null) {
                assertTrue(actual.isEmpty(), "deleted key visible: " + key);
            } else if (actual.isPresent()) {
                assertArrayEquals(b(value), actual.get(), key);
            }
        });
        assertSharedKeyHoldsTheLastWrite(engine);
    }

    /** Posle restarta sve dolazi iz WAL-a: SVAKA potvrđena mutacija mora biti tu. */
    private static void assertRecoveredState(Engine engine, Map<String, String> expected) {
        expected.forEach((key, value) -> {
            if (value == null) {
                assertTrue(engine.get(key).isEmpty(), key);
            } else {
                assertArrayEquals(b(value), engine.get(key).orElseThrow(), key);
            }
        });
        assertSharedKeyHoldsTheLastWrite(engine);
    }

    /** Poslednji upis ključa "shared" u globalnom redosledu je i = ITERATIONS-1 nekog pisca. */
    private static void assertSharedKeyHoldsTheLastWrite(Engine engine) {
        String shared = s(engine.get("shared").orElseThrow());
        assertTrue(shared.matches("w[0-" + (WRITERS - 1) + "]:" + (ITERATIONS - 1)), shared);
    }

    private static void checkSharedKey(Engine engine) {
        engine.get("shared").ifPresent(value -> {
            if (!s(value).matches("w\\d+:\\d+")) {
                throw new AssertionError("malformed shared value: " + s(value));
            }
        });
    }

    /**
     * Jedan SCAN mora biti uređen, bez duplikata, a svaka vrednost mora pripadati svom ključu. Ključevi bez
     * brisanja (j % 10 != 9) nikad ne smeju "otići unazad": da je stara verzija iz nepromenljive tabele ikad
     * pobedila novu iz aktivne, vrednost bi se vratila na manju iteraciju.
     */
    private static void checkScanSnapshot(Engine engine, Map<String, Integer> lastSeen) {
        String previous = null;
        for (Engine.KeyValue entry : engine.scan("w", "x", 100_000)) {
            if (previous != null && previous.compareTo(entry.key()) >= 0) {
                throw new AssertionError("scan not strictly ascending: " + previous + " then " + entry.key());
            }
            previous = entry.key();
            String value = s(entry.value());
            if (!value.startsWith(entry.key() + ":")) {
                throw new AssertionError("value does not belong to key " + entry.key() + ": " + value);
            }
            int slot = Integer.parseInt(entry.key().substring(entry.key().indexOf('-') + 1));
            if (slot % 10 != 9) {
                int iteration = Integer.parseInt(value.substring(value.indexOf(':') + 1));
                Integer before = lastSeen.put(entry.key(), iteration);
                if (before != null && iteration < before) {
                    throw new AssertionError("key " + entry.key() + " went backwards: " + before + " -> " + iteration);
                }
            }
        }
    }
}
