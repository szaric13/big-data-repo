package dlsm.engine;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Zajednički status čvora ({@code GET /admin/v1/status}, odeljak 24): sažet {@code standaloneStorage} i tačno jedna
 * sintetička particija {@code 0}, epoha {@code 0}, uloga {@code PRIMARY}. {@code metadataRevision = 0} i
 * {@code metadataLeaderId = null} su zamenske vrednosti za API kompatibilnost, ne upravljački sloj (CP1).
 */
public record NodeStatus(
        int protocolVersion,
        String nodeId,
        String nodeRole,
        EngineState.Lifecycle lifecycle,
        long metadataRevision,
        String metadataLeaderId,
        List<Partition> partitions,
        StandaloneStorage standaloneStorage) {

    /**
     * @param lastAcceptedSequence najveći redni broj vidljiv u lokalnom mehanizmu, 0 u praznoj bazi
     * @param lastDurableSequence  najveći redni broj čiji je WAL force završen ili je u objavljenoj SSTable;
     *                             nikad ne uključuje zapis kome force još nije završen
     */
    public record Partition(long partitionId, String role, long epoch, boolean ready, long lastAcceptedSequence,
                            long lastDurableSequence) {
    }

    public record StandaloneStorage(EngineState engineMode, long manifestGeneration, long flushedThroughSequence,
                                    long activeWalSegmentId, long sstableCount, boolean writeBackpressure) {
    }

    public NodeStatus {
        partitions = List.copyOf(partitions);
    }

    public String toJson() {
        return JsonWriter.write(toMap());
    }

    /** Isti sadržaj kao {@link #toJson()}, kao mapa (gornji sloj ili {@link StartupResult} mogu da dodaju polja). */
    public Map<String, Object> toMap() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocolVersion", protocolVersion);
        root.put("nodeId", nodeId);
        root.put("nodeRole", nodeRole);
        root.put("lifecycle", lifecycle.name());
        root.put("metadataRevision", metadataRevision);
        root.put("metadataLeaderId", metadataLeaderId);
        List<Object> ps = new ArrayList<>();
        for (Partition p : partitions) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("partitionId", p.partitionId());
            m.put("role", p.role());
            m.put("epoch", p.epoch());
            m.put("ready", p.ready());
            m.put("lastAcceptedSequence", p.lastAcceptedSequence());
            m.put("lastDurableSequence", p.lastDurableSequence());
            ps.add(m);
        }
        root.put("partitions", ps);
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("engineMode", standaloneStorage.engineMode().name());
        s.put("manifestGeneration", standaloneStorage.manifestGeneration());
        s.put("flushedThroughSequence", standaloneStorage.flushedThroughSequence());
        s.put("activeWalSegmentId", standaloneStorage.activeWalSegmentId());
        s.put("sstableCount", standaloneStorage.sstableCount());
        s.put("writeBackpressure", standaloneStorage.writeBackpressure());
        root.put("standaloneStorage", s);
        return root;
    }
}
