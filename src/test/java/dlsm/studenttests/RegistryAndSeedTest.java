package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Registar sa tačno 33 stabilna ID-ja (CP1 §29, §32) i pravila za seed (Project_Info §25.5). */
class RegistryAndSeedTest {

    @TempDir
    Path dir;

    @Test
    void registryHasExactlyTheThirtyThreeStableIdsInSpecOrder() {
        List<String> ids = ScenarioRegistry.all().stream().map(ScenarioDef::id).toList();
        assertEquals(33, ids.size());
        assertEquals(33, new HashSet<>(ids).size(), "duplicate id");
        assertEquals(EXPECTED_IDS, ids);
    }

    @Test
    void groupSizesAreFiveEightSevenSixFiveTwo() {
        for (String[] g : new String[][] {{"API", "5"}, {"WAL", "8"}, {"FLS", "7"}, {"SST", "6"}, {"CMP", "5"}, {"MDL", "2"}}) {
            long n = ScenarioRegistry.all().stream().filter(d -> d.id().startsWith("CP1-" + g[0] + "-")).count();
            assertEquals(Long.parseLong(g[1]), n, g[0]);
        }
    }

    @Test
    void listPrintsExactlyThirtyThreeIdsAndRunsNothing() throws Exception {
        Path reports = dir.resolve("reports");
        Result r = run("--list", "--reports-dir", reports.toString(), "--work-dir", dir.toString());
        assertEquals(0, r.code());
        assertEquals(EXPECTED_IDS, r.outLines());
        assertFalse(Files.exists(reports), "--list must not create reports");
        try (Stream<Path> s = Files.list(dir)) {
            assertEquals(0, s.count(), "--list must not create anything else either");
        }
    }

    @Test
    void validSeedsAreAccepted() {
        assertEquals(0L, Seed.parse("0"));
        assertEquals(Long.MIN_VALUE, Seed.parse("9223372036854775808"));    // 2^63
        assertEquals(-1L, Seed.parse("18446744073709551615"));              // 2^64-1
        assertEquals("18446744073709551615", Seed.toText(-1L));
        assertEquals("9223372036854775808", Seed.toText(Long.MIN_VALUE));
    }

    @Test
    void invalidSeedsAreRejected() {
        for (String bad : new String[] {"-1", "18446744073709551616", "abc", "", "1.5", "+1", " 1", "0x10", "99999999999999999999999"}) {
            assertThrows(IllegalArgumentException.class, () -> Seed.parse(bad), "'" + bad + "'");
        }
        assertThrows(IllegalArgumentException.class, () -> Seed.parse(null));
    }

    @Test
    void invalidSeedOnTheCommandLineIsAUsageErrorWithoutAnyRun() {
        for (String bad : new String[] {"-1", "18446744073709551616", "abc", ""}) {
            Result r = run("--seed", bad, "--reports-dir", dir.resolve("r").toString(), "--work-dir", dir.toString());
            assertEquals(2, r.code(), "'" + bad + "'");
            assertTrue(r.err().contains("--seed"), r.err());
            assertFalse(r.err().contains("Exception"), "no exception text in the output: " + r.err());
            assertFalse(Files.exists(dir.resolve("r")), "a usage error writes no report");
        }
    }

    @Test
    void unknownCaseAndOtherMisuseAreUsageErrorsWithoutExceptions() {
        for (String[] args : new String[][] {{"--case", "CP1-XXX-999"}, {"--case"}, {"--bogus"}, {"--list", "--case", "nope"},
                {"--case", "CP1-API-001", "--case", "CP1-API-001"}, {"--public-url", "http://x:1"}, {"--seed", "1", "--seed", "2"}}) {
            Result r = run(args);
            assertEquals(2, r.code(), String.join(" ", args));
            assertFalse(r.err().contains("Exception") || r.err().contains("\tat "), r.err());
        }
    }
}
