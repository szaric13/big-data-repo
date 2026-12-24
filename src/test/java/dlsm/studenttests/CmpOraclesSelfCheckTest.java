package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.CmpOracles.Planted;
import dlsm.studenttests.FlushOracles.ManifestView;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dlsm.studenttests.FakeResponses.raw;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-CMP-001..003 sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati {@link ScenarioFailure}
 * sa imenovanim pravilom, a tačna opažanja moraju proći. Ovo dokazuje oracle, ne engine.
 */
class CmpOraclesSelfCheckTest {

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    private static byte[] v(String s) {
        return s.getBytes();
    }

    /** CMP-001: T1 alpha=A1@1 beta=B1@2 delta=D1@3; T2 alpha=A2@4 gamma=G2@5; T3 beta=B3@6 delta=D3@7 epsilon=E3@8. */
    private static List<Planted> cmp001() {
        return List.of(new Planted("alpha", 1, v("A1")), new Planted("beta", 2, v("B1")), new Planted("delta", 3, v("D1")),
                new Planted("alpha", 4, v("A2")), new Planted("gamma", 5, v("G2")),
                new Planted("beta", 6, v("B3")), new Planted("delta", 7, v("D3")), new Planted("epsilon", 8, v("E3")));
    }

    /** CMP-002: T1 alpha=A1@1 beta=B1@2; T2 DELETE alpha@3, DELETE ghost@4, beta=B2@5. */
    private static List<Planted> cmp002() {
        return List.of(new Planted("alpha", 1, v("A1")), new Planted("beta", 2, v("B1")),
                new Planted("alpha", 3, null), new Planted("ghost", 4, null), new Planted("beta", 5, v("B2")));
    }

    // ---------------- inspektor ----------------

    private record Rec(String key, long sequence, boolean tombstone, long length) {
    }

    private static Map<String, Object> inspected(List<Rec> recs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "VALID");
        m.put("problem", null);
        m.put("header", Map.of("checksum", "OK"));
        long min = recs.stream().mapToLong(Rec::sequence).min().orElse(0);
        long max = recs.stream().mapToLong(Rec::sequence).max().orElse(0);
        Map<String, Object> footer = new LinkedHashMap<>();
        footer.put("checksum", "OK");
        footer.put("entryCount", (long) recs.size());
        footer.put("blockCount", 1L);
        footer.put("minKey", recs.get(0).key());
        footer.put("maxKey", recs.get(recs.size() - 1).key());
        footer.put("minSequence", min);
        footer.put("maxSequence", max);
        m.put("footer", footer);
        m.put("checksums", Map.of("header", "OK", "footer", "OK", "index", "OK", "bloom", "OK"));
        m.put("bloom", Map.of("entryCount", (long) recs.size()));
        m.put("regions", Map.of("data", Map.of("offset", 24L, "length", 500L)));
        m.put("index", List.of(Map.of("firstKey", recs.get(0).key(), "offset", 24L, "length", 500L)));
        List<Object> records = new ArrayList<>();
        for (Rec r : recs) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("key", r.key());
            o.put("sequence", r.sequence());
            o.put("kind", r.tombstone() ? "DELETE" : "PUT");
            o.put("valueLength", r.length());
            o.put("tombstone", r.tombstone());
            records.add(o);
        }
        m.put("records", records);
        return m;
    }

    private static List<Rec> good001() {
        return List.of(new Rec("alpha", 4, false, 2), new Rec("beta", 6, false, 2), new Rec("delta", 7, false, 2),
                new Rec("epsilon", 8, false, 2), new Rec("gamma", 5, false, 2));
    }

    private static List<Rec> good002() {
        return List.of(new Rec("alpha", 3, true, 0), new Rec("beta", 5, false, 2), new Rec("ghost", 4, true, 0));
    }

    private static List<Rec> with(List<Rec> recs, int index, Rec replacement) {
        List<Rec> out = new ArrayList<>(recs);
        out.set(index, replacement);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> edited(Map<String, Object> base, String path, Object value) {
        Map<String, Object> copy = (Map<String, Object>) Json.parse(dlsm.engine.JsonWriter.write(base));
        String[] p = path.split("\\.");
        Map<String, Object> cur = copy;
        for (int i = 0; i < p.length - 1; i++) {
            cur = (Map<String, Object>) cur.get(p[i]);
        }
        cur.put(p[p.length - 1], value);
        return copy;
    }

    @Test
    void theOutputMustHoldOneOrderedRecordPerKeyWithTheHighestSequence() {
        CmpOracles.outputTable(inspected(good001()), cmp001(), "w");
        fails("STALE version", () -> CmpOracles.outputTable(inspected(with(good001(), 0, new Rec("alpha", 1, false, 2))), cmp001(), "w"));
        fails("STALE version", () -> CmpOracles.outputTable(inspected(with(good001(), 1, new Rec("beta", 2, false, 2))), cmp001(), "w"));
        List<Rec> twice = new ArrayList<>(good001());
        twice.add(1, new Rec("alpha", 1, false, 2));
        fails("stored more than once", () -> CmpOracles.outputTable(inspected(twice), cmp001(), "w"));
        List<Rec> unordered = new ArrayList<>(good001());
        unordered.add(unordered.remove(0));
        fails("not strictly ascending", () -> CmpOracles.outputTable(inspected(unordered), cmp001(), "w"));
        List<Rec> missing = new ArrayList<>(good001());
        missing.remove(4);
        fails("missing [gamma]", () -> CmpOracles.outputTable(inspected(missing), cmp001(), "w"));
        fails("value of 3 bytes, expected 2", () -> CmpOracles.outputTable(inspected(with(good001(), 3, new Rec("epsilon", 8, false, 3))), cmp001(), "w"));
        fails("value of 1 bytes, expected 2", () -> CmpOracles.outputTable(inspected(with(good001(), 3, new Rec("epsilon", 8, false, 1))), cmp001(), "w"));
    }

    @Test
    void comparingByTableIdInsteadOfSequenceIsRejectedWhenTheTablesAreNotInSequenceOrder() {
        // tabela sa većim ID-jem nosi STARIJU verziju (npr. izlaz ranijeg compaction-a): pobednik po ID-ju bi dao A1, a po rednom broju A2
        List<Planted> v = List.of(new Planted("alpha", 9, v("A2")), new Planted("alpha", 3, v("A1")));
        CmpOracles.outputTable(inspected(List.of(new Rec("alpha", 9, false, 2))), v, "w");
        fails("STALE version", () -> CmpOracles.outputTable(inspected(List.of(new Rec("alpha", 3, false, 2))), v, "w"));
    }

    @Test
    void tombstonesMustBeKeptAndMustNotBeEmptyPuts() {
        CmpOracles.outputTable(inspected(good002()), cmp002(), "w");
        List<Rec> dropped = new ArrayList<>(good002());
        dropped.remove(0);
        fails("missing [alpha]", () -> CmpOracles.outputTable(inspected(dropped), cmp002(), "w"));
        fails("dropped TOMBSTONE", () -> CmpOracles.outputTable(inspected(dropped), cmp002(), "w"));
        fails("not an empty PUT", () -> CmpOracles.outputTable(inspected(with(good002(), 0, new Rec("alpha", 3, false, 0))), cmp002(), "w"));
        fails("STALE", () -> CmpOracles.outputTable(inspected(with(good002(), 0, new Rec("alpha", 1, false, 2))), cmp002(), "w"));
        fails("STALE", () -> CmpOracles.outputTable(inspected(with(good002(), 2, new Rec("ghost", 2, true, 0))), cmp002(), "w"));
        fails("has kind", () -> {
            Map<String, Object> m = inspected(good002());
            @SuppressWarnings("unchecked") Map<String, Object> rec = (Map<String, Object>) ((List<Object>) m.get("records")).get(0);
            rec.put("kind", "PUT");
            CmpOracles.outputTable(m, cmp002(), "w");
        });
    }

    @Test
    void theStructureOfTheOutputMustAgreeWithItsRecords() {
        Map<String, Object> ok = inspected(good001());
        CmpOracles.outputTable(ok, cmp001(), "w");
        fails("expected VALID", () -> CmpOracles.outputTable(edited(ok, "status", "CORRUPT"), cmp001(), "w"));
        fails("footer counts", () -> CmpOracles.outputTable(edited(ok, "footer.entryCount", 6L), cmp001(), "w"));
        fails("covers sequences", () -> CmpOracles.outputTable(edited(ok, "footer.minSequence", 1L), cmp001(), "w"));
        fails("Bloom filter was built for", () -> CmpOracles.outputTable(edited(ok, "bloom.entryCount", 4L), cmp001(), "w"));
        fails("checksum is", () -> CmpOracles.outputTable(edited(ok, "checksums.bloom", "MISMATCH"), cmp001(), "w"));
        fails("header/footer checksums", () -> CmpOracles.outputTable(edited(ok, "footer.checksum", "MISMATCH"), cmp001(), "w"));
        fails("first index entry", () -> CmpOracles.outputTable(edited(ok, "index", List.of(Map.of("firstKey", "beta", "offset", 24L, "length", 500L))), cmp001(), "w"));
        fails("contiguous offset", () -> CmpOracles.outputTable(edited(ok, "index", List.of(Map.of("firstKey", "alpha", "offset", 30L, "length", 500L))), cmp001(), "w"));
    }

    @Test
    void aTombstoneKeyLeftOutOfTheBloomFilterIsRejected() {
        Set<String> keys = Set.of("alpha", "beta", "ghost");
        CmpOracles.bloomHoldsEveryKey(Map.of("alpha", true, "beta", true, "ghost", true), keys, Set.of("alpha", "ghost"), "w");
        fails("TOMBSTONE key was left out", () -> CmpOracles.bloomHoldsEveryKey(Map.of("alpha", true, "beta", true, "ghost", false), keys, Set.of("alpha", "ghost"), "w"));
        fails("definitely absent", () -> CmpOracles.bloomHoldsEveryKey(Map.of("alpha", true, "beta", false, "ghost", true), keys, Set.of("alpha", "ghost"), "w"));
        fails("was not asked", () -> CmpOracles.bloomHoldsEveryKey(Map.of("alpha", true, "beta", true), keys, Set.of("alpha", "ghost"), "w"));
    }

    // ---------------- odgovor, manifest, brojači ----------------

    private static KvClient.Response compaction(String result, String inputs, Object output, long generation) {
        return raw(200, "{\"status\":\"OK\",\"result\":\"" + result + "\",\"inputTableIds\":" + inputs + ",\"outputTableId\":" + output
                + ",\"manifestGeneration\":" + generation + "}");
    }

    private static final ManifestView BEFORE = new ManifestView(3, 4, 8, List.of(1L, 2L, 3L));

    @Test
    void theResponseMustNameEveryInputOnceAndOneNewOutputAndOneAtomicPublication() {
        Set<Long> inputs = Set.of(1L, 2L, 3L);
        assertEquals(4L, CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,3]", 4, 4), inputs, BEFORE, "w"));
        fails("expected 200 PUBLISHED", () -> CmpOracles.publishedResponse(compaction("NO_OP", "[]", "null", 3), inputs, BEFORE, "w"));
        fails("expected exactly the published tables", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2]", 4, 4), inputs, BEFORE, "w"));
        fails("names an input table twice", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,2,3]", 4, 4), inputs, BEFORE, "w"));
        fails("no single output", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,3]", "null", 4), inputs, BEFORE, "w"));
        fails("is not new", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,3]", 2, 4), inputs, BEFORE, "w"));
        fails("is not new", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,3]", 3, 4), inputs, BEFORE, "w"));
        fails("exactly one atomic publication", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,3]", 4, 5), inputs, BEFORE, "w"));
        fails("exactly one atomic publication", () -> CmpOracles.publishedResponse(compaction("PUBLISHED", "[1,2,3]", 4, 3), inputs, BEFORE, "w"));
    }

    @Test
    void theManifestAfterMustReplaceExactlyTheInputsAndKeepTheHighWaterMark() {
        Set<Long> inputs = Set.of(1L, 2L, 3L);
        CmpOracles.manifestAfter(BEFORE, new ManifestView(4, 5, 8, List.of(4L)), inputs, 4, "w");
        fails("HYBRID", () -> CmpOracles.manifestAfter(BEFORE, new ManifestView(4, 5, 8, List.of(1L, 2L, 3L, 4L)), inputs, 4, "w"));
        fails("HYBRID", () -> CmpOracles.manifestAfter(BEFORE, new ManifestView(4, 5, 8, List.of(1L, 4L)), inputs, 4, "w"));
        fails("expected exactly [4]", () -> CmpOracles.manifestAfter(BEFORE, new ManifestView(4, 5, 8, List.of()), inputs, 4, "w"));
        fails("high-water", () -> CmpOracles.manifestAfter(BEFORE, new ManifestView(4, 5, 9, List.of(4L)), inputs, 4, "w"));
        fails("high-water", () -> CmpOracles.manifestAfter(BEFORE, new ManifestView(4, 5, 0, List.of(4L)), inputs, 4, "w"));
        fails("did not advance", () -> CmpOracles.manifestAfter(BEFORE, new ManifestView(3, 5, 8, List.of(4L)), inputs, 4, "w"));
        // nepovezana tabela se mora sačuvati
        ManifestView withOther = new ManifestView(3, 6, 8, List.of(1L, 2L, 5L));
        CmpOracles.manifestAfter(withOther, new ManifestView(4, 7, 8, List.of(5L, 6L)), Set.of(1L, 2L), 6, "w");
        fails("expected exactly [5, 6]", () -> CmpOracles.manifestAfter(withOther, new ManifestView(4, 7, 8, List.of(6L)), Set.of(1L, 2L), 6, "w"));
    }

    @Test
    void theCountersMustGrowByExactlyOneAndNoFlushMayRun() {
        CmpOracles.counters(1, 1, 0, 0, "w");
        fails("compactionAttempts", () -> CmpOracles.counters(0, 1, 0, 0, "w"));
        fails("compactionAttempts", () -> CmpOracles.counters(2, 1, 0, 0, "w"));
        fails("compactionPublications", () -> CmpOracles.counters(1, 0, 0, 0, "w"));
        fails("compactionPublications", () -> CmpOracles.counters(1, 2, 0, 0, "w"));
        fails("flush counters", () -> CmpOracles.counters(1, 1, 1, 0, "w"));
    }

    @Test
    void aNoOpCompactionNamesNoInputAndNoOutput() {
        CmpOracles.noOpResponse(compaction("NO_OP", "[]", "null", 4), "w");
        fails("must be 200 NO_OP", () -> CmpOracles.noOpResponse(compaction("PUBLISHED", "[]", 5, 5), "w"));
        fails("no input and no output", () -> CmpOracles.noOpResponse(compaction("NO_OP", "[4]", "null", 4), "w"));
    }

    @Test
    void theMemTablesMustBeEmpty() {
        Map<String, Object> ok = new LinkedHashMap<>();
        ok.put("activeMemtable", Map.of("entryCount", 0L));
        ok.put("immutableMemtable", null);
        CmpOracles.memtablesEmpty(ok, "w");
        fails("active MemTable holds", () -> CmpOracles.memtablesEmpty(edited(ok, "activeMemtable.entryCount", 1L), "w"));
        fails("immutable MemTable exists", () -> CmpOracles.memtablesEmpty(edited(ok, "immutableMemtable", Map.of("generation", 1L)), "w"));
    }

    // ---------------- fajlovi ----------------

    @Test
    void afterThePublicationOnlyConsumedInputsMayLingerBesideTheManifest() {
        ManifestView after = new ManifestView(4, 5, 8, List.of(4L));
        Set<Long> inputs = Set.of(1L, 2L, 3L);
        assertEquals(Set.of(), CmpOracles.filesAfterPublication(after, inputs, Set.of("sst-00000000000000000004.sst"), Set.of(), "w"));
        assertEquals(Set.of("sst-00000000000000000001.sst"), CmpOracles.filesAfterPublication(after, inputs,
                Set.of("sst-00000000000000000001.sst", "sst-00000000000000000004.sst"), Set.of(), "w"));
        fails("missing on disk", () -> CmpOracles.filesAfterPublication(after, inputs, Set.of("sst-00000000000000000001.sst"), Set.of(), "w"));
        fails("not consumed inputs", () -> CmpOracles.filesAfterPublication(after, inputs,
                Set.of("sst-00000000000000000004.sst", "sst-00000000000000000009.sst"), Set.of(), "w"));
        fails("temporary directory", () -> CmpOracles.filesAfterPublication(after, inputs, Set.of("sst-00000000000000000004.sst"),
                Set.of("sst-00000000000000000005.tmp"), "w"));
    }

    // ---------------- CMP-003 ----------------

    private static final ManifestView M = new ManifestView(2, 3, 6, List.of(1L, 2L));
    private static final Set<String> INPUTS = Set.of("sst-00000000000000000001.sst", "sst-00000000000000000002.sst");
    private static final Set<String> WITH_ORPHAN = Set.of("sst-00000000000000000001.sst", "sst-00000000000000000002.sst", "sst-00000000000000000003.sst");

    @Test
    void afterTheCrashTheManifestIsTheOldOneEveryInputIsKeptAndTheFinalizedOutputIsUnreferenced() {
        CmpOracles.crashedBeforeManifest(M, M, WITH_ORPHAN, Set.of(), 3, "w");
        fails("generation", () -> CmpOracles.crashedBeforeManifest(M, new ManifestView(3, 4, 6, List.of(3L)), WITH_ORPHAN, Set.of(), 3, "w"));
        fails("expected exactly [1, 2]", () -> CmpOracles.crashedBeforeManifest(M, new ManifestView(2, 4, 6, List.of(1L, 2L, 3L)), WITH_ORPHAN, Set.of(), 3, "w"));
        fails("expected exactly all inputs", () -> CmpOracles.crashedBeforeManifest(M, M, Set.of("sst-00000000000000000002.sst", "sst-00000000000000000003.sst"), Set.of(), 3, "w"));
        fails("expected exactly all inputs", () -> CmpOracles.crashedBeforeManifest(M, M, INPUTS, Set.of(), 3, "w"));
        fails("temporary directory is not empty", () -> CmpOracles.crashedBeforeManifest(M, M, WITH_ORPHAN, Set.of("sst-00000000000000000003.tmp"), 3, "w"));
    }

    private static Map<String, Object> stats(long publications, long orphans) {
        return Map.of("stats", Map.of("compactionPublications", publications, "orphanFilesRemoved", orphans));
    }

    @Test
    void recoveryKeepsTheOldManifestRemovesTheOrphanAndClaimsNoPublication() {
        CmpOracles.recoveredAfterCrash(M, M, INPUTS, Set.of(), 3, stats(0, 1), "w");
        fails("expected exactly [1, 2]", () -> CmpOracles.recoveredAfterCrash(M, new ManifestView(2, 4, 6, List.of(1L, 2L, 3L)), WITH_ORPHAN, Set.of(), 3, stats(0, 0), "w"));
        fails("generation", () -> CmpOracles.recoveredAfterCrash(M, new ManifestView(3, 4, 6, List.of(3L)), Set.of("sst-00000000000000000003.sst"), Set.of(), 3, stats(1, 2), "w"));
        fails("expected exactly the files of M", () -> CmpOracles.recoveredAfterCrash(M, M, WITH_ORPHAN, Set.of(), 3, stats(0, 1), "w"));
        fails("expected exactly the files of M", () -> CmpOracles.recoveredAfterCrash(M, M, Set.of("sst-00000000000000000002.sst"), Set.of(), 3, stats(0, 1), "w"));
        fails("compactionPublications is 1", () -> CmpOracles.recoveredAfterCrash(M, M, INPUTS, Set.of(), 3, stats(1, 1), "w"));
        fails("orphanFilesRemoved is 0", () -> CmpOracles.recoveredAfterCrash(M, M, INPUTS, Set.of(), 3, stats(0, 0), "w"));
        fails("temporary files remain", () -> CmpOracles.recoveredAfterCrash(M, M, INPUTS, Set.of("x.tmp"), 3, stats(0, 1), "w"));
    }

    @Test
    void theRetryMustUseANewIdAboveTheAbandonedOne() {
        CmpOracles.retryAfterRecovery(3, 4, "w");
        fails("reuses or undercuts", () -> CmpOracles.retryAfterRecovery(3, 3, "w"));
        fails("reuses or undercuts", () -> CmpOracles.retryAfterRecovery(3, 2, "w"));
    }

    @Test
    void theCrashMustBeProvenToHappenAtTheNamedHookForTheReservedOutput() {
        String hook = "compaction.after-output-finalize.before-manifest";
        String log = "{\"event\":\"node.lifecycle\"}\n{\"event\":\"failpoint.triggered\",\"failpoint\":\"" + hook + "\",\"outputTableId\":3}\n";
        CmpOracles.hookReached(log, hook, 3);
        fails("not proven", () -> CmpOracles.hookReached(log, hook, 4));
        fails("not proven", () -> CmpOracles.hookReached(log, "compaction.after-selection.before-output", 3));
        fails("not proven", () -> CmpOracles.hookReached("plain text\n", hook, 3));
    }

    @Test
    void theWinnerIsTheHighestSequenceAndTheLiveStateIsDerivedFromIt() {
        var w = CmpOracles.winners(cmp001());
        assertEquals(4, w.get("alpha").sequence());
        assertEquals(6, w.get("beta").sequence());
        ReferenceModel live = CmpOracles.liveModel(CmpOracles.winners(cmp002()));
        assertEquals(1, live.size());
        assertArrayEquals(v("B2"), live.get("beta"));
        assertNull(live.get("alpha"));
        assertNull(live.get("ghost"));
        assertThrows(ScenarioFailure.class, () -> CmpOracles.winners(List.of(new Planted("a", 1, v("x")), new Planted("b", 1, v("y")))));
    }
}
