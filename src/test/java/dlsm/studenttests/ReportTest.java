package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Izveštaj po §25.3: polja, tipovi, seed kao string, jedna stavka po ID-ju, FAILED nosi fazu i dijagnostiku. */
class ReportTest {

    @TempDir
    Path dir;

    @Test
    void notImplementedScenariosFailWithPhaseDiagnosticAndTraceAndTheReportExistsDespiteTheNonZeroExit() throws Exception {
        // u registru više nema neimplementiranog scenarija: izvršava se SINTETIČKI scenario koji baca ScenarioFailure.notImplemented
        Path reports = dir.resolve("reports");
        ScenarioDef synthetic = new ScenarioDef("CP1-MDL-999", "sintetički neimplementiran", List.of(ExecutionMode.CHILD_PROCESS),
                c -> {
                    throw ScenarioFailure.notImplemented("CP1-MDL-999");
                });
        Runner.Config cfg = new Runner.Config("checkpoint-1", reports, dir, "synthetic", System.getProperty("java.class.path"), null,
                Seed.parse("18446744073709551615"), Runner.CASE_TIMEOUT_MS);
        List<CaseResult> results = new Runner(cfg).run(List.of(synthetic));
        assertEquals(1, results.size());
        ReportWriter.write(reports, "checkpoint-1", "18446744073709551615", List.of("CP1-MDL-999"), results);

        Path report = reports.resolve("checkpoint-1-18446744073709551615.json");
        assertTrue(Files.isRegularFile(report));
        Map<String, Object> root = readJson(report);
        assertEquals(1L, root.get("schemaVersion"));
        assertEquals("18446744073709551615", root.get("seed"), "the seed is a STRING");
        List<?> cases = (List<?>) root.get("cases");
        assertEquals(1, cases.size(), "exactly one entry per selected id");
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) cases.get(0);
        assertEquals("FAILED", c.get("status"), "never SKIPPED and never a fake PASSED");
        assertEquals("NOT_IMPLEMENTED", c.get("failurePhase"));
        assertFalse(((String) c.get("diagnostic")).isBlank());
        assertEquals("reports/artifacts/CP1-MDL-999/trace.json", c.get("tracePath"));
        assertTrue(Files.isRegularFile(reports.resolve("artifacts/CP1-MDL-999/trace.json")));
    }

    @Test
    void aSetupFailureStillProducesExactlyOneFailedEntryWithTheSetupPhase() throws Exception {
        Path reports = dir.resolve("reports");
        // black-box prema adresi na kojoj nema nikoga: priprema ne uspeva, a stavka u izveštaju ipak postoji
        Result r = run("--seed", "5", "--case", "CP1-API-001", "--public-url", "http://127.0.0.1:1", "--admin-url", "http://127.0.0.1:1",
                "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(1, r.code());
        Map<String, Object> root = readJson(reports.resolve("checkpoint-1-5.json"));
        List<?> cases = (List<?>) root.get("cases");
        assertEquals(1, cases.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> c = (Map<String, Object>) cases.get(0);
        assertEquals("FAILED", c.get("status"));
        assertEquals("SETUP", c.get("failurePhase"));
        assertEquals("COMPOSE_URL", c.get("mode"));
        assertTrue(((String) c.get("diagnostic")).contains("not ready"), (String) c.get("diagnostic"));
    }

    @Test
    void generatedSeedIsPrintedAndRecorded() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--case", "CP1-API-001", "--public-url", "http://127.0.0.1:1", "--admin-url", "http://127.0.0.1:1", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(1, r.code());
        assertTrue(r.err().contains("generated seed"), r.err());
        String seed = r.err().replaceAll("(?s).*generated seed (\\d+).*", "$1");
        assertTrue(Files.isRegularFile(reports.resolve("checkpoint-1-" + seed + ".json")), seed);
        assertEquals(seed, readJson(reports.resolve("checkpoint-1-" + seed + ".json")).get("seed"));
    }

    @Test
    void theTraceNeverContainsUserValuesOnlyLengthAndDigest() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", "11", "--case", "CP1-API-001", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        String trace = Files.readString(reports.resolve("artifacts/CP1-API-001/trace.json"));
        assertTrue(trace.contains("sentValueSha256"));
        assertTrue(trace.contains("\"requestId\": \"CP1-API-001.s11.op0\""));
        assertFalse(trace.contains("\"value\""), "no raw value field in the trace");
    }
}
