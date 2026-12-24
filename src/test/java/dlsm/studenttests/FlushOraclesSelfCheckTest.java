package dlsm.studenttests;

import dlsm.engine.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static dlsm.studenttests.FakeResponses.raw;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-FLS-001..003 sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati
 * {@link ScenarioFailure} sa imenovanim pravilom; tačna opažanja moraju proći. Ovo dokazuje oracle, ne engine.
 */
class FlushOraclesSelfCheckTest {

    private static final String RID = "CP1-FLS-001-flush1.s1";
    private static final FlushOracles.ManifestView M0 = new FlushOracles.ManifestView(0, 1, 0, List.of());
    private static final FlushOracles.ManifestView M1 = new FlushOracles.ManifestView(1, 2, 12, List.of(1L));

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    private static KvClient.Response flush(String result, long target, String ids, long gen, long through) {
        return raw(200, "{\"status\":\"OK\",\"operation\":\"FLUSH\",\"requestId\":\"" + RID + "\",\"result\":\"" + result + "\",\"targetSequence\":"
                + target + ",\"publishedTableIds\":" + ids + ",\"manifestGeneration\":" + gen + ",\"flushedThroughSequence\":" + through + "}");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> status(long gen, long through, String tables, String immutable, String wal, long attempts, long pubs) {
        return (Map<String, Object>) Json.parse("{\"lifecycle\":\"READY\",\"lastFatalError\":null,\"immutableMemtable\":" + immutable
                + ",\"manifest\":{\"generation\":" + gen + ",\"nextTableId\":9,\"flushedThroughSequence\":" + through + ",\"sstableCount\":"
                + (tables.equals("[]") ? 0 : tables.split("\\},\\{").length) + "},\"sstables\":" + tables + ",\"walSegments\":" + wal
                + ",\"stats\":{\"resetEpoch\":0,\"flushAttempts\":" + attempts + ",\"flushPublications\":" + pubs
                + ",\"walRecordsReplayed\":4,\"temporaryFilesRemoved\":0,\"orphanFilesRemoved\":0}}");
    }

    private static final String T1 = "[{\"tableId\":1}]";
    private static final String WAL_ACTIVE = "[{\"segmentId\":3,\"role\":\"ACTIVE\",\"minSequence\":null,\"maxSequence\":null}]";

    @Test
    void firstFlushAcceptsThePublishedAnswerAndRejectsEveryWrongOne() {
        FlushOracles.flushPublished(flush("PUBLISHED", 12, "[1]", 1, 12), RID, 12, M0);
        FlushOracles.flushPublished(flush("PUBLISHED", 12, "[1]", 1, 15), RID, 12, M0);    // high-water may exceed T
        fails("expected PUBLISHED", () -> FlushOracles.flushPublished(flush("NO_OP", 12, "[]", 0, 0), RID, 12, M0));
        fails("targetSequence", () -> FlushOracles.flushPublished(flush("PUBLISHED", 11, "[1]", 1, 12), RID, 12, M0));
        fails("empty publishedTableIds", () -> FlushOracles.flushPublished(flush("PUBLISHED", 12, "[]", 1, 12), RID, 12, M0));
        fails("did not grow", () -> FlushOracles.flushPublished(flush("PUBLISHED", 12, "[1]", 0, 12), RID, 12, M0));
        fails("below the target", () -> FlushOracles.flushPublished(flush("PUBLISHED", 12, "[1]", 1, 11), RID, 12, M0));
        fails("requestId not echoed", () -> FlushOracles.flushPublished(flush("PUBLISHED", 12, "[1]", 1, 12), "other", 12, M0));
    }

    @Test
    void aNoOpWithAGrowingGenerationOrTablesOrAnUncoveredTargetIsRejected() {
        FlushOracles.flushNoOp(flush("NO_OP", 12, "[]", 1, 12), RID, M1);
        fails("generation changed", () -> FlushOracles.flushNoOp(flush("NO_OP", 12, "[]", 2, 12), RID, M1));
        fails("lists published tables", () -> FlushOracles.flushNoOp(flush("NO_OP", 12, "[2]", 1, 12), RID, M1));
        fails("expected NO_OP", () -> FlushOracles.flushNoOp(flush("PUBLISHED", 12, "[2]", 2, 12), RID, M1));
        fails("flushedThroughSequence changed", () -> FlushOracles.flushNoOp(flush("NO_OP", 12, "[]", 1, 13), RID, M1));
        fails("was not covered", () -> FlushOracles.flushNoOp(flush("NO_OP", 20, "[]", 1, 12), RID, M1));
    }

    @Test
    void aNoOpThatStartedAnAttemptOrChangedFilesIsRejected() {
        Map<String, Object> a = status(1, 12, T1, "null", WAL_ACTIVE, 1, 1);
        FlushOracles.noOpDidNoWork(a, status(1, 12, T1, "null", WAL_ACTIVE, 1, 1), Set.of("x"), Set.of("x"));
        fails("flushAttempts", () -> FlushOracles.noOpDidNoWork(a, status(1, 12, T1, "null", WAL_ACTIVE, 2, 1), Set.of("x"), Set.of("x")));
        fails("flushPublications", () -> FlushOracles.noOpDidNoWork(a, status(1, 12, T1, "null", WAL_ACTIVE, 1, 2), Set.of("x"), Set.of("x")));
        fails("changed the SSTable files", () -> FlushOracles.noOpDidNoWork(a, status(1, 12, T1, "null", WAL_ACTIVE, 1, 1), Set.of("x"), Set.of("x", "y")));
        fails("generation", () -> FlushOracles.noOpDidNoWork(a, status(2, 12, T1, "null", WAL_ACTIVE, 1, 1), Set.of("x"), Set.of("x")));
    }

    @Test
    void publishedStateRejectsALiveOrphanAMissingTableAnImmutableMemtableAndLeftoverTemporaryFiles() {
        KvClient.Response f = flush("PUBLISHED", 12, "[1]", 1, 12);
        Map<String, Object> ok = status(1, 12, T1, "null", WAL_ACTIVE, 1, 1);
        Set<String> sst = Set.of("sst-00000000000000000001.sst");
        assertEquals(M1.generation(), FlushOracles.publishedState(ok, f, 12, sst, Set.of()).generation());
        fails("not published", () -> FlushOracles.publishedState(ok, f, 12, Set.of(sst.iterator().next(), "sst-00000000000000000007.sst"), Set.of()));
        fails("differ from the manifest", () -> FlushOracles.publishedState(ok, f, 12, Set.of(), Set.of()));
        fails("immutable MemTable", () -> FlushOracles.publishedState(status(1, 12, T1, "{\"generation\":2}", WAL_ACTIVE, 1, 1), f, 12, sst, Set.of()));
        fails("temporary files remain", () -> FlushOracles.publishedState(ok, f, 12, sst, Set.of("sst-00000000000000000002.a.tmp")));
        fails("below the flush target", () -> FlushOracles.publishedState(status(1, 5, T1, "null", WAL_ACTIVE, 1, 1), f, 12, sst, Set.of()));
        fails("references no SSTable", () -> FlushOracles.publishedState(status(1, 12, "[]", "null", WAL_ACTIVE, 1, 1), f, 12, Set.of(), Set.of()));
        Map<String, Object> inconsistent = status(1, 12, "[{\"tableId\":1},{\"tableId\":2}]", "null", WAL_ACTIVE, 1, 1);
        ((Map<String, Object>) inconsistent.get("manifest")).put("sstableCount", 1L);
        fails("internally inconsistent", () -> FlushOracles.fromStatus(inconsistent, "x"));
    }

    @Test
    void coveredWalMustBeGoneOrExplicitlyPendingAndAnUncoveredWalMustNeverBeDeleted() {
        String pending = "[{\"segmentId\":1,\"role\":\"COVERED_PENDING_DELETE\",\"minSequence\":1,\"maxSequence\":12},"
                + "{\"segmentId\":3,\"role\":\"ACTIVE\",\"minSequence\":null,\"maxSequence\":null}]";
        assertTrue(FlushOracles.coveredWalCleaned(status(1, 12, T1, "null", WAL_ACTIVE, 1, 1), Set.of(3L), 12));
        assertFalse(FlushOracles.coveredWalCleaned(status(1, 12, T1, "null", pending, 1, 1), Set.of(1L, 3L), 12), "pending is allowed, but not final");
        fails("above the high-water", () -> FlushOracles.coveredWalCleaned(status(1, 12, T1, "null", pending, 1, 1), Set.of(1L, 3L), 5));
        fails("role IMMUTABLE", () -> FlushOracles.coveredWalCleaned(status(1, 12, T1, "null",
                "[{\"segmentId\":1,\"role\":\"IMMUTABLE\",\"minSequence\":1,\"maxSequence\":12}]", 1, 1), Set.of(1L), 12));
        // nepokriven zapis 13: aktivni segment ga drži samo ako je na disku i nije označen kao pokriven
        String holds = "[{\"segmentId\":3,\"role\":\"ACTIVE\",\"minSequence\":13,\"maxSequence\":13}]";
        FlushOracles.uncoveredWalProtected(status(1, 12, T1, "null", holds, 1, 1), Set.of(3L), 13, 12);
        fails("not on disk", () -> FlushOracles.uncoveredWalProtected(status(1, 12, T1, "null", holds, 1, 1), Set.of(), 13, 12));
        fails("no WAL segment protects", () -> FlushOracles.uncoveredWalProtected(status(1, 12, T1, "null", WAL_ACTIVE, 1, 1), Set.of(3L), 13, 12));
        fails("COVERED_PENDING_DELETE", () -> FlushOracles.uncoveredWalProtected(status(1, 12, T1, "null",
                "[{\"segmentId\":3,\"role\":\"COVERED_PENDING_DELETE\",\"minSequence\":13,\"maxSequence\":13}]", 1, 1), Set.of(3L), 13, 12));
    }

    @Test
    void readsThatNeedNoSstableBlocksAreRejected() {
        FlushOracles.keyReadBlocks("k", 1, "w");
        fails("MemTable", () -> FlushOracles.keyReadBlocks("k", 0, "w"));
        FlushOracles.scanReadBlocks(2, 2, "w");
        fails("range-scan blocks", () -> FlushOracles.scanReadBlocks(0, 0, "w"));
        fails("included", () -> FlushOracles.scanReadBlocks(3, 1, "w"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sst(String records) {
        return (Map<String, Object>) Json.parse("{\"status\":\"VALID\",\"records\":" + records + "}");
    }

    @Test
    void aTableThatDoesNotHoldTheLastVersionOfEveryKeyIsRejected() {
        Map<String, FlushOracles.Version> expected = Map.of("a", new FlushOracles.Version(5, false, 3), "b", new FlushOracles.Version(6, true, 0));
        String good = "[{\"key\":\"a\",\"sequence\":5,\"kind\":\"PUT\",\"valueLength\":3,\"tombstone\":false},"
                + "{\"key\":\"b\",\"sequence\":6,\"kind\":\"DELETE\",\"valueLength\":0,\"tombstone\":true}]";
        FlushOracles.sstableHoldsFinalVersions(sst(good), 1, expected, "w");
        fails("holds", () -> FlushOracles.sstableHoldsFinalVersions(sst(good.replace("\"sequence\":5", "\"sequence\":4")), 1, expected, "w"));
        fails("holds", () -> FlushOracles.sstableHoldsFinalVersions(sst(good.replace("DELETE", "PUT").replace("\"tombstone\":true", "\"tombstone\":false")), 1, expected, "w"));
        String dup = "[{\"key\":\"a\",\"sequence\":5,\"kind\":\"PUT\",\"valueLength\":3,\"tombstone\":false},"
                + "{\"key\":\"a\",\"sequence\":5,\"kind\":\"PUT\",\"valueLength\":3,\"tombstone\":false}]";
        fails("appears twice", () -> FlushOracles.sstableHoldsFinalVersions(sst(dup), 1, expected, "w"));
        fails("is MISSING", () -> FlushOracles.sstableHoldsFinalVersions(Map.of("status", "MISSING"), 1, expected, "w"));
    }

    // ---------------- FLS-002 / FLS-003 ----------------

    private static final FlushOracles.ManifestView M = new FlushOracles.ManifestView(1, 2, 4, List.of(1L));
    private static final Set<String> M_FILES = Set.of("sst-00000000000000000001.sst");

    @Test
    void abandonedTemporaryOutputMustNeverBeFinalOrReferenced() {
        FlushOracles.abandonedBeforeFinalName(M, M, M_FILES, Set.of(), 2, "w");                                                // izlaz odsutan
        FlushOracles.abandonedBeforeFinalName(M, M, M_FILES, Set.of("sst-00000000000000000002.1a2b.tmp"), 2, "w");            // izlaz prisutan
        fails("finalized table must not exist", () -> FlushOracles.abandonedBeforeFinalName(M, M,
                Set.of(M_FILES.iterator().next(), "sst-00000000000000000002.sst"), Set.of(), 2, "w"));
        fails("not a temporary output of table 2", () -> FlushOracles.abandonedBeforeFinalName(M, M, M_FILES, Set.of("sst-00000000000000000009.x.tmp"), 2, "w"));
        fails("not a temporary output", () -> FlushOracles.abandonedBeforeFinalName(M, M, M_FILES, Set.of("junk"), 2, "w"));
        fails("generation", () -> FlushOracles.abandonedBeforeFinalName(M, new FlushOracles.ManifestView(2, 3, 4, List.of(1L, 2L)), M_FILES, Set.of(), 2, "w"));
        fails("references tables", () -> FlushOracles.abandonedBeforeFinalName(M, new FlushOracles.ManifestView(1, 2, 4, List.of(1L, 2L)), M_FILES, Set.of(), 2, "w"));
    }

    @Test
    void anOrphanIsAValidFinalFileTheManifestDoesNotReference() {
        Set<String> withOrphan = Set.of(M_FILES.iterator().next(), "sst-00000000000000000002.sst");
        FlushOracles.orphanBeforeManifest(M, M, withOrphan, Set.of(), 2, "w");
        fails("expected exactly M's files plus", () -> FlushOracles.orphanBeforeManifest(M, M, M_FILES, Set.of(), 2, "w"));
        fails("references tables", () -> FlushOracles.orphanBeforeManifest(M, new FlushOracles.ManifestView(1, 2, 4, List.of(1L, 2L)), withOrphan, Set.of(), 2, "w"));
        fails("high-water mark moved", () -> FlushOracles.orphanBeforeManifest(M, new FlushOracles.ManifestView(1, 2, 9, List.of(1L)), withOrphan, Set.of(), 2, "w"));
        fails("not empty", () -> FlushOracles.orphanBeforeManifest(M, M, withOrphan, Set.of("sst-00000000000000000002.x.tmp"), 2, "w"));
    }

    @Test
    void walThatNoLongerHoldsAnUnflushedSequenceOrHoldsItTwiceIsRejected() {
        List<WalRecoveryOracles.FrameInfo> frames = List.of(new WalRecoveryOracles.FrameInfo("f", 5, "a", "PUT"), new WalRecoveryOracles.FrameInfo("f", 6, "b", "PUT"));
        FlushOracles.walHoldsUnflushed(frames, Set.of(5L, 6L), "w");
        fails("no longer holds", () -> FlushOracles.walHoldsUnflushed(frames, Set.of(5L, 6L, 7L), "w"));
        fails("twice", () -> FlushOracles.walHoldsUnflushed(List.of(frames.get(0), frames.get(0)), Set.of(5L), "w"));
    }

    @Test
    void hookEvidenceMustNameTheHookAndTheTable() {
        String log = "noise\n{\"event\":\"failpoint.triggered\",\"failpoint\":\"flush.after-sstable-finalize.before-manifest\",\"requestId\":null,\"tableId\":2}\n";
        FlushOracles.hookReached(log, "flush.after-sstable-finalize.before-manifest", 2);
        fails("no failpoint.triggered", () -> FlushOracles.hookReached(log, "flush.after-sstable-finalize.before-manifest", 3));
        fails("no failpoint.triggered", () -> FlushOracles.hookReached(log, "sstable.after-write.before-sync", 2));
        fails("no failpoint.triggered", () -> FlushOracles.hookReached("", "x", 1));
    }

    @Test
    void aMaintenanceRequestThatGotAnAnswerIsRejected() {
        FlushOracles.noResponse(new KvClient.Attempt(null, new java.io.IOException("reset"), ClientOutcome.CONNECTION_LOST), "w");
        fails("must not succeed", () -> FlushOracles.noResponse(new KvClient.Attempt(flush("PUBLISHED", 1, "[1]", 1, 1), null, ClientOutcome.SUCCESS), "w"));
    }

    private static final FlushOracles.HeldRecovery HELD = new FlushOracles.HeldRecovery(4, 3, 8, 0, 1);
    private static final String HELD_WAL = "[{\"segmentId\":2,\"role\":\"IMMUTABLE\",\"minSequence\":5,\"maxSequence\":8},"
            + "{\"segmentId\":4,\"role\":\"ACTIVE\",\"minSequence\":null,\"maxSequence\":null}]";
    private static final String IMM = "{\"generation\":2,\"entryCount\":3,\"maxSequence\":8}";

    @SuppressWarnings("unchecked")
    private static Map<String, Object> held(long gen, long through, String tables, String imm, long replayed, long orphans, long pubs) {
        Map<String, Object> st = status(gen, through, tables, imm, HELD_WAL, 1, pubs);
        Map<String, Object> stats = (Map<String, Object>) st.get("stats");
        stats.put("walRecordsReplayed", replayed);
        stats.put("orphanFilesRemoved", orphans);
        return st;
    }

    @Test
    void heldRecoveryAcceptsTheUnchangedManifestAndRejectsEveryOrphanBasedShortcut() {
        FlushOracles.ManifestView m = new FlushOracles.ManifestView(1, 2, 4, List.of(1L));
        FlushOracles.heldRecoveryState(held(1, 4, T1, IMM, 4, 1, 0), m, HELD, Set.of(2L, 4L), "w");
        fails("high-water mark moved", () -> FlushOracles.heldRecoveryState(held(1, 8, T1, IMM, 4, 1, 0), m, HELD, Set.of(2L, 4L), "w"));
        fails("references tables", () -> FlushOracles.heldRecoveryState(held(1, 4, "[{\"tableId\":1},{\"tableId\":2}]", IMM, 4, 1, 0), m, HELD, Set.of(2L, 4L), "w"));
        fails("flushPublications", () -> FlushOracles.heldRecoveryState(held(1, 4, T1, IMM, 4, 1, 1), m, HELD, Set.of(2L, 4L), "w"));
        fails("walRecordsReplayed", () -> FlushOracles.heldRecoveryState(held(1, 4, T1, IMM, 0, 1, 0), m, HELD, Set.of(2L, 4L), "w"));
        fails("orphanFilesRemoved", () -> FlushOracles.heldRecoveryState(held(1, 4, T1, IMM, 4, 0, 0), m, HELD, Set.of(2L, 4L), "w"));
        fails("no recovered immutable", () -> FlushOracles.heldRecoveryState(held(1, 4, T1, "null", 4, 1, 0), m, HELD, Set.of(2L, 4L), "w"));
        fails("not on disk", () -> FlushOracles.heldRecoveryState(held(1, 4, T1, IMM, 4, 1, 0), m, HELD, Set.of(4L), "w"));
    }

    @Test
    void theRecoveryFlushMustSkipTheAbandonedIdAndKeepEveryEarlierTable() {
        FlushOracles.recoveryFlushPublished(M, new FlushOracles.ManifestView(2, 4, 8, List.of(1L, 3L)), 2, 8, "w");
        fails("abandoned attempt", () -> FlushOracles.recoveryFlushPublished(M, new FlushOracles.ManifestView(2, 4, 8, List.of(1L, 2L)), 2, 8, "w"));
        fails("no longer referenced", () -> FlushOracles.recoveryFlushPublished(M, new FlushOracles.ManifestView(2, 4, 8, List.of(3L)), 2, 8, "w"));
        fails("not above", () -> FlushOracles.recoveryFlushPublished(M, new FlushOracles.ManifestView(2, 4, 8, List.of(1L, 3L)), 5, 8, "w"));
        fails("one publication", () -> FlushOracles.recoveryFlushPublished(M, new FlushOracles.ManifestView(3, 4, 8, List.of(1L, 3L)), 2, 8, "w"));
        fails("expected 8", () -> FlushOracles.recoveryFlushPublished(M, new FlushOracles.ManifestView(2, 4, 6, List.of(1L, 3L)), 2, 8, "w"));
        FlushOracles.heldRecoveryFiles(M, M_FILES, Set.of("sst-00000000000000000003.x.tmp"), 2, "w");
        fails("abandoned attempt used table 2", () -> FlushOracles.heldRecoveryFiles(M, M_FILES, Set.of("sst-00000000000000000002.x.tmp"), 2, "w"));
        fails("expected exactly M's", () -> FlushOracles.heldRecoveryFiles(M, Set.of(), Set.of(), 2, "w"));
    }

    @Test
    void manifestMayNotLoseATableOrMoveBackwards() {
        FlushOracles.manifestRetains(M1, new FlushOracles.ManifestView(2, 3, 13, List.of(1L, 2L)), "w");
        fails("not referenced now", () -> FlushOracles.manifestRetains(M1, new FlushOracles.ManifestView(2, 3, 13, List.of(2L)), "w"));
        fails("backwards", () -> FlushOracles.manifestRetains(M1, new FlushOracles.ManifestView(1, 3, 5, List.of(1L)), "w"));
    }
}
