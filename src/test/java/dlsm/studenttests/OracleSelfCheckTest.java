package dlsm.studenttests;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.FakeResponses.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a: FABRIKOVANA pogrešna opažanja (zastarela vrednost, izgubljena uspešna mutacija, nedostajući
 * tombstone, nemoguća mešavina snapshot-a, pogrešan redosled, prazna vrednost kao NOT_FOUND, ...) moraju da obore oracle
 * ({@link ScenarioFailure}), a tačna opažanja da prođu. Zamena za ubacivanje kvara u produkcioni kod, kojeg nema.
 */
class OracleSelfCheckTest {

    private static final byte[] A = {1, 2, 3};
    private static final byte[] B = {4, 5};
    private static final byte[] G = {7};
    private static final byte[] EMPTY = {};
    private static final String RID = "CP1-X.s1.op1";

    private static void fails(String expectedFragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(expectedFragment), "message was: " + f.getMessage());
    }

    // ---------------- GET / DELETE ----------------

    @Test
    void correctObservationsPass() {
        ScenarioSupport.expectValue(valueOk(RID, A), RID, A, "GET");
        ScenarioSupport.expectValue(valueOk(RID, EMPTY), RID, EMPTY, "GET empty");
        ScenarioSupport.expectNotFound(notFound(RID), RID, "GET after DELETE");
        ScenarioSupport.expectOk(mutationOk(RID), RID, "DELETE");
    }

    @Test
    void aStaleValueIsRejected() {
        fails("value bytes differ", () -> ScenarioSupport.expectValue(valueOk(RID, A), RID, B, "GET"));
    }

    @Test
    void anEmptyValueReportedAsNotFoundIsRejected() {
        fails("expected HTTP 200", () -> ScenarioSupport.expectValue(notFound(RID), RID, EMPTY, "GET empty"));
    }

    @Test
    void aDeleteAnsweredWithNotFoundIsRejected() {
        fails("expected HTTP 200", () -> ScenarioSupport.expectOk(notFound(RID), RID, "DELETE"));
    }

    @Test
    void aValueResurrectedAfterDeleteIsRejected() {
        fails("expected 404 NOT_FOUND", () -> ScenarioSupport.expectNotFound(valueOk(RID, A), RID, "GET after DELETE"));
    }

    @Test
    void aDeleteRepresentedAsAnEmptyValueIsRejected() {
        fails("expected 404 NOT_FOUND", () -> ScenarioSupport.expectNotFound(valueOk(RID, EMPTY), RID, "GET after DELETE"));
    }

    @Test
    void aWrongEnvelopeIsRejected() {
        fails("requestId not echoed", () -> ScenarioSupport.expectOk(mutationOk("other"), RID, "PUT"));
        fails("partitionId=0 and epoch=0", () -> ScenarioSupport.expectOk(
                raw(200, "{\"status\":\"OK\",\"requestId\":\"" + RID + "\",\"partitionId\":1,\"epoch\":0}"), RID, "PUT"));
        fails("no-store", () -> ScenarioSupport.expectOk(
                raw(200, "{\"status\":\"OK\",\"requestId\":\"" + RID + "\",\"partitionId\":0,\"epoch\":0}", false), RID, "PUT"));
    }

    // ---------------- SCAN ----------------

    private static List<ReferenceModel.Entry> list(Object... kv) {
        List<ReferenceModel.Entry> l = new ArrayList<>();
        for (int i = 0; i < kv.length; i += 2) {
            l.add(e((String) kv[i], (byte[]) kv[i + 1]));
        }
        return l;
    }

    @Test
    void aCorrectScanPassesAndEmptyListsAreAccepted() {
        List<ReferenceModel.Entry> want = list("alpha", A, "gamma", G);
        ScenarioSupport.checkScan(scan(RID, want), RID, want, "SCAN");
        ScenarioSupport.checkScan(scan(RID, List.of()), RID, List.of(), "SCAN empty");
    }

    @Test
    void anImpossibleSnapshotMixIsRejectedInBothDirections() {
        List<ReferenceModel.Entry> oldSnapshot = list("alpha", A, "gamma", G);
        List<ReferenceModel.Entry> newState = list("alpha", A, "beta", B);
        List<ReferenceModel.Entry> mix = list("alpha", A, "beta", B, "gamma", G);
        fails("expected 2 items", () -> ScenarioSupport.checkScan(scan(RID, mix), RID, oldSnapshot, "paused SCAN"));
        fails("expected 2 items", () -> ScenarioSupport.checkScan(scan(RID, mix), RID, newState, "later SCAN"));
        fails("item 1 key expected", () -> ScenarioSupport.checkScan(scan(RID, newState), RID, oldSnapshot, "new state seen by a paused SCAN"));
    }

    @Test
    void duplicatesWrongOrderAndWrongCountAreRejected() {
        List<ReferenceModel.Entry> want = list("alpha", A, "beta", B);
        fails("duplicate key", () -> ScenarioSupport.checkScan(scan(RID, list("alpha", A, "alpha", A)), RID, want, "SCAN"));
        fails("strictly ascending", () -> ScenarioSupport.checkScan(scan(RID, list("beta", B, "alpha", A)), RID, want, "SCAN"));
        fails("count field", () -> ScenarioSupport.checkScan(scan(RID, want, 3, "[{\"partitionId\":0,\"epoch\":0}]"), RID, want, "SCAN"));
        fails("exactly one observed partition", () -> ScenarioSupport.checkScan(
                scan(RID, want, 2, "[{\"partitionId\":0,\"epoch\":0},{\"partitionId\":1,\"epoch\":0}]"), RID, want, "SCAN"));
        fails("exactly one observed partition", () -> ScenarioSupport.checkScan(
                scan(RID, want, 2, "[{\"partitionId\":0,\"epoch\":1}]"), RID, want, "SCAN"));
    }

    @Test
    void anEmptyValueTurnedIntoDifferentBytesIsRejected() {
        fails("value bytes differ", () -> ScenarioSupport.checkScan(scan(RID, list("e", A)), RID, list("e", EMPTY), "SCAN"));
    }

    // ---------------- API-003: imenovani zabranjeni ishodi ----------------

    private static final byte[] D1 = {9, 9};
    private static final byte[] D2 = {8, 8, 8};
    private static final ApiOracles.Scan003Facts FACTS = new ApiOracles.Scan003Facts("omega", "beta", "epsilon", "delta", D1);

    private static final List<ReferenceModel.Entry> LIST_A = list("alpha", A, "delta", D2, "epsilon", EMPTY);

    private static void api003Fails(String forbidden, List<ReferenceModel.Entry> observed, List<ReferenceModel.Entry> expected) {
        fails("forbidden outcome (" + forbidden, () -> ApiOracles.checkScan003(scan(RID, observed), RID, expected, "(x)", FACTS));
    }

    @Test
    void api003AcceptsTheSpecifiedListsAndRejectsEachForbiddenOutcomeByName() {
        ApiOracles.checkScan003(scan(RID, LIST_A), RID, LIST_A, "(a)", FACTS);
        ApiOracles.checkScan003(scan(RID, LIST_A.subList(0, 2)), RID, LIST_A.subList(0, 2), "(b)", FACTS);

        api003Fails("the exclusive upper bound omega", list("alpha", A, "delta", D2, "epsilon", EMPTY, "omega", G), LIST_A);
        api003Fails("the deleted key beta is returned", list("alpha", A, "beta", B, "delta", D2, "epsilon", EMPTY), LIST_A);
        api003Fails("the key with the empty value epsilon", list("alpha", A, "delta", D2), LIST_A);
        api003Fails("the overwritten value of delta", list("alpha", A, "delta", D1, "epsilon", EMPTY), LIST_A);
        api003Fails("duplicate keys", list("alpha", A, "alpha", A, "delta", D2), LIST_A);
        api003Fails("not sorted by key", list("delta", D2, "alpha", A, "epsilon", EMPTY), LIST_A);
        // limit 2 koji računa obrisani beta: ostaje samo jedna stavka umesto dve
        api003Fails("the deleted key was counted toward the limit", list("alpha", A), LIST_A.subList(0, 2));
    }

    @Test
    void api003RejectsAnEmptyValueTurnedIntoAnotherValue() {
        fails("value bytes differ", () -> ApiOracles.checkScan003(scan(RID, list("alpha", A, "delta", D2, "epsilon", A)), RID, LIST_A, "(a)", FACTS));
    }

    // ---------------- API-002: fizički oracle (fabrikovan izlaz inspector-a) ----------------

    private static Map<String, Object> manifest(String status, long flushedThrough) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("flushedThroughSequence", flushedThrough);
        return m;
    }

    private static Map<String, Object> rec(String key, long seq, String kind, long valueLength) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("key", key);
        r.put("sequence", seq);
        r.put("kind", kind);
        r.put("valueLength", valueLength);
        r.put("tombstone", kind.equals("DELETE"));
        return r;
    }

    private static Map<String, Object> table(String status, List<Map<String, Object>> records) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("tableId", 1L);
        t.put("status", status);
        t.put("records", records);
        return t;
    }

    private static final Map<String, Long> TOMBSTONES = Map.of("alpha", 4L, "ghost", 5L);

    private static List<Map<String, Object>> goodTables() {
        return List.of(table("VALID", List.of(rec("alpha", 4, "DELETE", 0), rec("ghost", 5, "DELETE", 0))));
    }

    @Test
    void api002AcceptsTombstonesForBothKeysAndAnAllowedReplacedPut() {
        ApiOracles.checkDeleteRecords(manifest("VALID", 5), goodTables(), TOMBSTONES, 3);
    }

    @Test
    void api002RejectsAMissingTombstoneForTheNeverCreatedKey() {
        List<Map<String, Object>> tables = List.of(table("VALID", List.of(rec("alpha", 4, "DELETE", 0))));
        fails("no tombstone for ghost", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 5), tables, TOMBSTONES, 3));
    }

    @Test
    void api002RejectsADeleteEncodedAsAnEmptyPut() {
        List<Map<String, Object>> tables = List.of(table("VALID", List.of(rec("alpha", 4, "DELETE", 0), rec("ghost", 5, "PUT", 0))));
        fails("empty PUT", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 5), tables, TOMBSTONES, 3));
    }

    @Test
    void api002RejectsAResurrectedOrNewerPutThanTheTombstone() {
        List<Map<String, Object>> tables = List.of(table("VALID", List.of(rec("alpha", 6, "PUT", 3), rec("alpha", 4, "DELETE", 0), rec("ghost", 5, "DELETE", 0))));
        fails("is a PUT", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 6), tables, TOMBSTONES, 3));
    }

    @Test
    void api002RejectsAWrongTombstoneSequenceAndADeleteBelowTheOldPut() {
        fails("expected the last DELETE", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 6), goodTables(), Map.of("alpha", 4L, "ghost", 6L), 3));
        fails("not above the old PUT", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 5), goodTables(), TOMBSTONES, 4));
    }

    @Test
    void api002RejectsAHighWaterMarkThatDoesNotCoverTheDeletes() {
        fails("high-water mark", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 4), goodTables(), TOMBSTONES, 3));
    }

    @Test
    void api002RejectsAnInvalidManifestACorruptTableAndNoTables() {
        fails("manifest is not VALID", () -> ApiOracles.checkDeleteRecords(manifest("CORRUPT", 5), goodTables(), TOMBSTONES, 3));
        fails("is not VALID", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 5),
                List.of(table("CORRUPT", List.of())), TOMBSTONES, 3));
        fails("no published SSTable", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 5), List.of(), TOMBSTONES, 3));
        Map<String, Object> noRecords = table("VALID", List.of());
        noRecords.put("records", null);
        fails("has no records", () -> ApiOracles.checkDeleteRecords(manifest("VALID", 5), List.of(noRecords), TOMBSTONES, 3));
    }

    // ---------------- redosled i izgubljena mutacija preko skupa kandidata ----------------

    @Test
    void aLostSuccessfulMutationIsRejected() {
        CandidateSet s = new CandidateSet();
        s.apply(CandidateSet.Mutation.put("alpha", A), ClientOutcome.SUCCESS, false);
        fails("none of the", () -> s.observeGet("alpha", null));
    }

    @Test
    void aWrongFinalOrderOfTwoSuccessfulWritesIsRejected() {
        CandidateSet s = new CandidateSet();
        s.apply(CandidateSet.Mutation.put("alpha", A), ClientOutcome.SUCCESS, false);
        s.apply(CandidateSet.Mutation.put("alpha", B), ClientOutcome.SUCCESS, false);
        fails("none of the", () -> s.observeGet("alpha", A));
        s.observeGet("alpha", B);
    }

    @Test
    void aStaleValueAfterRecoveryIsRejectedAndAMissingValueAfterAConfirmedPutToo() {
        CandidateSet s = new CandidateSet();
        s.apply(CandidateSet.Mutation.put("k", A), ClientOutcome.SUCCESS, false);
        s.apply(CandidateSet.Mutation.delete("k"), ClientOutcome.SUCCESS, false);
        fails("none of the", () -> s.observeGet("k", A));
    }

    // ---------------- Await ----------------

    @Test
    void awaitIsBoundedAndNamesTheLastObservation() throws Exception {
        long t0 = System.nanoTime();
        ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> Await.until("never", 150, () -> Await.Polled.pending("seen-x")));
        assertTrue(f.getMessage().contains("seen-x") && f.getMessage().contains("150 ms"), f.getMessage());
        assertTrue((System.nanoTime() - t0) / 1_000_000L < 3_000, "the wait must not outlast its budget by much");
    }

    @Test
    void awaitReturnsAsSoonAsTheConditionHoldsWithoutAFixedDelay() throws Exception {
        int[] calls = {0};
        long t0 = System.nanoTime();
        String v = Await.until("third poll", 5_000, () -> ++calls[0] < 3 ? Await.Polled.pending("n") : Await.Polled.done("ok"));
        assertEquals("ok", v);
        assertEquals(3, calls[0]);
        assertTrue((System.nanoTime() - t0) / 1_000_000L < 1_000);
    }
}
