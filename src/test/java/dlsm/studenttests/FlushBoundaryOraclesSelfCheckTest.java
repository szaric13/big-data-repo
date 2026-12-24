package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.FlushBoundaryOracles.Choice;
import dlsm.studenttests.FlushBoundaryOracles.Tail;
import dlsm.studenttests.FlushOracles.ManifestView;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static dlsm.studenttests.FakeResponses.raw;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-FLS-004..007 sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati
 * {@link ScenarioFailure} sa imenovanim pravilom; tačna opažanja moraju proći. Ovo dokazuje oracle, ne engine.
 */
class FlushBoundaryOraclesSelfCheckTest {

    private static final ManifestView M = new ManifestView(2, 3, 6, List.of(1L, 2L));
    private static final ManifestView PUBLISHED = new ManifestView(3, 4, 17, List.of(1L, 2L, 3L));

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(String lifecycle, ManifestView m, String tablesJson, String active, String immutable, String wal, long replayed,
                                              long publications, long orphans, long temps) {
        return (Map<String, Object>) Json.parse("{\"lifecycle\":\"" + lifecycle + "\",\"lastFatalError\":" + ("FAILED".equals(lifecycle) ? "{\"code\":\"X\"}" : "null")
                + ",\"engineMode\":\"SERVING\",\"writeBackpressure\":false,\"backpressuredWriters\":0,\"nextSequence\":18,\"activeMemtable\":" + active
                + ",\"immutableMemtable\":" + immutable + ",\"walSegments\":" + wal + ",\"manifest\":{\"generation\":" + m.generation() + ",\"nextTableId\":" + m.nextTableId()
                + ",\"flushedThroughSequence\":" + m.flushedThrough() + ",\"sstableCount\":" + m.tableIds().size() + "},\"sstables\":" + tablesJson
                + ",\"maintenance\":{\"operation\":\"NONE\",\"phase\":\"IDLE\"},\"stats\":{\"resetEpoch\":0,\"flushPublications\":" + publications + ",\"walRecordsReplayed\":"
                + replayed + ",\"orphanFilesRemoved\":" + orphans + ",\"temporaryFilesRemoved\":" + temps + "}}");
    }

    private static String tables(ManifestView m) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < m.tableIds().size(); i++) {
            sb.append(i > 0 ? "," : "").append("{\"tableId\":").append(m.tableIds().get(i)).append('}');
        }
        return sb.append(']').toString();
    }

    private static final String ACTIVE_EMPTY = "{\"generation\":9,\"entryCount\":0,\"logicalBytes\":0,\"rotationRequired\":false}";
    private static final String WAL_ACTIVE = "[{\"segmentId\":9,\"role\":\"ACTIVE\",\"minSequence\":null,\"maxSequence\":null}]";

    private static Map<String, Object> recovered(long replayed, long publications, long orphans, long temps, String immutable, String active) {
        return status("READY", PUBLISHED, tables(PUBLISHED), active, immutable, WAL_ACTIVE, replayed, publications, orphans, temps);
    }

    // ---------------- FLS-004 ----------------

    @Test
    void publishedBeforeWalDeleteAcceptsTheNewManifestAndRejectsTheOldOneAMissingEntryAndALowHighWater() {
        Set<String> sst = PUBLISHED.files();
        FlushBoundaryOracles.publishedBeforeWalDelete(M, PUBLISHED, 3, 17, sst, Set.of(), "w");
        FlushBoundaryOracles.publishedBeforeWalDelete(M, new ManifestView(4, 5, 20, List.of(1L, 2L, 3L)), 3, 17, sst, Set.of(), "w");   // later complete generation
        fails("still generation 2", () -> FlushBoundaryOracles.publishedBeforeWalDelete(M, M, 3, 17, M.files(), Set.of(), "w"));
        fails("no longer referenced", () -> FlushBoundaryOracles.publishedBeforeWalDelete(M, new ManifestView(3, 4, 17, List.of(2L, 3L)), 3, 17,
                Set.of(VolumeFiles.sstName(2), VolumeFiles.sstName(3)), Set.of(), "w"));
        fails("does not reference the table 3", () -> FlushBoundaryOracles.publishedBeforeWalDelete(M, new ManifestView(3, 4, 17, List.of(1L, 2L)), 3, 17,
                M.files(), Set.of(), "w"));
        fails("does not cover sequence 17", () -> FlushBoundaryOracles.publishedBeforeWalDelete(M, new ManifestView(3, 4, 16, List.of(1L, 2L, 3L)), 3, 17, sst, Set.of(), "w"));
        fails("differ from the manifest", () -> FlushBoundaryOracles.publishedBeforeWalDelete(M, PUBLISHED, 3, 17, M.files(), Set.of(), "w"));
        fails("temporary files remain", () -> FlushBoundaryOracles.publishedBeforeWalDelete(M, PUBLISHED, 3, 17, sst, Set.of("x.tmp"), "w"));
    }

    @Test
    void recoveryMustApplyOnlyTheUncoveredTailAndNeverAFlushedRecordTwice() {
        // sve pokriveno: ništa se ne primenjuje, nema nepromenljive generacije
        FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(0, 0, 0, 0, "null", ACTIVE_EMPTY), PUBLISHED, Tail.NONE, "w");
        // dvostruka primena pokrivenih zapisa: brojač replay-a je veći od repa
        fails("applied again as new work", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(11, 0, 0, 0, "null", ACTIVE_EMPTY), PUBLISHED, Tail.NONE, "w"));
        fails("applied again", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(14, 0, 0, 0, "null", ACTIVE_EMPTY), PUBLISHED, new Tail(3, 3, 20), "w"));
        // oporavljena MemTable koja ipak sadrži pokriven zapis
        fails("a covered record was applied again", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(0, 0, 0, 0,
                "{\"generation\":8,\"entryCount\":4,\"minSequence\":7,\"maxSequence\":17}", ACTIVE_EMPTY), PUBLISHED, Tail.NONE, "w"));
        // rep sa tačnim opsegom iznad granice prolazi, a sa pokrivenim minimumom ne
        String imm = "{\"generation\":8,\"entryCount\":3,\"minSequence\":18,\"maxSequence\":20}";
        FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(3, 0, 0, 0, imm, ACTIVE_EMPTY), PUBLISHED, new Tail(3, 3, 20), "w");
        fails("at or below the high-water mark", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(3, 0, 0, 0,
                "{\"generation\":8,\"entryCount\":3,\"minSequence\":17,\"maxSequence\":20}", ACTIVE_EMPTY), PUBLISHED, new Tail(3, 3, 20), "w"));
        fails("no recovered generation", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(3, 0, 0, 0, "null", ACTIVE_EMPTY), PUBLISHED, new Tail(3, 3, 20), "w"));
        // objavljena tabela ne sme da bude orphan ni privremeni fajl; recovery ne objavljuje; stari manifest
        fails("orphanFilesRemoved", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(0, 0, 1, 0, "null", ACTIVE_EMPTY), PUBLISHED, Tail.NONE, "w"));
        fails("temporaryFilesRemoved", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(0, 0, 0, 1, "null", ACTIVE_EMPTY), PUBLISHED, Tail.NONE, "w"));
        fails("flushPublications", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(recovered(0, 1, 0, 0, "null", ACTIVE_EMPTY), PUBLISHED, Tail.NONE, "w"));
        fails("generation 2", () -> FlushBoundaryOracles.recoveryAppliedOnlyTheTail(status("READY", M, tables(M), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0),
                PUBLISHED, Tail.NONE, "w"));
    }

    @Test
    void theCoveredWalMustDisappearAndAnUncoveredSegmentMustNeverBeMarkedForDeletionOrBeMissing() {
        String covered = "[{\"segmentId\":4,\"role\":\"COVERED_PENDING_DELETE\",\"minSequence\":7,\"maxSequence\":17},{\"segmentId\":9,\"role\":\"ACTIVE\",\"minSequence\":null,\"maxSequence\":null}]";
        Map<String, Object> pending = status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null", covered, 0, 0, 0, 0);
        assertFalse(FlushBoundaryOracles.coveredWalGone(pending, Set.of(4L, 9L), 17), "a covered segment that still exists is not cleaned yet");
        assertTrue(FlushBoundaryOracles.coveredWalGone(status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0), Set.of(9L), 17));
        assertFalse(FlushBoundaryOracles.coveredWalGone(status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0), Set.of(4L, 9L), 17),
                "the status disagrees with the files on disk");
        fails("above the high-water mark", () -> FlushBoundaryOracles.coveredWalGone(pending, Set.of(4L, 9L), 16));
        // obrisan nepokriveni WAL: nijedan segment ne štiti redni broj 18 (oracle iz FLS-001..003 koji deli i FLS-004)
        fails("an uncovered WAL was deleted", () -> FlushOracles.uncoveredWalProtected(status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0),
                Set.of(9L), 18, 17));
        fails("is marked COVERED_PENDING_DELETE", () -> FlushOracles.uncoveredWalProtected(status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null",
                "[{\"segmentId\":4,\"role\":\"COVERED_PENDING_DELETE\",\"minSequence\":7,\"maxSequence\":20}]", 0, 0, 0, 0), Set.of(4L), 18, 17));
        fails("is not on disk", () -> FlushOracles.uncoveredWalProtected(status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null",
                "[{\"segmentId\":4,\"role\":\"IMMUTABLE\",\"minSequence\":7,\"maxSequence\":20}]", 0, 0, 0, 0), Set.of(9L), 18, 17));
        FlushOracles.uncoveredWalProtected(status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, "null",
                "[{\"segmentId\":4,\"role\":\"IMMUTABLE\",\"minSequence\":7,\"maxSequence\":20}]", 0, 0, 0, 0), Set.of(4L), 18, 17);
    }

    @Test
    void hookMustBeProvenInTheLogByManifestGeneration() {
        String line = "{\"event\":\"failpoint.triggered\",\"failpoint\":\"manifest.after-rename.before-directory-sync\",\"manifestGeneration\":3}\n";
        FlushBoundaryOracles.manifestHookReached(line, "manifest.after-rename.before-directory-sync", 3);
        fails("not proven", () -> FlushBoundaryOracles.manifestHookReached(line, "manifest.after-rename.before-directory-sync", 4));
        fails("not proven", () -> FlushBoundaryOracles.manifestHookReached(line, "manifest.after-temp-sync.before-rename", 3));
        fails("not proven", () -> FlushBoundaryOracles.manifestHookReached("not json\n", "manifest.after-rename.before-directory-sync", 3));
    }

    // ---------------- FLS-005 ----------------

    @Test
    void aFlushSuccessAfterTheInjectedIoErrorIsRejected() {
        FlushBoundaryOracles.flushStorageIo(raw(500, "{\"status\":\"ERROR\",\"code\":\"STORAGE_IO\",\"message\":\"x\",\"retryable\":false}"), "w");
        fails("HTTP 200", () -> FlushBoundaryOracles.flushStorageIo(raw(200, "{\"status\":\"OK\",\"operation\":\"FLUSH\",\"result\":\"PUBLISHED\"}"), "w"));
        fails("HTTP 500 STORAGE_IO", () -> FlushBoundaryOracles.flushStorageIo(raw(504, "{\"status\":\"ERROR\",\"code\":\"DEADLINE_EXCEEDED\"}"), "w"));
        fails("HTTP 500 STORAGE_IO", () -> FlushBoundaryOracles.flushStorageIo(raw(500, "{\"status\":\"ERROR\",\"code\":\"INTERNAL\"}"), "w"));
    }

    @Test
    void theOldManifestMustStayAuthoritativeAfterAFailureBeforeTheRename() {
        byte[] same = {1, 2, 3};
        String imm = "{\"generation\":8,\"entryCount\":3,\"minSequence\":7,\"maxSequence\":17}";
        String wal = "[{\"segmentId\":4,\"role\":\"IMMUTABLE\",\"minSequence\":7,\"maxSequence\":17},{\"segmentId\":9,\"role\":\"ACTIVE\",\"minSequence\":null,\"maxSequence\":null}]";
        Map<String, Object> ok = status("READY", M, tables(M), ACTIVE_EMPTY, imm, wal, 0, 2, 0, 0);
        Set<String> sst = M.files();
        Set<Long> wals = Set.of(4L, 9L);
        FlushBoundaryOracles.unchangedAfterFailedPublish(M, ok, 2, same, same.clone(), sst, wals, Set.of(7L, 17L), "w");
        // finalizovan izlaz iznad ID dodele je bezbedan ostatak
        FlushBoundaryOracles.unchangedAfterFailedPublish(M, ok, 2, same, same.clone(), Set.of(VolumeFiles.sstName(1), VolumeFiles.sstName(2), VolumeFiles.sstName(3)), wals, Set.of(7L), "w");
        fails("MANIFEST.json changed", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, ok, 2, same, new byte[] {1, 2, 4}, sst, wals, Set.of(7L), "w"));
        fails("generation", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, status("READY", PUBLISHED, tables(PUBLISHED), ACTIVE_EMPTY, imm, wal, 0, 2, 0, 0),
                2, same, same.clone(), sst, wals, Set.of(7L), "w"));
        fails("moved without a durable rename", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, status("READY", M, tables(M), ACTIVE_EMPTY, imm, wal, 0, 3, 0, 0),
                2, same, same.clone(), sst, wals, Set.of(7L), "w"));
        fails("immutable generation is gone", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, status("READY", M, tables(M), ACTIVE_EMPTY, "null", wal, 0, 2, 0, 0),
                2, same, same.clone(), sst, wals, Set.of(7L), "w"));
        fails("was deleted", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, ok, 2, same, same.clone(), Set.of(VolumeFiles.sstName(1)), wals, Set.of(7L), "w"));
        fails("below the ID allocation", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, ok, 2, same, same.clone(),
                Set.of(VolumeFiles.sstName(1), VolumeFiles.sstName(2), VolumeFiles.sstName(0)), wals, Set.of(7L), "w"));
        fails("uncovered WAL was deleted", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, status("READY", M, tables(M), ACTIVE_EMPTY, imm,
                WAL_ACTIVE, 0, 2, 0, 0), 2, same, same.clone(), sst, Set.of(9L), Set.of(7L), "w"));
        fails("READY", () -> FlushBoundaryOracles.unchangedAfterFailedPublish(M, status("FAILED", M, tables(M), ACTIVE_EMPTY, imm, wal, 0, 2, 0, 0),
                2, same, same.clone(), sst, wals, Set.of(7L), "w"));
    }

    @Test
    void theRetryMustReturnPublishedAndANoOpIsReportedAsTheDeviation() {
        String ok = "{\"status\":\"OK\",\"operation\":\"FLUSH\",\"requestId\":\"r\",\"result\":\"PUBLISHED\",\"targetSequence\":17,\"publishedTableIds\":[3],"
                + "\"manifestGeneration\":3,\"flushedThroughSequence\":17}";
        FlushBoundaryOracles.retryPublished(raw(200, ok), "r", 17, M);
        fails("NO_OP, expected PUBLISHED", () -> FlushBoundaryOracles.retryPublished(raw(200, ok.replace("PUBLISHED", "NO_OP").replace("[3]", "[]")), "r", 17, M));
        fails("expected HTTP 200", () -> FlushBoundaryOracles.retryPublished(raw(500, "{\"status\":\"ERROR\",\"code\":\"STORAGE_IO\"}"), "r", 17, M));
    }

    // ---------------- FLS-006 ----------------

    @Test
    void bothCompleteManifestsAreAcceptedAndASyntheticThirdSetIsRejected() {
        ManifestView mNew = FlushBoundaryOracles.expectedNew(M, 3, 17);
        assertEquals(List.of(1L, 2L, 3L), mNew.tableIds());
        assertEquals(3, mNew.generation());
        assertEquals(Choice.OLD, FlushBoundaryOracles.classify(M, mNew, new ManifestView(2, 99, 6, List.of(1L, 2L)), "w"));
        assertEquals(Choice.NEW, FlushBoundaryOracles.classify(M, mNew, new ManifestView(3, 99, 17, List.of(1L, 2L, 3L)), "w"));
        fails("third, synthesized", () -> FlushBoundaryOracles.classify(M, mNew, new ManifestView(3, 4, 17, List.of(1L, 3L)), "w"));      // novi skup bez starog ulaza
        fails("third, synthesized", () -> FlushBoundaryOracles.classify(M, mNew, new ManifestView(3, 4, 6, List.of(1L, 2L, 3L)), "w"));    // nova tabela, stara granica
        fails("third, synthesized", () -> FlushBoundaryOracles.classify(M, mNew, new ManifestView(2, 3, 6, List.of(1L, 2L, 3L)), "w"));
        fails("third, synthesized", () -> FlushBoundaryOracles.classify(M, mNew, new ManifestView(4, 5, 17, List.of(1L, 2L, 3L)), "w"));
    }

    @Test
    void anOracleThatCoversOnlyOneOfTheTwoAllowedOutcomesIsRejected() {
        FlushBoundaryOracles.bothOutcomesExercised(Set.of(Choice.OLD, Choice.NEW), "w");
        fails("only [NEW] was exercised", () -> FlushBoundaryOracles.bothOutcomesExercised(Set.of(Choice.NEW), "w"));
        fails("only [OLD] was exercised", () -> FlushBoundaryOracles.bothOutcomesExercised(Set.of(Choice.OLD), "w"));
        fails("was exercised", () -> FlushBoundaryOracles.bothOutcomesExercised(Set.of(), "w"));
    }

    @Test
    void afterTheDirectorySyncFailureTheEngineMustBeFailedAndNothingMayBeDeleted() {
        Map<String, Object> failed = status("FAILED", M, tables(M), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0);
        FlushBoundaryOracles.ambiguousPublishFailed(raw(500, "{\"status\":\"ERROR\",\"code\":\"STORAGE_IO\"}"), failed, "w");
        fails("HTTP 200", () -> FlushBoundaryOracles.ambiguousPublishFailed(raw(200, "{\"result\":\"PUBLISHED\"}"), failed, "w"));
        fails("expected FAILED", () -> FlushBoundaryOracles.ambiguousPublishFailed(raw(500, "{\"code\":\"STORAGE_IO\"}"),
                status("READY", M, tables(M), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0), "w"));
        List<WalRecoveryOracles.FrameInfo> frames = List.of(new WalRecoveryOracles.FrameInfo("w", 7, "a", "PUT"), new WalRecoveryOracles.FrameInfo("w", 8, "b", "PUT"));
        Set<String> sst = PUBLISHED.files();
        FlushBoundaryOracles.nothingDeletedBeforeDirectorySync(M, 3, sst, frames, Set.of(7L, 8L), "w");
        fails("old entry", () -> FlushBoundaryOracles.nothingDeletedBeforeDirectorySync(M, 3, Set.of(VolumeFiles.sstName(2), VolumeFiles.sstName(3)), frames, Set.of(7L), "w"));
        fails("the new table", () -> FlushBoundaryOracles.nothingDeletedBeforeDirectorySync(M, 3, M.files(), frames, Set.of(7L), "w"));
        fails("no longer holds", () -> FlushBoundaryOracles.nothingDeletedBeforeDirectorySync(M, 3, sst, frames, Set.of(7L, 8L, 9L), "w"));
    }

    // ---------------- FLS-007 ----------------

    private static Map<String, Object> pausedStatus(long immutableGeneration, long activeGeneration, boolean backpressure, long writers, String roles, long nextSequence,
                                                    boolean rotationRequired, long logicalBytes) {
        Map<String, Object> st = new java.util.LinkedHashMap<>(status("READY", M, tables(M), "{\"generation\":" + activeGeneration + ",\"entryCount\":1,\"logicalBytes\":"
                + logicalBytes + ",\"rotationRequired\":" + rotationRequired + "}", "{\"generation\":" + immutableGeneration + ",\"entryCount\":1}", roles, 0, 0, 0, 0));
        st.put("writeBackpressure", backpressure);
        st.put("backpressuredWriters", writers);
        st.put("nextSequence", nextSequence);
        return st;
    }

    private static final String ONE_EACH = "[{\"segmentId\":4,\"role\":\"IMMUTABLE\"},{\"segmentId\":5,\"role\":\"ACTIVE\"}]";

    @Test
    void exactlyOneActiveAndOneImmutableMemTableAreRequiredAndASecondImmutableOneIsRejected() {
        Map<String, Object> ok = pausedStatus(1, 2, true, 1, ONE_EACH, 3, true, 1200);
        FlushBoundaryOracles.oneActiveOneImmutable(ok, 1, "w");
        fails("another immutable", () -> FlushBoundaryOracles.oneActiveOneImmutable(pausedStatus(2, 3, true, 1, ONE_EACH, 3, true, 1200), 1, "w"));   // druga rotacija
        fails("another immutable", () -> FlushBoundaryOracles.oneActiveOneImmutable(pausedStatus(1, 3, true, 1, ONE_EACH, 3, true, 1200), 1, "w"));
        fails("2 immutable", () -> FlushBoundaryOracles.oneActiveOneImmutable(pausedStatus(1, 2, true, 1,
                "[{\"segmentId\":3,\"role\":\"IMMUTABLE\"},{\"segmentId\":4,\"role\":\"IMMUTABLE\"},{\"segmentId\":5,\"role\":\"ACTIVE\"}]", 3, true, 1200), 1, "w"));
        fails("no immutable MemTable", () -> FlushBoundaryOracles.oneActiveOneImmutable(status("READY", M, tables(M), ACTIVE_EMPTY, "null", ONE_EACH, 0, 0, 0, 0), 1, "w"));
    }

    @Test
    void backpressureMustBeVisibleWithAWaitingWriterAndTheWriterMustNotBeConfirmedEarly() {
        assertTrue(FlushBoundaryOracles.backpressureVisible(pausedStatus(1, 2, true, 1, ONE_EACH, 3, true, 1200)));
        assertFalse(FlushBoundaryOracles.backpressureVisible(pausedStatus(1, 2, false, 1, ONE_EACH, 3, true, 1200)));
        assertFalse(FlushBoundaryOracles.backpressureVisible(pausedStatus(1, 2, true, 0, ONE_EACH, 3, true, 1200)));
        assertFalse(FlushBoundaryOracles.backpressureVisible(pausedStatus(1, 2, true, 1, ONE_EACH, 3, false, 100)));
        FlushBoundaryOracles.waitingWriterNotConfirmed(false, pausedStatus(1, 2, true, 1, ONE_EACH, 3, true, 1200), 3, "w");
        fails("finished before the flush was released", () -> FlushBoundaryOracles.waitingWriterNotConfirmed(true, pausedStatus(1, 2, true, 1, ONE_EACH, 3, true, 1200), 3, "w"));
        fails("consumed a sequence", () -> FlushBoundaryOracles.waitingWriterNotConfirmed(false, pausedStatus(1, 2, true, 1, ONE_EACH, 4, true, 1200), 3, "w"));
    }

    @Test
    void theThresholdOracleRequiresTheRotationFlagAndTheLogicalSize() {
        FlushBoundaryOracles.thresholdReached(pausedStatus(1, 2, false, 0, ONE_EACH, 3, true, 1200), 1100, "w");
        fails("rotationRequired=false", () -> FlushBoundaryOracles.thresholdReached(pausedStatus(1, 2, false, 0, ONE_EACH, 3, false, 1200), 1100, "w"));
        fails("1000 logical bytes", () -> FlushBoundaryOracles.thresholdReached(pausedStatus(1, 2, false, 0, ONE_EACH, 3, true, 1000), 1100, "w"));
        assertEquals(32 + 3 + 5, FlushBoundaryOracles.logicalRecordSize("kab", 5));
        assertEquals(32 + 4 + 2, FlushBoundaryOracles.logicalRecordSize("kčb", 2), "the key size counts UTF-8 bytes");
    }

    @Test
    void theWaitingWriterMustSucceedAndATimeoutIsClassifiedByItsCauseNotConfused() {
        KvClient.Attempt ok = new KvClient.Attempt(raw(200, "{\"status\":\"OK\",\"requestId\":\"r\",\"partitionId\":0,\"epoch\":0}"), null, ClientOutcome.SUCCESS);
        FlushBoundaryOracles.waitingWriterSucceeded(ok, "r", 10_000, 5_000);
        KvClient.Attempt busy = new KvClient.Attempt(raw(503, "{\"status\":\"ERROR\",\"code\":\"NODE_NOT_READY\"}"), null, null);
        KvClient.Attempt late = new KvClient.Attempt(raw(504, "{\"status\":\"ERROR\",\"code\":\"DEADLINE_EXCEEDED\"}"), null, null);
        fails("503 NODE_NOT_READY (the backpressure timeout", () -> FlushBoundaryOracles.waitingWriterSucceeded(busy, "r", 10_000, 5_000));
        fails("504 DEADLINE_EXCEEDED (its request deadline", () -> FlushBoundaryOracles.waitingWriterSucceeded(late, "r", 10_000, 5_000));
        fails("got no response", () -> FlushBoundaryOracles.waitingWriterSucceeded(new KvClient.Attempt(null, new java.io.IOException("x"), null), "r", 10_000, 5_000));
        // odluka tima: rok zahteva ne duži od backpressure roka daje 504, duži daje 503
        assertEquals("DEADLINE_EXCEEDED", FlushBoundaryOracles.expectedTimeoutCode(2_000, 5_000));
        assertEquals("DEADLINE_EXCEEDED", FlushBoundaryOracles.expectedTimeoutCode(5_000, 5_000));
        assertEquals("NODE_NOT_READY", FlushBoundaryOracles.expectedTimeoutCode(10_000, 5_000));
    }

    @Test
    void backpressureThatPersistsOrADroppedGenerationIsRejectedAfterTheRelease() {
        Map<String, Object> ok = status("READY", M, tables(M), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 2, 0, 0);
        FlushBoundaryOracles.backpressureEnded(ok, 1, "w");
        fails("backpressure persists", () -> FlushBoundaryOracles.backpressureEnded(pausedStatus(1, 2, true, 1, ONE_EACH, 3, true, 1200), 1, "w"));
        fails("flushPublications is 0", () -> FlushBoundaryOracles.backpressureEnded(status("READY", M, tables(M), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 0, 0, 0), 1, "w"));
        fails("references no table", () -> FlushBoundaryOracles.backpressureEnded(status("READY", new ManifestView(0, 1, 0, List.of()), "[]", ACTIVE_EMPTY, "null",
                WAL_ACTIVE, 0, 1, 0, 0), 1, "w"));
        fails("FAILED", () -> FlushBoundaryOracles.backpressureEnded(status("FAILED", M, tables(M), ACTIVE_EMPTY, "null", WAL_ACTIVE, 0, 2, 0, 0), 1, "w"));
    }
}
