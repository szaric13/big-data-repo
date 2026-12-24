package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Šema, konzistentnost i izvođenje statusa (odeljak 24, invarijanta I9); JSON se proverava parserom projekta. */
class StatusSnapshotTest extends CompactionTestSupport {

    static final List<String> TOP = List.of("protocolVersion", "nodeId", "lifecycle", "engineMode", "writeBackpressure",
            "backpressuredWriters", "lastFatalError", "nextSequence", "activeMemtable", "immutableMemtable",
            "walSegments", "manifest", "sstables", "maintenance", "stats");
    static final List<String> STATS = List.of("resetEpoch", "walAppendAttempts", "walAppendsCompleted",
            "walForceAttempts", "walForcesSucceeded", "walBytesWritten", "flushAttempts", "flushPublications",
            "compactionAttempts", "compactionPublications", "sstableDataBlocksRead", "sstableDataBytesRead",
            "bloomNegativeSkips", "bloomPositiveProbes", "rangeScanBlocksRead", "orphanFilesRemoved",
            "temporaryFilesRemoved", "walRecordsReplayed", "walTornTailsTruncated");

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(String text) {
        return (Map<String, Object>) Json.parse(text);
    }

    @Test
    void freshDatabaseHasTheExactSchemaFromSection24() throws Exception {
        Engine e = open();
        Map<String, Object> j = json(e.storageStatus().toJson());

        assertEquals(TOP, List.copyOf(j.keySet()), "required fields, in specification order");
        assertEquals(1L, j.get("protocolVersion"));
        assertEquals("standalone", j.get("nodeId"));
        assertEquals("READY", j.get("lifecycle"));
        assertEquals("SERVING", j.get("engineMode"));
        assertEquals(false, j.get("writeBackpressure"));
        assertEquals(0L, j.get("backpressuredWriters"));
        assertNull(j.get("lastFatalError"));
        assertEquals(1L, j.get("nextSequence"));
        assertNull(j.get("immutableMemtable"));
        Map<?, ?> active = (Map<?, ?>) j.get("activeMemtable");
        assertEquals(List.of("generation", "walSegmentId", "entryCount", "logicalBytes", "minSequence", "maxSequence",
                "rotationRequired"), List.copyOf(active.keySet()));
        assertNull(active.get("minSequence"));
        assertNull(active.get("maxSequence"));
        List<?> wal = (List<?>) j.get("walSegments");
        assertEquals(1, wal.size());
        Map<?, ?> seg = (Map<?, ?>) wal.get(0);
        assertEquals("ACTIVE", seg.get("role"));
        assertEquals((long) WalFormat.HEADER_LENGTH, seg.get("sizeBytes"));
        assertNull(seg.get("minSequence"));
        assertEquals(Map.of("generation", 0L, "nextTableId", 1L, "flushedThroughSequence", 0L, "sstableCount", 0L),
                j.get("manifest"));
        assertEquals(List.of(), j.get("sstables"));
        Map<?, ?> m = (Map<?, ?>) j.get("maintenance");
        assertEquals("NONE", m.get("operation"));
        assertEquals("IDLE", m.get("phase"));
        assertNull(m.get("targetSequence"));
        assertEquals(List.of(), m.get("inputTableIds"));
        Map<?, ?> stats = (Map<?, ?>) j.get("stats");
        assertEquals(STATS, List.copyOf(stats.keySet()), "19 stats fields");
        stats.values().forEach(v -> assertEquals(0L, v));
    }

    @Test
    void sharedStatusHasTheSyntheticPartitionAndStandaloneDefaults() throws Exception {
        Engine e = open();
        Map<String, Object> j = json(e.nodeStatus().toJson());
        assertEquals(List.of("protocolVersion", "nodeId", "nodeRole", "lifecycle", "metadataRevision",
                "metadataLeaderId", "partitions", "standaloneStorage"), List.copyOf(j.keySet()));
        assertEquals("STORAGE", j.get("nodeRole"));
        assertEquals(0L, j.get("metadataRevision"));
        assertNull(j.get("metadataLeaderId"));
        List<?> parts = (List<?>) j.get("partitions");
        assertEquals(1, parts.size());
        assertEquals(Map.of("partitionId", 0L, "role", "PRIMARY", "epoch", 0L, "ready", true,
                "lastAcceptedSequence", 0L, "lastDurableSequence", 0L), parts.get(0));
        assertEquals(Map.of("engineMode", "SERVING", "manifestGeneration", 0L, "flushedThroughSequence", 0L,
                "activeWalSegmentId", 1L, "sstableCount", 0L, "writeBackpressure", false), j.get("standaloneStorage"));

        e.put("a", b("1"));
        e.put("b", b("2"));
        NodeStatus.Partition p = e.nodeStatus().partitions().get(0);
        assertEquals(2, p.lastAcceptedSequence());
        assertEquals(2, p.lastDurableSequence());
    }

    @Test
    void numbersFollowMutationsAndMatchTheRealEngineState() throws Exception {
        Engine e = open();
        e.put("alpha", b("A"));
        e.put("alpha", b("AA"));
        e.delete("beta");
        StorageStatus s = e.storageStatus();

        assertEquals(4L, s.nextSequence());
        StorageStatus.ActiveMemtable a = s.activeMemtable();
        assertEquals(2, a.entryCount(), "tombstone counts as a stored entry; the overwritten record does not");
        assertEquals(e.activeMemtableLogicalBytes(), a.logicalBytes());
        assertEquals(1L, a.minSequence());
        assertEquals(3L, a.maxSequence());
        StorageStatus.WalSegment w = s.walSegments().get(0);
        assertEquals(1L, w.minSequence());
        assertEquals(3L, w.maxSequence());
        assertEquals(java.nio.file.Files.size(TestWal.file(dataDir, 1)), w.sizeBytes(), "size is the real file size");
    }

    @Test
    void tablesAreOrderedByIdAndTheCountEqualsTheArrayEverywhere() throws Exception {
        Engine e = open();
        buildFourTables(e);
        StorageStatus s = e.storageStatus();

        assertEquals(List.of(1L, 2L, 3L, 4L), s.sstables().stream().map(StorageStatus.SstableInfo::tableId).toList());
        assertEquals(s.sstables().size(), s.manifest().sstableCount());
        assertEquals(e.manifestForTests().generation(), s.manifest().generation());
        assertEquals(e.manifestForTests().flushedThroughSequence(), s.manifest().flushedThroughSequence());
        assertEquals(e.manifestForTests().nextTableId(), s.manifest().nextTableId());
        for (int i = 0; i < 4; i++) {
            SSTableMeta m = e.tablesForTests().get(i).meta();
            StorageStatus.SstableInfo t = s.sstables().get(i);
            assertEquals(DataLayout.sstFileName(m.tableId()), t.file());
            assertEquals(m.minKey(), t.minKey());
            assertEquals(m.maxKey(), t.maxKey());
            assertEquals(m.entryCount(), t.entryCount());
            assertEquals(m.sizeBytes(), t.sizeBytes());
            assertEquals(m.minSequence(), t.minSequence());
            assertEquals(m.maxSequence(), t.maxSequence());
        }
        assertEquals(s.sstables().size(), e.nodeStatus().standaloneStorage().sstableCount());

        e.compact();
        StorageStatus c = e.storageStatus();
        assertEquals(1, c.sstables().size());
        assertEquals(1, c.manifest().sstableCount());
        assertEquals(5L, c.sstables().get(0).tableId());
    }

    @Test
    void theModelRefusesInternallyInconsistentCombinations() throws Exception {
        StorageStatus s = open().storageStatus();
        assertThrows(IllegalArgumentException.class, () -> new StorageStatus(1, "n", s.lifecycle(), s.engineMode(), false,
                0, null, 1L, s.activeMemtable(), null, s.walSegments(),
                new StorageStatus.ManifestInfo(0, 1, 0, 3), List.of(), s.maintenance(), s.stats()));
        StorageStatus.SstableInfo t1 = new StorageStatus.SstableInfo(2, "f", "a", "b", 1, 1, 1, 1);
        StorageStatus.SstableInfo t2 = new StorageStatus.SstableInfo(1, "f", "a", "b", 1, 1, 1, 1);
        assertThrows(IllegalArgumentException.class, () -> new StorageStatus(1, "n", s.lifecycle(), s.engineMode(), false,
                0, null, 1L, s.activeMemtable(), null, s.walSegments(),
                new StorageStatus.ManifestInfo(0, 1, 0, 2), List.of(t1, t2), s.maintenance(), s.stats()));
    }

    @Test
    void immutableGenerationAndWalRolesAcrossFlush() throws Exception {
        Engine e = open(100);
        e.put("a", filled(100));
        e.put("b", filled(100));          // rotira: a postaje nepromenljiva
        StorageStatus s = e.storageStatus();
        StorageStatus.ImmutableMemtable imm = s.immutableMemtable();
        assertEquals(1, imm.generation());
        assertEquals(1, imm.entryCount());
        assertEquals(List.of(1L), imm.walSegmentIds());
        assertEquals(1L, imm.maxSequence());
        assertEquals(List.of(StorageStatus.WalRole.IMMUTABLE, StorageStatus.WalRole.ACTIVE),
                s.walSegments().stream().map(StorageStatus.WalSegment::role).toList());
        assertEquals(List.of(1L, 2L), s.walSegments().stream().map(StorageStatus.WalSegment::segmentId).toList());
        assertEquals(2, s.activeMemtable().generation());
        assertEquals(2L, s.activeMemtable().walSegmentId());

        e.flush();                         // FIFO: nepromenljiva, pa aktivna
        StorageStatus f = e.storageStatus();
        assertNull(f.immutableMemtable());
        assertEquals(2, f.sstables().size());
        assertEquals(1, f.walSegments().size(), "covered WAL segments are deleted");
        assertEquals(StorageStatus.WalRole.ACTIVE, f.walSegments().get(0).role());
    }

    @Test
    void recoveredGenerationListsAllItsWalSegmentsAscending() throws Exception {
        Engine first = open(100);
        first.put("a", filled(100));
        first.put("b", filled(100));
        first.removeImmutableForTests();      // flush bi uradio isto; WAL ostaje i oporavak ga ponovo primenjuje
        first.put("c", filled(100));
        first.close();

        Engine e = open(config().withMemtableMaxBytes(100));
        StorageStatus s = e.storageStatus();
        StorageStatus.ImmutableMemtable imm = s.immutableMemtable();
        assertEquals(List.of(1L, 2L, 3L), imm.walSegmentIds());
        assertEquals(3, imm.entryCount());
        assertEquals(1L, imm.minSequence());
        assertEquals(3L, imm.maxSequence());
        assertEquals(4, s.walSegments().size());
        assertEquals(List.of(StorageStatus.WalRole.IMMUTABLE, StorageStatus.WalRole.IMMUTABLE,
                StorageStatus.WalRole.IMMUTABLE, StorageStatus.WalRole.ACTIVE),
                s.walSegments().stream().map(StorageStatus.WalSegment::role).toList());
        assertEquals(4L, s.nextSequence());
        assertEquals(3, e.nodeStatus().partitions().get(0).lastAcceptedSequence(), "recovered records are visible");
        assertEquals(3, e.nodeStatus().partitions().get(0).lastDurableSequence());
    }

    @Test
    void backpressureShowsTheModeAndTheWaitingWriters() throws Exception {
        Engine e = open(config().withMemtableMaxBytes(100).withBackpressureTimeout(java.time.Duration.ofSeconds(30)));
        e.put("a", filled(100));
        e.put("b", filled(100));          // rotacija, nepromenljiva ostaje (nema radnika)
        CompletableFuture<Void> w = CompletableFuture.runAsync(() -> e.put("c", filled(100)));
        assertTrue(await(() -> e.storageStatus().backpressuredWriters() == 1, 5_000));
        StorageStatus s = e.storageStatus();
        assertEquals(EngineState.BACKPRESSURED, s.engineMode());
        assertEquals(EngineState.Lifecycle.READY, s.lifecycle(), "mode complements the lifecycle");
        assertTrue(s.writeBackpressure());
        assertTrue(s.activeMemtable().rotationRequired());
        assertTrue(e.nodeStatus().standaloneStorage().writeBackpressure());
        e.flush();
        w.get(10, TimeUnit.SECONDS);
        StorageStatus d = e.storageStatus();
        assertEquals(EngineState.SERVING, d.engineMode());
        assertEquals(0, d.backpressuredWriters());
        assertFalse(d.writeBackpressure());
    }

    @Test
    void failedModeCarriesTheLastFatalError() throws Exception {
        FailpointRegistry fp = FailpointRegistry.enabled();
        Engine e = open(config(), fp);
        fp.arm("t", FailpointRegistry.Rule.of(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, FailpointAction.IO_ERROR));
        assertThrows(EngineFailedException.class, () -> e.put("a", b("secret-value")));

        StorageStatus s = e.storageStatus();
        assertEquals(EngineState.FAILED, s.engineMode());
        assertEquals(EngineState.Lifecycle.FAILED, s.lifecycle());
        assertEquals("WAL_IO_ERROR", s.lastFatalError().code());
        assertFalse(s.lastFatalError().message().contains("secret-value"));
        assertFalse(e.nodeStatus().partitions().get(0).ready());
        Map<String, Object> j = json(s.toJson());
        assertEquals("WAL_IO_ERROR", ((Map<?, ?>) j.get("lastFatalError")).get("code"));
        assertEquals(0L, e.nodeStatus().partitions().get(0).lastAcceptedSequence(), "never became visible");
        assertEquals(0L, e.nodeStatus().partitions().get(0).lastDurableSequence(), "force did not finish");
    }

    private void seedWal(long sequence) throws Exception {
        open().close();
        TestWal.append(TestWal.file(dataDir, 1), TestWal.frame(TestWal.put("seed", sequence, "S")));
    }

    @Test
    void nextSequenceIsNullAfterTheSequenceSpaceIsExhausted() throws Exception {
        seedWal(Long.MAX_VALUE - 1);
        Engine e = open();
        assertEquals(Long.MAX_VALUE, e.storageStatus().nextSequence());
        e.put("a", b("A"));               // poslednji važeći broj
        StorageStatus s = e.storageStatus();
        assertNull(s.nextSequence());
        assertNull(json(s.toJson()).get("nextSequence"));
        assertEquals("SEQUENCE_EXHAUSTED", s.lastFatalError().code());
        assertEquals(Long.MAX_VALUE, e.nodeStatus().partitions().get(0).lastAcceptedSequence());
    }

    @Test
    void recoveredMaximumSequenceReportsNullFromTheStart() throws Exception {
        seedWal(Long.MAX_VALUE);
        Engine e = open();
        assertNull(e.storageStatus().nextSequence());
        assertEquals(EngineState.FAILED, e.storageStatus().engineMode());
    }
}
