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

/** CP1-FLS-001..007 protiv pravog produkcionog programa (proces dete) za seed-ove 0, 12345 i 2^64-1, sa dokazima iz traga. */
@DisabledOnOs(OS.WINDOWS)
class FlushScenariosRunTest {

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

    @Test
    @SuppressWarnings("unchecked")
    void fls001And002And003PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-FLS-001", "--case", "CP1-FLS-002", "--case", "CP1-FLS-003",
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            for (Object o : (List<?>) root.get("cases")) {
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("PASSED", c.get("status"), c.get("id") + " seed " + seed);
                assertEquals("CHILD_PROCESS", c.get("mode"));
            }
            List<Map<String, Object>> t1 = events(reports.resolve("artifacts/CP1-FLS-001/trace.json"));
            assertEquals(3, count(t1, "VOLUME_COPY", null, null) + 1, "two stopped-volume copies, seed " + seed);
            assertTrue(t1.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).count() >= 7);
            assertTrue(t1.stream().anyMatch(e -> "HTTP".equals(e.get("type")) && "/admin/v1/storage/flush".equals(e.get("path"))
                    && "NO_OP".equals(String.valueOf(e.get("result"))) || "/admin/v1/storage/stats/reset".equals(e.get("path"))), "flush and reset were called");
            List<Map<String, Object>> t2 = events(reports.resolve("artifacts/CP1-FLS-002/trace.json"));
            assertEquals(2, count(t2, "CRASH_OBSERVED", null, null), "two independent crashes, seed " + seed);
            assertEquals(2, t2.stream().filter(e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action"))
                    && "CRASH".equals(e.get("failpointAction"))).count());
            assertEquals(2, t2.stream().filter(e -> "FAILPOINT".equals(e.get("type")) && "AWAIT".equals(e.get("action"))
                    && "TRIGGERED".equals(e.get("wanted"))).count(), "the held recovery flush is proven by TRIGGERED, seed " + seed);
            List<Map<String, Object>> t3 = events(reports.resolve("artifacts/CP1-FLS-003/trace.json"));
            assertEquals(1, count(t3, "CRASH_OBSERVED", null, null));
            assertTrue(t3.stream().anyMatch(e -> "FAILPOINT".equals(e.get("type")) && "flush.after-sstable-finalize.before-manifest".equals(e.get("name"))));
            assertTrue(t3.stream().anyMatch(e -> "NOTE".equals(e.get("type")) && "CP1-FLS-003.orphanFile".equals(e.get("key"))));
        }
    }

    /** Dokaz iz traga: događaji tipa FAILPOINT sa datom akcijom pravila i imenom hook-a. */
    private static long armed(List<Map<String, Object>> events, String hook, String action) {
        return events.stream().filter(e -> "FAILPOINT".equals(e.get("type")) && "ARM".equals(e.get("action")) && hook.equals(e.get("name"))
                && action.equals(e.get("failpointAction"))).count();
    }

    /**
     * FLS-004..007 prolaze protiv pravog programa. FLS-005 prolazi zato što engine sadrži ispravku (DESIGN.md 14.10; ručni flush ne
     * zakazuje pozadinskog radnika, {@code docs/proposals/FLS-005-manual-flush-no-background-retry.patch}): posle ubrizgane greške
     * ponovni ručni poziv vraća {@code PUBLISHED}, a ne {@code NO_OP}.
     */
    @Test
    @SuppressWarnings("unchecked")
    void fls004To007PassAgainstTheRealJarForSeeds0And12345AndMaxWithTheirEvidenceInTheTrace() throws Exception {
        for (String seed : SEEDS) {
            Path reports = dir.resolve("reports-p2-" + seed);
            Result r = run("--seed", seed, "--case", "CP1-FLS-004", "--case", "CP1-FLS-005", "--case", "CP1-FLS-006", "--case", "CP1-FLS-007",
                    "--reports-dir", reports.toString(), "--work-dir", dir.toString());
            assertEquals(0, r.code(), "seed " + seed + "\n" + r.out() + r.err());
            Map<String, Object> root = readJson(reports.resolve("checkpoint-1-" + seed + ".json"));
            assertEquals(4, ((List<?>) root.get("cases")).size(), "FLS-004..007, seed " + seed);
            for (Object o : (List<?>) root.get("cases")) {
                Map<String, Object> c = (Map<String, Object>) o;
                assertEquals("CHILD_PROCESS", c.get("mode"), c.get("id") + " seed " + seed);
                assertEquals("PASSED", c.get("status"), c.get("id") + " seed " + seed + ": " + c.get("diagnostic"));
            }

            List<Map<String, Object>> t4 = events(reports.resolve("artifacts/CP1-FLS-004/trace.json"));
            assertEquals(2, count(t4, "CRASH_OBSERVED", null, null), "two independent crashes, seed " + seed);
            assertEquals(2, armed(t4, "flush.after-manifest-publish.before-wal-delete", "CRASH"), "seed " + seed);
            assertEquals(1, armed(t4, "sstable.after-write.before-sync", "PAUSE"), "the mixed variant holds the flush once");
            assertTrue(t4.stream().filter(e -> "ORACLE_OK".equals(e.get("type"))).count() >= 8);
            assertTrue(t4.stream().filter(e -> "VOLUME_COPY".equals(e.get("type"))).count() >= 4, "pre-recovery and second-restart copies");

            List<Map<String, Object>> t5 = events(reports.resolve("artifacts/CP1-FLS-005/trace.json"));
            assertEquals(1, armed(t5, "manifest.after-temp-sync.before-rename", "IO_ERROR"), "seed " + seed);
            assertTrue(t5.stream().anyMatch(e -> "ORACLE_OK".equals(e.get("type")) && String.valueOf(e.get("name")).contains("byte-identical")),
                    "the old manifest stayed byte-identical before the retry");
            assertTrue(t5.stream().anyMatch(e -> "ORACLE_OK".equals(e.get("type")) && String.valueOf(e.get("name")).contains("the retried flush is PUBLISHED")),
                    "the retried manual flush returned PUBLISHED (no background retry stole it), seed " + seed);

            List<Map<String, Object>> t6 = events(reports.resolve("artifacts/CP1-FLS-006/trace.json"));
            assertEquals(1, count(t6, "CRASH_OBSERVED", null, null), "the CRASH sub-case; the IO_ERROR sub-case ends FAILED, not crashed");
            assertEquals(1, armed(t6, "manifest.after-rename.before-directory-sync", "CRASH"));
            assertEquals(1, armed(t6, "manifest.after-rename.before-directory-sync", "IO_ERROR"));
            for (String sub : new String[] {"crash", "ioerror"}) {
                for (String outcome : new String[] {"new", "old"}) {
                    assertTrue(t6.stream().anyMatch(e -> "ORACLE_OK".equals(e.get("type")) && String.valueOf(e.get("name")).startsWith("CP1-FLS-006-" + sub + "-" + outcome
                            + ":") && String.valueOf(e.get("name")).contains("second restart")), "both manifests recovered with a second restart: " + sub + "/" + outcome);
                }
            }

            List<Map<String, Object>> t7 = events(reports.resolve("artifacts/CP1-FLS-007/trace.json"));
            assertEquals(1, armed(t7, "sstable.after-write.before-sync", "PAUSE"), "one PAUSE activation");
            assertTrue(t7.stream().anyMatch(e -> "NOTE".equals(e.get("type")) && "CP1-FLS-007.engineModeDuringBackpressure".equals(e.get("key"))
                    && "BACKPRESSURED".equals(e.get("value"))), "seed " + seed);
            assertTrue(t7.stream().anyMatch(e -> "INVOKE".equals(e.get("type")) && String.valueOf(e.get("requestId")).startsWith("CP1-FLS-007-put-waiting")));
        }
    }
}
