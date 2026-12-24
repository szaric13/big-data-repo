package dlsm.studenttests;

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

/** Izvršavač: izveštaj i artefakti postoje i kad priprema pukne, stavka po ID-ju, ponovljivost po seed-u (Project_Info §25.3, §25.5). */
@DisabledOnOs(OS.WINDOWS)
class ExecutorTest {

    @TempDir
    Path dir;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return (Map<String, Object>) o;
    }

    @Test
    void aServerThatCannotStartStillGivesAFailedEntryAReportAndATrace() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", "8", "--case", "CP1-API-001", "--server-classpath", dir.resolve("no-such.jar").toString(),
                "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(1, r.code());
        Map<String, Object> root = readJson(reports.resolve("checkpoint-1-8.json"));
        List<?> cases = (List<?>) root.get("cases");
        assertEquals(1, cases.size());
        Map<String, Object> c = asMap(cases.get(0));
        assertEquals("FAILED", c.get("status"));
        assertEquals("SETUP", c.get("failurePhase"));
        assertTrue(((String) c.get("diagnostic")).contains("exited"), (String) c.get("diagnostic"));
        assertTrue(Files.isRegularFile(reports.resolve("artifacts/CP1-API-001/trace.json")));
        assertTrue(Files.isRegularFile(reports.resolve("artifacts/CP1-API-001/node-1.log")), "the child's output is kept as an artifact");
        try (Stream<Path> s = Files.list(dir)) {
            assertEquals(List.of("reports"), s.map(p -> p.getFileName().toString()).toList(), "temporary directories are removed after a failure too");
        }
    }

    @Test
    void everySelectedIdGetsExactlyOneEntryAndItsOwnArtifactDirectoryInSelectionOrder() throws Exception {
        Path reports = dir.resolve("reports");
        List<String> ids = List.of("CP1-API-002", "CP1-API-001");
        Result r = run("--seed", "31", "--case", ids.get(0), "--case", ids.get(1),
                "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        Map<String, Object> root = readJson(reports.resolve("checkpoint-1-31.json"));
        assertEquals(ids, root.get("selectedCaseIds"));
        List<?> cases = (List<?>) root.get("cases");
        assertEquals(2, cases.size());
        List<String> statuses = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            Map<String, Object> c = asMap(cases.get(i));
            assertEquals(ids.get(i), c.get("id"));
            statuses.add((String) c.get("status"));
            Path trace = reports.resolve("artifacts").resolve(ids.get(i)).resolve("trace.json");
            assertTrue(Files.isRegularFile(trace), ids.get(i));
            Map<String, Object> t = readJson(trace);
            assertEquals(ids.get(i), t.get("caseId"));
            assertEquals("31", t.get("seed"));
            assertEquals(c.get("status"), t.get("status"));
            assertInstanceOf(List.class, t.get("events"));
            assertTrue(((List<?>) c.get("artifactPaths")).contains("reports/artifacts/" + ids.get(i) + "/trace.json"));
        }
        assertEquals(List.of("PASSED", "PASSED"), statuses);
        try (Stream<Path> s = Files.list(reports)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")), "the report is written atomically, no .tmp left");
        }
    }

    private List<String> operations(Path trace) throws Exception {
        List<String> ops = new ArrayList<>();
        for (Object o : (List<?>) readJson(trace).get("events")) {
            Map<String, Object> e = asMap(o);
            if ("HTTP".equals(e.get("type")) && "public".equals(e.get("plane"))) {
                ops.add(e.get("method") + " " + e.get("path") + " " + e.get("requestId") + " " + e.get("sentValueSha256") + " " + e.get("valueSha256"));
            }
        }
        return ops;
    }

    @Test
    void theSameSeedReplaysTheSameOperationsAndADifferentSeedDoesNot() throws Exception {
        List<List<String>> runs = new ArrayList<>();
        for (String[] spec : new String[][] {{"77", "a"}, {"77", "b"}, {"78", "c"}}) {
            Path reports = dir.resolve("reports-" + spec[1]);
            Result r = run("--seed", spec[0], "--case", "CP1-WAL-001", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), r.out() + r.err());
            runs.add(operations(reports.resolve("artifacts/CP1-WAL-001/trace.json")));
        }
        assertTrue(runs.get(0).size() >= 25, "at least 25 confirmed mutations: " + runs.get(0).size());
        assertEquals(runs.get(0), runs.get(1), "same seed, same sequence of operations, ids and value digests");
        assertNotEquals(runs.get(0), runs.get(2), "another seed gives another sequence");
    }
}
