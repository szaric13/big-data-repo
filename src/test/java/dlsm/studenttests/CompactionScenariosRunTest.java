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
 * CP1-CMP-001..003 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1, sa dokazima iz traga: tačan broj poziva
 * compaction-a, pad na imenovanom hook-u koji je zaista stigao (CRASH_OBSERVED), bar jedan oracle po fazi, beleške o izlaznom ID-ju i broju restarta.
 */
@DisabledOnOs(OS.WINDOWS)
class CompactionScenariosRunTest {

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

    private static long compactCalls(List<Map<String, Object>> events) {
        return events.stream().filter(e -> "INVOKE".equals(e.get("type")) && "/admin/v1/storage/compact".equals(e.get("path"))).count();
    }

    @Test
    @SuppressWarnings("unchecked")
    void cmp001And002And003PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-CMP-001", "--case", "CP1-CMP-002", "--case", "CP1-CMP-003",
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (Object o : (List<?>) root.get("cases")) {
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("PASSED", c.get("status"), c.get("id") + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
            }

            List<Map<String, Object>> t1 = events(reports.resolve("artifacts/CP1-CMP-001/trace.json"));
            assertEquals("[1, 2, 3]", note(t1, "inputTableIds"), "three published tables, seed " + seed);
            assertEquals(4L, note(t1, "outputTableId"), "one new output above the inputs, seed " + seed);
            assertEquals(2, compactCalls(t1), "one real compaction and one repeated NO_OP, seed " + seed);
            assertTrue(count(t1, "ORACLE_OK", null, null) >= 6, "oracles before/after/physical/restart/no-op, seed " + seed);
            assertEquals(2, count(t1, "PROCESS", "action", "START"), "two processes (initial and restart), seed " + seed);

            List<Map<String, Object>> t2 = events(reports.resolve("artifacts/CP1-CMP-002/trace.json"));
            long restarts = (Long) note(t2, "restarts");
            assertTrue(restarts == 1 || restarts == 2, "1..2 restarts, seed " + seed);
            assertEquals(1, compactCalls(t2), "exactly one compaction, seed " + seed);
            assertTrue(count(t2, "ORACLE_OK", null, null) >= 2 + 2 * (restarts + 1) - 1, "physical + logical oracle after each restart, seed " + seed);

            List<Map<String, Object>> t3 = events(reports.resolve("artifacts/CP1-CMP-003/trace.json"));
            assertEquals(1, count(t3, "CRASH_OBSERVED", "noClientResponse", true), "the crash was observed and unanswered, seed " + seed);
            assertEquals(2, compactCalls(t3), "the crashed compaction and one retry, seed " + seed);
            assertEquals(3, count(t3, "PROCESS", "action", "START"), "initial process, recovery and second restart, seed " + seed);
            assertEquals("sst-0000000000000000000" + note(t3, "reservedOutputTableId") + ".sst", note(t3, "orphanFile"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void cmp004And005PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports2-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-CMP-004", "--case", "CP1-CMP-005", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (Object o : (List<?>) root.get("cases")) {
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("PASSED", c.get("status"), c.get("id") + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
            }

            List<Map<String, Object>> t4 = events(reports.resolve("artifacts/CP1-CMP-004/trace.json"));
            assertEquals(1, count(t4, "CRASH_OBSERVED", "noClientResponse", true), "the crash was observed and unanswered, seed " + seed);
            assertEquals(1, compactCalls(t4), "exactly one compaction (it crashed), seed " + seed);
            assertEquals(3, count(t4, "PROCESS", "action", "START"), "initial process and two restarts, seed " + seed);
            assertTrue(count(t4, "ORACLE_OK", null, null) >= 7, "oracle per phase, seed " + seed);

            List<Map<String, Object>> t5 = events(reports.resolve("artifacts/CP1-CMP-005/trace.json"));
            assertEquals(1, compactCalls(t5), "exactly one compaction, seed " + seed);
            assertEquals(1, count(t5, "FAILPOINT", "action", "RELEASE"), "the single pause was released once, seed " + seed);
            assertEquals(1, count(t5, "TASK", "role", "flusher") / 2, "one flusher task (START and END), seed " + seed);
            assertEquals(1, count(t5, "FILE_MUTATION", "action", "SWAP_TABLE_CONTENTS"), "the divergence fixture was built once, seed " + seed);
            assertTrue(note(t5, "swappedContentsOfTables").toString().matches("1<->[23]"), "lowest and highest table swapped, seed " + seed);
            assertTrue(List.of("BLOCKED_UNTIL_RELEASE", "PUBLISHED_WHILE_PAUSED", "CONFLICT_THEN_RETRY").contains(note(t5, "flushOutcome")), "seed " + seed);
            assertEquals(3, count(t5, "PROCESS", "action", "START"), "initial node, restart over the fixture and the final restart, seed " + seed);
        }
    }
}
