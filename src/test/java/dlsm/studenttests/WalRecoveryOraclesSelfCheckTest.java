package dlsm.studenttests;

import dlsm.engine.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static dlsm.studenttests.FakeResponses.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-WAL-005..008 sa FABRIKOVANIM pogrešnim opažanjima: izgubljen {@code alpha} posle pada posle force-a,
 * dopisana kopija pri replay-u, ponovljen redni broj ili WAL ID, delimična vrednost kandidata, izgubljena osnovna vrednost, plan
 * padova koji zavisi od jednog redosleda, rast loga pri prekinutom oporavku i skraćivanje kompletnog okvira. Tačna opažanja moraju da
 * prođu, uključujući OBA dozvoljena ishoda WAL-006 (oracle ne sme da zahteva ni prisustvo ni odsustvo kandidata).
 */
class WalRecoveryOraclesSelfCheckTest {

    private static final String RID = "CP1-WAL-X.s1.op1";

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> storage(long next, long activeId, long replayed, long torn, long appends, String fatal) {
        return (Map<String, Object>) Json.parse("{\"lifecycle\":\"READY\",\"lastFatalError\":" + fatal + ",\"nextSequence\":" + next
                + ",\"walSegments\":[{\"segmentId\":1,\"role\":\"IMMUTABLE\",\"sizeBytes\":61},{\"segmentId\":" + activeId
                + ",\"role\":\"ACTIVE\",\"sizeBytes\":24}],\"stats\":{\"walAppendAttempts\":" + appends + ",\"walAppendsCompleted\":"
                + appends + ",\"walBytesWritten\":" + (appends * 37) + ",\"walRecordsReplayed\":" + replayed + ",\"walTornTailsTruncated\":"
                + torn + "}}");
    }

    // ---------------- WAL-005 ----------------

    @Test
    void alphaAbsentAfterACrashFollowingTheForceIsRejectedBecauseTheHookProvesTheForce() {
        byte[] a = {1, 2, 3};
        WalRecoveryOracles.syncedMutationRecovered(valueOk(RID, a), RID, a, "alpha");
        fails("ABSENT", () -> WalRecoveryOracles.syncedMutationRecovered(notFound(RID), RID, a, "alpha"));
        fails("differ", () -> WalRecoveryOracles.syncedMutationRecovered(valueOk(RID, new byte[] {1, 2}), RID, a, "alpha"));
    }

    @Test
    void recoveryAccountingAcceptsTheCorrectStatusAndRejectsEveryWrongOne() {
        WalRecoveryOracles.RecoveryExpectation e = WalRecoveryOracles.RecoveryExpectation.of(2, 0, 2, 1);
        WalRecoveryOracles.recoveryAccounting(storage(3, 2, 2, 0, 0, "null"), e, "ok");
        fails("fatal error", () -> WalRecoveryOracles.recoveryAccounting(storage(3, 2, 2, 0, 0, "{\"code\":\"WAL\"}"), e, "x"));
        fails("walRecordsReplayed is 1", () -> WalRecoveryOracles.recoveryAccounting(storage(3, 2, 1, 0, 0, "null"), e, "x"));
        fails("walRecordsReplayed is 4", () -> WalRecoveryOracles.recoveryAccounting(storage(3, 2, 4, 0, 0, "null"), e, "x"));
        fails("reused", () -> WalRecoveryOracles.recoveryAccounting(storage(2, 2, 2, 0, 0, "null"), e, "x"));
        fails("NEW one above 1", () -> WalRecoveryOracles.recoveryAccounting(storage(3, 1, 2, 0, 0, "null"), e, "x"));
        fails("appended a copy", () -> WalRecoveryOracles.recoveryAccounting(storage(3, 2, 2, 0, 2, "null"), e, "x"));
        fails("walTornTailsTruncated", () -> WalRecoveryOracles.recoveryAccounting(storage(3, 2, 2, 1, 0, "null"), e, "x"));
    }

    @Test
    void aReplayThatAppendedADuplicateOrGrewTheLogIsRejected() {
        WalRecoveryOracles.noReplayCopies(framesJson(List.of(1L, 2L, 3L), 3), 3, 3, "ok");
        fails("appears twice", () -> WalRecoveryOracles.noReplayCopies(framesJson(List.of(1L, 2L, 2L), 3), 3, 3, "x"));
        fails("above the highest valid", () -> WalRecoveryOracles.noReplayCopies(framesJson(List.of(1L, 2L, 4L), 3), 3, 3, "x"));
        fails("grew", () -> WalRecoveryOracles.noReplayCopies(framesJson(List.of(1L, 2L, 3L), 3), 3, 2, "x"));
        fails("CORRUPT", () -> WalRecoveryOracles.noReplayCopies(corrupt(), 3, 3, "x"));
        fails("only the 24-byte header", () -> WalRecoveryOracles.freshActiveSegmentIsEmpty(61, "x"));
        WalRecoveryOracles.freshActiveSegmentIsEmpty(24, "x");
    }

    // ---------------- WAL-006 ----------------

    @Test
    void bothCompleteModelsAreAcceptedAndNeitherPresenceNorAbsenceIsRequired() {
        byte[] v = {5}, c = {6, 7};
        assertFalse(WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(v, v, null, c, "absent"));
        assertTrue(WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(v, v, c.clone(), c, "present"));
    }

    @Test
    void aLostBasePartialCandidateOrAnotherValueIsRejected() {
        byte[] v = {5}, c = {6, 7, 8};
        fails("ABSENT", () -> WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(null, v, null, c, "x"));
        fails("different value", () -> WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(new byte[] {9}, v, null, c, "x"));
        fails("not exactly C", () -> WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(v, v, new byte[] {6, 7}, c, "partial"));
        fails("not exactly C", () -> WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(v, v, new byte[0], c, "empty"));
    }

    @Test
    void aReusedSequenceNumberIsRejected() {
        WalRecoveryOracles.sequenceAboveRetained(4, 3, "ok");
        fails("reused", () -> WalRecoveryOracles.sequenceAboveRetained(3, 3, "x"));
        fails("reused", () -> WalRecoveryOracles.sequenceAboveRetained(2, 3, "x"));
    }

    @Test
    void theFileStateBeforeRecoveryMustBeOneOfTheTwoCompleteModels() {
        assertFalse(WalRecoveryOracles.preSyncInspection(walJson("VALID", "VALID", 2, 100), "wal-00000000000000000001.log", 2, 100, 40));
        assertTrue(WalRecoveryOracles.preSyncInspection(walJson("VALID", "VALID", 3, 140), "wal-00000000000000000001.log", 2, 100, 40));
        fails("only the complete frame", () -> WalRecoveryOracles.preSyncInspection(walJson("TORN_TAIL", "TORN_TAIL", 2, 110),
                "wal-00000000000000000001.log", 2, 100, 40));
        fails("only the complete frame", () -> WalRecoveryOracles.preSyncInspection(walJson("VALID", "VALID", 3, 139),
                "wal-00000000000000000001.log", 2, 100, 40));
    }

    // ---------------- WAL-007 ----------------

    @Test
    void nextSequenceMustBeExactlySevenBeforeDelta() {
        WalRecoveryOracles.nextSequenceIs(storage(7, 10, 6, 0, 0, "null"), 7, "ok");
        fails("expected exactly 7", () -> WalRecoveryOracles.nextSequenceIs(storage(6, 10, 6, 0, 0, "null"), 7, "x"));
        fails("expected exactly 7", () -> WalRecoveryOracles.nextSequenceIs(storage(8, 10, 6, 0, 0, "null"), 7, "x"));
        fails("reused", () -> WalRecoveryOracles.recoveryAccounting(storage(7, 9, 6, 0, 0, "null"),
                WalRecoveryOracles.RecoveryExpectation.of(6, 0, 7, 9), "x"));
    }

    // ---------------- WAL-008 ----------------

    @Test
    void theCrashPlanMustCoverEveryHookNotDependOnOneOrderAndKeepTruncateBeforeReplay() {
        String m = WalRecoveryOracles.HOOK_MANIFEST, t = WalRecoveryOracles.HOOK_TRUNCATE, r = WalRecoveryOracles.HOOK_REPLAY;
        WalRecoveryOracles.validCrashPlan(List.of(m, t, r, r));
        WalRecoveryOracles.validCrashPlan(List.of(t, m, r, m, r));
        WalRecoveryOracles.validCrashPlan(List.of(t, r, r, m));
        fails("at least twice", () -> WalRecoveryOracles.validCrashPlan(List.of(m, t, r)));
        fails("every recovery hook", () -> WalRecoveryOracles.validCrashPlan(List.of(t, r, r)));
        fails("before the tail-truncate hook", () -> WalRecoveryOracles.validCrashPlan(List.of(m, r, t, r)));
    }

    @Test
    void theLogAfterAnInterruptedRecoveryMustKeepEveryCompleteFrameAndTheTailExactlyAsExpected() {
        String file = "wal-00000000000000000001.log";
        WalRecoveryOracles.walAfterCrashedRecovery(crashLog("TORN_TAIL", 336, 338, 336, 6, List.of(1L, 2L, 3L, 4L, 5L, 6L)), file, 336, 2, false, 6, "ok");
        WalRecoveryOracles.walAfterCrashedRecovery(crashLog("VALID", 336, 336, 336, 6, List.of(1L, 2L, 3L, 4L, 5L, 6L)), file, 336, 2, true, 6, "ok");
        fails("below L", () -> WalRecoveryOracles.walAfterCrashedRecovery(crashLog("VALID", 336, 300, 300, 6, List.of(1L, 2L, 3L, 4L, 5L, 6L)),
                file, 336, 2, true, 6, "x"));
        fails("not removed", () -> WalRecoveryOracles.walAfterCrashedRecovery(crashLog("VALID", 336, 338, 336, 6, List.of(1L, 2L, 3L, 4L, 5L, 6L)),
                file, 336, 2, true, 6, "x"));
        fails("TORN_TAIL", () -> WalRecoveryOracles.walAfterCrashedRecovery(crashLog("VALID", 336, 336, 336, 6, List.of(1L, 2L, 3L, 4L, 5L, 6L)),
                file, 336, 2, false, 6, "x"));
        fails("repeated", () -> WalRecoveryOracles.walAfterCrashedRecovery(crashLog("VALID", 336, 336, 336, 6, List.of(1L, 2L, 3L, 4L, 5L, 5L)),
                file, 336, 2, true, 6, "x"));
        fails("added", () -> WalRecoveryOracles.walAfterCrashedRecovery(crashLog("VALID", 336, 336, 336, 7, List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L)),
                file, 336, 2, true, 6, "x"));
        fails("CORRUPT", () -> WalRecoveryOracles.walAfterCrashedRecovery(corrupt(), file, 336, 2, true, 6, "x"));
    }

    @Test
    void theFinalStateOfTheCrashedVolumeMustEqualTheControl() {
        ReferenceModel a = new ReferenceModel();
        a.put("k1", new byte[] {1});
        ReferenceModel b = a.copy();
        WalRecoveryOracles.sameLogicalState(a, b, "ok");
        b.put("k2", new byte[] {2});
        fails("differs from the control", () -> WalRecoveryOracles.sameLogicalState(a, b, "x"));
        ReferenceModel c = new ReferenceModel();
        c.put("k1", new byte[] {9});
        fails("differs from the control", () -> WalRecoveryOracles.sameLogicalState(a, c, "x"));
    }

    // ---------------- pomoćne: fabrikovani inspector JSON ----------------

    @SuppressWarnings("unchecked")
    private static InspectTool.Result result(String json) {
        return new InspectTool.Result(0, (Map<String, Object>) Json.parse(json), "");
    }

    private static InspectTool.Result corrupt() {
        return new InspectTool.Result(3, (Map<String, Object>) Json.parse("{\"status\":\"CORRUPT\",\"recovery\":{\"outcome\":\"FAILS\"},\"segments\":[]}"), "");
    }

    private static InspectTool.Result framesJson(List<Long> sequences, int unused) {
        StringBuilder f = new StringBuilder();
        for (int i = 0; i < sequences.size(); i++) {
            f.append(i > 0 ? "," : "").append("{\"offset\":").append(24 + i * 37).append(",\"sequence\":").append(sequences.get(i))
                    .append(",\"kind\":\"PUT\",\"key\":\"k").append(i).append("\"}");
        }
        return result("{\"status\":\"VALID\",\"segments\":[{\"file\":\"wal-00000000000000000001.log\",\"recordCount\":" + sequences.size()
                + ",\"frames\":[" + f + "]}]}");
    }

    private static InspectTool.Result walJson(String status, String classification, long records, long size) {
        return result("{\"status\":\"" + status + "\",\"segments\":[{\"file\":\"wal-00000000000000000001.log\",\"classification\":\""
                + classification + "\",\"recordCount\":" + records + ",\"sizeBytes\":" + size + "}]}");
    }

    private static InspectTool.Result crashLog(String status, long validLength, long size, long validLen2, long records, List<Long> sequences) {
        StringBuilder f = new StringBuilder();
        for (int i = 0; i < sequences.size(); i++) {
            f.append(i > 0 ? "," : "").append("{\"sequence\":").append(sequences.get(i)).append(",\"kind\":\"PUT\",\"key\":\"k\"}");
        }
        return result("{\"status\":\"" + status + "\",\"segments\":[{\"file\":\"wal-00000000000000000001.log\",\"id\":1,\"sizeBytes\":" + size
                + ",\"recordCount\":" + records + ",\"validLength\":" + validLen2 + ",\"frames\":[" + f + "]},"
                + "{\"file\":\"wal-00000000000000000002.log\",\"id\":2,\"sizeBytes\":24,\"recordCount\":0,\"validLength\":24}]}");
    }
}
