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
 * CP1-MDL-001 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1, sa dokazima iz traga: digest plana jednak digest-u
 * nezavisno generisanog plana (ponovljivost), pokrivenost iz izveštaja, 10+ restarta sa inspektorom, automatski compaction i faza validacije.
 */
@DisabledOnOs(OS.WINDOWS)
class ModelScenariosRunTest {

    private static final String[] SEEDS = {"0", "12345", "18446744073709551615"};

    @TempDir
    Path dir;

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(Path trace) throws Exception {
        return (List<Map<String, Object>>) (List<?>) ((List<?>) readJson(trace).get("events"));
    }

    private static Map<String, Object> first(List<Map<String, Object>> events, String type) {
        return events.stream().filter(e -> type.equals(e.get("type"))).findFirst().orElseThrow(() -> new AssertionError("no " + type + " event"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void mdl001PassesAgainstTheRealJarForSeeds0And12345AndMaxWithItsCoverageInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-MDL-001", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            Map<String, Object> c = (Map<String, Object>) ((List<?>) root.get("cases")).get(0);
            assertEquals("PASSED", c.get("status"), seed);
            assertEquals("CHILD_PROCESS", c.get("mode"));
            assertTrue((Long) c.get("durationMs") < Runner.CASE_TIMEOUT_MS, "inside the 90 s per-test budget, seed " + seed + ": " + c.get("durationMs") + " ms");

            List<Map<String, Object>> t = events(reports.resolve("artifacts/CP1-MDL-001/trace.json"));
            Map<String, Object> plan = first(t, "MDL_PLAN");
            assertEquals(MdlPlan.generate(Seed.parse(seed)).digest(), plan.get("digest"), "the executed plan is the plan this seed generates, seed " + seed);
            Map<String, Object> cov = first(t, "MDL_COVERAGE");
            assertTrue((Long) cov.get("clientOperations") >= 10_000, seed);
            assertTrue((Long) cov.get("keySpace") >= 512, seed);
            assertTrue((Long) cov.get("manualFlushesPublished") >= 20, seed);
            assertTrue((Long) cov.get("manualCompactionsPublished") >= 5, seed);
            assertTrue((Long) cov.get("restarts") >= 10, seed);
            assertTrue((Long) cov.get("autoCompactionsObserved") >= 1, seed);
            assertTrue((Long) cov.get("rejectedRequests") >= 60, seed);
            assertEquals(Boolean.TRUE, cov.get("idleAtEnd"));
            long sigkills = t.stream().filter(e -> "PROCESS".equals(e.get("type")) && "SIGKILL".equals(e.get("action"))).count();
            assertTrue(sigkills >= 10, "SIGKILL count " + sigkills + ", seed " + seed);
            assertTrue(t.stream().noneMatch(e -> "MDL_FAILURE".equals(e.get("type"))), seed);
            assertTrue(t.stream().filter(e -> "INSPECT".equals(e.get("type"))).count() >= 2 * (Long) cov.get("restarts") + 3, "manifest and WAL inspectors ran over every stopped volume plus the final tables, seed " + seed);
        }
    }
}
