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
import java.util.TreeMap;

import static dlsm.studenttests.FakeResponses.raw;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-CMP-004 i CP1-CMP-005 ({@link CmpPhase2Oracles}) sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati
 * {@link ScenarioFailure} sa imenovanim pravilom, a tačna opažanja moraju proći. Ovo dokazuje oracle, ne engine.
 */
class CmpPhase2OraclesSelfCheckTest {

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    private static byte[] v(String s) {
        return s.getBytes();
    }

    private static ManifestView mv(long generation, long next, long hw, Long... ids) {
        return new ManifestView(generation, next, hw, List.of(ids));
    }

    private static Map<String, Object> status(long compactionPublications, Long... liveIds) {
        Map<String, Object> st = new LinkedHashMap<>();
        List<Object> tables = new ArrayList<>();
        for (long id : liveIds) {
            tables.add(new LinkedHashMap<>(Map.of("tableId", id, "minSequence", 1L, "maxSequence", 2L)));
        }
        st.put("sstables", tables);
        st.put("stats", new LinkedHashMap<>(Map.of("compactionPublications", compactionPublications, "orphanFilesRemoved", 0L)));
        return st;
    }

    private static Map<String, Object> tableRow(long id, long maxSequence) {
        return new LinkedHashMap<>(Map.of("tableId", id, "minSequence", 1L, "maxSequence", maxSequence));
    }

    private static Set<String> files(long... ids) {
        List<Long> l = new ArrayList<>();
        for (long id : ids) {
            l.add(id);
        }
        return VolumeFiles.sstNames(l);
    }

    // ================================================================================================================
    // CMP-004
    // ================================================================================================================

    @Test
    void afterTheCrashTheManifestMustBeTheNewOneWithTheOutputAndNoSelectedInput() {
        ManifestView old = mv(2, 3, 6, 1L, 2L);
        Set<Long> inputs = Set.of(1L, 2L);
        ManifestView good = mv(3, 4, 6, 3L);
        CmpPhase2Oracles.crashedAfterManifest(old, good, inputs, 3, files(1, 2, 3), Set.of(), "w");
        fails("HYBRID", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(3, 4, 6, 1L, 2L, 3L), inputs, 3, files(1, 2, 3), Set.of(), "w"));
        fails("still references the selected inputs", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(2, 3, 6, 1L, 2L), inputs, 3, files(1, 2, 3), Set.of(), "w"));
        fails("still references the selected inputs", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(3, 4, 6, 1L, 3L), inputs, 3, files(1, 2, 3), Set.of(), "w"));
        fails("expected exactly", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(3, 4, 6, 4L), inputs, 3, files(1, 2, 4), Set.of(), "w"));
        fails("flushedThroughSequence", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(3, 4, 5, 3L), inputs, 3, files(1, 2, 3), Set.of(), "w"));
        fails("flushedThroughSequence", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(3, 4, 7, 3L), inputs, 3, files(1, 2, 3), Set.of(), "w"));
        fails("one publication", () -> CmpPhase2Oracles.crashedAfterManifest(old, mv(4, 4, 6, 3L), inputs, 3, files(1, 2, 3), Set.of(), "w"));
        fails("output is missing on disk", () -> CmpPhase2Oracles.crashedAfterManifest(old, good, inputs, 3, files(1, 2), Set.of(), "w"));
        fails("ALL selected inputs", () -> CmpPhase2Oracles.crashedAfterManifest(old, good, inputs, 3, files(2, 3), Set.of(), "w"));
        fails("ALL selected inputs", () -> CmpPhase2Oracles.crashedAfterManifest(old, good, inputs, 3, files(1, 2, 3, 9), Set.of(), "w"));
        fails("temporary directory", () -> CmpPhase2Oracles.crashedAfterManifest(old, good, inputs, 3, files(1, 2, 3), Set.of("x.tmp"), "w"));
    }

    @Test
    void anOldInputMustNeverComeBackIntoTheLiveSetNotByTheManifestNorByListingTheDirectory() {
        Set<Long> inputs = Set.of(1L, 2L);
        ManifestView mNew = mv(3, 4, 6, 3L);
        CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(3, 4, 6, 3L), inputs, status(0, 3L), "w");
        // stari skup izabran posle potpuno objavljenog manifesta
        fails("consumed inputs", () -> CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(2, 3, 6, 1L, 2L), inputs, status(0, 1L, 2L), "w"));
        // oba skupa su živa (hibrid)
        fails("consumed inputs", () -> CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(3, 4, 6, 1L, 2L, 3L), inputs, status(0, 1L, 2L, 3L), "w"));
        // manifest je ispravan, ali status nabraja stare ulaze (vraćeni nabrajanjem direktorijuma)
        fails("lists the consumed inputs", () -> CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(3, 4, 6, 3L), inputs, status(0, 1L, 3L), "w"));
        fails("lists the consumed inputs", () -> CmpPhase2Oracles.liveSetExcludesInputs(mNew, status(0, 2L, 3L), inputs, "w"));
        // manifest je nov, ali je high-water pomeren ili je izlaz izgubljen
        fails("flushedThroughSequence", () -> CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(3, 4, 0, 3L), inputs, status(0, 3L), "w"));
        fails("references tables", () -> CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(3, 4, 6, 4L), inputs, status(0, 4L), "w"));
        // restartovani proces ne sme da tvrdi objavljivanje prekinutog compaction-a
        fails("must not claim a publication", () -> CmpPhase2Oracles.recoveredWithNewManifest(mNew, mv(3, 4, 6, 3L), inputs, status(1, 3L), "w"));
    }

    @Test
    void theCleanupMustLeaveExactlyTheFilesOfTheManifestAndCountTheRemovedOrphans() {
        ManifestView m = mv(3, 4, 6, 3L);
        CmpPhase2Oracles.cleanedUp(m, files(3), Set.of(), "w");
        fails("expected exactly the files of the manifest", () -> CmpPhase2Oracles.cleanedUp(m, files(1, 3), Set.of(), "w"));
        fails("expected exactly the files of the manifest", () -> CmpPhase2Oracles.cleanedUp(m, Set.of(), Set.of(), "w"));
        fails("temporary files", () -> CmpPhase2Oracles.cleanedUp(m, files(3), Set.of("a.tmp"), "w"));
        Map<String, Object> st = status(0, 3L);
        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) st.get("stats");
        stats.put("orphanFilesRemoved", 2L);
        CmpPhase2Oracles.orphansRemoved(st, 2, "w");
        fails("orphanFilesRemoved is 2, expected 0", () -> CmpPhase2Oracles.orphansRemoved(st, 0, "w"));
        fails("orphanFilesRemoved is 2, expected 3", () -> CmpPhase2Oracles.orphansRemoved(st, 3, "w"));
    }

    // ================================================================================================================
    // CMP-005: fikstura i izabrani ulazi
    // ================================================================================================================

    @Test
    void theFixtureMustPutTheHighestSequencesIntoTheLowestTableIdOtherwiseTheIdComparisonIsNotDetectable() {
        // razilaze se: najniži ID nosi najviše redne brojeve
        CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(1, 9), tableRow(2, 6), tableRow(3, 3)), "w");
        CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(1, 6), tableRow(2, 3)), "w");
        // poklapaju se (tabele nastale redom): ne razlikuje poređenje po ID-ju
        fails("agrees with the sequence order", () -> CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(1, 3), tableRow(2, 6), tableRow(3, 9)), "w"));
        fails("agrees with the sequence order", () -> CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(1, 3), tableRow(2, 6)), "w"));
        // delimično razilaženje bez najviših rednih brojeva u najnižem ID-ju nije dovoljno
        fails("agrees with the sequence order", () -> CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(1, 3), tableRow(2, 9), tableRow(3, 6)), "w"));
        fails("at least two tables", () -> CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(1, 3)), "w"));
        fails("ascending ID", () -> CmpPhase2Oracles.fixtureDiverges(List.of(tableRow(2, 9), tableRow(1, 3)), "w"));
    }

    private static Map<String, Object> pausedStatus(String operation, Long... inputs) {
        Map<String, Object> mt = new LinkedHashMap<>();
        mt.put("operation", operation);
        mt.put("phase", "WRITE_OUTPUT");
        mt.put("inputTableIds", new ArrayList<Object>(List.of(inputs)));
        return new LinkedHashMap<>(Map.of("maintenance", mt));
    }

    @Test
    void thePausedCompactionMustHaveSelectedExactlyEveryPublishedTable() {
        assertEquals(Set.of(1L, 2L, 3L), CmpPhase2Oracles.pausedSelection(pausedStatus("COMPACTION", 3L, 1L, 2L), Set.of(1L, 2L, 3L), "w"));
        fails("expected COMPACTION", () -> CmpPhase2Oracles.pausedSelection(pausedStatus("FLUSH", 1L, 2L), Set.of(1L, 2L), "w"));
        fails("selected [1, 2]", () -> CmpPhase2Oracles.pausedSelection(pausedStatus("COMPACTION", 1L, 2L), Set.of(1L, 2L, 3L), "w"));
        fails("selected [1, 2, 3, 4]", () -> CmpPhase2Oracles.pausedSelection(pausedStatus("COMPACTION", 1L, 2L, 3L, 4L), Set.of(1L, 2L, 3L), "w"));
    }

    // ================================================================================================================
    // CMP-005: odgovori
    // ================================================================================================================

    private static KvClient.Response flushJson(int status, String result, String ids, long target, long generation, long through) {
        return raw(status, "{\"protocolVersion\":1,\"status\":\"OK\",\"operation\":\"FLUSH\",\"result\":\"" + result + "\",\"targetSequence\":" + target
                + ",\"publishedTableIds\":" + ids + ",\"manifestGeneration\":" + generation + ",\"flushedThroughSequence\":" + through + "}");
    }

    private static KvClient.Response conflict() {
        return raw(409, "{\"status\":\"ERROR\",\"code\":\"MAINTENANCE_CONFLICT\",\"message\":\"x\",\"requestId\":\"r\",\"retryable\":true}");
    }

    @Test
    void theFlushMayBeBlockedPublishWhilePausedOrBeRefusedAndRetriedButNeverLoseTheNewcomer() {
        KvClient.Response ok = flushJson(200, "PUBLISHED", "[5]", 10, 5, 10);
        assertEquals(CmpPhase2Oracles.FlushOutcome.BLOCKED_UNTIL_RELEASE, CmpPhase2Oracles.classifyFlush(ok, null, false, 10, "w"));
        assertEquals(CmpPhase2Oracles.FlushOutcome.PUBLISHED_WHILE_PAUSED, CmpPhase2Oracles.classifyFlush(ok, null, true, 10, "w"));
        assertEquals(CmpPhase2Oracles.FlushOutcome.CONFLICT_THEN_RETRY, CmpPhase2Oracles.classifyFlush(conflict(), ok, false, 10, "w"));
        fails("never retried", () -> CmpPhase2Oracles.classifyFlush(conflict(), null, false, 10, "w"));
        fails("expected 200 PUBLISHED", () -> CmpPhase2Oracles.classifyFlush(conflict(), conflict(), false, 10, "w"));
        fails("NO_OP means the newcomer was lost", () -> CmpPhase2Oracles.classifyFlush(flushJson(200, "NO_OP", "[]", 10, 5, 10), null, false, 10, "w"));
        fails("NO_OP means the newcomer was lost", () -> CmpPhase2Oracles.classifyFlush(conflict(), flushJson(200, "NO_OP", "[]", 10, 5, 10), false, 10, "w"));
        fails("expected MAINTENANCE_CONFLICT", () -> CmpPhase2Oracles.classifyFlush(raw(409, "{\"status\":\"ERROR\",\"code\":\"NODE_NOT_READY\",\"message\":\"x\"}"), ok, false, 10, "w"));
        fails("HTTP 503", () -> CmpPhase2Oracles.classifyFlush(raw(503, "{\"status\":\"ERROR\",\"code\":\"NODE_NOT_READY\",\"message\":\"x\"}"), null, false, 10, "w"));
        fails("exactly one table", () -> CmpPhase2Oracles.classifyFlush(flushJson(200, "PUBLISHED", "[5,6]", 10, 5, 10), null, false, 10, "w"));
        fails("exactly one table", () -> CmpPhase2Oracles.classifyFlush(flushJson(200, "PUBLISHED", "[]", 10, 5, 10), null, false, 10, "w"));
        fails("newcomer's sequence 10", () -> CmpPhase2Oracles.classifyFlush(flushJson(200, "PUBLISHED", "[5]", 9, 5, 10), null, false, 10, "w"));
        fails("does not cover the newcomer", () -> CmpPhase2Oracles.classifyFlush(flushJson(200, "PUBLISHED", "[5]", 10, 5, 9), null, false, 10, "w"));
    }

    private static KvClient.Response compactionJson(String result, String inputs, String output, long generation) {
        return raw(200, "{\"protocolVersion\":1,\"status\":\"OK\",\"operation\":\"COMPACTION\",\"result\":\"" + result + "\",\"inputTableIds\":" + inputs
                + ",\"outputTableId\":" + output + ",\"manifestGeneration\":" + generation + ",\"flushedThroughSequence\":9}");
    }

    @Test
    void theCompactionMustReplaceExactlyTheSelectedSetAndPublishInOneOfTheTwoAllowedOrders() {
        ManifestView before = mv(3, 4, 9, 1L, 2L, 3L);
        Set<Long> selected = Set.of(1L, 2L, 3L);
        assertEquals(4, CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2,3]", "4", 4), selected, before, "w"));
        assertEquals(4, CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[3,1,2]", "4", 5), selected, before, "w"));
        fails("generation 6", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2,3]", "4", 6), selected, before, "w"));
        fails("generation 3", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2,3]", "4", 3), selected, before, "w"));
        fails("expected exactly the selected set", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2]", "4", 4), selected, before, "w"));
        fails("expected exactly the selected set", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2,3,5]", "4", 4), selected, before, "w"));
        fails("expected exactly the selected set", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,1,2,3]", "4", 4), selected, before, "w"));
        fails("not a new one", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2,3]", "3", 4), selected, before, "w"));
        fails("not a new one", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("PUBLISHED", "[1,2,3]", "null", 4), selected, before, "w"));
        fails("expected 200 PUBLISHED", () -> CmpPhase2Oracles.compactionResponseInRace(compactionJson("NO_OP", "[]", "null", 3), selected, before, "w"));
        fails("expected 200 PUBLISHED", () -> CmpPhase2Oracles.compactionResponseInRace(conflict(), selected, before, "w"));
    }

    // ================================================================================================================
    // CMP-005: konačni manifest
    // ================================================================================================================

    private static final ManifestView BEFORE = mv(3, 4, 9, 1L, 2L, 3L);
    private static final Set<Long> SELECTED = Set.of(1L, 2L, 3L);

    @Test
    void theFinalManifestMustHoldTheCompactionOutputAndTheFlushTableAndNoSelectedInput() {
        // serijalizovano: compaction pa flush
        CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 4L, 5L), "w");
        // preklopljeno: flush objavljuje prvi sa nižim ID-jem od izlaza; redosled ID-jeva ne sme da smeta
        CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 5, List.of(4L), 10, mv(5, 6, 10, 4L, 5L), "w");
    }

    @Test
    void aHybridManifestWithInputsAndOutputBothLiveIsRejected() {
        fails("HYBRID", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 1L, 2L, 3L, 4L, 5L), "w"));
        fails("HYBRID", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 2L, 4L, 5L), "w"));
    }

    @Test
    void aCompactionThatPublishesAStaleManifestWithoutTheFlushTableIsRejected() {
        fails("missing from the final manifest", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 4L), "w"));
        // zastareo manifest vraća i high-water unazad
        fails("went backwards", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 9, 4L, 5L), "w"));
    }

    @Test
    void aFlushThatReintroducesTheSelectedInputsIsRejected() {
        fails("re-introduced them", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 1L, 2L, 3L, 5L), "w"));
        fails("re-introduced them", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 3L, 5L), "w"));
        fails("is missing from the final manifest", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 6, 10, 5L, 7L), "w"));
    }

    @Test
    void aTableOutsideTheSelectedSetMayNotBeReplacedAndNoExtraTableMayAppear() {
        ManifestView before = mv(4, 5, 9, 1L, 2L, 3L, 4L);          // tabela 4 je objavljena, ali je compaction NIJE izabrao
        Set<Long> selected = Set.of(1L, 2L, 3L);
        CmpPhase2Oracles.raceManifest(before, selected, 5, List.of(4L, 6L), 10, mv(6, 7, 10, 4L, 5L, 6L), "w");
        fails("missing from the final manifest", () -> CmpPhase2Oracles.raceManifest(before, selected, 5, List.of(4L, 6L), 10, mv(6, 7, 10, 5L, 6L), "w"));
        fails("extra table", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 8, 10, 4L, 5L, 7L), "w"));
    }

    @Test
    void eachOperationMustPublishOnceAndTheGenerationAndAllocatorMustBeConsistent() {
        fails("expected 5", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(4, 6, 10, 4L, 5L), "w"));
        fails("expected 5", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(6, 6, 10, 4L, 5L), "w"));
        fails("nextTableId", () -> CmpPhase2Oracles.raceManifest(BEFORE, SELECTED, 4, List.of(5L), 10, mv(5, 5, 10, 4L, 5L), "w"));
        CmpPhase2Oracles.raceCounters(1, 1, "w");
        fails("compactionPublications grew by 2", () -> CmpPhase2Oracles.raceCounters(2, 1, "w"));
        fails("compactionPublications grew by 0", () -> CmpPhase2Oracles.raceCounters(0, 1, "w"));
        fails("flushPublications grew by 2", () -> CmpPhase2Oracles.raceCounters(1, 2, "w"));
        fails("flushPublications grew by 0", () -> CmpPhase2Oracles.raceCounters(1, 0, "w"));
    }

    // ================================================================================================================
    // CMP-005: newcomer tačno jednom
    // ================================================================================================================

    private static Map<Long, TreeMap<String, SstOracles.Physical>> tables(Object... spec) {
        Map<Long, TreeMap<String, SstOracles.Physical>> out = new LinkedHashMap<>();
        for (int i = 0; i < spec.length; i += 2) {
            @SuppressWarnings("unchecked")
            TreeMap<String, SstOracles.Physical> recs = (TreeMap<String, SstOracles.Physical>) spec[i + 1];
            out.put((Long) spec[i], recs);
        }
        return out;
    }

    private static TreeMap<String, SstOracles.Physical> recs(Object... spec) {
        TreeMap<String, SstOracles.Physical> m = new TreeMap<>();
        for (int i = 0; i < spec.length; i += 2) {
            m.put((String) spec[i], (SstOracles.Physical) spec[i + 1]);
        }
        return m;
    }

    @Test
    void theNewcomerMustBeStoredExactlyOnceInTheFlushTable() {
        SstOracles.Physical put = new SstOracles.Physical(10, false, 12);
        TreeMap<String, SstOracles.Physical> output = recs("alpha", new SstOracles.Physical(7, true, 0));
        Set<Long> flushIds = Set.of(5L);
        CmpPhase2Oracles.newcomerExactlyOnce(tables(4L, output, 5L, recs("newcomer", put)), "newcomer", 10, 12, flushIds, "w");
        fails("LOST", () -> CmpPhase2Oracles.newcomerExactlyOnce(tables(4L, output), "newcomer", 10, 12, flushIds, "w"));
        fails("DUPLICATED", () -> CmpPhase2Oracles.newcomerExactlyOnce(tables(4L, recs("newcomer", put), 5L, recs("newcomer", put)), "newcomer", 10, 12, flushIds, "w"));
        fails("not a flush table", () -> CmpPhase2Oracles.newcomerExactlyOnce(tables(4L, recs("newcomer", put), 5L, output), "newcomer", 10, 12, flushIds, "w"));
        fails("expected the PUT with sequence 10", () -> CmpPhase2Oracles.newcomerExactlyOnce(tables(5L, recs("newcomer", new SstOracles.Physical(9, false, 12))), "newcomer", 10, 12, flushIds, "w"));
        fails("as a tombstone", () -> CmpPhase2Oracles.newcomerExactlyOnce(tables(5L, recs("newcomer", new SstOracles.Physical(10, true, 0))), "newcomer", 10, 12, flushIds, "w"));
        fails("expected the PUT with sequence 10 and 12 bytes", () -> CmpPhase2Oracles.newcomerExactlyOnce(tables(5L, recs("newcomer", new SstOracles.Physical(10, false, 7))), "newcomer", 10, 12, flushIds, "w"));
    }

    // ================================================================================================================
    // CMP-005: izlaz nad fiksturom sa razilaženjem ("poređenje po ID-ju" mora biti razlikovno)
    // ================================================================================================================

    /** Posle zamene: ID 1 nosi NAJNOVIJE redne brojeve, ID 3 najstarije. */
    private static List<Planted> divergentVersions() {
        return List.of(new Planted("alpha", 1, v("A1")), new Planted("beta", 2, v("B1")), new Planted("delta", 3, v("D1")),
                new Planted("alpha", 4, v("A2")), new Planted("beta", 5, v("B2")), new Planted("delta", 6, v("D2")),
                new Planted("alpha", 7, null), new Planted("beta", 8, v("B3")), new Planted("delta", 9, v("D3")));
    }

    private record Rec(String key, long sequence, boolean tombstone, long length) {
    }

    private static Map<String, Object> inspected(List<Rec> recs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "VALID");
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
        return Json.parse(dlsm.engine.JsonWriter.write(m)) instanceof Map<?, ?> copy ? castMap(copy) : m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        return (Map<String, Object>) m;
    }

    @Test
    void comparingByTableIdInsteadOfSequenceIsDetectedOnTheDivergentFixture() {
        List<Rec> bySequence = List.of(new Rec("alpha", 7, true, 0), new Rec("beta", 8, false, 2), new Rec("delta", 9, false, 2));
        CmpPhase2Oracles.outputOverDivergentFixture(inspected(bySequence), divergentVersions(), "w");
        // pobednik po ID-ju tabele: najveći ID (3) nosi NAJSTARIJE verzije
        List<Rec> byHighestTableId = List.of(new Rec("alpha", 1, false, 2), new Rec("beta", 2, false, 2), new Rec("delta", 3, false, 2));
        fails("STALE version", () -> CmpPhase2Oracles.outputOverDivergentFixture(inspected(byHighestTableId), divergentVersions(), "w"));
        // pobednik po najnižem ID-ju (1): najnovije verzije, ali tombstone ostaje; mešavina po ID-ju daje zastarele verzije za neke ključeve
        List<Rec> mixed = List.of(new Rec("alpha", 7, true, 0), new Rec("beta", 5, false, 2), new Rec("delta", 9, false, 2));
        fails("STALE version", () -> CmpPhase2Oracles.outputOverDivergentFixture(inspected(mixed), divergentVersions(), "w"));
        // oživljen alpha: tombstone izbačen i vraćena starija vrednost
        List<Rec> resurrected = List.of(new Rec("alpha", 4, false, 2), new Rec("beta", 8, false, 2), new Rec("delta", 9, false, 2));
        fails("STALE version", () -> CmpPhase2Oracles.outputOverDivergentFixture(inspected(resurrected), divergentVersions(), "w"));
        List<Rec> droppedTombstone = List.of(new Rec("beta", 8, false, 2), new Rec("delta", 9, false, 2));
        fails("dropped TOMBSTONE", () -> CmpPhase2Oracles.outputOverDivergentFixture(inspected(droppedTombstone), divergentVersions(), "w"));
    }

    @Test
    void theWinnersOfTheDivergentFixtureAreDerivedFromSequencesNotFromTheOrderOfTheVersions() {
        TreeMap<String, Planted> w = CmpOracles.winners(divergentVersions());
        assertEquals(7, w.get("alpha").sequence());
        assertTrue(w.get("alpha").tombstone());
        assertEquals(8, w.get("beta").sequence());
        assertEquals(9, w.get("delta").sequence());
        List<Planted> reversed = new ArrayList<>(divergentVersions());
        java.util.Collections.reverse(reversed);
        assertEquals(w.keySet(), CmpOracles.winners(reversed).keySet());
        assertEquals(7, CmpOracles.winners(reversed).get("alpha").sequence());
    }
}
