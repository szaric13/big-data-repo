package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Rotacija, nepromenljiva MemTable, backpressure i put čitanja preko dva izvora (odeljci 9.1, 10, 10.1, 11). */
class RotationTest extends EngineTestSupport {

    /** Proverava POLJA strukturiranog loga (ime događaja i nivo), ne slobodan tekst. */
    private static final class LogCapture {
        final List<StructuredLog.Event> records = new CopyOnWriteArrayList<>();
        private AutoCloseable registration;

        boolean has(System.Logger.Level level, String event) {
            return records.stream().anyMatch(r -> r.level() == level && r.event().equals(event));
        }
    }

    private LogCapture logs;

    @BeforeEach
    void attachLogCapture() throws Exception {
        logs = new LogCapture();
        logs.registration = StructuredLog.addSink(logs.records::add);
    }

    @AfterEach
    void detachLogCapture() throws Exception {
        logs.registration.close();
    }

    private EngineConfig small(long timeoutMillis) {
        return config().withMemtableMaxBytes(100).withBackpressureTimeout(Duration.ofMillis(timeoutMillis));
    }

    /** Dva upisa od po 133 logička bajta: imutabilna {a}, aktivna {b}, a rotacija je opet potrebna. */
    private Engine blockedEngine(long timeoutMillis) throws Exception {
        Engine engine = open(small(timeoutMillis));
        engine.put("a", filled(100)); // 133 >= 100: rotacija potrebna
        engine.put("b", filled(100)); // rotira pre dopisivanja; 133 >= 100: opet potrebna
        EngineStatus s = engine.status();
        assertTrue(s.rotationNeeded());
        assertTrue(s.immutable().isPresent());
        return engine;
    }

    // ---------- par MemTable + WAL ----------

    @Test
    void rotationSwapsTheMemtableAndItsWalSegmentAsOnePair() throws Exception {
        Engine engine = open(100);
        engine.put("a", filled(100)); // seq 1
        EngineStatus before = engine.status();
        assertTrue(before.rotationNeeded());
        assertEquals(1, before.active().generation());
        assertEquals(List.of(1L), before.active().walSegmentIds());
        assertTrue(before.immutable().isEmpty());

        engine.put("b", filled(10));  // seq 2: rotacija pre dopisivanja

        EngineStatus after = engine.status();
        assertFalse(after.rotationNeeded());
        assertEquals(2, after.active().generation());
        assertEquals(List.of(2L), after.active().walSegmentIds());
        assertEquals(32 + 1 + 10, after.active().logicalBytes());
        assertEquals(2, after.active().maxSequence());

        EngineStatus.MemtableStatus frozen = after.immutable().orElseThrow();
        assertEquals(1, frozen.generation());
        assertEquals(List.of(1L), frozen.walSegmentIds());
        assertEquals(32 + 1 + 100, frozen.logicalBytes());
        assertEquals(1, frozen.maxSequence());

        // WAL fajlovi prate istu podelu: stara generacija u starom, nova u novom segmentu
        assertEquals(List.of("a"), TestWal.read(TestWal.file(dataDir, 1), 1).stream().map(InternalRecord::key).toList());
        assertEquals(List.of("b"), TestWal.read(TestWal.file(dataDir, 2), 2).stream().map(InternalRecord::key).toList());
    }

    @Test
    void theRotatedGenerationIsFrozenAndNoWriterCanModifyIt() throws Exception {
        Engine engine = open(100);
        engine.put("a", filled(100));
        engine.put("b", filled(10));      // rotira

        MemTable frozen = engine.immutableTableForTests();
        assertTrue(frozen.isFrozen());
        assertThrows(IllegalStateException.class,
                () -> frozen.apply(TestWal.put("a", 99, "tamper")));
        assertArrayEquals(filled(100), engine.get("a").orElseThrow());
        engine.close();

        Engine recovered = open(100);     // i oporavljena generacija je nepromenljiva od starta
        assertTrue(recovered.immutableTableForTests().isFrozen());
    }

    @Test
    void theTriggeringMutationSucceedsAndRotationHappensOnTheNextOne() throws Exception {
        Engine engine = open(100);
        engine.put("a", filled(1000));   // mnogo veći od praga: prihvaćen u praznu aktivnu tabelu
        assertTrue(engine.status().immutable().isEmpty(), "rotation must not run inside the triggering mutation");
        assertEquals(List.of(1L), engine.status().active().walSegmentIds());
        assertTrue(engine.isRotationNeeded());
    }

    @Test
    void singleRecordLargerThanTheThresholdIsNeverSplitOrRejected() throws Exception {
        Engine engine = open(100);
        engine.put("big", filled(5000));
        engine.put("next", b("n"));      // rotira; velika tabela postaje nepromenljiva u celini

        EngineStatus.MemtableStatus frozen = engine.status().immutable().orElseThrow();
        assertEquals(32 + 3 + 5000, frozen.logicalBytes());
        assertArrayEquals(filled(5000), engine.get("big").orElseThrow());
        assertEquals(1, TestWal.read(TestWal.file(dataDir, 1), 1).size());
    }

    // ---------- čitanje preko aktivne i nepromenljive ----------

    @Test
    void getAndScanSeeBothMemtablesAndTheHighestSequenceWins() throws Exception {
        Engine engine = open(100);
        engine.put("a", filled(100));    // seq 1, postaje nepromenljiva
        engine.put("b", b("B"));         // seq 2, aktivna

        assertArrayEquals(filled(100), engine.get("a").orElseThrow());   // iz nepromenljive
        assertArrayEquals(b("B"), engine.get("b").orElseThrow());        // iz aktivne
        assertEquals(List.of("a", "b"), keys(engine.scan("a", "z", 10)));

        engine.put("a", b("A2"));        // novija verzija u aktivnoj nadjačava stariju u nepromenljivoj
        assertArrayEquals(b("A2"), engine.get("a").orElseThrow());
        assertArrayEquals(b("A2"), engine.scan("a", "b", 10).get(0).value());

        engine.delete("a");              // tombstone u aktivnoj skriva PUT iz nepromenljive
        assertTrue(engine.get("a").isEmpty());
        assertEquals(List.of("b"), keys(engine.scan("a", "z", 10)));

        engine.put("a", b("A3"));        // i obrnuto: PUT posle tombstone-a je opet vidljiv
        assertArrayEquals(b("A3"), engine.get("a").orElseThrow());
        assertEquals(List.of("a", "b"), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void aNewerPutInTheActiveTableBeatsATombstoneInTheImmutableOne() throws Exception {
        Engine engine = open(100);
        engine.delete("y");              // seq 1: tombstone
        engine.put("pad", filled(100));  // seq 2: prag dostignut
        engine.put("y", b("new"));       // seq 3: rotira, pa piše u novu aktivnu

        assertEquals(1, engine.status().immutable().orElseThrow().generation());
        assertArrayEquals(b("new"), engine.get("y").orElseThrow());
        assertEquals(List.of("pad", "y"), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void scanLimitAndTombstonesBehaveAcrossBothTables() throws Exception {
        Engine engine = open(100);
        engine.put("a", filled(100));    // nepromenljiva
        engine.put("b", b("B"));
        engine.put("c", b("C"));
        engine.delete("b");              // tombstone u aktivnoj, PUT b nije u nepromenljivoj; ključ postoji samo kao tombstone
        assertEquals(List.of("a", "c"), keys(engine.scan("a", "z", 10)));
        assertEquals(List.of("a", "c"), keys(engine.scan("a", "z", 2)), "tombstone must not use up the limit");
        assertEquals(List.of("a"), keys(engine.scan("a", "z", 1)));
    }

    // ---------- neuspela rotacija ----------

    @Test
    void failedWalCreationKeepsTheOldPairAndDoesNotFailTheEngine() throws Exception {
        Engine engine = open(100);
        engine.put("a", filled(100));
        Path walOne = TestWal.file(dataDir, 1);
        long walOneSize = Files.size(walOne);

        // Rezervisano odredište već postoji: stvaranje segmenta 2 mora da pukne i NE sme da ga prepiše.
        Path occupied = TestWal.file(dataDir, 2);
        Files.write(occupied, b("JUNK"));

        assertThrows(RotationFailedException.class, () -> engine.put("b", filled(10)));

        EngineStatus s = engine.status();
        assertFalse(s.failed());
        assertTrue(s.rotationNeeded());
        assertEquals(1, s.active().generation());
        assertEquals(List.of(1L), s.active().walSegmentIds());
        assertTrue(s.immutable().isEmpty());
        assertEquals(2, engine.nextSequence(), "the rejected mutation consumed no sequence");
        assertTrue(engine.get("b").isEmpty());
        assertEquals(walOneSize, Files.size(walOne), "old WAL untouched");
        assertArrayEquals(b("JUNK"), Files.readAllBytes(occupied), "an existing destination is never overwritten");
        try (DirectoryStream<Path> tmp = Files.newDirectoryStream(new DataLayout(dataDir).tmpDir())) {
            assertFalse(tmp.iterator().hasNext(), "no temporary file left behind");
        }
        assertTrue(logs.has(System.Logger.Level.WARNING, "rotation.failed"));

        // sledeći pokušaj koristi sledeći ID (praznina je dozvoljena) i uspeva
        engine.put("b", filled(10));
        EngineStatus retried = engine.status();
        assertEquals(2, retried.active().generation());
        assertEquals(List.of(3L), retried.active().walSegmentIds());
        assertEquals(List.of(1L), retried.immutable().orElseThrow().walSegmentIds());
    }

    // ---------- backpressure ----------

    @Test
    void secondRotationWaitsWhileReadsContinueAndProceedsOnceTheImmutableIsRemoved() throws Exception {
        Engine engine = blockedEngine(30_000);
        long appendsBefore = engine.status().wal().appendAttempts();

        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> engine.put("c", filled(10)));
        assertTrue(await(() -> engine.status().writersWaiting() == 1, 5_000), "the writer should be waiting");
        assertFalse(writer.isDone());

        // čitanja se nastavljaju dok pisac čeka (await je pustio write lock)
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertArrayEquals(filled(100), engine.get("a").orElseThrow());
            assertArrayEquals(filled(100), engine.get("b").orElseThrow());
            assertEquals(List.of("a", "b"), keys(engine.scan("a", "z", 10)));
        });
        EngineStatus waiting = engine.status();
        assertEquals(1, waiting.writersWaiting());
        assertEquals(1, waiting.backpressureWaits());
        assertEquals(0, waiting.backpressureTimeouts());
        assertEquals(1, waiting.immutable().orElseThrow().generation());
        assertEquals(appendsBefore, waiting.wal().appendAttempts(), "a waiting writer must not touch the WAL");
        assertEquals(3, engine.nextSequence(), "a waiting writer holds no sequence yet");
        assertTrue(logs.has(System.Logger.Level.WARNING, "backpressure.wait"), "backpressure must be visible in the log");

        engine.removeImmutableForTests();   // kasnije: flush objavljuje SSTable i uklanja nepromenljivu tabelu

        writer.get(10, TimeUnit.SECONDS);
        EngineStatus done = engine.status();
        assertEquals(0, done.writersWaiting());
        assertEquals(2, done.immutable().orElseThrow().generation(), "second rotation happened: {b} is now immutable");
        assertEquals(3, done.active().generation());
        assertArrayEquals(filled(10), engine.get("c").orElseThrow());
        assertEquals(4, engine.nextSequence());
    }

    @Test
    void backpressureExpiresWithADefinedExceptionAndLeavesNoTrace() throws Exception {
        Engine engine = blockedEngine(150);
        long appends = engine.status().wal().appendAttempts();
        long start = System.nanoTime();

        assertThrows(BackpressureTimeoutException.class, () -> engine.put("c", filled(10)));

        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 100, "it must really wait");
        EngineStatus s = engine.status();
        assertEquals(1, s.backpressureWaits());
        assertEquals(1, s.backpressureTimeouts());
        assertEquals(0, s.writersWaiting());
        assertFalse(s.failed(), "a timeout is not a failure of the engine");
        assertEquals(3, engine.nextSequence(), "no sequence consumed");
        assertEquals(appends, s.wal().appendAttempts(), "WAL untouched");
        assertTrue(engine.get("c").isEmpty());
        assertTrue(logs.has(System.Logger.Level.WARNING, "backpressure.timeout"));

        engine.removeImmutableForTests();   // posle uklanjanja isti zahtev prolazi
        engine.put("c", filled(10));
        assertArrayEquals(filled(10), engine.get("c").orElseThrow());
    }

    @Test
    void closingTheEngineReleasesAWaitingWriterImmediately() throws Exception {
        Engine engine = blockedEngine(30_000);
        CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> engine.put("c", filled(10)));
        assertTrue(await(() -> engine.status().writersWaiting() == 1, 5_000));

        engine.close();

        assertTrue(await(writer::isDone, 5_000), "the writer must not sit out its 30 s deadline");
        assertTrue(writer.isCompletedExceptionally());
    }

    @Test
    void recoveredGenerationHoldsBackRotationUntilItIsRemoved() throws Exception {
        Engine first = open(100);
        first.put("a", filled(100));
        first.close();

        Engine engine = open(small(100));        // posle restarta nepromenljiva je oporavljena tabela
        assertEquals(1, engine.status().immutable().orElseThrow().generation());
        engine.put("b", filled(100));            // aktivna tabela puna, rotacija je potrebna
        assertThrows(BackpressureTimeoutException.class, () -> engine.put("c", b("C")));

        engine.removeImmutableForTests();        // flush (Deo IV) bi uradio isto
        engine.put("c", b("C"));
        assertArrayEquals(b("C"), engine.get("c").orElseThrow());
    }

    // ---------- restart posle rotacije ----------

    @Test
    void restartAfterRotationRecoversOldAndNewWalSegmentsTogether() throws Exception {
        Engine engine = open(100);
        engine.put("x", b("v1"));         // seq 1  wal-1
        engine.put("a", filled(100));     // seq 2  wal-1, prag
        engine.put("x", b("v2"));         // seq 3  rotira: wal-2
        engine.put("c", filled(10));      // seq 4  wal-2
        engine.removeImmutableForTests(); // kao da je flush uklonio generaciju 1; WAL ostaje na disku
        engine.put("d", filled(100));     // seq 5  wal-2, prag
        engine.close();
        assertEquals(List.of(1L, 2L), TestWal.ids(dataDir));

        Engine recovered = open(100);
        assertEquals(5, recovered.status().wal().recordsReplayed());
        assertEquals(6, recovered.nextSequence());
        assertArrayEquals(b("v2"), recovered.get("x").orElseThrow(), "newer version in the newer segment wins");
        assertArrayEquals(filled(100), recovered.get("a").orElseThrow());
        assertArrayEquals(filled(10), recovered.get("c").orElseThrow());
        assertArrayEquals(filled(100), recovered.get("d").orElseThrow());
        assertEquals(List.of("a", "c", "d", "x"), keys(recovered.scan("a", "z", 10)));

        EngineStatus.MemtableStatus immutable = recovered.status().immutable().orElseThrow();
        assertEquals(1, immutable.generation());
        assertEquals(List.of(1L, 2L), immutable.walSegmentIds());
        assertEquals(2, recovered.status().active().generation());
        assertEquals(List.of(3L), recovered.status().active().walSegmentIds());
        assertEquals(List.of(1L, 2L, 3L), TestWal.ids(dataDir));

        // još jedan ciklus: upis u novi segment, pa ponovo restart
        recovered.put("e", b("E"));
        recovered.close();
        Engine again = open(100);
        assertEquals(6, again.status().wal().recordsReplayed());
        assertEquals(7, again.nextSequence());
        assertEquals(List.of("a", "c", "d", "e", "x"), keys(again.scan("a", "z", 10)));
    }
}
