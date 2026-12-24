package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * CP1-SST-001..006 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1, sa dokazima iz traga
 * (reset brojača pre SVAKOG GET-a, direktna proba Bloom reader-a, veličina tabele i broj blokova).
 */
@DisabledOnOs(OS.WINDOWS)
class SstScenariosRunTest {

    private static final String[] SEEDS = {"0", "12345", "18446744073709551615"};

    @TempDir
    Path dir;

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(Path trace) throws Exception {
        return (List<Map<String, Object>>) (List<?>) ((List<?>) readJson(trace).get("events"));
    }

    private static long count(List<Map<String, Object>> events, String type, String key, Object value) {
        return events.stream().filter(e -> type.equals(e.get("type")) && (key == null || value.equals(e.get(key)))).count();
    }

    private static Object note(List<Map<String, Object>> events, String key) {
        return events.stream().filter(e -> "NOTE".equals(e.get("type")) && key.equals(e.get("key"))).map(e -> e.get("value")).findFirst().orElse(null);
    }

    /** Indeks prvog događaja po tipu/putanji posle zadate pozicije, da se proveri redosled "reset pa GET". */
    private static long countResetBeforeEachGet(List<Map<String, Object>> events, String keyPrefix) {
        long pairs = 0;
        boolean armed = false;
        for (Map<String, Object> e : events) {
            if (!"INVOKE".equals(e.get("type"))) {
                continue;
            }
            String path = String.valueOf(e.get("path"));
            if (path.equals("/admin/v1/storage/stats/reset")) {
                armed = true;
            } else if ("GET".equals(e.get("method")) && path.startsWith("/v1/kv/") && String.valueOf(e.get("requestId")).contains("-get-")
                    && !String.valueOf(e.get("requestId")).contains("corrupt")) {
                if (!armed) {
                    return -1;                                  // GET bez reseta neposredno pre njega
                }
                armed = false;
                pairs++;
            }
        }
        return pairs;
    }

    @Test
    @SuppressWarnings("unchecked")
    void sst001And002And003PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-SST-001", "--case", "CP1-SST-002", "--case", "CP1-SST-003",
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (Object o : (List<?>) root.get("cases")) {
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("PASSED", c.get("status"), c.get("id") + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
            }

            List<Map<String, Object>> t1 = events(reports.resolve("artifacts/CP1-SST-001/trace.json"));
            assertTrue((Long) note(t1, "keys") >= 300, "at least 300 keys, seed " + seed);
            assertTrue((Long) note(t1, "indexBlocks") > 3, "enough blocks to tell a bounded lookup from a whole-file read, seed " + seed);
            assertEquals(12, countResetBeforeEachGet(t1, "get"), "counters reset right before each of the 3+3+4+2 GETs, seed " + seed);
            assertEquals(1, count(t1, "FILE_MUTATION", null, null), "one flipped byte for the I7 probe, seed " + seed);
            assertTrue(t1.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).count() >= 7, "seed " + seed);
            assertTrue(t1.stream().anyMatch(e -> "INSPECT".equals(e.get("type")) && String.valueOf(e.get("args")).startsWith("sstable")), "inspector used");

            List<Map<String, Object>> t2 = events(reports.resolve("artifacts/CP1-SST-002/trace.json"));
            assertTrue((Long) note(t2, "storedKeys") >= 2000, "N >= 2000, seed " + seed);
            assertTrue((Long) note(t2, "absentKeysM") >= 10_000, "M >= 10000, seed " + seed);
            assertTrue((Long) note(t2, "directProbeStoredKeys") >= 2000, "direct probe over every stored key, seed " + seed);
            assertTrue((Long) note(t2, "tombstones") > 0 && (Long) note(t2, "emptyValues") > 0, "tombstones and empty values in the table, seed " + seed);
            assertEquals(1, count(t2, "VOLUME_COPY", null, null), "one stopped-volume copy (inspector and direct probe), seed " + seed);
            assertTrue(t2.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).count() >= 6, "seed " + seed);

            List<Map<String, Object>> t3 = events(reports.resolve("artifacts/CP1-SST-003/trace.json"));
            assertTrue((Long) note(t3, "keys") >= 10_000, "seed " + seed);
            assertTrue((Long) note(t3, "tableBlocks") >= 100, "at least 100 data blocks, seed " + seed);
            assertEquals(6, countResetBeforeEachGet(t3, "get"), "five targets plus the repeat after the second restart, seed " + seed);
            assertEquals(1, count(t3, "VOLUME_COPY", null, null), "one stopped-volume copy before the restarts, seed " + seed);
        }
    }

    @Test
    void sst004And005And006PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-p2-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-SST-004", "--case", "CP1-SST-005", "--case", "CP1-SST-006",
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + ": " + r.out());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            assertEquals(3, ((List<?>) root.get("cases")).size());
            for (Object o : (List<?>) root.get("cases")) {
                @SuppressWarnings("unchecked")
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("PASSED", c.get("status"), seed + " " + c.get("id"));
                assertEquals("CHILD_PROCESS", c.get("mode"));
            }
            List<Map<String, Object>> t4 = events(reports.resolve("artifacts/CP1-SST-004/trace.json"));
            assertTrue((Long) note(t4, "keys") >= 20_000, "seed " + seed);
            assertTrue((Long) note(t4, "tableBlocks") >= 200, "seed " + seed);
            assertEquals(2, count(t4, "INVOKE", "path", "/admin/v1/storage/stats/reset"), "counters reset before each of the two scans, seed " + seed);
            assertTrue(String.valueOf(note(t4, "counters.scanA")).contains("rangeScanBlocksRead="), "seed " + seed);

            List<Map<String, Object>> t5 = events(reports.resolve("artifacts/CP1-SST-005/trace.json"));
            assertEquals(1, count(t5, "FAILPOINT", "action", "ARM"), "a single PAUSE rule, seed " + seed);
            assertEquals(1, count(t5, "FAILPOINT", "action", "RELEASE"), "seed " + seed);
            assertEquals(1, count(t5, "FAILPOINT", "wanted", "TRIGGERED"), "the flush reached the hook before the checks, seed " + seed);
            assertTrue(t5.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).count() >= 4, "seed " + seed);

            List<Map<String, Object>> t6 = events(reports.resolve("artifacts/CP1-SST-006/trace.json"));
            for (char tag : "abcdefgh".toCharArray()) {
                assertNotNull(note(t6, "subcase." + tag), "subcase " + tag + " ran, seed " + seed);
            }
            assertEquals(1 + 1 + 8, count(t6, "VOLUME_COPY", null, null), "base + control + eight independent clones, seed " + seed);
            assertTrue(count(t6, "FILE_MUTATION", null, null) >= 8, "each subcase recorded its mutation, seed " + seed);
            assertTrue(t6.stream().filter(e -> "INSPECT".equals(e.get("type")) && !Long.valueOf(0).equals(e.get("exitCode"))).count() >= 14,
                    "both inspectors returned a code other than zero for the damaged copies, seed " + seed);
        }
    }
}
