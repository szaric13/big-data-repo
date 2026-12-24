package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.SstOracles.Block;
import dlsm.studenttests.SstOracles.Counters;
import dlsm.studenttests.SstOracles.Layout;
import dlsm.studenttests.SstOracles.Physical;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static dlsm.studenttests.FakeResponses.raw;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-SST-001..003 sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati
 * {@link ScenarioFailure} sa imenovanim pravilom; tačna opažanja moraju proći. Ovo dokazuje oracle, ne engine.
 */
class SstOraclesSelfCheckTest {

    /** Pet blokova: k0000, k0100, k0200, k0300, k0400; ukupno 500 zapisa. */
    private static final Layout L = new Layout(7, "k0000", "k0499", 500, 21_000, List.of(
            new Block("k0000", 24, 4100), new Block("k0100", 4124, 4200), new Block("k0200", 8324, 4150),
            new Block("k0300", 12474, 4300), new Block("k0400", 16774, 4120)));

    private static Counters c(long blocks, long bytes, long neg, long pos) {
        return new Counters(blocks, bytes, 0, neg, pos);
    }

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    // ---------------- prisutan (sačuvan) ključ ----------------

    @Test
    void storedKeyAcceptsOneValidatedCandidateBlockOfThePredecessorAndRejectsEverythingElse() {
        SstOracles.storedKeyLookup(L, "k0150", c(1, 4200, 0, 1), "w");                       // blok prethodnika k0100
        SstOracles.storedKeyLookup(L, "k0150", c(2, 4200 + 4100, 0, 1), "w");                // dokumentovani granični sused
        SstOracles.storedKeyLookup(L, "k0100", c(2, 4200 + 4150, 0, 1), "w");                // ključ tačno jednak prvom ključu bloka
        fails("whole file", () -> SstOracles.storedKeyLookup(L, "k0150", c(5, 20_870, 0, 1), "w"));
        fails("more than 2 candidate blocks", () -> SstOracles.storedKeyLookup(L, "k0150", c(3, 12_450, 0, 1), "w"));
        fails("false negative", () -> SstOracles.storedKeyLookup(L, "k0150", c(0, 0, 1, 0), "w"));
        fails("read no data block", () -> SstOracles.storedKeyLookup(L, "k0150", c(0, 0, 0, 1), "w"));
        fails("exactly 1", () -> SstOracles.storedKeyLookup(L, "k0150", c(1, 4200, 0, 2), "w"));
        fails("wrong block", () -> SstOracles.storedKeyLookup(L, "k0150", c(1, 4100, 0, 1), "w"));              // počeo od nultog bloka
        fails("wrong block", () -> SstOracles.storedKeyLookup(L, "k0150", c(2, 4100 + 4300, 0, 1), "w"));       // dva bloka koji nisu susedni
        fails("range-scan", () -> SstOracles.storedKeyLookup(L, "k0150", new Counters(1, 4200, 1, 0, 1), "w"));
        fails("outside the table range", () -> SstOracles.storedKeyLookup(L, "k0500", c(1, 4120, 0, 1), "w"));
    }

    // ---------------- odsutan ključ unutar opsega ----------------

    @Test
    void absentKeyInsideTheRangeIsEitherBloomNegativeWithZeroReadsOrAFalsePositiveWithAtMostTwo() {
        SstOracles.absentInRangeLookup(L, "k0150x", c(0, 0, 1, 0), "w");
        SstOracles.absentInRangeLookup(L, "k0150x", c(1, 4200, 0, 1), "w");
        SstOracles.absentInRangeLookup(L, "k0150x", c(2, 4200 + 4100, 0, 1), "w");
        fails("negative result must prevent", () -> SstOracles.absentInRangeLookup(L, "k0150x", c(1, 4200, 1, 0), "w"));
        fails("more than 2 candidate blocks", () -> SstOracles.absentInRangeLookup(L, "k0150x", c(3, 12_450, 0, 1), "w"));
        fails("exactly one consultation", () -> SstOracles.absentInRangeLookup(L, "k0150x", c(0, 0, 0, 0), "w"));   // nijedna konsultacija
        fails("exactly one consultation", () -> SstOracles.absentInRangeLookup(L, "k0150x", c(1, 4200, 1, 1), "w"));
        fails("read no block", () -> SstOracles.absentInRangeLookup(L, "k0150x", c(0, 0, 0, 1), "w"));
        fails("wrong block", () -> SstOracles.absentInRangeLookup(L, "k0150x", c(1, 4300, 0, 1), "w"));
        fails("outside the table range", () -> SstOracles.absentInRangeLookup(L, "zzzz", c(0, 0, 1, 0), "w"));
    }

    @Test
    void keyOutsideTheRangeNeverReadsABlock() {
        SstOracles.outOfRangeLookup(L, "k0499x", c(0, 0, 0, 0), "w");
        SstOracles.outOfRangeLookup(L, "a", c(0, 0, 1, 0), "w");                              // Bloom ne mora biti konsultovan, ali sme
        fails("without any block read", () -> SstOracles.outOfRangeLookup(L, "k0499x", c(1, 4120, 0, 1), "w"));
        fails("without any block read", () -> SstOracles.outOfRangeLookup(L, "z", c(0, 7, 0, 0), "w"));
        fails("inside the table range", () -> SstOracles.outOfRangeLookup(L, "k0250", c(0, 0, 0, 0), "w"));
    }

    // ---------------- I7 ----------------

    @Test
    void aCorruptedBlockIsAnExplicitStorageErrorNeverNotFoundAndNeverAValue() {
        String notFound = "{\"status\":\"ERROR\",\"code\":\"NOT_FOUND\",\"message\":\"x\",\"requestId\":\"r\"}";
        SstOracles.corruptedBlockRead(raw(500, "{\"status\":\"ERROR\",\"code\":\"STORAGE_IO\",\"message\":\"x\",\"requestId\":\"r\"}"), "k0150", "w");
        fails("never be reported as absence", () -> SstOracles.corruptedBlockRead(raw(404, notFound), "k0150", "w"));
        fails("returned a value", () -> SstOracles.corruptedBlockRead(
                raw(200, "{\"status\":\"OK\",\"requestId\":\"r\",\"value\":\"AA==\"}"), "k0150", "w"));
        fails("explicit storage error", () -> SstOracles.corruptedBlockRead(
                raw(503, "{\"status\":\"ERROR\",\"code\":\"NODE_NOT_READY\",\"message\":\"x\",\"requestId\":\"r\"}"), "k0150", "w"));
        fails("explicit storage error", () -> SstOracles.corruptedBlockRead(
                raw(500, "{\"status\":\"ERROR\",\"code\":\"INTERNAL_ERROR\",\"message\":\"x\",\"requestId\":\"r\"}"), "k0150", "w"));
    }

    // ---------------- SST-001 priprema ----------------

    @Test
    void sst001RequiresTheExactBoundsEntryCountAndMoreThanTwoBlocks() {
        SstOracles.sst001Layout(L, "k0000", "k0499", 500, "w");
        fails("table bounds", () -> SstOracles.sst001Layout(L, "k0000", "k0498", 500, "w"));
        fails("physical entries", () -> SstOracles.sst001Layout(L, "k0000", "k0499", 499, "w"));
        Layout tiny = new Layout(1, "k0000", "k0099", 100, 6000, List.of(new Block("k0000", 24, 3000), new Block("k0050", 3024, 3000)));
        fails("whole-file read is distinguishable", () -> SstOracles.sst001Layout(tiny, "k0000", "k0099", 100, "w"));
    }

    // ---------------- SST-002 ----------------

    @Test
    void theDirectProbeRejectsAnyFalseNegativeAndNamesTombstoneKeys() {
        Map<String, Boolean> ok = new LinkedHashMap<>(Map.of("a", true, "b", true));
        SstOracles.noFalseNegatives(ok, Set.of("b"), "w");
        Map<String, Boolean> bad = new LinkedHashMap<>(Map.of("a", true, "b", false));
        fails("false negative", () -> SstOracles.noFalseNegatives(bad, Set.of("a"), "w"));
        fails("TOMBSTONE", () -> SstOracles.noFalseNegatives(bad, Set.of("b"), "w"));
    }

    @Test
    void bloomStatisticsRejectAnAlwaysPositiveFilterOutOfRangeCountedAsNegativeAndBlocksAfterANegative() {
        long m = 10_000;
        SstOracles.bloomStatistics(m, c(73, 73 * 4000L, m - 73, 73), "w");
        SstOracles.bloomStatistics(m, c(500, 500 * 4000L, m - 500, 500), "w");                // tačno 5%
        fails("above the allowed 5%", () -> SstOracles.bloomStatistics(m, c(m, m * 4000L, 0, m), "w"));      // filter koji uvek odgovara pozitivno
        fails("above the allowed 5%", () -> SstOracles.bloomStatistics(m, c(501, 0, m - 501, 501), "w"));
        fails("exceeds the", () -> SstOracles.bloomStatistics(m, c(73, 0, m, 73), "w"));                    // odbacivanje van opsega računato kao negativ
        fails("expected exactly M", () -> SstOracles.bloomStatistics(m, c(0, 0, m - 10, 0), "w"));
        fails("after a negative", () -> SstOracles.bloomStatistics(m, c(147, 0, m - 73, 73), "w"));          // blokovi čitani posle negativa
        fails("range-scan", () -> SstOracles.bloomStatistics(m, new Counters(0, 0, 3, m, 0), "w"));
    }

    @Test
    void positivesMustEqualTheOfflineProbeOfTheSameProductionFilter() {
        SstOracles.deterministicPositives(73, 73, "w");
        fails("random per-process seed", () -> SstOracles.deterministicPositives(73, 71, "w"));
    }

    @Test
    void absentSetMustBeLargeDistinctUnstoredAndStrictlyInsideTheRange() {
        Layout l = new Layout(1, "b", "y", 3, 100, List.of(new Block("b", 24, 76)));
        SstOracles.absentSet(l, List.of("c", "d", "e"), Set.of("b", "y"), 3, "w");
        fails("requires at least", () -> SstOracles.absentSet(l, List.of("c", "d"), Set.of("b", "y"), 3, "w"));
        fails("twice", () -> SstOracles.absentSet(l, List.of("c", "c", "e"), Set.of("b", "y"), 3, "w"));
        fails("physically stored", () -> SstOracles.absentSet(l, List.of("c", "b", "e"), Set.of("b", "y"), 3, "w"));
        fails("strictly inside", () -> SstOracles.absentSet(l, List.of("c", "d", "z"), Set.of("b", "y"), 3, "w"));
        fails("strictly inside", () -> SstOracles.absentSet(l, List.of("c", "d", "b"), Set.of("x"), 3, "w"));     // jednak min nije unutra
    }

    @Test
    void thePhysicalTableMustMatchThePlanIncludingTombstonesAndEmptyValues() {
        TreeMap<String, Physical> actual = new TreeMap<>();
        actual.put("a", new Physical(1, false, 5));
        actual.put("b", new Physical(2, true, 0));
        actual.put("c", new Physical(3, false, 0));
        SstOracles.physicalMatchesPlan(actual, Set.of("a", "b", "c"), Set.of("b"), Set.of("c"), 3, "w");
        TreeMap<String, Physical> omitted = new TreeMap<>(actual);
        omitted.remove("b");                                                                   // tombstone izostavljen pri izgradnji
        fails("missing b", () -> SstOracles.physicalMatchesPlan(omitted, Set.of("a", "b", "c"), Set.of("b"), Set.of("c"), 2, "w"));
        fails("plan says value", () -> SstOracles.physicalMatchesPlan(actual, Set.of("a", "b", "c"), Set.of(), Set.of("c"), 3, "w"));
        fails("plan says tombstone", () -> SstOracles.physicalMatchesPlan(actual, Set.of("a", "b", "c"), Set.of("a", "b"), Set.of("c"), 3, "w"));
        fails("empty value", () -> SstOracles.physicalMatchesPlan(actual, Set.of("a", "b", "c"), Set.of("b"), Set.of("a"), 3, "w"));
        fails("at least 4", () -> SstOracles.physicalMatchesPlan(actual, Set.of("a", "b", "c"), Set.of("b"), Set.of("c"), 4, "w"));
        TreeMap<String, Physical> plain = new TreeMap<>();
        plain.put("a", new Physical(1, false, 5));
        plain.put("b", new Physical(2, false, 7));
        plain.put("c", new Physical(3, false, 9));
        fails("both tombstones and empty", () -> SstOracles.physicalMatchesPlan(plain, Set.of("a", "b", "c"), Set.of(), Set.of(), 3, "w"));
    }

    // ---------------- SST-003 ----------------

    @Test
    void aLargeTableNeedsEnoughKeysAndBlocksAndASparseIndex() {
        Layout big = new Layout(1, "u000000", "u009999", 10_000, 1_000_000, blocks(120));
        SstOracles.largeTable(big, 10_000, 100, "w");
        fails("requires at least 10001", () -> SstOracles.largeTable(big, 10_001, 100, "w"));
        fails("data blocks", () -> SstOracles.largeTable(big, 10_000, 121, "w"));
        Layout dense = new Layout(1, "u000000", "u000099", 100, 1_000_000, blocks(100));
        fails("one entry per block", () -> SstOracles.largeTable(dense, 100, 100, "w"));       // pun indeks: jedna stavka po ključu
    }

    private static List<Block> blocks(int n) {
        java.util.ArrayList<Block> out = new java.util.ArrayList<>();
        long off = 24;
        for (int i = 0; i < n; i++) {
            out.add(new Block(String.format("u%06d", i * 80), off, 8000));
            off += 8000;
        }
        return out;
    }

    @Test
    void boundedLookupRejectsAScanFromTheFirstBlockAndABytesBudgetOfTheWholeTable() {
        Layout big = new Layout(1, "u000000", "u009999", 10_000, 960_024, blocks(120));
        String key = "u009500";                                                              // blok 118
        SstOracles.boundedPresentLookup(big, key, c(1, 8000, 0, 1), "w");
        fails("more than 2 candidate blocks", () -> SstOracles.boundedPresentLookup(big, key, c(119, 119 * 8000L, 0, 1), "w"));   // početak od nultog bloka
        fails("wrong block", () -> SstOracles.boundedPresentLookup(big, key, c(1, 7999, 0, 1), "w"));
        fails("read no data block", () -> SstOracles.boundedPresentLookup(big, key, c(0, 0, 0, 1), "w"));
        Layout small = new Layout(1, "u000000", "u009999", 10_000, 30_000, blocks(120));   // veličina tabele fabrikovana da bi bajtovi bili >= 10%
        fails("bounded by the framed block", () -> SstOracles.boundedPresentLookup(small, key, c(1, 8000, 0, 1), "w"));
    }

    @Test
    void startupValidationReadsMustBeCountedBeforeTheResetAndNothingMayBeInMemory() {
        Layout big = new Layout(1, "u000000", "u009999", 10_000, 960_024, blocks(120));
        SstOracles.startupReadsPrecedeReset(big, 120, "w");
        fails("start-up validation must stream all 120", () -> SstOracles.startupReadsPrecedeReset(big, 0, "w"));
        SstOracles.nothingInMemory(status(0, false), "w");
        fails("active MemTable holds", () -> SstOracles.nothingInMemory(status(3, false), "w"));
        fails("immutable MemTable exists", () -> SstOracles.nothingInMemory(status(0, true), "w"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(long active, boolean immutable) {
        return (Map<String, Object>) Json.parse("{\"activeMemtable\":{\"entryCount\":" + active + "},\"immutableMemtable\":"
                + (immutable ? "{\"generation\":2}" : "null") + "}");
    }

    @Test
    @SuppressWarnings("unchecked")
    void theLayoutIsReadFromTheInspectorAndRejectsAnInconsistentIndex() {
        String ok = "{\"status\":\"VALID\",\"tableId\":3,\"sizeBytes\":9000,\"footer\":{\"minKey\":\"a\",\"maxKey\":\"z\",\"entryCount\":9,\"blockCount\":2},"
                + "\"index\":[{\"firstKey\":\"a\",\"offset\":24,\"length\":100},{\"firstKey\":\"m\",\"offset\":124,\"length\":200}]}";
        Layout l = SstOracles.layoutFromInspect((Map<String, Object>) Json.parse(ok), "w");
        assertEquals(2, l.blockCount());
        assertEquals(0, l.floorIndex("c"));
        assertEquals(1, l.floorIndex("m"));
        assertEquals(-1, l.floorIndex("0"));
        fails("not inspectable", () -> SstOracles.layoutFromInspect(null, "w"));
        fails("CORRUPT", () -> SstOracles.layoutFromInspect((Map<String, Object>) Json.parse("{\"status\":\"CORRUPT\"}"), "w"));
        fails("declares 3 blocks", () -> SstOracles.layoutFromInspect((Map<String, Object>) Json.parse(ok.replace("\"blockCount\":2", "\"blockCount\":3")), "w"));
        fails("does not start where", () -> SstOracles.layoutFromInspect((Map<String, Object>) Json.parse(ok.replace("\"offset\":124", "\"offset\":130")), "w"));
        fails("strictly ascending", () -> SstOracles.layoutFromInspect((Map<String, Object>) Json.parse(ok.replace("\"firstKey\":\"m\"", "\"firstKey\":\"a\"")), "w"));
    }

    @Test
    void theAbsentKeyGeneratorProducesDistinctKeysStrictlyBetweenStoredKeysWithoutAnyBloomCode() {
        List<String> stored = new java.util.ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            stored.add(String.format("ab%07d", i * 3));
        }
        List<String> absent = SstScenarios.absentKeys(stored, 10_000);
        assertEquals(10_000, absent.size());
        assertEquals(10_000, new java.util.HashSet<>(absent).size());
        Layout l = new Layout(1, stored.get(0), stored.get(stored.size() - 1), 2000, 100, List.of(new Block(stored.get(0), 24, 76)));
        SstOracles.absentSet(l, absent, new java.util.HashSet<>(stored), 10_000, "w");
    }
}
