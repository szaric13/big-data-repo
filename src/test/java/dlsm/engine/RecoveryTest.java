package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Oporavak pri pokretanju (odeljak 21): manifest + tabele, pa samo WAL sufiks iznad praga. I3, I6, I7, I9. */
class RecoveryTest extends EngineTestSupport {

    private DataLayout initialized() throws Exception {
        Engine e = Engine.open(config());
        e.close();
        DataLayout layout = new DataLayout(dataDir);
        for (long id : layout.walIds()) {
            Files.delete(layout.walFile(id));      // prazan segment inicijalizacije nam ne treba
        }
        return layout;
    }

    private static void publish(DataLayout layout, long generation, long nextTableId, long flushed,
                                SSTableMeta... tables) throws Exception {
        Files.writeString(layout.manifest(),
                SSTableTestSupport.manifestOf(generation, nextTableId, flushed, tables).toJson());
    }

    private static InternalRecord rec(String key, long seq, String value) {
        return TestWal.put(key, seq, value);
    }

    private static void wal(DataLayout layout, long id, InternalRecord... records) throws IOException {
        Files.write(layout.walFile(id), TestWal.segment(id, records));
    }

    private static String k(String prefix, int n) {
        return prefix + String.format("%03d", n);
    }

    private static InternalRecord[] range(String prefix, int from, int to) {
        List<InternalRecord> out = new ArrayList<>();
        for (int i = from; i <= to; i++) {
            out.add(rec(k(prefix, i), i, "v" + i));
        }
        return out.toArray(new InternalRecord[0]);
    }

    // ---------- 21.2: razrađen primer ----------

    @Test
    void theWorkedExampleOfSection212RecoversThroughTheManifestThenTheWalSuffixAndAnIncompleteTail()
            throws Exception {
        DataLayout layout = initialized();
        SSTableMeta t1 = SSTableTestSupport.install(layout, 1, range("k", 1, 20));
        SSTableMeta t2 = SSTableTestSupport.install(layout, 2, range("k", 21, 40));
        publish(layout, 12, 3, 40, t1, t2);                              // generacija 12, flushedThroughSequence 40
        wal(layout, 6, range("m", 41, 47));
        byte[] partial = TestWal.frame(rec("m048", 48, "never confirmed"));
        TestWal.append(layout.walFile(6), Arrays.copyOf(partial, partial.length - 5));  // prefiks okvira za 48
        long cleanLength = Files.size(layout.walFile(6)) - (partial.length - 5);

        Engine engine = open();

        assertEquals(1, engine.status().wal().truncatedTails(), "step 9: only the incomplete final frame is cut");
        assertEquals(cleanLength, Files.size(layout.walFile(6)), "truncated to the start of that frame (and forced)");
        assertEquals(7, engine.status().wal().recordsReplayed(), "sequences 41-47 only; 1-40 live in the tables");
        assertEquals(48, engine.nextSequence(), "the attempted 48 never durably owned that number");
        assertNotNull(engine.immutableTableForTests(), "a recovered immutable generation exists");
        assertEquals(47, engine.immutableTableForTests().maxSequence());
        assertEquals(List.of(6L), engine.status().immutable().orElseThrow().walSegmentIds(),
                "it is protected by the old segment until a flush publishes it");
        assertEquals(List.of(7L), engine.status().active().walSegmentIds(), "a NEW active segment, never the old one");
        assertEquals(2, engine.tablesForTests().size());
        assertEquals(47, engine.scan("a", "z", 1000).size());
        assertEquals(12, engine.manifestForTests().generation());
        assertEquals(0, engine.status().wal().appendsCompleted(), "replay never writes the records to the WAL again");
        assertEquals(EngineState.SERVING, engine.status().state());
    }

    @Test
    void recoveringTwiceFromTheSameDiskStateIsIdempotent() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 3, 2, 3, SSTableTestSupport.install(layout, 1, range("k", 1, 3)));
        wal(layout, 4, range("m", 4, 9));
        String before = TestWal.sha256(layout.walFile(4));

        Engine first = open();
        List<String> keysFirst = keys(first.scan("a", "z", 100));
        assertEquals(6, first.status().wal().recordsReplayed());
        first.close();                                   // pad "usred" oporavka: ništa nije objavljeno
        Engine second = open();

        assertEquals(keysFirst, keys(second.scan("a", "z", 100)), "nothing duplicated, resurrected or lost (I6)");
        assertEquals(6, second.status().wal().recordsReplayed());
        assertEquals(before, TestWal.sha256(layout.walFile(4)), "the data segment is never rewritten");
        assertEquals(10, second.nextSequence());
    }

    // ---------- 21.3: pravilo ponovne primene ----------

    @Test
    void onlyRecordsAboveTheHighWaterMarkAreReplayedAndTheSegmentKeepsProtectingThem() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 3, SSTableTestSupport.install(layout, 1, range("k", 1, 3)));
        wal(layout, 5, range("k", 1, 5));                // 1..3 su već u tabeli, 4..5 nisu

        Engine engine = open();

        assertEquals(2, engine.status().wal().recordsReplayed());
        assertEquals(List.of("k001", "k002", "k003", "k004", "k005"), keys(engine.scan("a", "z", 100)));
        assertEquals(List.of(5L), engine.status().immutable().orElseThrow().walSegmentIds());
        assertTrue(Files.exists(layout.walFile(5)), "a segment with ANY uncovered record is kept");
        assertEquals(6, engine.nextSequence());
    }

    @Test
    void aSegmentCoveredEntirelyByTheManifestIsRemovedAndNoImmutableGenerationExists() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 3, SSTableTestSupport.install(layout, 1, range("k", 1, 3)));
        wal(layout, 5, range("k", 1, 3));

        Engine engine = open();

        assertEquals(0, engine.status().wal().recordsReplayed());
        assertNull(engine.immutableTableForTests(), "nothing to replay, so no recovered generation");
        assertFalse(Files.exists(layout.walFile(5)), "step 13: fully covered segments are removed");
        assertEquals(List.of(6L), TestWal.ids(dataDir));
        assertEquals(4, engine.nextSequence(), "max(flushedThroughSequence, greatest WAL sequence) + 1");
        assertEquals(1, engine.generationOfActiveForTests());
    }

    @Test
    void theNextSequenceCountsSuppressedVersionsAndStaysAboveTheHighWaterMark() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 3, SSTableTestSupport.install(layout, 1, range("k", 1, 3)));
        wal(layout, 5, rec("a", 4, "first"), rec("a", 8, "second"));   // verzija 4 je potisnuta, ali je trajna

        Engine engine = open();

        assertEquals("second", new String(engine.get("a").orElseThrow()));
        assertEquals(9, engine.nextSequence(), "a number of a suppressed durable record is never reused");
    }

    @Test
    void replayedTombstonesBeatOlderVersionsInPublishedTablesExactlyLikeValues() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 2, SSTableTestSupport.install(layout, 1, rec("gone", 1, "old"), rec("stay", 2, "x")));
        wal(layout, 5, TestWal.del("gone", 3), rec("fresh", 4, "new"));

        Engine engine = open();

        assertTrue(engine.get("gone").isEmpty());
        assertEquals(List.of("fresh", "stay"), keys(engine.scan("a", "z", 10)));
    }

    @Test
    void aRecoveredGenerationMayExceedTheThresholdAndTheNormalBackpressureRuleThenApplies() throws Exception {
        DataLayout layout = initialized();
        InternalRecord[] records = new InternalRecord[5];
        for (int i = 0; i < 5; i++) {
            records[i] = rec(k("big", i), i + 1, "x".repeat(80));
        }
        wal(layout, 3, records);
        EngineConfig tiny = config().withMemtableMaxBytes(100).withBackpressureTimeout(Duration.ofMillis(200));

        Engine engine = open(tiny);

        assertTrue(engine.status().immutable().orElseThrow().logicalBytes() > 100,
                "replay never discards valid WAL records because of the size limit");
        assertEquals(5, keys(engine.scan("a", "z", 100)).size());
        engine.put("a1", b("x".repeat(80)));               // aktivna prihvata upise ...
        assertThrows(BackpressureTimeoutException.class, () -> engine.put("a2", b("y")),
                "... ali kad se napuni važi pravilo jedne nepromenljive generacije");
        engine.flush();                                    // objavljivanje oslobađa pisce
        engine.put("a2", b("y"));
        assertEquals(7, keys(engine.scan("a", "z", 100)).size());
    }

    // ---------- 21.1: redosled, 21.4: otkazi ----------

    @Test
    void validationHappensBeforeCleanupSoAFailedStartupDeletesNoEvidence() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 3, 2, SSTableTestSupport.install(layout, 1, range("k", 1, 2)));
        SSTableTestSupport.install(layout, 2, rec("orphan", 9, "o"));            // orphan
        Path tmp = layout.tmpDir().resolve("sst-00000000000000000007.abc.tmp");
        Files.writeString(tmp, "partial");
        SSTableTestSupport.flip(layout.sstFile(1), 40);                         // oštećena REFERENCIRANA tabela

        assertThrows(ManifestException.class, () -> Engine.open(config()));

        assertTrue(Files.exists(layout.sstFile(2)), "step 6 never ran: the orphan is still there");
        assertTrue(Files.exists(tmp), "and so is the temporary file");
        assertThrows(ManifestException.class, () -> Engine.open(config()), "and it fails again, the same way");
    }

    @Test
    void aCompleteBadFrameInsideACoveredSegmentStillAbortsStartup() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 3, SSTableTestSupport.install(layout, 1, range("k", 1, 3)));
        wal(layout, 5, range("k", 1, 3));
        TestWal.flipByte(layout.walFile(5), WalFormat.HEADER_LENGTH + 60);     // unutar drugog okvira

        assertThrows(WalCorruptionException.class, () -> Engine.open(config()),
                "every frame is validated before anything is skipped or deleted (I7)");
        assertTrue(Files.exists(layout.walFile(5)), "evidence is kept");
    }

    @Test
    void theHighWaterMarkNeverLetsAnInvalidSequenceOrderSlipThrough() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 5, SSTableTestSupport.install(layout, 1, range("k", 1, 5)));
        wal(layout, 5, rec("a", 3, "x"), rec("b", 2, "y"));                     // oba pokrivena, ali neuređena

        assertThrows(WalCorruptionException.class, () -> Engine.open(config()));
    }

    @Test
    void startupRemovesTemporaryAndOrphanFilesAndForcesTheDirectories() throws Exception {
        DataLayout layout = initialized();
        publish(layout, 1, 2, 2, SSTableTestSupport.install(layout, 1, range("k", 1, 2)));
        SSTableTestSupport.install(layout, 5, rec("orphan", 9, "o"));
        Files.writeString(layout.tmpDir().resolve("MANIFEST-2.tmp"), "{}");
        Files.writeString(layout.tmpDir().resolve("sst-00000000000000000006.x.tmp"), "partial");

        Engine engine = open();

        assertEquals(List.of("sst-00000000000000000001.sst"), names(layout.sstDir()));
        assertEquals(List.of(), names(layout.tmpDir()));
        assertEquals(7, engine.nextTableIdForTests(), "ids of removed files still count (computed before cleanup)");
        assertEquals(List.of("k001", "k002"), keys(engine.scan("a", "z", 10)));
    }

    private static List<String> names(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        try (var s = Files.newDirectoryStream(dir)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        java.util.Collections.sort(out);
        return out;
    }
}
