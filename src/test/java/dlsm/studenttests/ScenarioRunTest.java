package dlsm.studenttests;

import dlsm.server.NodeHost;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Implementirani scenariji (API-001, WAL-001; API-002/003 vidi ApiScenariosRunTest) protiv pravog produkcionog programa (proces dete, SIGKILL) i ceo skup od 33. */
@DisabledOnOs(OS.WINDOWS)
class ScenarioRunTest {

    @TempDir
    Path dir;

    private Map<String, Object> caseOf(Map<String, Object> root, String id) {
        for (Object o : (List<?>) root.get("cases")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> c = (Map<String, Object>) o;
            if (id.equals(c.get("id"))) {
                return c;
            }
        }
        return fail("no report entry for " + id);
    }

    @Test
    void api001AndWal001PassAgainstTheRealJarForSeveralSeeds() throws Exception {
        for (String seed : new String[] {"0", "12345", "9223372036854775808", "18446744073709551615"}) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-API-001", "--case", "CP1-WAL-001", "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (String id : new String[] {"CP1-API-001", "CP1-WAL-001"}) {
                Map<String, Object> c = caseOf(root, id);
                assertEquals("PASSED", c.get("status"), id);
                assertEquals("CHILD_PROCESS", c.get("mode"));
                assertFalse(c.containsKey("failurePhase"));
            }
            // WAL-001: tri procesa (početni, posle prvog i posle drugog SIGKILL-a), svi ubijeni signalom
            String trace = Files.readString(reports.resolve("artifacts/CP1-WAL-001/trace.json"));
            assertEquals(3, trace.split("\"action\": \"START\"", -1).length - 1);
            assertEquals(3, trace.split("\"action\": \"SIGKILL\"", -1).length - 1, "two scripted kills + the cleanup of the last node");
        }
    }

    @Test
    void api001RunsBlackBoxAgainstAnAlreadyRunningNodeAndRefusesANonCleanVolume() throws Exception {
        Path data = Files.createDirectory(dir.resolve("data"));
        dlsm.server.NodeConfig cfg = new dlsm.server.NodeConfig("standalone", data, true, 0, 0, 1 << 20, 4);
        try (NodeHost host = new NodeHost(cfg, name -> null)) {
            host.start();
            assertEquals(dlsm.server.NodeLifecycle.READY, host.awaitSettled(20_000));
            String pub = "http://127.0.0.1:" + host.publicPort();
            String adm = "http://127.0.0.1:" + host.adminPort();
            Path reports = dir.resolve("reports");
            Result first = run("--seed", "3", "--case", "CP1-API-001", "--public-url", pub, "--admin-url", adm,
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, first.code(), first.out() + first.err());
            assertEquals("COMPOSE_URL", caseOf(readJson(reports.resolve("checkpoint-1-3.json")), "CP1-API-001").get("mode"));
            // isti volumen drugi put: više nije čist, scenario to mora iskreno da prijavi (ne lažni PASSED)
            Result second = run("--seed", "4", "--case", "CP1-API-001", "--public-url", pub, "--admin-url", adm,
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(1, second.code());
            Map<String, Object> c = caseOf(readJson(reports.resolve("checkpoint-1-4.json")), "CP1-API-001");
            assertEquals("FAILED", c.get("status"));
            assertEquals("SETUP", c.get("failurePhase"));
            assertTrue(((String) c.get("diagnostic")).contains("not clean"), (String) c.get("diagnostic"));
        }
    }

    @Test
    void walScenarioIgnoresTheUrlTargetAndStillUsesAChildProcess() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", "9", "--case", "CP1-WAL-001", "--public-url", "http://127.0.0.1:1", "--admin-url", "http://127.0.0.1:1",
                "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        assertEquals("CHILD_PROCESS", caseOf(readJson(reports.resolve("checkpoint-1-9.json")), "CP1-WAL-001").get("mode"));
    }

    @Test
    void fullSuiteHasThirtyThreeEntriesAllPassedAndExitsZero() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", "12345", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        Map<String, Object> root = readJson(reports.resolve("checkpoint-1-12345.json"));
        assertEquals(EXPECTED_IDS, root.get("selectedCaseIds"));
        List<?> cases = (List<?>) root.get("cases");
        assertEquals(33, cases.size());
        List<String> passed = new ArrayList<>();
        for (Object o : cases) {
            @SuppressWarnings("unchecked")
            Map<String, Object> c = (Map<String, Object>) o;
            if ("PASSED".equals(c.get("status"))) {
                passed.add((String) c.get("id"));
            } else {
                fail(c.get("id") + " did not pass: " + c.get("failurePhase") + " " + c.get("diagnostic"));
            }
        }
        assertEquals(List.of("CP1-API-001", "CP1-API-002", "CP1-API-003", "CP1-API-004", "CP1-API-005", "CP1-WAL-001",
                "CP1-WAL-002", "CP1-WAL-003", "CP1-WAL-004", "CP1-WAL-005", "CP1-WAL-006", "CP1-WAL-007", "CP1-WAL-008", "CP1-FLS-001", "CP1-FLS-002", "CP1-FLS-003",
                "CP1-FLS-004", "CP1-FLS-005", "CP1-FLS-006", "CP1-FLS-007", "CP1-SST-001", "CP1-SST-002", "CP1-SST-003", "CP1-SST-004", "CP1-SST-005", "CP1-SST-006", "CP1-CMP-001", "CP1-CMP-002", "CP1-CMP-003", "CP1-CMP-004", "CP1-CMP-005", "CP1-MDL-001", "CP1-MDL-002"), passed);
        assertTrue(r.out().contains("33/33 PASSED"), r.out());
        try (Stream<Path> s = Files.list(dir)) {
            assertEquals(List.of("reports"), s.map(p -> p.getFileName().toString()).toList(), "no temp directory left behind");
        }
    }
}
