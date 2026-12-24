package dlsm.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Dijagnostički snapshot skladišta: tačno šema {@code GET /admin/v1/storage/status} iz odeljka 24. Imena i tipovi
 * obaveznih polja se ne menjaju. Snimak je nepromenljiv i interno konzistentan; pravi ga {@link StatusBoard}
 * BEZ {@code engineLock}-a i {@code maintenanceLock}-a (DESIGN.md, odeljak 9).
 *
 * <p>Konstruktor odbija interno nekonzistentne kombinacije: {@code manifest.sstableCount} mora biti jednak dužini
 * niza {@code sstables}, a nizovi moraju biti poređani po numeričkom identifikatoru.
 *
 * @param nextSequence sledeći pozitivan broj koji se može dodeliti, {@code null} samo posle iscrpljivanja
 */
public record StorageStatus(
        int protocolVersion,
        String nodeId,
        EngineState.Lifecycle lifecycle,
        EngineState engineMode,
        boolean writeBackpressure,
        long backpressuredWriters,
        FatalError lastFatalError,
        Long nextSequence,
        ActiveMemtable activeMemtable,
        ImmutableMemtable immutableMemtable,
        List<WalSegment> walSegments,
        ManifestInfo manifest,
        List<SstableInfo> sstables,
        MaintenanceInfo maintenance,
        Stats stats) {

    public static final int PROTOCOL_VERSION = 1;

    public enum WalRole { ACTIVE, IMMUTABLE, COVERED_PENDING_DELETE }

    public enum MaintenanceOperation { NONE, FLUSH, COMPACTION }

    public enum MaintenancePhase {
        IDLE, CAPTURE, WRITE_OUTPUT, SYNC_OUTPUT, FINALIZE_OUTPUT, PUBLISH_MANIFEST, RETIRE_INPUTS, CLEANUP
    }

    /** @param code kratka stabilna oznaka uzroka (npr. {@code WAL_IO_ERROR}); {@code message} bez sadržaja vrednosti */
    public record FatalError(String code, String message) {
    }

    /** {@code minSequence}/{@code maxSequence} su {@code null} za praznu MemTable. */
    public record ActiveMemtable(long generation, long walSegmentId, long entryCount, long logicalBytes,
                                 Long minSequence, Long maxSequence, boolean rotationRequired) {
    }

    /** {@code walSegmentIds} rastuće: oporavak može povezati više segmenata sa jednom generacijom. */
    public record ImmutableMemtable(long generation, long entryCount, long logicalBytes, Long minSequence,
                                    Long maxSequence, List<Long> walSegmentIds) {
    }

    public record WalSegment(long segmentId, WalRole role, Long minSequence, Long maxSequence, long sizeBytes) {
    }

    public record ManifestInfo(long generation, long nextTableId, long flushedThroughSequence, long sstableCount) {
    }

    public record SstableInfo(long tableId, String file, String minKey, String maxKey, long minSequence,
                              long maxSequence, long entryCount, long sizeBytes) {
    }

    /** {@code targetSequence} nije null samo za flush; {@code inputTableIds} nije prazan samo za compaction. */
    public record MaintenanceInfo(MaintenanceOperation operation, MaintenancePhase phase, Long targetSequence,
                                  List<Long> inputTableIds) {
        public static final MaintenanceInfo IDLE =
                new MaintenanceInfo(MaintenanceOperation.NONE, MaintenancePhase.IDLE, null, List.of());
    }

    /** 19 polja objekta {@code stats}: {@code resetEpoch} i 18 brojača (odeljak 24, tabela granica). */
    public record Stats(
            long resetEpoch,
            long walAppendAttempts,
            long walAppendsCompleted,
            long walForceAttempts,
            long walForcesSucceeded,
            long walBytesWritten,
            long flushAttempts,
            long flushPublications,
            long compactionAttempts,
            long compactionPublications,
            long sstableDataBlocksRead,
            long sstableDataBytesRead,
            long bloomNegativeSkips,
            long bloomPositiveProbes,
            long rangeScanBlocksRead,
            long orphanFilesRemoved,
            long temporaryFilesRemoved,
            long walRecordsReplayed,
            long walTornTailsTruncated) {
    }

    public StorageStatus {
        walSegments = List.copyOf(walSegments);
        sstables = List.copyOf(sstables);
        if (manifest.sstableCount() != sstables.size()) {
            throw new IllegalArgumentException("manifest.sstableCount " + manifest.sstableCount()
                    + " differs from the length of sstables " + sstables.size());
        }
        requireAscending(walSegments.stream().map(WalSegment::segmentId).toList(), "walSegments");
        requireAscending(sstables.stream().map(SstableInfo::tableId).toList(), "sstables");
        if (immutableMemtable != null) {
            requireAscending(immutableMemtable.walSegmentIds(), "immutableMemtable.walSegmentIds");
        }
    }

    private static void requireAscending(List<Long> ids, String what) {
        for (int i = 1; i < ids.size(); i++) {
            if (ids.get(i - 1) >= ids.get(i)) {
                throw new IllegalArgumentException(what + " must be strictly ascending by id");
            }
        }
    }

    /** JSON iz odeljka 24, uvučen, sa redosledom polja kao u specifikaciji. */
    public String toJson() {
        return JsonWriter.write(toMap());
    }

    Map<String, Object> toMap() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocolVersion", protocolVersion);
        root.put("nodeId", nodeId);
        root.put("lifecycle", lifecycle.name());
        root.put("engineMode", engineMode.name());
        root.put("writeBackpressure", writeBackpressure);
        root.put("backpressuredWriters", backpressuredWriters);
        if (lastFatalError == null) {
            root.put("lastFatalError", null);
        } else {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("code", lastFatalError.code());
            e.put("message", lastFatalError.message());
            root.put("lastFatalError", e);
        }
        root.put("nextSequence", nextSequence);

        Map<String, Object> a = new LinkedHashMap<>();
        a.put("generation", activeMemtable.generation());
        a.put("walSegmentId", activeMemtable.walSegmentId());
        a.put("entryCount", activeMemtable.entryCount());
        a.put("logicalBytes", activeMemtable.logicalBytes());
        a.put("minSequence", activeMemtable.minSequence());
        a.put("maxSequence", activeMemtable.maxSequence());
        a.put("rotationRequired", activeMemtable.rotationRequired());
        root.put("activeMemtable", a);

        if (immutableMemtable == null) {
            root.put("immutableMemtable", null);
        } else {
            Map<String, Object> i = new LinkedHashMap<>();
            i.put("generation", immutableMemtable.generation());
            i.put("entryCount", immutableMemtable.entryCount());
            i.put("logicalBytes", immutableMemtable.logicalBytes());
            i.put("minSequence", immutableMemtable.minSequence());
            i.put("maxSequence", immutableMemtable.maxSequence());
            i.put("walSegmentIds", new ArrayList<>(immutableMemtable.walSegmentIds()));
            root.put("immutableMemtable", i);
        }

        List<Object> wal = new ArrayList<>();
        for (WalSegment s : walSegments) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("segmentId", s.segmentId());
            m.put("role", s.role().name());
            m.put("minSequence", s.minSequence());
            m.put("maxSequence", s.maxSequence());
            m.put("sizeBytes", s.sizeBytes());
            wal.add(m);
        }
        root.put("walSegments", wal);

        Map<String, Object> mf = new LinkedHashMap<>();
        mf.put("generation", manifest.generation());
        mf.put("nextTableId", manifest.nextTableId());
        mf.put("flushedThroughSequence", manifest.flushedThroughSequence());
        mf.put("sstableCount", manifest.sstableCount());
        root.put("manifest", mf);

        List<Object> tables = new ArrayList<>();
        for (SstableInfo t : sstables) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tableId", t.tableId());
            m.put("file", t.file());
            m.put("minKey", t.minKey());
            m.put("maxKey", t.maxKey());
            m.put("minSequence", t.minSequence());
            m.put("maxSequence", t.maxSequence());
            m.put("entryCount", t.entryCount());
            m.put("sizeBytes", t.sizeBytes());
            tables.add(m);
        }
        root.put("sstables", tables);

        Map<String, Object> mt = new LinkedHashMap<>();
        mt.put("operation", maintenance.operation().name());
        mt.put("phase", maintenance.phase().name());
        mt.put("targetSequence", maintenance.targetSequence());
        mt.put("inputTableIds", new ArrayList<>(maintenance.inputTableIds()));
        root.put("maintenance", mt);

        Map<String, Object> st = new LinkedHashMap<>();
        st.put("resetEpoch", stats.resetEpoch());
        st.put("walAppendAttempts", stats.walAppendAttempts());
        st.put("walAppendsCompleted", stats.walAppendsCompleted());
        st.put("walForceAttempts", stats.walForceAttempts());
        st.put("walForcesSucceeded", stats.walForcesSucceeded());
        st.put("walBytesWritten", stats.walBytesWritten());
        st.put("flushAttempts", stats.flushAttempts());
        st.put("flushPublications", stats.flushPublications());
        st.put("compactionAttempts", stats.compactionAttempts());
        st.put("compactionPublications", stats.compactionPublications());
        st.put("sstableDataBlocksRead", stats.sstableDataBlocksRead());
        st.put("sstableDataBytesRead", stats.sstableDataBytesRead());
        st.put("bloomNegativeSkips", stats.bloomNegativeSkips());
        st.put("bloomPositiveProbes", stats.bloomPositiveProbes());
        st.put("rangeScanBlocksRead", stats.rangeScanBlocksRead());
        st.put("orphanFilesRemoved", stats.orphanFilesRemoved());
        st.put("temporaryFilesRemoved", stats.temporaryFilesRemoved());
        st.put("walRecordsReplayed", stats.walRecordsReplayed());
        st.put("walTornTailsTruncated", stats.walTornTailsTruncated());
        root.put("stats", st);
        return root;
    }
}
