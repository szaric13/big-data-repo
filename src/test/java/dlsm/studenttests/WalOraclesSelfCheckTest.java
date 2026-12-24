package dlsm.studenttests;

import dlsm.engine.Json;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dlsm.studenttests.FakeResponses.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere WAL oracle-a (CP1-WAL-002..004): FABRIKOVANA pogrešna opažanja (skraćivanje na pogrešan pomeraj, zaobiđeno
 * odsecanje kompletnog oštećenog okvira, primena kasnijih okvira iza oštećenja, delimična vrednost, izgubljeno potvrđeno
 * stanje, prekoračen skup kandidata, ponovljeno skraćivanje, uspeh posle neuspelog I/O) moraju da obore oracle, a tačna
 * opažanja da prođu. Nema mreže ni procesa.
 */
class WalOraclesSelfCheckTest {

    private static final String FILE = "wal-00000000000000000001.log";
    private static final String RID = "CP1-WAL-X.s1.op1";

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static InspectTool.Result result(int exit, String json) {
        return new InspectTool.Result(exit, (Map<String, Object>) Json.parse(json), "");
    }

    // ---------------- WAL-002: inspector, popravka, brojači ----------------

    /** Strogi prefiks od {@code p} bajtova iza {@code L=start}; deklarisana dužina je {@code null} unutar zaštićenog zaglavlja. */
    private static String tornJson(String status, long start, long p, String cut, String declared, String truncates, String classification) {
        return "{\"command\":\"wal\",\"status\":\"" + status + "\",\"exitCode\":0,\"recovery\":{\"outcome\":\"STARTS\",\"error\":null,"
                + "\"truncatesTail\":" + truncates + "},\"segments\":[{\"file\":\"" + FILE + "\",\"id\":1,\"sizeBytes\":" + (start + p)
                + ",\"classification\":\"" + classification + "\",\"recordCount\":2,\"minSequence\":1,\"maxSequence\":2,\"validLength\":" + start
                + ",\"tornTail\":{\"frameStartOffset\":" + start + ",\"eofOffset\":" + (start + p) + ",\"incompleteBytes\":" + p
                + ",\"cut\":\"" + cut + "\",\"declaredFrameLength\":" + declared + "}}]}";
    }

    private static String cutOf(long start, long p) {
        return "{\"file\":\"" + FILE + "\",\"atOffset\":" + start + ",\"bytes\":" + p + "}";
    }

    private static InspectTool.Result goodTorn(long start, long p, long frame) {
        boolean guard = p < 8;
        return result(0, tornJson("TORN_TAIL", start, p, guard ? "INSIDE_LENGTH_HEADER" : "INSIDE_FRAME_BODY", guard ? "null" : String.valueOf(frame),
                cutOf(start, p), "TORN_TAIL"));
    }

    @Test
    void aCorrectTornTailPassesForEveryCutKind() {
        WalOracles.tornTailInspection(goodTorn(169, 1, 60), FILE, 169, 1, 60, 2, 2);
        WalOracles.tornTailInspection(goodTorn(169, 7, 60), FILE, 169, 7, 60, 2, 2);
        WalOracles.tornTailInspection(goodTorn(169, 8, 60), FILE, 169, 8, 60, 2, 2);
        WalOracles.tornTailInspection(goodTorn(169, 59, 60), FILE, 169, 59, 60, 2, 2);
    }

    @Test
    void aStrictPrefixPresentedAsValidOrWithAWrongBoundaryIsRejected() {
        fails("TORN_TAIL", () -> WalOracles.tornTailInspection(
                result(0, tornJson("VALID", 169, 5, "INSIDE_LENGTH_HEADER", "null", cutOf(169, 5), "VALID")), FILE, 169, 5, 60, 2, 2));
        fails("recovery would truncate", () -> WalOracles.tornTailInspection(goodTorn(170, 5, 60), FILE, 169, 5, 60, 2, 2));
        fails("recovery would truncate", () -> WalOracles.tornTailInspection(goodTorn(169, 5, 60), FILE, 169, 6, 60, 2, 2));
        fails("cuts INSIDE_FRAME_BODY", () -> WalOracles.tornTailInspection(
                result(0, tornJson("TORN_TAIL", 169, 9, "INSIDE_LENGTH_HEADER", "null", cutOf(169, 9), "TORN_TAIL")), FILE, 169, 9, 60, 2, 2));
        fails("declaredFrameLength", () -> WalOracles.tornTailInspection(
                result(0, tornJson("TORN_TAIL", 169, 9, "INSIDE_FRAME_BODY", "61", cutOf(169, 9), "TORN_TAIL")), FILE, 169, 9, 60, 2, 2));
        fails("recordCount", () -> WalOracles.tornTailInspection(goodTorn(169, 5, 60), FILE, 169, 5, 60, 3, 2));
    }

    @Test
    void truncatingToTheWrongOffsetIsRejectedInBothDirections() {
        WalOracles.truncatedExactly(169, 169, "x");
        fails("a complete earlier frame was removed", () -> WalOracles.truncatedExactly(168, 169, "x"));
        fails("the incomplete tail was not removed", () -> WalOracles.truncatedExactly(170, 169, "x"));
    }

    @Test
    void aRepeatedTruncationOrAMissingRepairCounterIsRejected() {
        Map<String, Object> once = status("{\"walTornTailsTruncated\":1}");
        Map<String, Object> twice = status("{\"walTornTailsTruncated\":2}");
        Map<String, Object> none = status("{\"walTornTailsTruncated\":0}");
        WalOracles.tornTailsTruncated(once, 1, "first");
        WalOracles.tornTailsTruncated(none, 0, "second");
        fails("exactly once", () -> WalOracles.tornTailsTruncated(twice, 1, "first"));
        fails("exactly once", () -> WalOracles.tornTailsTruncated(none, 1, "first"));
        fails("must not be truncated again", () -> WalOracles.tornTailsTruncated(once, 0, "second"));
    }

    @Test
    void aTornTailReportedAsCorruptionOrANotReadyNodeIsRejected() {
        Map<String, Object> fine = status("{}");
        WalOracles.noCorruptionReported(fine, "x");
        fails("fatal error", () -> WalOracles.noCorruptionReported(statusRaw("{\"lifecycle\":\"READY\",\"lastFatalError\":{\"code\":\"X\"},\"stats\":{}}"), "x"));
        fails("expected READY", () -> WalOracles.noCorruptionReported(statusRaw("{\"lifecycle\":\"FAILED\",\"lastFatalError\":null,\"stats\":{}}"), "x"));
    }

    @Test
    void afterTheRepairTheLogMustBeValidAndTheOldSegmentMustEndAtL() {
        String ok = "{\"status\":\"VALID\",\"exitCode\":0,\"segments\":[{\"file\":\"" + FILE + "\",\"classification\":\"VALID\",\"recordCount\":2,"
                + "\"validLength\":169,\"sizeBytes\":169}]}";
        WalOracles.walRepaired(result(0, ok), FILE, 169, 2);
        fails("TORN_TAIL", () -> WalOracles.walRepaired(result(0, ok.replace("VALID\",\"exitCode", "TORN_TAIL\",\"exitCode")), FILE, 169, 2));
        fails("validLength", () -> WalOracles.walRepaired(result(0, ok.replace("\"validLength\":169", "\"validLength\":150")), FILE, 169, 2));
        fails("recordCount", () -> WalOracles.walRepaired(result(0, ok.replace("\"recordCount\":2", "\"recordCount\":1")), FILE, 169, 2));
    }

    // ---------------- WAL-003: oštećenje ----------------

    private static String corruptJson(int exit, String status, String outcome, String truncates, String file, long offset, String category,
                                      String classification) {
        return "{\"status\":\"" + status + "\",\"exitCode\":" + exit + ",\"recovery\":{\"outcome\":\"" + outcome + "\",\"error\":{\"kind\":\"CORRUPTION\","
                + "\"category\":\"" + category + "\",\"file\":\"" + file + "\",\"offset\":" + offset + ",\"reason\":\"r\"},\"truncatesTail\":" + truncates
                + "},\"segments\":[{\"file\":\"" + FILE + "\",\"classification\":\"" + classification + "\",\"corruption\":{\"kind\":\"CORRUPTION\","
                + "\"category\":\"" + category + "\",\"file\":\"" + file + "\",\"offset\":" + offset + ",\"reason\":\"r\"}}]}";
    }

    private static final Set<String> CHECKSUM = Set.of("CHECKSUM");

    @Test
    void aCorrectCorruptionReportPasses() {
        WalOracles.corruptInspection(result(3, corruptJson(3, "CORRUPT", "FAILS", "null", FILE, 59, "CHECKSUM", "CORRUPT")), FILE, 59, CHECKSUM);
    }

    @Test
    void aCompleteDamagedFrameCutAsATornTailIsRejected() {
        // zaobiđeno odsecanje: inspector tvrdi da je oporavak sme da odseče kao prekinut završetak
        fails("repairable torn tail", () -> WalOracles.corruptInspection(
                result(0, tornJson("TORN_TAIL", 59, 40, "INSIDE_FRAME_BODY", "40", cutOf(59, 40), "TORN_TAIL")), FILE, 59, CHECKSUM));
        fails("must FAIL", () -> WalOracles.corruptInspection(
                result(3, corruptJson(3, "CORRUPT", "STARTS", "null", FILE, 59, "CHECKSUM", "CORRUPT")), FILE, 59, CHECKSUM));
        fails("never be truncated", () -> WalOracles.corruptInspection(
                result(3, corruptJson(3, "CORRUPT", "FAILS", cutOf(59, 40), FILE, 59, "CHECKSUM", "CORRUPT")), FILE, 59, CHECKSUM));
    }

    @Test
    void aWrongOffsetFileOrCategoryOfTheDiagnosisIsRejected() {
        fails("offset 60", () -> WalOracles.corruptInspection(
                result(3, corruptJson(3, "CORRUPT", "FAILS", "null", FILE, 60, "CHECKSUM", "CORRUPT")), FILE, 59, CHECKSUM));
        fails("names file other.log", () -> WalOracles.corruptInspection(
                result(3, corruptJson(3, "CORRUPT", "FAILS", "null", "other.log", 59, "CHECKSUM", "CORRUPT")), FILE, 59, CHECKSUM));
        fails("category ORDERING", () -> WalOracles.corruptInspection(
                result(3, corruptJson(3, "CORRUPT", "FAILS", "null", FILE, 59, "ORDERING", "CORRUPT")), FILE, 59, CHECKSUM));
    }

    private static Map<String, Object> failedStatus(String lifecycle, String fatal, long offset, String category) {
        return statusRaw("{\"lifecycle\":\"" + lifecycle + "\",\"lastFatalError\":" + fatal + ",\"diagnostics\":{\"category\":\"" + category
                + "\",\"file\":\"" + FILE + "\",\"offset\":" + offset + ",\"cause\":\"c\"}}");
    }

    @Test
    void aNodeThatStartsAsReadyOrWithoutDiagnosticsAfterCorruptionIsRejected() {
        WalOracles.failedNodeStatus(failedStatus("FAILED", "{\"code\":\"WAL_CORRUPT\",\"message\":\"m\"}", 59, "CHECKSUM"), FILE, 59, CHECKSUM);
        fails("expected FAILED", () -> WalOracles.failedNodeStatus(failedStatus("READY", "null", 59, "CHECKSUM"), FILE, 59, CHECKSUM));
        fails("lastFatalError with a code", () -> WalOracles.failedNodeStatus(failedStatus("FAILED", "null", 59, "CHECKSUM"), FILE, 59, CHECKSUM));
        fails("offset 0", () -> WalOracles.failedNodeStatus(failedStatus("FAILED", "{\"code\":\"X\"}", 0, "CHECKSUM"), FILE, 59, CHECKSUM));
    }

    @Test
    void servingAnyPublicTrafficAfterCorruptionIsRejected() {
        // primena kasnijih okvira iza oštećenja / delimično spremna baza: GET bi vratio 200 sa vrednošću
        fails("expected 503 NODE_NOT_READY but got 200", () -> WalOracles.notReady(valueOk(RID, new byte[] {1}), RID, "GET after the damage"));
        fails("expected 503 NODE_NOT_READY but got 404", () -> WalOracles.notReady(notFound(RID), RID, "GET of a key from before the damage"));
        fails("expected 503 NODE_NOT_READY but got 200", () -> WalOracles.notReady(mutationOk(RID), RID, "PUT"));
        WalOracles.notReady(notReady(RID), RID, "GET");
    }

    @Test
    void aShrunkenOrRepairedOrPartiallySkippedLogIsRejected() {
        Map<String, String> before = new LinkedHashMap<>(Map.of(FILE, "300:aa"));
        WalOracles.walUntouched(before, new LinkedHashMap<>(before), "x");
        WalOracles.notShrunk(300, 300, "x");
        fails("shrank", () -> WalOracles.notShrunk(300, 259, "x"));
        fails("changed", () -> WalOracles.walUntouched(before, Map.of(FILE, "259:bb"), "x"));
        fails("changed", () -> WalOracles.walUntouched(before, Map.of(FILE, "300:bb"), "x"));          // neprimetna popravka bajta
        fails("was removed", () -> WalOracles.walUntouched(before, Map.of(), "x"));
        fails("gained files", () -> WalOracles.walUntouched(before, Map.of(FILE, "300:aa", "wal-00000000000000000002.log", "24:cc"), "x"));
    }

    // ---------------- WAL-004: ubrizgane greške ----------------

    private static KvClient.Attempt attempt(KvClient.Response r) {
        return new KvClient.Attempt(r, null, ClientOutcome.of(r));
    }

    @Test
    void aFailedMutationMustNeverBeConfirmedAndMustAnswerWithAStorageOrNotReadyError() {
        WalOracles.failedMutation(attempt(storageError(RID)), RID, "PUT");
        WalOracles.failedMutation(attempt(notReady(RID)), RID, "PUT");
        fails("confirmed with HTTP 200", () -> WalOracles.failedMutation(attempt(mutationOk(RID)), RID, "PUT"));
        fails("connection was lost", () -> WalOracles.failedMutation(
                new KvClient.Attempt(null, new IOException("reset"), ClientOutcome.CONNECTION_LOST), RID, "PUT"));
        fails("expected a storage or not-ready error", () -> WalOracles.failedMutation(attempt(notFound(RID)), RID, "PUT"));
    }

    @Test
    void aVisibleCandidateOrAWrongBaseValueOrALaterAcceptedMutationIsRejected() {
        WalOracles.candidateNotVisible(notFound(RID), RID, "GET");
        WalOracles.candidateNotVisible(notReady(RID), RID, "GET");
        fails("visible in the live process", () -> WalOracles.candidateNotVisible(valueOk(RID, new byte[] {9}), RID, "GET"));
        byte[] base = {1, 2, 3};
        WalOracles.baseNeverWrong(valueOk(RID, base), RID, base, "GET base");
        WalOracles.baseNeverWrong(notReady(RID), RID, base, "GET base");
        fails("value bytes differ", () -> WalOracles.baseNeverWrong(valueOk(RID, new byte[] {1, 2}), RID, base, "GET base"));     // delimična
        fails("expected HTTP 200", () -> WalOracles.baseNeverWrong(notFound(RID), RID, base, "GET base"));                     // izgubljena
        WalOracles.laterMutationRefused(attempt(notReady(RID)), RID, "PUT");
        fails("a later mutation was accepted", () -> WalOracles.laterMutationRefused(attempt(mutationOk(RID)), RID, "PUT"));
        fails("expected 503 NODE_NOT_READY", () -> WalOracles.laterMutationRefused(attempt(storageError(RID)), RID, "PUT"));
    }

    @Test
    void theWalCountersMustMatchTheInjectedFailurePoint() {
        WalOracles.WalDelta beforeSync = new WalOracles.WalDelta(1, 1, 1, 0, 60);
        Map<String, Long> good = Map.of("walAppendAttempts", 1L, "walAppendsCompleted", 1L, "walForceAttempts", 1L, "walForcesSucceeded", 0L,
                "walBytesWritten", 60L);
        WalOracles.walDelta(good, beforeSync, "x");
        Map<String, Long> forceCounted = new LinkedHashMap<>(good);
        forceCounted.put("walForcesSucceeded", 1L);
        fails("walForcesSucceeded grew by 1", () -> WalOracles.walDelta(forceCounted, beforeSync, "x"));
        Map<String, Long> appended = new LinkedHashMap<>(good);
        appended.put("walAppendAttempts", 2L);          // zapis dopisan iza neuspelog završetka
        fails("walAppendAttempts grew by 2", () -> WalOracles.walDelta(appended, beforeSync, "x"));
        Map<String, Long> partial = new LinkedHashMap<>(good);
        partial.put("walBytesWritten", 30L);
        fails("walBytesWritten grew by 30", () -> WalOracles.walDelta(partial, beforeSync, "x"));
    }

    @Test
    void aValidCompleteFrameIsNotATornTailAndATornTailIsNotValid() {
        String valid = "{\"status\":\"VALID\",\"exitCode\":0,\"segments\":[{\"file\":\"" + FILE + "\",\"classification\":\"VALID\",\"recordCount\":3,"
                + "\"maxSequence\":3,\"sizeBytes\":229,\"validLength\":229}]}";
        WalOracles.validInspection(result(0, valid), FILE, 3, 3, 229);
        fails("VALID", () -> WalOracles.validInspection(goodTorn(169, 20, 60), FILE, 3, 3, 229));
        fails("recordCount", () -> WalOracles.validInspection(result(0, valid), FILE, 2, 2, 229));
    }

    @Test
    void theRecoveredModelAfterAForceFailureIsOneOfTwoCompleteModelsNeverAPartialValue() {
        byte[] base = {1, 2, 3};
        byte[] cand = {7, 8, 9, 10};
        CandidateSet absent = twoModels(base, cand);
        absent.observeGet("base", base);
        absent.observeGet("cand", null);                          // potpuno odsutan: dozvoljeno
        assertTrue(absent.exact());
        CandidateSet present = twoModels(base, cand);
        present.observeGet("cand", cand);                         // tačno C: dozvoljeno
        assertTrue(present.exact());
        fails("none of the", () -> twoModels(base, cand).observeGet("cand", new byte[] {7, 8}));            // delimična vrednost
        fails("none of the", () -> twoModels(base, cand).observeGet("cand", new byte[] {7, 8, 9, 11}));     // druga vrednost (prekoračen skup)
        fails("none of the", () -> twoModels(base, cand).observeGet("base", null));                         // izgubljeno potvrđeno stanje
        fails("none of the", () -> twoModels(base, cand).observeGet("base", new byte[] {1, 2}));            // delimična osnovna vrednost
        WalOracles.observedValue(valueOk(RID, cand), RID, "GET");
        fails("expected 404", () -> WalOracles.observedValue(storageError(RID), RID, "GET"));
    }

    private static CandidateSet twoModels(byte[] base, byte[] cand) {
        CandidateSet s = new CandidateSet();
        s.apply(CandidateSet.Mutation.put("base", base), ClientOutcome.SUCCESS, false);
        s.apply(CandidateSet.Mutation.put("cand", cand), ClientOutcome.NO_RESPONSE, false);
        assertEquals(2, s.size());
        return s;
    }

    @Test
    void theIndependentFrameFormulaMatchesTheSpecificationExamples() {
        assertEquals(31, WalFiles.frameLength(1, 0));          // najmanji važeći okvir (16.3.1)
        assertEquals(262302, WalFiles.frameLength(128, 262144)); // najveći važeći okvir
        List<WalFiles.Frame> frames = WalFiles.layout(List.of(CandidateSet.Mutation.put("alpha", new byte[] {1, 2}),
                CandidateSet.Mutation.delete("alpha")));
        assertEquals(24, frames.get(0).offset());
        assertEquals(24 + 30 + 5 + 2, frames.get(1).offset());
        assertEquals(24 + 37 + 35, WalFiles.segmentLength(List.of(CandidateSet.Mutation.put("alpha", new byte[] {1, 2}),
                CandidateSet.Mutation.delete("alpha"))));
    }

    // ---------------- pomoćne ----------------

    private static KvClient.Response notReady(String rid) {
        return raw(503, "{\"status\":\"ERROR\",\"code\":\"NODE_NOT_READY\",\"message\":\"x\",\"requestId\":\"" + rid
                + "\",\"retryable\":false,\"partitionId\":0,\"epoch\":0}");
    }

    private static KvClient.Response storageError(String rid) {
        return raw(500, "{\"status\":\"ERROR\",\"code\":\"STORAGE_IO\",\"message\":\"x\",\"requestId\":\"" + rid
                + "\",\"retryable\":false,\"partitionId\":0,\"epoch\":0}");
    }

    /** Status skladišta sa zadatim brojačima (polje {@code stats}) i spremnim čvorom bez greške. */
    private static Map<String, Object> status(String statsJson) {
        return statusRaw("{\"lifecycle\":\"READY\",\"lastFatalError\":null,\"stats\":" + statsJson + "}");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> statusRaw(String json) {
        return (Map<String, Object>) Json.parse(json);
    }
}
