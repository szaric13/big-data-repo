package dlsm.studenttests;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Opcione postavke čvora-deteta (nepostavljeno = podrazumevana vrednost produkcionog koda). {@code bootstrapFailpointsJson}
 * je JSON niz pravila za {@code DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64} (CP1 26.3); šalje se samo tom procesu, nikad na volumen.
 */
public record NodeOptions(Long memtableMaxBytes, Integer compactionThreshold, String bootstrapFailpointsJson) {

    public static final NodeOptions DEFAULTS = new NodeOptions(null, null, null);

    public NodeOptions(Long memtableMaxBytes, Integer compactionThreshold) {
        this(memtableMaxBytes, compactionThreshold, null);
    }

    public NodeOptions withBootstrapFailpoints(String json) {
        return new NodeOptions(memtableMaxBytes, compactionThreshold, json);
    }

    /** Standardni Base64 UTF-8 JSON-a, ili {@code null}. */
    String bootstrapFailpointsB64() {
        return bootstrapFailpointsJson == null ? null
                : Base64.getEncoder().encodeToString(bootstrapFailpointsJson.getBytes(StandardCharsets.UTF_8));
    }
}
