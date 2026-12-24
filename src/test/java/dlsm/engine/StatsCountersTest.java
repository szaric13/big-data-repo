package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Rule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Granice uvećavanja svih 18 brojača iz tabele u odeljku 24: bar jedan test po brojaču. */
class StatsCountersTest extends CompactionTestSupport {

    private static StorageStatus.Stats stats(Engine e) {
        return e.storageStatus().stats();
    }

    private static long frame(String key, int valueLength) {
        return 30L + key.length() + valueLength;
    }

    private static long dataLength(Path sst) throws Exception {
        byte[] all = Files.readAllBytes(sst);
        return SSTableFormat.decodeFooter(Arrays.copyOfRange(all, all.length - SSTableFormat.FOOTER_LENGTH, all.length),
                sst.getFileName().toString()).dataLength();
    }

    // ---------- WAL ----------

    @Test
    void walCountersOfASuccessfulMutation() throws Exception {
        Engine e = open();
        e.put("alpha", b("A"));
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.walAppendAttempts());
        assertEquals(1, s.walAppendsCompleted());
        assertEquals(1, s.walForceAttempts());
        assertEquals(1, s.walForcesSucceeded());
        assertEquals(frame("alpha", 1), s.walBytesWritten(), "frame bytes only, without the segment header");
    }

    @Test
    void anAttemptIsCountedBeforeTheFirstWriteEvenIfNothingIsWritten() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        fp.arm("t", Rule.of(Failpoints.WAL_BEFORE_APPEND, FailpointAction.IO_ERROR));
        assertThrows(EngineFailedException.class, () -> e.put("a", b("1")));
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.walAppendAttempts());
        assertEquals(0, s.walAppendsCompleted());
        assertEquals(0, s.walForceAttempts());
        assertEquals(0, s.walBytesWritten());
    }

    @Test
    void aPartiallyAppendedFrameCountsItsBytesButIsNotCompleted() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.IO_ERROR).parameter("prefixBytes", 9));
        assertThrows(EngineFailedException.class, () -> e.put("a", b("1")));
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.walAppendAttempts());
        assertEquals(0, s.walAppendsCompleted());
        assertEquals(9, s.walBytesWritten(), "bytes of the partial append that later fails are included");
        assertEquals(0, s.walForceAttempts());
    }

    @Test
    void aFailedForceCountsTheAttemptButNotTheSuccess() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("seed", b("S"));
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, FailpointAction.IO_ERROR));
        assertThrows(EngineFailedException.class, () -> e.put("a", b("1")));
        StorageStatus.Stats s = stats(e);
        assertEquals(2, s.walAppendAttempts());
        assertEquals(2, s.walAppendsCompleted(), "every byte was accepted before the force");
        assertEquals(2, s.walForceAttempts());
        assertEquals(1, s.walForcesSucceeded());
    }

    // ---------- flush i compaction ----------

    @Test
    void flushCountersAndNoOp() throws Exception {
        Engine e = open();
        e.flush();                                                       // NO_OP
        assertEquals(0, stats(e).flushAttempts());
        assertEquals(0, stats(e).flushPublications());
        e.put("a", b("1"));
        e.flush();
        assertEquals(1, stats(e).flushAttempts());
        assertEquals(1, stats(e).flushPublications());
        e.flush();                                                       // opet NO_OP
        assertEquals(1, stats(e).flushAttempts());
        assertEquals(1, stats(e).flushPublications());
    }

    @Test
    void aFailedFlushCountsTheAttemptOnlyAndCountsTheRemovedOutputAsAnOrphan() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("a", b("1"));
        fp.arm("t", Rule.of(Failpoints.FLUSH_AFTER_SSTABLE_FINALIZE_BEFORE_MANIFEST, FailpointAction.RETURN_ERROR));
        assertThrows(FlushFailedException.class, e::flush);
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.flushAttempts());
        assertEquals(0, s.flushPublications());
        assertEquals(1, s.orphanFilesRemoved(), "the finalized, unpublished .sst was really removed");
        assertEquals(0, s.temporaryFilesRemoved(), "the tmp file had already been renamed");
    }

    @Test
    void compactionCountersAndNoOpWithZeroAndOneTable() throws Exception {
        Engine e = open();
        e.compact();                                                     // 0 tabela
        e.put("a", b("1"));
        e.flush();
        e.compact();                                                     // 1 tabela
        assertEquals(0, stats(e).compactionAttempts());
        assertEquals(0, stats(e).compactionPublications());
        e.put("b", b("2"));
        e.flush();
        e.compact();
        assertEquals(1, stats(e).compactionAttempts());
        assertEquals(1, stats(e).compactionPublications());
    }

    @Test
    void aFailedCompactionCountsTheAttemptOnly() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        buildFourTables(e);
        fp.arm("t", Rule.of(Failpoints.COMPACTION_AFTER_SELECTION_BEFORE_OUTPUT, FailpointAction.RETURN_ERROR));
        assertThrows(CompactionFailedException.class, e::compact);
        assertEquals(1, stats(e).compactionAttempts());
        assertEquals(0, stats(e).compactionPublications());
    }

    // ---------- čitanje SSTable-a ----------

    private Engine oneBlockTable() throws Exception {
        Engine e = open();
        e.put("b", b("1"));
        e.put("d", b("2"));
        e.flush();
        e.resetStats();                  // validacija pri flush-u ne ulazi u brojeve posle granice
        return e;
    }

    @Test
    void aGetReadsOneBlockWithItsPhysicalBytes() throws Exception {
        Engine e = oneBlockTable();
        long block = dataLength(TestWalSst.file(dataDir, 1));
        assertEquals(1, e.get("b").orElseThrow().length);
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.sstableDataBlocksRead());
        assertEquals(block, s.sstableDataBytesRead());
        assertEquals(1, s.bloomPositiveProbes());
        assertEquals(0, s.bloomNegativeSkips());
        assertEquals(0, s.rangeScanBlocksRead(), "GET is not a scan");
    }

    @Test
    void aBloomNegativeSkipsTheBlockAndAKeyOutsideTheRangeConsultsNoFilter() throws Exception {
        Engine e = oneBlockTable();
        SSTable table = e.tablesForTests().get(0);
        e.get("a");                          // izvan [b, d]: ključni opseg odbacuje, Bloom se ne konsultuje
        e.get("z");
        assertEquals(0, stats(e).bloomNegativeSkips() + stats(e).bloomPositiveProbes());
        assertEquals(0, stats(e).sstableDataBlocksRead());

        long skipsBefore = table.bloomSkips();
        boolean skipped = false;
        for (int i = 0; i < 200 && !skipped; i++) {
            e.get("c" + i);                  // unutar opsega, odsutan; Bloom sme da kaže "možda" (lažno pozitivan)
            skipped = table.bloomSkips() > skipsBefore;
        }
        assertTrue(skipped, "some absent in-range key is rejected by the filter");
        StorageStatus.Stats s = stats(e);
        assertEquals(table.bloomSkips(), s.bloomNegativeSkips(), "one count per consulted table");
        assertEquals(table.bloomChecks(), s.bloomNegativeSkips() + s.bloomPositiveProbes());
        assertEquals(s.bloomPositiveProbes(), s.sstableDataBlocksRead(), "only a positive answer reads a block");
    }

    @Test
    void aScanReadsBlocksWithoutConsultingBloomFiltersAndCountsThemInBothCounters() throws Exception {
        Engine e = oneBlockTable();
        assertEquals(2, e.scan("a", "z", 10).size());
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.rangeScanBlocksRead());
        assertEquals(1, s.sstableDataBlocksRead(), "included in the general counter");
        assertEquals(dataLength(TestWalSst.file(dataDir, 1)), s.sstableDataBytesRead());
        assertEquals(0, s.bloomNegativeSkips() + s.bloomPositiveProbes(), "SCAN does not consult Bloom filters");
    }

    @Test
    void compactionReadsCountAsDataBlocksButNeverAsScanBlocks() throws Exception {
        Engine e = open();
        e.put("a", b("1"));
        e.flush();
        e.put("b", b("2"));
        e.flush();
        e.resetStats();
        e.compact();
        StorageStatus.Stats s = stats(e);
        assertTrue(s.sstableDataBlocksRead() >= 2, "both inputs are read (and the output is validated)");
        assertEquals(0, s.rangeScanBlocksRead());
    }

    @Test
    void startupValidationIsCountedUnlessTheCountersAreResetAfterIt() throws Exception {
        Engine first = open();
        buildFourTables(first);
        long blocks = first.tablesForTests().stream().mapToLong(t -> t.meta().blockCount()).sum();
        long bytes = 0;
        for (SSTable t : first.tablesForTests()) {
            bytes += dataLength(t.path());
        }
        first.close();

        Engine e = open();
        assertEquals(blocks, stats(e).sstableDataBlocksRead());
        assertEquals(bytes, stats(e).sstableDataBytesRead());
        e.resetStats();
        assertEquals(0, stats(e).sstableDataBlocksRead());
        assertEquals(0, stats(e).sstableDataBytesRead());
    }

    // ---------- čišćenje, replay, odsecanje ----------

    @Test
    void startupCleanupCountsEachReallyRemovedFileOnly() throws Exception {
        Engine first = open();
        first.put("a", b("1"));
        first.flush();
        first.close();
        DataLayout layout = new DataLayout(dataDir);
        Files.write(layout.sstFile(99), new byte[] {1, 2, 3});                       // orphan
        Files.write(layout.tmpDir().resolve("one.tmp"), new byte[] {1});
        Files.write(layout.tmpDir().resolve("two.tmp"), new byte[] {2});

        Engine e = open();
        StorageStatus.Stats s = stats(e);
        assertEquals(1, s.orphanFilesRemoved(), "the referenced table is neither removed nor counted");
        assertEquals(2, s.temporaryFilesRemoved());
        assertTrue(Files.exists(layout.sstFile(1)));
        e.close();
        assertEquals(0, stats(open()).orphanFilesRemoved(), "nothing left to remove: nothing counted");
    }

    @Test
    void onlyReallyReappliedRecordsAreCountedAsReplayed() throws Exception {
        Engine first = open();
        for (int i = 0; i < 5; i++) {
            first.put("k" + i, b("v"));
        }
        first.close();
        Engine second = open();
        assertEquals(5, stats(second).walRecordsReplayed());
        second.flush();                      // sve je sada u SSTable: pokriveni zapisi se ne primenjuju ponovo
        second.close();
        assertEquals(0, stats(open()).walRecordsReplayed());
    }

    @Test
    void aTornTailIsCountedWhenItIsReallyTruncatedAndNotTheNextTime() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        e.put("seed", b("S"));
        fp.arm("t", Rule.of(Failpoints.WAL_AFTER_RECORD_PREFIX, FailpointAction.IO_ERROR).parameter("prefixBytes", 9));
        assertThrows(EngineFailedException.class, () -> e.put("a", b("1")));
        e.close();

        Engine recovered = open();
        assertEquals(1, stats(recovered).walTornTailsTruncated());
        assertEquals(1, stats(recovered).walRecordsReplayed());
        recovered.close();
        assertEquals(0, stats(open()).walTornTailsTruncated(), "the tail is already gone");
    }

    /** Putanje SSTable fajlova bez oslanjanja na Engine. */
    static final class TestWalSst {
        static Path file(Path dataDir, long id) {
            return new DataLayout(dataDir).sstFile(id);
        }
    }

    @Test
    void removingTheTemporaryWalFileOfAFailedSegmentCreationIsNotCounted() throws Exception {
        Engine e = open(config().withMemtableMaxBytes(100));
        e.put("a", b("x".repeat(100)));
        java.nio.file.Files.write(TestWal.file(dataDir, 2), b("JUNK"));   // the reserved destination exists
        long before = e.storageStatus().stats().temporaryFilesRemoved();
        assertThrows(RotationFailedException.class, () -> e.put("b", b("y")));
        try (java.nio.file.DirectoryStream<java.nio.file.Path> tmp =
                     java.nio.file.Files.newDirectoryStream(new DataLayout(dataDir).tmpDir())) {
            assertTrue(!tmp.iterator().hasNext(), "the temporary WAL file really was removed");
        }
        assertEquals(before, e.storageStatus().stats().temporaryFilesRemoved(),
                "team choice TC-06: this removal is not counted");
    }
}
