package dlsm.engine;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Konfiguracija engine-a.
 *
 * @param dataDir             koren trajnog volumena (odeljak 14); u produkciji {@code /var/lib/dlsm}
 * @param nodeId              konfigurisani identitet čvora, poredi se sa {@code node.json}
 * @param memtableMaxBytes    {@code MEMTABLE_MAX_BYTES}, prag aktivne MemTable (odeljak 10)
 * @param backpressureTimeout najduže čekanje pisca kada je rotacija potrebna a nepromenljiva tabela postoji
 * @param autoFlush           da li pozadinski radnik sam izvršava održavanje: flush posle rotacije i posle oporavka
 *                            (odeljak 21.3: oporavljena generacija se stavlja u red za neposredni flush posle
 *                            spremnosti) i automatski compaction (odeljak 20.1); {@code false}: samo ručno
 *                            ({@link Engine#flush()}, {@link Engine#compact()})
 * @param compactionThreshold najmanji broj objavljenih SSTable koji pokreće automatski compaction (odeljak 20.1,
 *                            podrazumevano 4; mora biti {@code >= 2})
 * @param testMode            testni režim (odeljak 26.4): samo u njemu failpoint registar prihvata {@code arm};
 *                            van njega je registar onemogućen i bez ikakvog uticaja na ponašanje (podrazumevano
 *                            {@code false})
 */
public record EngineConfig(Path dataDir, String nodeId, long memtableMaxBytes, Duration backpressureTimeout,
                           boolean autoFlush, int compactionThreshold, boolean testMode) {

    public static final int DEFAULT_COMPACTION_THRESHOLD = 4;

    public EngineConfig(Path dataDir, String nodeId, long memtableMaxBytes, Duration backpressureTimeout,
                        boolean autoFlush, int compactionThreshold) {
        this(dataDir, nodeId, memtableMaxBytes, backpressureTimeout, autoFlush, compactionThreshold, false);
    }

    public EngineConfig(Path dataDir, String nodeId, long memtableMaxBytes, Duration backpressureTimeout,
                        boolean autoFlush) {
        this(dataDir, nodeId, memtableMaxBytes, backpressureTimeout, autoFlush, DEFAULT_COMPACTION_THRESHOLD);
    }

    public static final String DEFAULT_NODE_ID = "standalone";
    public static final Duration DEFAULT_BACKPRESSURE_TIMEOUT = Duration.ofSeconds(5);

    public EngineConfig(Path dataDir, String nodeId, long memtableMaxBytes, Duration backpressureTimeout) {
        this(dataDir, nodeId, memtableMaxBytes, backpressureTimeout, true);
    }

    public EngineConfig {
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(backpressureTimeout, "backpressureTimeout");
        if (nodeId.isEmpty() || nodeId.chars().anyMatch(c -> c < 0x20 || c == '"' || c == '\\')) {
            throw new IllegalArgumentException("nodeId must be non-empty without quotes, backslashes or control characters");
        }
        if (memtableMaxBytes <= 0) {
            throw new IllegalArgumentException("memtableMaxBytes must be > 0: " + memtableMaxBytes);
        }
        if (backpressureTimeout.isNegative()) {
            throw new IllegalArgumentException("backpressureTimeout must not be negative");
        }
        if (compactionThreshold < 2) {
            throw new IllegalArgumentException("compactionThreshold must be >= 2: " + compactionThreshold);
        }
    }

    /** Podrazumevane vrednosti: čvor {@code standalone}, 1 MiB, rok 5 s. */
    public static EngineConfig of(Path dataDir) {
        return new EngineConfig(dataDir, DEFAULT_NODE_ID, Engine.DEFAULT_MEMTABLE_MAX_BYTES,
                DEFAULT_BACKPRESSURE_TIMEOUT, true);
    }

    public EngineConfig withMemtableMaxBytes(long bytes) {
        return new EngineConfig(dataDir, nodeId, bytes, backpressureTimeout, autoFlush, compactionThreshold, testMode);
    }

    public EngineConfig withBackpressureTimeout(Duration timeout) {
        return new EngineConfig(dataDir, nodeId, memtableMaxBytes, timeout, autoFlush, compactionThreshold, testMode);
    }

    public EngineConfig withNodeId(String id) {
        return new EngineConfig(dataDir, id, memtableMaxBytes, backpressureTimeout, autoFlush, compactionThreshold, testMode);
    }

    public EngineConfig withAutoFlush(boolean enabled) {
        return new EngineConfig(dataDir, nodeId, memtableMaxBytes, backpressureTimeout, enabled, compactionThreshold, testMode);
    }

    public EngineConfig withCompactionThreshold(int threshold) {
        return new EngineConfig(dataDir, nodeId, memtableMaxBytes, backpressureTimeout, autoFlush, threshold, testMode);
    }

    public EngineConfig withTestMode(boolean enabled) {
        return new EngineConfig(dataDir, nodeId, memtableMaxBytes, backpressureTimeout, autoFlush, compactionThreshold,
                enabled);
    }
}
