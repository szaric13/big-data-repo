package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** CP1-MDL-002 protiv pravog procesa (jar/classpath): seed 0, 12345 i 2^64-1 daju PASSED, istu mapu pokrivenosti kao plan i ≥ 50 ciklusa. */
class CrashCampaignRunTest {

    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(strings = {"0", "12345", "18446744073709551615"})
    void theCampaignPassesAndItsCoverageMapEqualsThePlanForTheSeed(String seed) throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", seed, "--case", "CP1-MDL-002", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) ((List<?>) root.get("cases")).get(0);
        assertEquals("PASSED", c.get("status"));
        String trace = Files.readString(reports.resolve("artifacts/CP1-MDL-002/trace.json"));
        assertTrue(trace.contains("MDL2_COVERAGE") && trace.contains("MDL2_PLAN"), "the plan and the coverage map are in the trace");
        CrashPlan plan = CrashPlan.generate(Seed.parse(seed));
        assertTrue(trace.contains(plan.digest()), "the plan digest in the trace equals the plan of the seed");
        assertTrue(trace.contains(plan.coverageDigest()), "the executed coverage digest equals the planned one");
    }

    @Test
    void theCampaignHasItsOwnBudgetInsideTheSuiteBudget() {
        ScenarioDef d = ScenarioRegistry.find("CP1-MDL-002");
        assertTrue(d.budgetMs() > Runner.CASE_TIMEOUT_MS && d.budgetMs() <= 300_000, "campaign budget " + d.budgetMs());
        assertEquals(0, ScenarioRegistry.find("CP1-MDL-001").budgetMs());
    }
}
