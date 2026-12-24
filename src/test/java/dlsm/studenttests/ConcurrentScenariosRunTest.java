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
 * CP1-API-004 i CP1-API-005 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1. Oba scenarija
 * traže SIGKILL i ponovno pokretanje nad istim volumenom, pa su uvek CHILD_PROCESS (URL režim se ignoriše kao kod API-002).
 */
@DisabledOnOs(OS.WINDOWS)
class ConcurrentScenariosRunTest {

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
    private static List<Map<String, Object>> events(Path reports, String id) throws Exception {
        return (List<Map<String, Object>>) (List<?>) ((List<?>) readJson(reports.resolve("artifacts/" + id + "/trace.json")).get("events"));
    }

    private static int indexOf(List<Map<String, Object>> ev, java.util.function.Predicate<Map<String, Object>> p, String what) {
        for (int i = 0; i < ev.size(); i++) {
            if (p.test(ev.get(i))) {
                return i;
            }
        }
        return fail("no trace event: " + what);
    }

    @Test
    void api004AndApi005PassAgainstTheRealJarForSeeds0And12345AndMax() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-API-004", "--case", "CP1-API-005", "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (String id : new String[] {"CP1-API-004", "CP1-API-005"}) {
                Map<String, Object> c = caseOf(root, id);
                assertEquals("PASSED", c.get("status"), id + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
                assertFalse(c.containsKey("failurePhase"));
            }
            assertTrue(r.out().contains("2/2 PASSED"), r.out());
            assertConcurrentWriteTrace(seed, events(reports, "CP1-API-004"));
            assertConcurrentScanTrace(seed, events(reports, "CP1-API-005"));
        }
    }

    /** B je pozvan DOK je A zaustavljen na failpoint-u (TRIGGERED), A i B završavaju tek posle RELEASE; zatim SIGKILL, inspekcija WAL-a, restart. */
    private static void assertConcurrentWriteTrace(String seed, List<Map<String, Object>> ev) {
        String ridA = "CP1-API-004-A.s" + seed;
        String ridB = "CP1-API-004-B.s" + seed;
        int arm = indexOf(ev, e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action")), "ARM");
        Map<?, ?> filters = (Map<?, ?>) ev.get(arm).get("filters");
        assertEquals(ridA, filters.get("requestId"), "the failpoint filter must be the exact request ID");
        assertEquals("wal.after-sync.before-memtable", ev.get(arm).get("name"));
        assertEquals("PAUSE", ev.get(arm).get("failpointAction"));
        int invokeA = indexOf(ev, e -> "OP_INVOKE".equals(e.get("type")) && ridA.equals(e.get("id")), "OP_INVOKE A");
        int triggered = indexOf(ev, e -> "FAILPOINT".equals(e.get("type")) && "AWAIT".equals(e.get("action")) && "TRIGGERED".equals(e.get("wanted")), "AWAIT TRIGGERED");
        int invokeB = indexOf(ev, e -> "OP_INVOKE".equals(e.get("type")) && ridB.equals(e.get("id")), "OP_INVOKE B");
        int release = indexOf(ev, e -> "FAILPOINT".equals(e.get("type")) && "RELEASE".equals(e.get("action")), "RELEASE");
        int completeA = indexOf(ev, e -> "OP_COMPLETE".equals(e.get("type")) && ridA.equals(e.get("id")), "OP_COMPLETE A");
        int completeB = indexOf(ev, e -> "OP_COMPLETE".equals(e.get("type")) && ridB.equals(e.get("id")), "OP_COMPLETE B");
        assertTrue(arm < invokeA && invokeA < triggered && triggered < invokeB, "A is paused before B is invoked");
        assertTrue(invokeB < completeA, "B must be invoked before A completes (the operations overlap)");
        assertEquals("SUCCESS", ev.get(completeA).get("outcome"));
        assertEquals("SUCCESS", ev.get(completeB).get("outcome"));
        assertTrue(ev.stream().anyMatch(e -> "PROCESS".equals(e.get("type")) && "SIGKILL".equals(e.get("action"))));
        assertEquals(1, ev.stream().filter(e -> "RESTART".equals(e.get("type"))).count());
        assertTrue(ev.stream().anyMatch(e -> "INSPECT".equals(e.get("type")) && String.valueOf(e.get("args")).startsWith("wal --frames")),
                "the WAL frames are inspected on a copy of the killed volume");
        assertTrue(ev.stream().anyMatch(e -> "INSPECT".equals(e.get("type")) && String.valueOf(e.get("args")).startsWith("sstable")));
        assertTrue(ev.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).count() >= 6);
        assertTrue(release >= 0 && completeA >= 0);
    }

    /** Skeniranje je zaustavljeno na scan.after-snapshot.before-merge, obe mutacije su pozvane pre RELEASE; nijedno čekanje nije fiksno. */
    private static void assertConcurrentScanTrace(String seed, List<Map<String, Object>> ev) {
        String ridScan = "CP1-API-005-scan.s" + seed;
        int arm = indexOf(ev, e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action")), "ARM");
        assertEquals("scan.after-snapshot.before-merge", ev.get(arm).get("name"));
        assertEquals(ridScan, ((Map<?, ?>) ev.get(arm).get("filters")).get("requestId"));
        int triggered = indexOf(ev, e -> "FAILPOINT".equals(e.get("type")) && "AWAIT".equals(e.get("action")) && "TRIGGERED".equals(e.get("wanted")), "AWAIT TRIGGERED");
        int release = indexOf(ev, e -> "FAILPOINT".equals(e.get("type")) && "RELEASE".equals(e.get("action")), "RELEASE");
        List<Integer> mutationInvokes = new ArrayList<>();
        for (int i = 0; i < ev.size(); i++) {
            if ("OP_INVOKE".equals(ev.get(i).get("type"))) {
                mutationInvokes.add(i);
            }
        }
        assertEquals(2, mutationInvokes.size(), "one PUT and one DELETE run concurrently with the scan");
        for (int i : mutationInvokes) {
            assertTrue(triggered < i && i < release, "the mutation is invoked while the scan is paused");
        }
        assertEquals(List.of("PUT", "DELETE"), mutationInvokes.stream().map(i -> (String) ev.get(i).get("kind")).sorted(java.util.Comparator.reverseOrder()).toList());
        assertEquals(1, ev.stream().filter(e -> "RESTART".equals(e.get("type"))).count());
        List<String> oracles = ev.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).map(e -> (String) e.get("name")).toList();
        assertEquals(4, oracles.size(), oracles.toString());
        assertTrue(oracles.get(1).startsWith("the paused SCAN is exactly"), "the snapshot oracle runs while the scan is still the paused one");
    }

    @Test
    void sameSeedGivesTheSameOperationsAndAnotherSeedChangesValuesAndIds() throws Exception {
        List<List<String>> runs = new ArrayList<>();
        for (String seed : new String[] {"12345", "12345", "777"}) {
            Path reports = dir.resolve("rep-" + seed + "-" + runs.size());
            Result r = run("--seed", seed, "--case", "CP1-API-004", "--case", "CP1-API-005", "--reports-dir", reports.toString(),
                    "--work-dir", dir.toString());
            assertEquals(0, r.code(), r.out() + r.err());
            List<String> ops = new ArrayList<>();
            for (String id : new String[] {"CP1-API-004", "CP1-API-005"}) {
                for (Map<String, Object> e : events(reports, id)) {
                    if ("INVOKE".equals(e.get("type")) && e.get("requestId") != null && "public".equals(e.get("plane"))) {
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
        // Dve konkurentne niti nemaju određen redosled pozivanja između sebe; skup operacija i vrednosti izveden iz seed-a jeste određen.
        assertEquals(runs.get(0).stream().sorted().toList(), runs.get(1).stream().sorted().toList(),
                "the same seed must produce the same set of public operations and values");
        assertNotEquals(runs.get(0).stream().sorted().toList(), runs.get(2).stream().sorted().toList());
        assertNotEquals(runs.get(0).stream().filter(x -> x.startsWith("value ")).sorted().toList(),
                runs.get(2).stream().filter(x -> x.startsWith("value ")).sorted().toList(), "values come from the seed");
    }

    @Test
    void bothScenariosNeedKillAndRestartSoTheyUseAChildProcessEvenWhenUrlsAreGiven() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--seed", "9", "--case", "CP1-API-004", "--case", "CP1-API-005", "--public-url", "http://127.0.0.1:1",
                "--admin-url", "http://127.0.0.1:1", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code(), r.out() + r.err());
        Map<String, Object> root = readJson(reports.resolve("checkpoint-1-9.json"));
        assertEquals("CHILD_PROCESS", caseOf(root, "CP1-API-004").get("mode"));
        assertEquals("CHILD_PROCESS", caseOf(root, "CP1-API-005").get("mode"));
    }
}
