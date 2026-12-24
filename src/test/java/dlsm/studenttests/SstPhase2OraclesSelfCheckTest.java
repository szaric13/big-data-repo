package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.SstOracles.Block;
import dlsm.studenttests.SstOracles.Counters;
import dlsm.studenttests.SstOracles.Layout;
import dlsm.studenttests.SstOracles.Physical;
import dlsm.studenttests.SstPhase2Oracles.Cause;
import dlsm.studenttests.SstPhase2Oracles.Expectation;
import dlsm.studenttests.SstPhase2Oracles.Inspected;
import dlsm.studenttests.SstPhase2Oracles.Located;
import dlsm.studenttests.SstPhase2Oracles.Problem;
import dlsm.studenttests.SstPhase2Oracles.Regions;
import dlsm.studenttests.SstPhase2Oracles.Reply;
import dlsm.studenttests.SstPhase2Oracles.ScanPlan;
import dlsm.studenttests.SstPhase2Oracles.Source;
import dlsm.studenttests.SstPhase2Oracles.Startup;
import dlsm.studenttests.SstPhase2Oracles.Version;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static dlsm.studenttests.FakeResponses.e;
import static dlsm.studenttests.FakeResponses.raw;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-SST-004..006 sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati
 * {@link ScenarioFailure} sa imenovanim pravilom, a tačna opažanja moraju proći. Ovo dokazuje oracle, ne engine.
 */
class SstPhase2OraclesSelfCheckTest {

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(String text) {
        return (Map<String, Object>) Json.parse(text);
    }

    // ================================================================================================================
    // SST-004
    // ================================================================================================================

    /** 40 blokova dužine 4000+i, po 100 zapisa; tombstone zapisi k3905 i k3906. */
    private static final Layout L = layout();
    private static final List<Located> RECORDS = records();

    private static Layout layout() {
        List<Block> blocks = new ArrayList<>();
        long offset = 24;
        for (int i = 0; i < 40; i++) {
            blocks.add(new Block(String.format("k%04d", i * 100), offset, 4000 + i));
            offset += 4000 + i;
        }
        return new Layout(3, "k0000", "k3999", 4000, offset + 1000, blocks);
    }

    private static List<Located> records() {
        List<Located> out = new ArrayList<>();
        for (int i = 0; i < 4000; i++) {
            out.add(new Located(String.format("k%04d", i), i == 3905 || i == 3906, i / 100));
        }
        return out;
    }

    private static ScanPlan plan() {
        return SstPhase2Oracles.planScan(L, RECORDS, "k3900", "k3950", 20, "w");
    }

    @Test
    void theScanPlanSkipsTombstonesWithoutSpendingTheLimitAndNamesFirstAndLastBlock() {
        ScanPlan p = plan();
        assertEquals(20, p.expectedKeys().size());
        assertEquals("k3900", p.expectedKeys().get(0));
        assertEquals("k3921", p.expectedKeys().get(19), "two tombstones pushed the 20th live key two positions further");
        assertFalse(p.expectedKeys().contains("k3905"));
        assertEquals(2, p.tombstonesSkipped());
        assertEquals(39, p.firstBlock());
        assertEquals(39, p.lastBlock());
        assertEquals(1, p.neededBlocks());
        SstPhase2Oracles.windowNearTheEnd(L, p, "w");
    }

    @Test
    void theScanPlanRejectsAnImpossibleOrMisplacedWindow() {
        fails("only", () -> SstPhase2Oracles.planScan(L, RECORDS, "k3990", "k4000", 20, "w"));
        ScanPlan early = SstPhase2Oracles.planScan(L, RECORDS, "k1000", "k1050", 20, "w");
        fails("last 10%", () -> SstPhase2Oracles.windowNearTheEnd(L, early, "w"));
    }

    @Test
    void aScanThatCountedTombstonesAgainstTheLimitIsRejectedByTheClientOracle() {
        ScanPlan p = plan();
        List<ReferenceModel.Entry> expected = new ArrayList<>();
        for (String key : p.expectedKeys()) {
            expected.add(e(key, new byte[] {1}));
        }
        ScenarioSupport.checkScan(FakeResponses.scan("r", expected), "r", expected, "w");
        List<ReferenceModel.Entry> eighteen = new ArrayList<>(expected.subList(0, 18));          // limit potrošen na dva tombstone zapisa
        fails("expected 20 items", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", eighteen), "r", expected, "w"));
        List<ReferenceModel.Entry> overrun = new ArrayList<>(expected);
        overrun.add(e("k3950", new byte[] {1}));                                                  // iza isključivog kraja
        fails("expected 20 items", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", overrun), "r", expected, "w"));
    }

    @Test
    void rangeScanCountersAcceptTheNeededBlocksPlusOneBoundaryBlockAndRejectEverythingElse() {
        ScanPlan p = plan();
        SstPhase2Oracles.rangeScanCounters(L, p, new Counters(1, 4039, 1, 0, 0), "w");
        SstPhase2Oracles.rangeScanCounters(L, p, new Counters(2, 4039 + 4038, 2, 0, 0), "w");       // + prethodni granični blok
        fails("whole table was read", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(40, 161_000, 40, 0, 0), "w"));
        fails("exceeds the 1 blocks", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(4, 16_000, 4, 0, 0), "w"));
        fails("below", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(0, 0, 0, 0, 0), "w"));
        fails("differs from rangeScanBlocksRead", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(21, 84_000, 1, 0, 0), "w"));
        fails("does not include", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(0, 4039, 1, 0, 0), "w"));
        fails("Bloom", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(1, 4039, 1, 20, 0), "w"));        // GET po ključu
        fails("wrong blocks", () -> SstPhase2Oracles.rangeScanCounters(L, p, new Counters(1, 4000, 1, 0, 0), "w"));  // pogrešan blok
    }

    @Test
    void aWholeTableScanIsRejectedEvenForASmallTable() {
        Layout small = new Layout(1, "k0000", "k0399", 400, 20_000, List.of(new Block("k0000", 24, 4000), new Block("k0100", 4024, 4000),
                new Block("k0200", 8024, 4000), new Block("k0300", 12_024, 4000)));
        List<Located> recs = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            recs.add(new Located(String.format("k%04d", i), false, i / 100));
        }
        ScanPlan p = SstPhase2Oracles.planScan(small, recs, "k0310", "k0350", 20, "w");
        fails("whole table", () -> SstPhase2Oracles.rangeScanCounters(small, p, new Counters(4, 16_000, 4, 0, 0), "w"));
    }

    @Test
    void locatedRecordsRejectAnUnknownBlockAndUnorderedKeys() {
        Layout tiny = new Layout(1, "a", "b", 2, 100, List.of(new Block("a", 24, 40)));
        fails("no index entry", () -> SstPhase2Oracles.locatedFromInspect(json("{\"records\":[{\"key\":\"a\",\"blockOffset\":99,\"tombstone\":false}]}"), tiny, "w"));
        fails("ascending", () -> SstPhase2Oracles.locatedFromInspect(
                json("{\"records\":[{\"key\":\"b\",\"blockOffset\":24,\"tombstone\":false},{\"key\":\"a\",\"blockOffset\":24,\"tombstone\":true}]}"), tiny, "w"));
        List<Located> ok = SstPhase2Oracles.locatedFromInspect(
                json("{\"records\":[{\"key\":\"a\",\"blockOffset\":24,\"tombstone\":false},{\"key\":\"b\",\"blockOffset\":24,\"tombstone\":true}]}"), tiny, "w");
        assertEquals(List.of(new Located("a", false, 0), new Located("b", true, 0)), ok);
    }

    // ================================================================================================================
    // SST-005
    // ================================================================================================================

    private static byte[] v(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static List<Version> chain() {
        return List.of(new Version("alpha", 1, v("A1"), Source.SSTABLE_1), new Version("beta", 2, v("B1"), Source.SSTABLE_1), new Version("epsilon", 3, v("E1"), Source.SSTABLE_1),
                new Version("alpha", 4, v("A2"), Source.SSTABLE_2), new Version("gamma", 5, v("G2"), Source.SSTABLE_2), new Version("delta", 6, v("D2"), Source.SSTABLE_2),
                new Version("beta", 7, null, Source.IMMUTABLE), new Version("delta", 8, v("D3"), Source.IMMUTABLE),
                new Version("alpha", 9, v("A4"), Source.ACTIVE), new Version("gamma", 10, null, Source.ACTIVE), new Version("zeta", 11, v("Z4"), Source.ACTIVE));
    }

    @Test
    void theWinnerIsTheHighestSequenceAndTheLiveStateIsTheOneTheSpecificationDemands() {
        TreeMap<String, Version> w = SstPhase2Oracles.winners(chain());
        assertEquals(9, w.get("alpha").sequence());
        assertTrue(w.get("beta").tombstone());
        assertTrue(w.get("gamma").tombstone());
        assertEquals(8, w.get("delta").sequence());
        assertEquals(3, w.get("epsilon").sequence());
        ReferenceModel live = SstPhase2Oracles.liveModel(w);
        assertEquals(List.of("alpha", "delta", "epsilon", "zeta"), ScenarioSupport.keysOf(live.scan("alpha", "zzzz", 100)));
        assertArrayEquals(v("D3"), live.get("delta"));
        assertNull(live.get("beta"));
        assertNull(live.get("gamma"));
        SstPhase2Oracles.winnerSourcesAsSpecified(w, Map.of("alpha", Source.ACTIVE, "beta", Source.IMMUTABLE, "gamma", Source.ACTIVE, "delta", Source.IMMUTABLE,
                "epsilon", Source.SSTABLE_1), "w");
        fails("needs ACTIVE", () -> SstPhase2Oracles.winnerSourcesAsSpecified(w, Map.of("beta", Source.ACTIVE), "w"));
        List<Version> duplicated = new ArrayList<>(chain());
        duplicated.add(new Version("x", 4, v("X"), Source.ACTIVE));
        fails("same sequence", () -> SstPhase2Oracles.winners(duplicated));
    }

    @Test
    void theClientOracleRejectsAnOldVersionARevivedKeyADuplicateAndALostKey() {
        ReferenceModel live = SstPhase2Oracles.liveModel(SstPhase2Oracles.winners(chain()));
        List<ReferenceModel.Entry> expected = live.scan("alpha", "zzzz", 100);
        ScenarioSupport.checkScan(FakeResponses.scan("r", expected), "r", expected, "w");
        List<ReferenceModel.Entry> oldAlpha = new ArrayList<>(expected);
        oldAlpha.set(0, e("alpha", v("A2")));                                                    // A2/A1 prema redosledu tabela
        fails("value bytes differ", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", oldAlpha), "r", expected, "w"));
        List<ReferenceModel.Entry> oldDelta = new ArrayList<>(expected);
        oldDelta.set(1, e("delta", v("D2")));
        fails("value bytes differ", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", oldDelta), "r", expected, "w"));
        List<ReferenceModel.Entry> revived = new ArrayList<>(expected);
        revived.add(1, e("beta", v("B1")));
        fails("expected 4 items", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", revived), "r", expected, "w"));
        List<ReferenceModel.Entry> duplicate = new ArrayList<>(expected);
        duplicate.add(1, e("alpha", v("A4")));
        fails("duplicate key", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", duplicate), "r", expected, "w"));
        List<ReferenceModel.Entry> lost = new ArrayList<>(expected);
        lost.remove(2);                                                                          // izgubljen epsilon
        fails("expected 4 items", () -> ScenarioSupport.checkScan(FakeResponses.scan("r", lost), "r", expected, "w"));
        fails("expected 404 NOT_FOUND", () -> ScenarioSupport.expectNotFound(FakeResponses.valueOk("r", v("B1")), "r", "GET beta"));
    }

    private static Map<String, Object> pausedStatus(String immutable, int tables, String operation, int activeEntries) {
        StringBuilder t = new StringBuilder();
        for (int i = 1; i <= tables; i++) {
            t.append(i > 1 ? "," : "").append("{\"tableId\":").append(i).append(",\"minSequence\":").append(i == 1 ? 1 : 4).append(",\"maxSequence\":").append(i == 1 ? 3 : 6).append('}');
        }
        return json("{\"activeMemtable\":{\"entryCount\":" + activeEntries + ",\"minSequence\":9,\"maxSequence\":11},\"immutableMemtable\":" + immutable
                + ",\"sstables\":[" + t + "],\"maintenance\":{\"operation\":\"" + operation + "\",\"phase\":\"WRITING\"}}");
    }

    private static final String IMMUTABLE = "{\"entryCount\":2,\"minSequence\":7,\"maxSequence\":8}";

    private static void paused(Map<String, Object> status) {
        SstPhase2Oracles.pausedSources(status, List.of(1L, 2L), new long[][] {{1, 3}, {4, 6}}, new long[] {7, 8}, 2, new long[] {9, 11}, 3, "w");
    }

    @Test
    void thePausedStatusMustShowBothMemTablesAtLeastTwoTablesAndTheirPlantedSequences() {
        paused(pausedStatus(IMMUTABLE, 2, "FLUSH", 3));
        fails("no immutableMemtable", () -> paused(pausedStatus("null", 2, "FLUSH", 3)));
        fails("only 1 published", () -> paused(pausedStatus(IMMUTABLE, 1, "FLUSH", 3)));
        fails("expected the paused FLUSH", () -> paused(pausedStatus(IMMUTABLE, 2, "NONE", 3)));
        fails("active MemTable holds 2", () -> paused(pausedStatus(IMMUTABLE, 2, "FLUSH", 2)));
        fails("covers sequences 7..9", () -> paused(pausedStatus("{\"entryCount\":2,\"minSequence\":7,\"maxSequence\":9}", 2, "FLUSH", 3)));
    }

    @Test
    void afterTheFlushNoImmutableGenerationMayRemainAndTheNewTableCoversItsSequences() {
        Map<String, Object> ok = json("{\"activeMemtable\":{\"entryCount\":3,\"minSequence\":9,\"maxSequence\":11},\"immutableMemtable\":null,"
                + "\"sstables\":[{\"tableId\":1},{\"tableId\":2},{\"tableId\":3,\"minSequence\":7,\"maxSequence\":8}]}");
        SstPhase2Oracles.afterFlushSources(ok, List.of(1L, 2L, 3L), new long[] {7, 8}, new long[] {9, 11}, 3, "w");
        Map<String, Object> still = json("{\"activeMemtable\":{\"entryCount\":3,\"minSequence\":9,\"maxSequence\":11},\"immutableMemtable\":" + IMMUTABLE
                + ",\"sstables\":[{\"tableId\":1},{\"tableId\":2},{\"tableId\":3,\"minSequence\":7,\"maxSequence\":8}]}");
        fails("still exists", () -> SstPhase2Oracles.afterFlushSources(still, List.of(1L, 2L, 3L), new long[] {7, 8}, new long[] {9, 11}, 3, "w"));
        fails("expected [1, 2]", () -> SstPhase2Oracles.afterFlushSources(ok, List.of(1L, 2L), new long[] {7, 8}, new long[] {9, 11}, 3, "w"));      // treća tabela nije očekivana
    }

    private static KvClient.Response compaction(String result, String inputs, long output, long generation) {
        return raw(200, "{\"status\":\"OK\",\"result\":\"" + result + "\",\"inputTableIds\":" + inputs + ",\"outputTableId\":" + output + ",\"manifestGeneration\":" + generation + "}");
    }

    private static Map<String, Object> afterCompaction(String tables) {
        return json("{\"sstables\":" + tables + "}");
    }

    @Test
    void theCompactionMustPublishExactlyTheConsumedTablesAndOneOutputWithTheMergedRange() {
        Map<String, Object> out = afterCompaction("[{\"tableId\":4,\"minSequence\":3,\"maxSequence\":8,\"entryCount\":5}]");
        SstPhase2Oracles.compactionPublished(compaction("PUBLISHED", "[1,2,3]", 4, 5), List.of(1L, 2L, 3L), 4, out, 3, 8, 5, "w");
        fails("expected PUBLISHED", () -> SstPhase2Oracles.compactionPublished(compaction("NO_OP", "[]", 0, 4), List.of(1L, 2L, 3L), 4, out, 3, 8, 5, "w"));
        fails("expected exactly the published tables", () -> SstPhase2Oracles.compactionPublished(compaction("PUBLISHED", "[1,2]", 4, 5), List.of(1L, 2L, 3L), 4, out, 3, 8, 5, "w"));
        fails("did not advance", () -> SstPhase2Oracles.compactionPublished(compaction("PUBLISHED", "[1,2,3]", 4, 4), List.of(1L, 2L, 3L), 4, out, 3, 8, 5, "w"));
        fails("reuses the input", () -> SstPhase2Oracles.compactionPublished(compaction("PUBLISHED", "[1,2,3]", 2, 5), List.of(1L, 2L, 3L), 4, out, 3, 8, 5, "w"));
        Map<String, Object> two = afterCompaction("[{\"tableId\":3},{\"tableId\":4,\"minSequence\":3,\"maxSequence\":8,\"entryCount\":5}]");
        fails("expected only 4", () -> SstPhase2Oracles.compactionPublished(compaction("PUBLISHED", "[1,2,3]", 4, 5), List.of(1L, 2L, 3L), 4, two, 3, 8, 5, "w"));
        Map<String, Object> wrongCount = afterCompaction("[{\"tableId\":4,\"minSequence\":3,\"maxSequence\":8,\"entryCount\":4}]");
        fails("tombstones kept", () -> SstPhase2Oracles.compactionPublished(compaction("PUBLISHED", "[1,2,3]", 4, 5), List.of(1L, 2L, 3L), 4, wrongCount, 3, 8, 5, "w"));
    }

    private static TreeMap<String, Physical> physicalOutput() {
        TreeMap<String, Physical> m = new TreeMap<>();
        m.put("alpha", new Physical(9, false, 2));
        m.put("beta", new Physical(7, true, 0));
        m.put("delta", new Physical(8, false, 2));
        m.put("epsilon", new Physical(3, false, 2));
        m.put("gamma", new Physical(10, true, 0));
        m.put("zeta", new Physical(11, false, 2));
        return m;
    }

    @Test
    void theCompactionOutputKeepsTheHighestSequenceAndTheTombstones() {
        SstPhase2Oracles.compactedRecords(physicalOutput(), chain(), "w");
        TreeMap<String, Physical> byTableOrder = physicalOutput();
        byTableOrder.put("alpha", new Physical(1, false, 2));                                    // starija verzija pobedila po redosledu tabela
        fails("highest input sequence", () -> SstPhase2Oracles.compactedRecords(byTableOrder, chain(), "w"));
        TreeMap<String, Physical> droppedTombstone = physicalOutput();
        droppedTombstone.remove("beta");                                                         // tombstone uklonjen, ključ bi mogao da oživi
        fails("output stores keys", () -> SstPhase2Oracles.compactedRecords(droppedTombstone, chain(), "w"));
        TreeMap<String, Physical> revived = physicalOutput();
        revived.put("beta", new Physical(7, false, 2));
        fails("a tombstone", () -> SstPhase2Oracles.compactedRecords(revived, chain(), "w"));
        TreeMap<String, Physical> lostEpsilon = physicalOutput();
        lostEpsilon.remove("epsilon");
        fails("output stores keys", () -> SstPhase2Oracles.compactedRecords(lostEpsilon, chain(), "w"));
        TreeMap<String, Physical> wrongLength = physicalOutput();
        wrongLength.put("delta", new Physical(8, false, 9));
        fails("bytes", () -> SstPhase2Oracles.compactedRecords(wrongLength, chain(), "w"));
    }

    // ================================================================================================================
    // SST-006
    // ================================================================================================================

    private static final Regions RG = new Regions(24, 1000, 1024, 100, 1124, 200, 1324, 360);
    private static final String FILE = "sst-00000000000000000001.sst";

    private static Expectation expect(Cause cause, String field, long offset, long newLength, Block block) {
        return new Expectation(cause, 1, FILE, 0, field, offset, newLength, block, RG);
    }

    private static Inspected inspected(int manifestExit, String manifestProblem, int sstableExit, String sstableJson) {
        String m = "{\"validation\":{\"valid\":false,\"problem\":" + manifestProblem + "}}";
        return new Inspected(manifestExit, json(m), sstableExit, sstableJson == null ? null : json(sstableJson));
    }

    private static final String CORRUPT_TABLE = "{\"kind\":\"CORRUPT_TABLE\",\"category\":\"CHECKSUM\",\"field\":\"sstables[0].file\",\"table\":1,\"reason\":\"data block checksum mismatch\"}";

    private static String sstable(String stage, long offset, long size) {
        return "{\"status\":\"CORRUPT\",\"sizeBytes\":" + size + ",\"problem\":{\"kind\":\"CORRUPTION\",\"category\":\"CHECKSUM\",\"stage\":\"" + stage + "\",\"offset\":" + offset
                + ",\"reason\":\"data block checksum mismatch\"}}";
    }

    @Test
    void theInspectorMustReturnNonZeroAndNameTheChangedRegion() {
        Expectation data = expect(Cause.DATA_BLOCK, null, 300, -1, new Block("a", 124, 400));
        Problem p = SstPhase2Oracles.inspectorProblem(data, inspected(3, CORRUPT_TABLE, 3, sstable("block@124", 124, 1684)), "w");
        assertEquals("CHECKSUM", p.category());
        assertEquals(124L, p.offset());
        fails("exit code 0", () -> SstPhase2Oracles.inspectorProblem(data, inspected(0, CORRUPT_TABLE, 3, sstable("block@124", 124, 1684)), "w"));
        fails("exit code 0", () -> SstPhase2Oracles.inspectorProblem(data, inspected(3, CORRUPT_TABLE, 0, sstable("block@124", 124, 1684)), "w"));
        fails("expected 3", () -> SstPhase2Oracles.inspectorProblem(data, inspected(5, CORRUPT_TABLE, 3, sstable("block@124", 124, 1684)), "w"));
        fails("data block", () -> SstPhase2Oracles.inspectorProblem(data, inspected(3, CORRUPT_TABLE, 3, sstable("block@524", 524, 1684)), "w"));     // drugi blok
        fails("data block", () -> SstPhase2Oracles.inspectorProblem(data, inspected(3, CORRUPT_TABLE, 3, sstable("index", 1030, 1684)), "w"));         // druga oblast
        fails("calls the damaged volume valid", () -> SstPhase2Oracles.inspectorProblem(data,
                new Inspected(0, json("{\"validation\":{\"valid\":true,\"problem\":null}}"), 3, json(sstable("block@124", 124, 1684))), "w"));
        fails("CORRUPT_TABLE", () -> SstPhase2Oracles.inspectorProblem(data, inspected(3, CORRUPT_TABLE.replace("CORRUPT_TABLE", "METADATA_MISMATCH"), 3, sstable("block@124", 124, 1684)), "w"));
        Expectation index = expect(Cause.INDEX, null, 1030, -1, null);
        SstPhase2Oracles.inspectorProblem(index, inspected(3, CORRUPT_TABLE, 3, sstable("index", 1030, 1684)), "w");
        fails("index region", () -> SstPhase2Oracles.inspectorProblem(index, inspected(3, CORRUPT_TABLE, 3, sstable("bloom", 1130, 1684)), "w"));
        Expectation cut = expect(Cause.TRUNCATED_REGION, null, -1, 1100, null);
        SstPhase2Oracles.inspectorProblem(cut, inspected(3, CORRUPT_TABLE, 3, sstable("footer", 1000, 1100)), "w");
        fails("truncated file has 1100", () -> SstPhase2Oracles.inspectorProblem(cut, inspected(3, CORRUPT_TABLE, 3, sstable("footer", 1000, 1684)), "w"));
    }

    @Test
    void aMissingTableAMismatchAndAnInvalidManifestHaveTheirOwnInspectorSignature() {
        Expectation missing = expect(Cause.REFERENCED_FILE_MISSING, null, -1, -1, null);
        String missingProblem = "{\"kind\":\"MISSING_TABLE\",\"category\":\"MANIFEST_REFERENCE\",\"field\":\"sstables[0].file\",\"table\":1,\"reason\":\"referenced SSTable is missing\"}";
        SstPhase2Oracles.inspectorProblem(missing, inspected(4, missingProblem, 4, "{\"status\":\"MISSING\"}"), "w");
        fails("expected 4", () -> SstPhase2Oracles.inspectorProblem(missing, inspected(3, missingProblem, 4, "{\"status\":\"MISSING\"}"), "w"));
        fails("MISSING_TABLE", () -> SstPhase2Oracles.inspectorProblem(missing, inspected(4, missingProblem.replace("sstables[0]", "sstables[1]"), 4, "{\"status\":\"MISSING\"}"), "w"));

        Expectation mismatch = expect(Cause.MANIFEST_TABLE_MISMATCH, "maxSequence", -1, -1, null);
        String mismatchProblem = "{\"kind\":\"METADATA_MISMATCH\",\"category\":\"MANIFEST_REFERENCE\",\"field\":\"sstables[0].maxSequence\",\"table\":1,\"reason\":\"contradicts\"}";
        SstPhase2Oracles.inspectorProblem(mismatch, inspected(3, mismatchProblem, 0, "{\"status\":\"VALID\"}"), "w");
        fails("expected METADATA_MISMATCH", () -> SstPhase2Oracles.inspectorProblem(mismatch, inspected(3, mismatchProblem.replace("maxSequence", "minSequence"), 0, "{\"status\":\"VALID\"}"), "w"));
        fails("table itself must stay valid", () -> SstPhase2Oracles.inspectorProblem(mismatch, inspected(3, mismatchProblem, 3, "{\"status\":\"CORRUPT\"}"), "w"));

        Expectation invalid = expect(Cause.MANIFEST_INVALID, null, -1, -1, null);
        String invalidProblem = "{\"kind\":\"INVALID_MANIFEST\",\"category\":\"CHECKSUM\",\"field\":\"checksum\",\"table\":null,\"reason\":\"checksum mismatch\"}";
        SstPhase2Oracles.inspectorProblem(invalid, inspected(3, invalidProblem, -1, null), "w");
        fails("manifest-level", () -> SstPhase2Oracles.inspectorProblem(invalid, inspected(3, CORRUPT_TABLE, -1, null), "w"));
    }

    private static Startup startup(String lifecycle, int ready, String mode, List<Reply> traffic) {
        return new Startup(lifecycle, ready, Map.of(), Map.of("engineMode", mode), traffic);
    }

    private static List<Reply> refused() {
        return List.of(new Reply("GET a", 503, "NODE_NOT_READY"), new Reply("SCAN", 503, "NODE_NOT_READY"), new Reply("PUT a", 503, "NODE_NOT_READY"));
    }

    @Test
    void aDamagedVolumeMustNotBecomeReadyNorServeAnyPartOfTheDatabase() {
        SstPhase2Oracles.startupRefused(startup("FAILED", 503, "FAILED", refused()), "w");
        fails("became READY", () -> SstPhase2Oracles.startupRefused(startup("READY", 200, "NORMAL", refused()), "w"));
        fails("expected FAILED", () -> SstPhase2Oracles.startupRefused(startup("RECOVERING", 503, "FAILED", refused()), "w"));
        fails("/health/ready returned HTTP 200", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 200, "FAILED", refused()), "w"));
        fails("engine mode", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 503, "NORMAL", refused()), "w"));
        fails("404 NOT_FOUND", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 503, "FAILED",
                List.of(new Reply("GET damaged", 404, "NOT_FOUND"))), "w"));
        fails("partial database", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 503, "FAILED",
                List.of(new Reply("GET undamaged-table-key", 200, null))), "w"));
        fails("partial database", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 503, "FAILED",
                List.of(new Reply("SCAN", 200, null))), "w"));
        fails("expected 503 NODE_NOT_READY", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 503, "FAILED",
                List.of(new Reply("GET a", 500, "STORAGE_IO"))), "w"));
        fails("no traffic", () -> SstPhase2Oracles.startupRefused(startup("FAILED", 503, "FAILED", List.of()), "w"));
    }

    @Test
    void afterAFailedStartEveryFileMustBeByteIdentical() {
        Map<String, String> before = Map.of("lsm/MANIFEST.json", "m1", "lsm/sst/" + FILE, "s1", "lsm/sst/sst-2.sst", "s2");
        SstPhase2Oracles.filesUntouched(before, new TreeMap<>(before), "w");
        Map<String, String> orphaned = new TreeMap<>(before);
        orphaned.remove("lsm/sst/" + FILE);                                                     // referencirani fajl obrisan kao orphan
        fails("deleted", () -> SstPhase2Oracles.filesUntouched(before, orphaned, "w"));
        Map<String, String> repaired = new TreeMap<>(before);
        repaired.put("lsm/sst/" + FILE, "s1-repaired");
        fails("modified", () -> SstPhase2Oracles.filesUntouched(before, repaired, "w"));
        Map<String, String> rebuilt = new TreeMap<>(before);
        rebuilt.put("lsm/MANIFEST.json.new", "empty");                                           // best-effort/prazan manifest
        fails("created", () -> SstPhase2Oracles.filesUntouched(before, rebuilt, "w"));
    }

    private static Map<String, Object> failedNode(String code, String message, String category, String file, Long offset) {
        return json("{\"lifecycle\":\"FAILED\",\"lastFatalError\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"},\"diagnostics\":{\"category\":\"" + category
                + "\",\"file\":\"" + file + "\",\"offset\":" + offset + "}}");
    }

    @Test
    void theStartupDiagnosticsMustNameTheSameCauseAsTheInspector() {
        Expectation data = expect(Cause.DATA_BLOCK, null, 300, -1, new Block("a", 124, 400));
        Problem inspector = new Problem("CHECKSUM", "data block checksum mismatch", 124L, "sstables[0].file", 1L);
        Map<String, Object> ok = failedNode("SSTABLE_CORRUPT", FILE + ": data block checksum mismatch", "CHECKSUM", FILE, 124L);
        SstPhase2Oracles.startupNamesTheCause(data, ok, inspector, "w");
        fails("lastFatalError.code is MANIFEST_INVALID", () -> SstPhase2Oracles.startupNamesTheCause(data,
                failedNode("MANIFEST_INVALID", FILE + ": data block checksum mismatch", "CHECKSUM", FILE, 124L), inspector, "w"));
        fails("name file", () -> SstPhase2Oracles.startupNamesTheCause(data,
                failedNode("SSTABLE_CORRUPT", "x: data block checksum mismatch", "CHECKSUM", "sst-00000000000000000002.sst", 124L), inspector, "w"));
        fails("category", () -> SstPhase2Oracles.startupNamesTheCause(data,
                failedNode("SSTABLE_CORRUPT", FILE + ": data block checksum mismatch", "FORMAT", FILE, 124L), inspector, "w"));
        fails("offset", () -> SstPhase2Oracles.startupNamesTheCause(data,
                failedNode("SSTABLE_CORRUPT", FILE + ": data block checksum mismatch", "CHECKSUM", FILE, 524L), inspector, "w"));
        fails("disagree on the cause", () -> SstPhase2Oracles.startupNamesTheCause(data,
                failedNode("SSTABLE_CORRUPT", FILE + ": something else", "CHECKSUM", FILE, 124L), inspector, "w"));
        fails("lastFatalError with a code", () -> SstPhase2Oracles.startupNamesTheCause(data, json("{\"lifecycle\":\"FAILED\",\"lastFatalError\":null,\"diagnostics\":{}}"), inspector, "w"));
    }

    @Test
    void aManifestMismatchMustIdentifyExactlyTheChangedField() {
        Expectation mismatch = expect(Cause.MANIFEST_TABLE_MISMATCH, "maxSequence", -1, -1, null);
        Problem inspector = new Problem("MANIFEST_REFERENCE", "contradicts", null, "sstables[0].maxSequence", 1L);
        String good = FILE + " contradicts the manifest: file says T[tableId=1, minSequence=1, maxSequence=526], manifest says T[tableId=1, minSequence=1, maxSequence=525]";
        SstPhase2Oracles.startupNamesTheCause(mismatch, failedNode("MANIFEST_INVALID", good, "MANIFEST_REFERENCE", "MANIFEST.json", null), new Problem("MANIFEST_REFERENCE", "x", null, null, 1L), "w");
        String wrongField = good.replace("minSequence=1, maxSequence=526", "minSequence=2, maxSequence=526");
        fails("[minSequence, maxSequence]", () -> SstPhase2Oracles.startupNamesTheCause(mismatch,
                failedNode("MANIFEST_INVALID", wrongField, "MANIFEST_REFERENCE", "MANIFEST.json", null), inspector, "w"));
        fails("cannot be identified", () -> SstPhase2Oracles.startupNamesTheCause(mismatch,
                failedNode("MANIFEST_INVALID", FILE + " is inconsistent", "MANIFEST_REFERENCE", "MANIFEST.json", null), inspector, "w"));
        assertEquals(Set.of("maxSequence"), SstPhase2Oracles.differingFields(good));
        assertNull(SstPhase2Oracles.differingFields("no brackets"));
    }

    @Test
    void theStartupFailedLogRecordMustAgreeWithTheStatus() {
        Map<String, Object> node = failedNode("SSTABLE_CORRUPT", "m", "CHECKSUM", FILE, 124L);
        String line = "{\"event\":\"startup.failed\",\"errorCode\":\"SSTABLE_CORRUPT\",\"corruptionCategory\":\"CHECKSUM\",\"file\":\"" + FILE + "\"}";
        SstPhase2Oracles.startupLogAgrees("noise\n" + line + "\n", node, "w");
        fails("no startup.failed record", () -> SstPhase2Oracles.startupLogAgrees("{\"event\":\"startup.ready\"}\n", node, "w"));
        fails("errorCode", () -> SstPhase2Oracles.startupLogAgrees(line.replace("SSTABLE_CORRUPT", "MANIFEST_INVALID"), node, "w"));
        fails("file", () -> SstPhase2Oracles.startupLogAgrees(line.replace(FILE, "sst-9.sst"), node, "w"));
    }
}
