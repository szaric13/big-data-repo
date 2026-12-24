package dlsm.studenttests;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.FakeResponses.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-API-004 i CP1-API-005: fabrikovana pogrešna opažanja (izgubljena uspešna mutacija, nemoguć
 * redosled, nemoguća mešavina snapshot-a, duplikati, pogrešan redosled ključeva, pogrešan fizički zapis) moraju da obore
 * oracle ({@link ScenarioFailure}); tačna opažanja moraju da prođu.
 */
class ConcurrencyOracleSelfCheckTest {

    private static final byte[] VA = {1};
    private static final byte[] VB = {2, 2};
    private static final byte[] VC = {3, 3, 3};
    private static final String RID = "CP1-API-005-scan.s1";

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    private static OpLog.Op op(String id, long invoked, long completed, ClientOutcome outcome) {
        return new OpLog.Op(id, "client-" + id, "PUT", "alpha", 1, invoked, completed, outcome);
    }

    private static Map<String, byte[]> values() {
        return Map.of("A", VA, "B", VB, "C", VC);
    }

    // ---------------- API-004: logički redosled ----------------

    @Test
    void overlappingWritesAllowTheProvenOrderOnly() {
        List<OpLog.Op> ops = List.of(op("A", 1, 3, ClientOutcome.SUCCESS), op("B", 2, 4, ClientOutcome.SUCCESS));
        List<String[]> proven = List.<String[]>of(new String[]{"A", "B"});
        ApiOracles.checkWriteOrder(ops, values(), proven, VB, "x");
        fails("linearized before a later write", () -> ApiOracles.checkWriteOrder(ops, values(), proven, VA, "x"));
    }

    @Test
    void withoutProofBothOrdersOfOverlappingWritesAreAllowed() {
        List<OpLog.Op> ops = List.of(op("A", 1, 4, ClientOutcome.SUCCESS), op("B", 2, 3, ClientOutcome.SUCCESS));
        ApiOracles.checkWriteOrder(ops, values(), List.of(), VA, "x");
        ApiOracles.checkWriteOrder(ops, values(), List.of(), VB, "x");
    }

    @Test
    void anImpossibleOrderAgainstRealTimePrecedenceIsRejected() {
        List<OpLog.Op> ops = List.of(op("A", 1, 2, ClientOutcome.SUCCESS), op("B", 3, 4, ClientOutcome.SUCCESS));
        ApiOracles.checkWriteOrder(ops, values(), List.of(), VB, "x");
        fails("linearized before a later write", () -> ApiOracles.checkWriteOrder(ops, values(), List.of(), VA, "x"));
    }

    @Test
    void aLostSuccessfulMutationIsRejected() {
        List<OpLog.Op> ops = List.of(op("A", 1, 3, ClientOutcome.SUCCESS), op("B", 2, 4, ClientOutcome.SUCCESS));
        fails("value of no write", () -> ApiOracles.checkWriteOrder(ops, values(), List.of(), VC, "x"));
    }

    @Test
    void aWriteThatDidNotSucceedOrNeverCompletedIsRejected() {
        fails("must not be lost", () -> ApiOracles.checkWriteOrder(
                List.of(op("A", 1, 3, ClientOutcome.TIMEOUT), op("B", 2, 4, ClientOutcome.SUCCESS)), values(), List.of(), VB, "x"));
        fails("never completed", () -> ApiOracles.checkWriteOrder(
                List.of(op("A", 1, -1, null), op("B", 2, 4, ClientOutcome.SUCCESS)), values(), List.of(), VB, "x"));
    }

    @Test
    void aProofContradictingTheInvocationTicksIsRejected() {
        List<OpLog.Op> ops = List.of(op("A", 2, 3, ClientOutcome.SUCCESS), op("B", 1, 4, ClientOutcome.SUCCESS));
        fails("was invoked first", () -> ApiOracles.checkWriteOrder(ops, values(), List.<String[]>of(new String[]{"A", "B"}), VB, "x"));
    }

    @Test
    void threeOverlappingWritesWithAProvenChainAllowOnlyTheLastOfTheChain() {
        List<OpLog.Op> ops = List.of(op("A", 1, 5, ClientOutcome.SUCCESS), op("B", 2, 6, ClientOutcome.SUCCESS),
                op("C", 3, 7, ClientOutcome.SUCCESS));
        List<String[]> proven = List.<String[]>of(new String[]{"A", "B"});
        ApiOracles.checkWriteOrder(ops, values(), proven, VB, "x");
        ApiOracles.checkWriteOrder(ops, values(), proven, VC, "x");
        fails("linearized before", () -> ApiOracles.checkWriteOrder(ops, values(), proven, VA, "x"));
    }

    // ---------------- API-004: fizički WAL i SSTable ----------------

    private static Map<String, Object> frame(long seq, String kind, String key, long len, String checksum, boolean damaged) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("offset", 0L);
        f.put("sequence", seq);
        f.put("kind", kind);
        f.put("key", key);
        f.put("valueLength", len);
        f.put("checksum", checksum);
        f.put("damaged", damaged);
        return f;
    }

    private static Map<String, Object> wal(String status, String classification, List<Map<String, Object>> frames) {
        Map<String, Object> seg = new LinkedHashMap<>();
        seg.put("id", 1L);
        seg.put("classification", classification);
        seg.put("frames", new ArrayList<Object>(frames));
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("status", status);
        w.put("segments", new ArrayList<Object>(List.of(seg)));
        return w;
    }

    private static Map<String, Object> goodWal() {
        return wal("VALID", "VALID", List.of(frame(1, "PUT", "alpha", 1, "OK", false), frame(2, "PUT", "alpha", 2, "OK", false)));
    }

    @Test
    void aCorrectWalPasses() {
        ApiOracles.checkWalFrames(goodWal(), "alpha", List.of(1, 2));
    }

    @Test
    void aWalWithTheWrongValueOrderIsRejected() {
        fails("earlier write must have the smaller sequence", () -> ApiOracles.checkWalFrames(goodWal(), "alpha", List.of(2, 1)));
    }

    @Test
    void aWalWithNonIncreasingSequencesIsRejected() {
        Map<String, Object> w = wal("VALID", "VALID", List.of(frame(2, "PUT", "alpha", 1, "OK", false), frame(2, "PUT", "alpha", 2, "OK", false)));
        fails("not strictly increasing", () -> ApiOracles.checkWalFrames(w, "alpha", List.of(1, 2)));
    }

    @Test
    void tornDamagedOrForeignWalFramesAreRejected() {
        fails("not VALID", () -> ApiOracles.checkWalFrames(wal("DAMAGED", "VALID", List.of()), "alpha", List.of()));
        fails("is TORN_TAIL", () -> ApiOracles.checkWalFrames(wal("VALID", "TORN_TAIL", List.of()), "alpha", List.of()));
        fails("damaged or has a bad checksum", () -> ApiOracles.checkWalFrames(
                wal("VALID", "VALID", List.of(frame(1, "PUT", "alpha", 1, "BAD", false))), "alpha", List.of(1)));
        fails("is not a PUT of alpha", () -> ApiOracles.checkWalFrames(
                wal("VALID", "VALID", List.of(frame(1, "DELETE", "alpha", 0, "OK", false))), "alpha", List.of(0)));
        fails("is not a PUT of alpha", () -> ApiOracles.checkWalFrames(
                wal("VALID", "VALID", List.of(frame(1, "PUT", "other", 1, "OK", false))), "alpha", List.of(1)));
    }

    @Test
    void aWrongFrameCountIsRejected() {
        fails("expected 3 complete WAL frames, found 2", () -> ApiOracles.checkWalFrames(goodWal(), "alpha", List.of(1, 2, 3)));
    }

    private static Map<String, Object> sstable(String status, List<Map<String, Object>> records) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("status", status);
        t.put("records", new ArrayList<Object>(records));
        return t;
    }

    @Test
    void theWinnerRecordMustBeTheLaterPutAndUnique() {
        Map<String, Object> ok = sstable("VALID", List.of(frame(2, "PUT", "alpha", 2, "OK", false)));
        ApiOracles.checkWinnerRecord(ok, "alpha", 2, 2);
        fails("expected the PUT with sequence 2", () -> ApiOracles.checkWinnerRecord(
                sstable("VALID", List.of(frame(1, "PUT", "alpha", 1, "OK", false))), "alpha", 2, 2));
        fails("exactly one record", () -> ApiOracles.checkWinnerRecord(
                sstable("VALID", List.of(frame(1, "PUT", "alpha", 1, "OK", false), frame(2, "PUT", "alpha", 2, "OK", false))), "alpha", 2, 2));
        fails("not VALID", () -> ApiOracles.checkWinnerRecord(sstable("DAMAGED", List.of()), "alpha", 2, 2));
    }

    // ---------------- API-005: snapshot ----------------

    private static final List<ReferenceModel.Entry> SNAPSHOT = List.of(e("alpha", VA), e("gamma", VC));
    private static final List<ReferenceModel.Entry> LATER = List.of(e("alpha", VA), e("beta", VB));

    @Test
    void theExactSnapshotPasses() {
        ApiOracles.checkSnapshotScan(scan(RID, SNAPSHOT), RID, SNAPSHOT, LATER, "scan");
    }

    @Test
    void theStateAfterLaterMutationsIsForbidden() {
        fails("not its own snapshot", () -> ApiOracles.checkSnapshotScan(scan(RID, LATER), RID, SNAPSHOT, LATER, "scan"));
    }

    @Test
    void anImpossibleMixOfTwoStatesIsForbidden() {
        List<ReferenceModel.Entry> mix = List.of(e("alpha", VA), e("beta", VB), e("gamma", VC));
        fails("impossible mix", () -> ApiOracles.checkSnapshotScan(scan(RID, mix), RID, SNAPSHOT, LATER, "scan"));
    }

    @Test
    void aSnapshotMissingAKeyIsRejected() {
        fails("expected 2 items", () -> ApiOracles.checkSnapshotScan(scan(RID, List.of(e("alpha", VA))), RID, SNAPSHOT, LATER, "scan"));
    }

    @Test
    void aDuplicateKeyIsForbidden() {
        List<ReferenceModel.Entry> dup = List.of(e("alpha", VA), e("alpha", VA));
        fails("duplicate key", () -> ApiOracles.checkSnapshotScan(scan(RID, dup), RID, SNAPSHOT, LATER, "scan"));
    }

    @Test
    void keysOutOfOrderAreRejected() {
        List<ReferenceModel.Entry> unordered = List.of(e("gamma", VC), e("alpha", VA));
        fails("strictly ascending", () -> ApiOracles.checkSnapshotScan(scan(RID, unordered), RID, SNAPSHOT, LATER, "scan"));
    }

    @Test
    void aWrongValueInTheSnapshotIsRejected() {
        fails("value bytes differ", () -> ApiOracles.checkSnapshotScan(
                scan(RID, List.of(e("alpha", VB), e("gamma", VC))), RID, SNAPSHOT, LATER, "scan"));
    }
}
