package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * CP1-WAL-002..008 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1, sa dokazima iz
 * traga: koliko je padova, izmena bajtova, pregleda i ubrizganih grešaka zaista izvršeno.
 */
@DisabledOnOs(OS.WINDOWS)
class WalScenariosRunTest {

    private static final String[] SEEDS = {"0", "12345", "18446744073709551615"};
    private static final String[] IDS = {"CP1-WAL-002", "CP1-WAL-003", "CP1-WAL-004"};

    @TempDir
    Path dir;

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(Path trace) throws Exception {
        return (List<Map<String, Object>>) (List<?>) ((List<?>) readJson(trace).get("events"));
    }

    private static long count(List<Map<String, Object>> events, String type, String key, Object value) {
        return events.stream().filter(e -> type.equals(e.get("type")) && (key == null || value.equals(e.get(key)))).count();
    }

    @Test
    @SuppressWarnings("unchecked")
    void wal002And003And004PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", IDS[0], "--case", IDS[1], "--case", IDS[2], "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (Object o : (List<?>) root.get("cases")) {
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("PASSED", c.get("status"), c.get("id") + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
            }
            List<Map<String, Object>> t2 = events(reports.resolve("artifacts/CP1-WAL-002/trace.json"));
            assertEquals(6, count(t2, "FAILPOINT", "failpointAction", "CRASH"), "six cut points armed with CRASH, seed " + seed);
            assertEquals(6, t2.stream().filter(e -> "PROCESS".equals(e.get("type")) && "EXITED".equals(e.get("action"))
                    && Long.valueOf(137).equals(e.get("exitCode"))).count(), "six expected crashes with exit code 137");
            assertEquals(0, t2.stream().filter(e -> "PROCESS".equals(e.get("type")) && "SIGKILL".equals(e.get("action"))
                    && Boolean.FALSE.equals(e.get("wasAlive"))).count(), "a crashed process is never 'killed' again");
            assertTrue(count(t2, "INSPECT", null, null) >= 12, "inspect before and after every cut point");
            assertEquals(6, count(t2, "FAILPOINT", "action", "AWAIT") , "the truncation hook is awaited once per cut point");
            assertTrue(t2.stream().anyMatch(e -> "ORACLE_OK".equals(e.get("type")) && String.valueOf(e.get("name")).contains("inside-guard-min")));
            assertTrue(t2.stream().anyMatch(e -> "ORACLE_OK".equals(e.get("type")) && String.valueOf(e.get("name")).contains("one-byte-before-end")));

            List<Map<String, Object>> t3 = events(reports.resolve("artifacts/CP1-WAL-003/trace.json"));
            long mutations = count(t3, "FILE_MUTATION", null, null);
            assertEquals(13, mutations, "exactly one byte changed in each of the 13 subcases, seed " + seed);
            List<Object> lengths = t3.stream().filter(e -> "FILE_MUTATION".equals(e.get("type"))).map(e -> e.get("fileLength")).distinct().toList();
            assertEquals(1, lengths.size(), "the file length is the same in every mutation: " + lengths);
            assertEquals(13 * 2, t3.stream().filter(e -> "PROCESS".equals(e.get("type")) && "START".equals(e.get("action"))).count() - 1,
                    "two starts per damaged copy (+ the base node)");

            List<Map<String, Object>> t4 = events(reports.resolve("artifacts/CP1-WAL-004/trace.json"));
            assertEquals(4, count(t4, "FAILPOINT", "failpointAction", "IO_ERROR"));
            assertEquals(4, count(t4, "FAILPOINT", "action", "AWAIT"));
            assertEquals(Long.valueOf(0), (long) t4.stream().filter(e -> "HTTP".equals(e.get("type")) && "PUT".equals(e.get("method"))
                    && String.valueOf(e.get("requestId")).contains("-candidate.") && Long.valueOf(200).equals(e.get("status"))).count());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void wal005To008PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        java.util.Set<String> plans = new java.util.HashSet<>();
        java.util.Set<String> boundaries = new java.util.HashSet<>();
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports5-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-WAL-005", "--case", "CP1-WAL-006", "--case", "CP1-WAL-007", "--case", "CP1-WAL-008",
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            assertEquals(4, ((List<?>) root.get("cases")).size());
            for (Object o : (List<?>) root.get("cases")) {
                assertEquals("PASSED", ((Map<String, Object>) o).get("status"), ((Map<String, Object>) o).get("id") + " seed " + seed);
            }
            List<Map<String, Object>> t5 = events(reports.resolve("artifacts/CP1-WAL-005/trace.json"));
            assertEquals(1, t5.stream().filter(e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action"))
                    && "wal.after-sync.before-memtable".equals(e.get("name")) && "CRASH".equals(e.get("failpointAction"))).count());
            assertEquals(1, count(t5, "CRASH_OBSERVED", null, null), "one observed crash, no SIGKILL of the crashed process");
            assertEquals(3, count(t5, "PROCESS", "action", "START"), "the crashed process and two restarts");

            List<Map<String, Object>> t6 = events(reports.resolve("artifacts/CP1-WAL-006/trace.json"));
            assertEquals(1, t6.stream().filter(e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action"))
                    && "wal.after-append.before-sync".equals(e.get("name")) && "CRASH".equals(e.get("failpointAction"))).count());
            assertEquals(3, count(t6, "PROCESS", "action", "START"));
            assertTrue(t6.stream().anyMatch(e -> "NOTE".equals(e.get("type")) && "candidatePresentAfterFirstRestart".equals(e.get("key"))),
                    "the recovered candidate model is recorded, not asserted");

            List<Map<String, Object>> t7 = events(reports.resolve("artifacts/CP1-WAL-007/trace.json"));
            assertEquals(2 + 2 * 2, count(t7, "PROCESS", "action", "START"), "valid set: start + restart; two invalid subcases: two starts each");
            assertEquals(0, count(t7, "CRASH_OBSERVED", null, null));
            assertEquals(2, t7.stream().filter(e -> "NOTE".equals(e.get("type")) && "firstInvalidSegment".equals(e.get("key"))).count());
            t7.stream().filter(e -> "NOTE".equals(e.get("type")) && "firstInvalidSegment".equals(e.get("key")))
                    .forEach(e -> boundaries.add(seed + ":" + e.get("value")));

            List<Map<String, Object>> t8 = events(reports.resolve("artifacts/CP1-WAL-008/trace.json"));
            assertEquals(1, t8.stream().filter(e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action"))
                    && "wal.after-record-prefix".equals(e.get("name"))).count());
            long observed = count(t8, "CRASH_OBSERVED", null, null);
            assertTrue(observed >= 5 && observed <= 7, "the torn-tail crash plus 4..6 recovery crashes, got " + observed);
            assertEquals(observed + 2, count(t8, "PROCESS", "action", "START"), "crashed runs + control + final run");
            assertEquals(0, t8.stream().filter(e -> "PROCESS".equals(e.get("type")) && "SIGKILL".equals(e.get("action"))
                    && Boolean.FALSE.equals(e.get("wasAlive"))).count());
            t8.stream().filter(e -> "NOTE".equals(e.get("type")) && "crashPlan".equals(e.get("key"))).forEach(e -> plans.add(String.valueOf(e.get("value"))));
        }
        assertTrue(plans.size() >= 2, "the order of recovery hooks must vary with the seed, got " + plans);
        assertTrue(boundaries.stream().map(b -> b.substring(b.indexOf(':'))).distinct().count() >= 2, "both boundaries are used: " + boundaries);
    }

    @Test
    void theSameSeedGivesTheSameOperationsAndAnotherSeedChangesBytesAndCutPoints() throws Exception {
        List<List<String>> runs = new ArrayList<>();
        for (String seed : new String[] {"12345", "12345", "777"}) {
            Path reports = dir.resolve("rep-" + seed + "-" + runs.size());
            Result r = run("--seed", seed, "--case", IDS[0], "--case", IDS[1], "--case", IDS[2], "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), r.out() + r.err());
            List<String> ops = new ArrayList<>();
            for (String id : IDS) {
                for (Map<String, Object> e : events(reports.resolve("artifacts/" + id + "/trace.json"))) {
                    if ("HTTP".equals(e.get("type")) && e.get("sentValueSha256") != null) {
                        ops.add(e.get("method") + " " + e.get("path") + " " + e.get("sentValueSha256"));
                    }
                    if ("FILE_MUTATION".equals(e.get("type"))) {
                        ops.add("mutate " + e.get("offset") + " " + e.get("newByte"));
                    }
                    if ("FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action"))) {
                        ops.add("arm " + e.get("name") + " " + e.get("filters"));
                    }
                }
            }
            runs.add(ops);
        }
        assertFalse(runs.get(0).isEmpty());
        assertEquals(runs.get(0), runs.get(1), "the same seed must produce the same inputs");
        assertNotEquals(runs.get(0), runs.get(2), "another seed must change keys, values, cut points and damaged bytes");
    }
}
