package dlsm.server;

import dlsm.engine.Engine;
import dlsm.engine.EngineConfig;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;

/**
 * Konfiguracija čvora iz okruženja (CP1 odeljak 3, Project_Info 15 i 17). Nepostavljena promenljiva daje
 * podrazumevanu vrednost; POSTAVLJENA ali prazna ili nevažeća promenljiva je greška (ne pogađa se).
 *
 * <pre>
 * NODE_ID                standalone
 * DATA_DIR               /var/lib/dlsm
 * TEST_MODE              false          ("true" | "false")
 * PUBLIC_PORT            8080           (0 = slučajan slobodan port, za testove)
 * ADMIN_PORT             8082
 * MEMTABLE_MAX_BYTES     1048576
 * COMPACTION_THRESHOLD   4              (>= 2)
 * DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64    (čita ga engine pri oporavku, samo uz TEST_MODE=true)
 * </pre>
 */
public record NodeConfig(String nodeId, Path dataDir, boolean testMode, int publicPort, int adminPort,
                         long memtableMaxBytes, int compactionThreshold) {

    public static final String DEFAULT_DATA_DIR = "/var/lib/dlsm";
    public static final int DEFAULT_PUBLIC_PORT = 8080;
    public static final int DEFAULT_ADMIN_PORT = 8082;

    public NodeConfig {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(dataDir, "dataDir");
        if (publicPort < 0 || publicPort > 65535 || adminPort < 0 || adminPort > 65535) {
            throw new IllegalArgumentException("ports must be in 0..65535");
        }
        if (publicPort != 0 && publicPort == adminPort) {
            throw new IllegalArgumentException("PUBLIC_PORT and ADMIN_PORT must differ: " + publicPort);
        }
        engineConfig(nodeId, dataDir, testMode, memtableMaxBytes, compactionThreshold); // iste provere kao engine
    }

    public static NodeConfig defaults(Path dataDir) {
        return new NodeConfig(EngineConfig.DEFAULT_NODE_ID, dataDir, false, DEFAULT_PUBLIC_PORT, DEFAULT_ADMIN_PORT,
                Engine.DEFAULT_MEMTABLE_MAX_BYTES, EngineConfig.DEFAULT_COMPACTION_THRESHOLD);
    }

    /** @throws IllegalArgumentException postavljena a nevažeća (ili prazna) promenljiva; poruka imenuje promenljivu */
    public static NodeConfig fromEnv(Function<String, String> env) {
        String nodeId = text(env, "NODE_ID", EngineConfig.DEFAULT_NODE_ID);
        Path dataDir = Path.of(text(env, "DATA_DIR", DEFAULT_DATA_DIR));
        boolean testMode = switch (text(env, "TEST_MODE", "false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("TEST_MODE must be 'true' or 'false'");
        };
        int publicPort = (int) number(env, "PUBLIC_PORT", DEFAULT_PUBLIC_PORT, 0, 65535);
        int adminPort = (int) number(env, "ADMIN_PORT", DEFAULT_ADMIN_PORT, 0, 65535);
        long memtable = number(env, "MEMTABLE_MAX_BYTES", Engine.DEFAULT_MEMTABLE_MAX_BYTES, 1, Long.MAX_VALUE);
        int threshold = (int) number(env, "COMPACTION_THRESHOLD", EngineConfig.DEFAULT_COMPACTION_THRESHOLD, 2,
                Integer.MAX_VALUE);
        try {
            return new NodeConfig(nodeId, dataDir, testMode, publicPort, adminPort, memtable, threshold);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("invalid configuration: " + e.getMessage(), e);
        }
    }

    public EngineConfig toEngineConfig() {
        return engineConfig(nodeId, dataDir, testMode, memtableMaxBytes, compactionThreshold);
    }

    private static EngineConfig engineConfig(String nodeId, Path dataDir, boolean testMode, long memtableMaxBytes,
                                             int compactionThreshold) {
        return new EngineConfig(dataDir, nodeId, memtableMaxBytes, Duration.ofSeconds(5), true, compactionThreshold,
                testMode);
    }

    private static String text(Function<String, String> env, String name, String fallback) {
        String v = env.apply(name);
        if (v == null) {
            return fallback;
        }
        if (v.isEmpty()) {
            throw new IllegalArgumentException(name + " is set but empty");
        }
        return v;
    }

    private static long number(Function<String, String> env, String name, long fallback, long min, long max) {
        String v = env.apply(name);
        if (v == null) {
            return fallback;
        }
        if (!v.matches("[0-9]{1,18}")) {
            throw new IllegalArgumentException(name + " must be a non-negative integer");
        }
        long n = Long.parseLong(v);
        if (n < min || n > max) {
            throw new IllegalArgumentException(name + " is out of range " + min + ".." + max);
        }
        return n;
    }
}
