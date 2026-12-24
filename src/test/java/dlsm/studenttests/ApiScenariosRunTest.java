package dlsm.studenttests;

import dlsm.server.NodeConfig;
import dlsm.server.NodeHost;
import dlsm.server.NodeLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** CP1-API-002 i CP1-API-003 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1, i u URL režimu. */
@DisabledOnOs(OS.WINDOWS)
class ApiScenariosRunTest {

    private static final String[] SEEDS = {"0", "12345", "18446744073709551615"};

    @TempDir
    Path dir;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> caseOf(Map<String, Object> root, String id) {
        for (Object o : (List<?>) root.get("cases")) {
            Map<String, Object> c = (Map<String, Object>) o;
            if (id.equals(c.get("id"))) {
                return c;
            }
        }
        return fail("no report entry for " + id);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> events(Path trace) throws Exception {
        return (List<Map<String, Object>>) (List<?>) ((List<?>) readJson(trace).get("events"));
    }

    @Test
    void api002AndApi003PassAgainstTheRealJarForSeeds0And12345AndMax() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-API-002", "--case", "CP1-API-003", "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (String id : new String[] {"CP1-API-002", "CP1-API-003"}) {
                Map<String, Object> c = caseOf(root, id);
                assertEquals("PASSED", c.get("status"), id + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
                assertFalse(c.containsKey("failurePhase"));
            }
            List<Map<String, Object>> t2 = events(reports.resolve("artifacts/CP1-API-002/trace.json"));
            assertEquals(2, t2.stream().filter(e -> "INSPECT".equals(e.get("type"))).count(), "manifest + sstable inspected");
            assertEquals(1, t2.stream().filter(e -> "RESTART".equals(e.get("type"))).count());
            assertTrue(t2.stream().anyMatch(e -> "PROCESS".equals(e.get("type")) && "SIGKILL".equals(e.get("action"))));
            List<String> oracles = t2.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).map(e -> (String) e.get("name")).toList();
            assertTrue(oracles.size() >= 8, oracles.toString());
            List<Map<String, Object>> t3 = events(reports.resolve("artifacts/CP1-API-003/trace.json"));
            long scans = t3.stream().filter(e -> "HTTP".equals(e.get("type")) && String.valueOf(e.get("path")).startsWith("/v1/scan")).count();
            assertTrue(scans >= 10, "4 mandatory + 3 limit variations + 3 adjacency scans, got " + scans);
        }
    }

    @Test
    void sameSeedGivesTheSameOperationSequenceAndAnotherSeedChangesIdsAndValues() throws Exception {
        List<List<String>> runs = new ArrayList<>();
        for (String seed : new String[] {"12345", "12345", "777"}) {
            Path reports = dir.resolve("rep-" + seed + "-" + runs.size());
            Result r = run("--seed", seed, "--case", "CP1-API-002", "--case", "CP1-API-003", "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), r.out() + r.err());
            List<String> ops = new ArrayList<>();
            for (String id : new String[] {"CP1-API-002", "CP1-API-003"}) {
                for (Map<String, Object> e : events(reports.resolve("artifacts/" + id + "/trace.json"))) {
                    if ("INVOKE".equals(e.get("type")) && e.get("requestId") != null) {
                        ops.add(e.get("method") + " " + e.get("path") + " " + e.get("requestId"));
                    }
                    if ("HTTP".equals(e.get("type")) && e.get("sentValueSha256") != null) {
                        ops.add("value " + e.get("sentValueSha256"));
                    }
                }
            }
            runs.add(ops);
        }
        assertFalse(runs.get(0).isEmpty());
        assertEquals(runs.get(0), runs.get(1), "the same seed must produce the same sequence of operations");
        assertNotEquals(runs.get(0), runs.get(2), "another seed must change IDs and values");
        List<String> values0 = runs.get(0).stream().filter(x -> x.startsWith("value ")).toList();
        List<String> values2 = runs.get(2).stream().filter(x -> x.startsWith("value ")).toList();
        assertNotEquals(values0, values2, "the values must come from the seed, not be hard-coded");
    }

    @Test
    void api003RunsBlackBoxAgainstARunningNodeAndRefusesANonCleanVolume() throws Exception {
        Path data = Files.createDirectory(dir.resolve("data"));
        try (NodeHost host = new NodeHost(new NodeConfig("standalone", data, true, 0, 0, 1 << 20, 4), name -> null)) {
            host.start();
            assertEquals(NodeLifecycle.READY, host.awaitSettled(20_000));
            String pub = "http://127.0.0.1:" + host.publicPort();
            String adm = "http://127.0.0.1:" + host.adminPort();
            Path reports = dir.resolve("reports");
            Result first = run("--seed", "31", "--case", "CP1-API-003", "--public-url", pub, "--admin-url", adm,
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, first.code(), first.out() + first.err());
            assertEquals("COMPOSE_URL", caseOf(readJson(reports.resolve("checkpoint-1-31.json")), "CP1-API-003").get("mode"));
            Result second = run("--seed", "32", "--case", "CP1-API-003", "--public-url", pub, "--admin-url", adm,
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(1, second.code());
            Map<String, Object> c = caseOf(readJson(reports.resolve("checkpoint-1-32.json")), "CP1-API-003");
            assertEquals("FAILED", c.get("status"));
            assertEquals("SETUP", c.get("failurePhase"));
            assertTrue(((String) c.get("diagnostic")).contains("not clean"), (String) c.get("diagnostic"));
            assertEquals("./dbctl test checkpoint-1 --case CP1-API-003 --seed 32", c.get("replay"));
        }
    }

    @Test
    void api002NeedsARestartSoItAlwaysUsesAChildProcessEvenWhenUrlsAreGiven() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", "9", "--case", "CP1-API-002", "--public-url", "http://127.0.0.1:1", "--admin-url", "http://127.0.0.1:1",
                "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        assertEquals("CHILD_PROCESS", caseOf(readJson(reports.resolve("checkpoint-1-9.json")), "CP1-API-002").get("mode"));
    }

    @Test
    void aFailureReportCarriesTheLastSuccessfulOracleConfigurationReferencesAndReplayCommand() throws Exception {
        Path reports = dir.resolve("reports");
        ScenarioDef def = new ScenarioDef("CP1-API-002", "x", List.of(ExecutionMode.CHILD_PROCESS), c -> {
            c.oracle("first oracle");
            c.oracle("second oracle");
            c.note("manifestGeneration", 7L);
            c.startNode(new NodeOptions(4096L, 3), null);
            c.phase("LATER");
            throw new ScenarioFailure("fabricated wrong observation");
        });
        Runner runner = new Runner(new Runner.Config("checkpoint-1", reports, dir, "rid", System.getProperty("java.class.path"), null, 42, 30_000));
        CaseResult res = runner.run(List.of(def)).get(0);
        assertEquals("FAILED", res.status());
        assertEquals("LATER", res.failurePhase());
        assertEquals("second oracle", res.lastSuccessfulOracle());
        assertEquals("./dbctl test checkpoint-1 --case CP1-API-002 --seed 42", res.replay());
        Map<String, Object> trace = readJson(reports.resolve("artifacts/CP1-API-002/trace.json"));
        assertEquals("42", trace.get("seed"));
        assertEquals("second oracle", trace.get("lastSuccessfulOracle"));
        assertEquals(7L, ((Map<?, ?>) trace.get("references")).get("manifestGeneration"));
        Map<?, ?> cfg = (Map<?, ?>) ((List<?>) trace.get("config")).get(0);
        assertEquals(4096L, cfg.get("memtableMaxBytes"));
        assertEquals(3L, cfg.get("compactionThreshold"));
        Path report = ReportWriter.write(reports, "checkpoint-1", "42", List.of("CP1-API-002"), List.of(res));
        Map<String, Object> entry = caseOf(readJson(report), "CP1-API-002");
        assertEquals("second oracle", entry.get("lastSuccessfulOracle"));
        assertEquals("reports/artifacts/CP1-API-002/trace.json", entry.get("tracePath"));
    }
}
