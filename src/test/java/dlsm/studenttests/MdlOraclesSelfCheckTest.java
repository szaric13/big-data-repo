package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.FlushOracles.ManifestView;
import dlsm.studenttests.MdlOracles.Coverage;
import dlsm.studenttests.MdlOracles.MdlFailure;
import dlsm.studenttests.MdlOracles.Reject;
import dlsm.studenttests.MdlOracles.Session;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dlsm.studenttests.FakeResponses.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovere oracle-a CP1-MDL-001 sa FABRIKOVANIM pogrešnim opažanjima (bez mreže i procesa): svako mora dati {@link ScenarioFailure}
 * (obično {@link MdlFailure} sa indeksom operacije), a tačna opažanja moraju proći. Ovo dokazuje oracle i plan, ne engine.
 */
class MdlOraclesSelfCheckTest {

    private static final String[] SEEDS = {"0", "12345", "18446744073709551615"};

    private static byte[] v(String s) {
        return s.getBytes();
    }

    private static void fails(String fragment, Runnable oracle) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, oracle::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(fragment), "message was: " + f.getMessage());
    }

    private static Session sessionWith(String key, String value) {
        Session s = new Session(12345);
        s.at(0);
        s.put(key, v(value), mutationOk("r0"), "r0");
        return s;
    }

    // ---------------- čitanja se porede ODMAH ----------------

    @Test
    void anAcknowledgedMutationThatReadsAsAbsentFailsAtThatOperationWithItsIndexAndTheLastOperations() {
        Session s = sessionWith("alpha", "A1");
        s.at(1);
        MdlFailure f = assertThrows(MdlFailure.class, () -> s.get("alpha", notFound("r1"), "r1"));
        assertTrue(f.getMessage().startsWith("op #1 GET alpha"), f.getMessage());
        assertEquals(1L, f.details().get("operationIndex"));
        assertEquals("12345", f.details().get("seed"));
        assertNotNull(f.details().get("modelDigest"));
        assertFalse(((List<?>) f.details().get("lastOperations")).isEmpty());
    }

    @Test
    void aPartialValueFails() {
        Session s = sessionWith("alpha", "ABCDEF");
        s.at(1);
        fails("value bytes differ", () -> s.get("alpha", valueOk("r1", v("ABC")), "r1"));
    }

    @Test
    void anAbsentKeyThatReadsAsPresentFails() {
        Session s = new Session(1);
        s.at(0);
        fails("expected 404 NOT_FOUND", () -> s.get("ghost", valueOk("r0", v("x")), "r0"));
    }

    @Test
    void anEmptyValueIsNotAbsentAndAbsentIsNotAnEmptyValue() {
        Session s = sessionWith("alpha", "");
        s.at(1);
        s.get("alpha", valueOk("r1", new byte[0]), "r1");
        Session fresh = new Session(1);
        fresh.at(2);
        fails("expected 404", () -> fresh.get("alpha", valueOk("r2", new byte[0]), "r2"));
        fails("NOT_FOUND", () -> s.get("alpha", notFound("r3"), "r3"));
    }

    @Test
    void anInterimMismatchIsNotExcusedByAFinalStateThatAgreesWithTheModel() {
        Session s = sessionWith("alpha", "A1");
        s.at(1);
        MdlFailure f = assertThrows(MdlFailure.class, () -> s.get("alpha", valueOk("r1", v("STALE")), "r1"));
        assertEquals(1L, f.details().get("operationIndex"), "the failure carries the FIRST diverging index");
        // posle toga čak i tačan odgovor ne može da "pokrije" neuspeh: prsten i dalje nosi neuspeli korak
        assertTrue(((List<?>) f.details().get("lastOperations")).stream().anyMatch(x -> x.toString().contains("GET alpha -> HTTP 200")));
    }

    @Test
    void aScanThatReturnsAPrefixOrALostKeyOrWrongOrderFails() {
        Session s = new Session(7);
        s.at(0);
        s.put("a", v("1"), mutationOk("p0"), "p0");
        s.put("b", v("2"), mutationOk("p1"), "p1");
        s.put("c", v("3"), mutationOk("p2"), "p2");
        s.at(3);
        List<ReferenceModel.Entry> all = List.of(e("a", v("1")), e("b", v("2")), e("c", v("3")));
        s.scan("a", "z", 10, scan("r", all), "r");
        fails("expected 3 items", () -> s.scan("a", "z", 10, scan("r", all.subList(0, 2)), "r"));
        fails("expected 3 items", () -> s.scan("a", "z", 10, scan("r", List.of(all.get(0), all.get(2))), "r"));
        fails("strictly ascending", () -> s.scan("a", "z", 10, scan("r", List.of(all.get(1), all.get(0), all.get(2))), "r"));
        fails("count field", () -> s.scan("a", "z", 10, scan("r", all, 2, "[{\"partitionId\":0,\"epoch\":0}]"), "r"));
        fails("limit", () -> s.scan("a", "z", 2, scan("r", all), "r"));
    }

    @Test
    void aDeleteRemovesTheKeyFromTheModelOnlyAfterASuccessfulResponse() {
        Session s = sessionWith("alpha", "A1");
        s.at(1);
        fails("expected HTTP 200", () -> s.delete("alpha", notFound("r1"), "r1"));
        assertNotNull(s.model().get("alpha"), "a failed response must not touch the model");
        s.delete("alpha", mutationOk("r2"), "r2");
        assertNull(s.model().get("alpha"));
    }

    @Test
    void aMutationThatFailsLeavesTheModelAndTheAcceptedCountUnchanged() {
        Session s = new Session(1);
        s.at(0);
        fails("expected HTTP 200", () -> s.put("k", v("x"), raw(503, "{\"status\":\"ERROR\",\"code\":\"NODE_NOT_READY\",\"requestId\":\"r\"}"), "r"));
        assertEquals(0, s.model().size());
        assertEquals(0, s.acceptedMutations());
    }

    @Test
    void sequenceNumbersMustAdvanceByExactlyOnePerAcceptedMutation() {
        Session s = sessionWith("alpha", "A1");
        s.sequence(2);
        fails("nextSequence is 3 after 1", () -> s.sequence(3));
        fails("nextSequence is 1 after 1", () -> s.sequence(1));
    }

    // ---------------- ceo prostor ključeva ----------------

    private static MdlOracles.Reader readerOver(ReferenceModel served) {
        return new MdlOracles.Reader() {
            @Override
            public KvClient.Response get(String key, String rid) {
                byte[] b = served.get(key);
                return b == null ? notFound(rid) : valueOk(rid, b);
            }

            @Override
            public KvClient.Response scan(String start, String end, int limit, String rid) {
                return FakeResponses.scan(rid, served.scan(start, end, limit));
            }
        };
    }

    @Test
    void theFullKeySpaceVerificationPassesForAnEqualStateAndFailsForALostMutationOrAPartialValue() throws Exception {
        MdlPlan plan = MdlPlan.generate(12345);
        Session s = new Session(12345);
        s.at(0);
        int i = 0;
        for (String key : plan.keys().subList(0, 40)) {
            s.put(key, v("value-" + key), mutationOk("p" + i), "p" + i);
            i++;
        }
        s.at(41);
        int[] n = {0};
        s.verifyAll("self-check", plan.keys(), 25, readerOver(s.model().copy()), () -> "q" + n[0]++);
        ReferenceModel lost = s.model().copy();
        lost.delete(plan.keys().get(7));
        fails("GET " + plan.keys().get(7), () -> {
            try {
                s.verifyAll("self-check", plan.keys(), 25, readerOver(lost), () -> "q" + n[0]++);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        ReferenceModel partial = s.model().copy();
        partial.put(plan.keys().get(3), v("val"));
        fails("value bytes differ", () -> {
            try {
                s.verifyAll("self-check", plan.keys(), 25, readerOver(partial), () -> "q" + n[0]++);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    // ---------------- fizički snimci i odbijeni zahtevi ----------------

    private static Map<String, Object> storage(long nextSeq, long walBytes, long entries, long generation) {
        return obj("{\"lifecycle\":\"READY\",\"engineMode\":\"SERVING\",\"nextSequence\":" + nextSeq
                + ",\"activeMemtable\":{\"generation\":2,\"walSegmentId\":2,\"entryCount\":" + entries + ",\"logicalBytes\":10,\"minSequence\":1,\"maxSequence\":3},"
                + "\"immutableMemtable\":null,\"walSegments\":[{\"segmentId\":2,\"role\":\"ACTIVE\",\"minSequence\":1,\"maxSequence\":3,\"sizeBytes\":" + walBytes + "}],"
                + "\"manifest\":{\"generation\":" + generation + ",\"nextTableId\":2,\"flushedThroughSequence\":0,\"sstableCount\":0},\"sstables\":[],"
                + "\"stats\":{\"resetEpoch\":0,\"walAppendAttempts\":3,\"walAppendsCompleted\":3,\"walForceAttempts\":3,\"walForcesSucceeded\":3,"
                + "\"walBytesWritten\":" + walBytes + ",\"flushAttempts\":0,\"flushPublications\":0,\"compactionAttempts\":0,\"compactionPublications\":0}}");
    }

    private static Map<String, Object> node(long accepted) {
        return obj("{\"partitions\":[{\"partitionId\":0,\"lastAcceptedSequence\":" + accepted + ",\"lastDurableSequence\":" + accepted + "}]}");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(String json) {
        return (Map<String, Object>) Json.parse(json);
    }

    private static MdlOracles.Snapshot snap(long nextSeq, long walBytes, long entries, long generation, long diskBytes) {
        return MdlOracles.Snapshot.of(storage(nextSeq, walBytes, entries, generation), node(nextSeq - 1), Map.of("wal-00000000000000000002.log", diskBytes));
    }

    @Test
    void aRejectedRequestThatChangesTheSequenceTheWalTheMemTableOrTheManifestFails() {
        MdlOracles.Snapshot base = snap(4, 99, 3, 5, 99);
        MdlOracles.unchanged(base, snap(4, 99, 3, 5, 99), "ok");
        fails("nextSequence", () -> MdlOracles.unchanged(base, snap(5, 99, 3, 5, 99), "x"));
        fails("walSegments", () -> MdlOracles.unchanged(base, snap(4, 130, 3, 5, 99), "x"));
        fails("walFilesOnDisk", () -> MdlOracles.unchanged(base, snap(4, 99, 3, 5, 100), "x"));
        fails("activeMemtable", () -> MdlOracles.unchanged(base, snap(4, 99, 4, 5, 99), "x"));
        fails("manifest", () -> MdlOracles.unchanged(base, snap(4, 99, 3, 6, 99), "x"));
    }

    private static final java.util.function.Function<String, String> IDS = label -> "CP1-MDL-001-" + label + ".s18446744073709551615";

    private static KvClient.Response error(int status, String code, String rid) {
        return raw(status, "{\"status\":\"ERROR\",\"code\":\"" + code + "\",\"message\":\"The request is invalid.\",\"requestId\":\"" + rid
                + "\",\"retryable\":false,\"partitionId\":0,\"epoch\":0}");
    }

    @Test
    void everyValidationCaseGetsItsPrescribedErrorAndAnythingElseFails() {
        List<Reject> cases = MdlOracles.rejections(12345, IDS);
        assertTrue(cases.size() >= 60, "the validation phase is broad: " + cases.size());
        Set<String> labels = new HashSet<>();
        for (Reject c : cases) {
            assertTrue(labels.add(c.label()), "duplicate label " + c.label());
            String echo = c.validRequestId() ? c.requestId() : "srv-00000000-0000-0000-0000-000000000000";
            MdlOracles.rejection(c, error(400, c.code(), echo));
            fails("expected HTTP 400", () -> MdlOracles.rejection(c, error(200, c.code(), echo)));
            fails("expected HTTP 400", () -> MdlOracles.rejection(c, error(500, "STORAGE_IO", echo)));
            fails("expected HTTP 400", () -> MdlOracles.rejection(c, error(400, c.code().equals("INVALID_REQUEST") ? "VALUE_TOO_LARGE" : "INVALID_REQUEST", echo)));
        }
        assertTrue(cases.stream().anyMatch(c -> c.code().equals("VALUE_TOO_LARGE") && c.body().length > 349_000), "one byte over the maximum is sent");
        assertTrue(cases.stream().anyMatch(c -> !c.validRequestId()), "invalid X-Request-Id cases exist");
        for (String needle : new String[] {"base64", "key-129", "limit-zero", "limit-1001", "start-equals-end", "timeout-99", "timeout-10001", "invalid-request-id"}) {
            assertTrue(cases.stream().anyMatch(c -> c.label().contains(needle)), "missing case family " + needle);
        }
    }

    @Test
    void aRejectionMustKeepTheEnvelopeAndNeverLeakAStackTraceOrAHostPath() {
        Reject c = MdlOracles.rejections(1, IDS).get(0);
        fails("requestId not echoed", () -> MdlOracles.rejection(c, error(400, "INVALID_REQUEST", "someone-else")));
        fails("stack trace or a host path", () -> MdlOracles.rejection(c, raw(400, "{\"status\":\"ERROR\",\"code\":\"INVALID_REQUEST\",\"message\":\"boom at /home/user/x\","
                + "\"requestId\":\"" + c.requestId() + "\",\"retryable\":false,\"partitionId\":0,\"epoch\":0}")));
        fails("retryable=false", () -> MdlOracles.rejection(c, raw(400, "{\"status\":\"ERROR\",\"code\":\"INVALID_REQUEST\",\"message\":\"m\","
                + "\"requestId\":\"" + c.requestId() + "\",\"retryable\":true,\"partitionId\":0,\"epoch\":0}")));
        fails("no-store", () -> MdlOracles.rejection(c, raw(400, "{\"status\":\"ERROR\",\"code\":\"INVALID_REQUEST\",\"message\":\"m\","
                + "\"requestId\":\"" + c.requestId() + "\",\"retryable\":false,\"partitionId\":0,\"epoch\":0}", false)));
        Reject bad = MdlOracles.rejections(1, IDS).stream().filter(r -> !r.validRequestId()).findFirst().orElseThrow();
        fails("server-generated", () -> MdlOracles.rejection(bad, error(400, "INVALID_REQUEST", bad.requestId())));
        fails("server-generated", () -> MdlOracles.rejection(bad, error(400, "INVALID_REQUEST", "not valid!")));
    }

    @Test
    void requestIdsStayWithinSixtyFourCharactersForTheLargestSeed() {
        for (Reject c : MdlOracles.rejections(-1L, label -> new ScenarioContext("CP1-MDL-001", -1L, ExecutionMode.CHILD_PROCESS, java.nio.file.Path.of("."), "r", "",
                null, new Trace()).namedRequestId(label))) {
            if (c.validRequestId()) {
                assertTrue(c.requestId().length() <= 64, c.requestId());
            }
        }
        ScenarioContext ctx = new ScenarioContext("CP1-MDL-001", -1L, ExecutionMode.CHILD_PROCESS, java.nio.file.Path.of("."), "r", "", null, new Trace());
        assertTrue(ctx.requestId(99_999).length() <= 64);
    }

    // ---------------- pokrivenost ----------------

    private static Coverage cover(long ops, long puts, long dels, long gets, long scans, int keys, long fl, long cmp, long rs, long auto, long rej, long rot, boolean idle) {
        return new Coverage(ops, puts, dels, gets, scans, keys, fl, cmp, rs, auto, rej, rot, idle);
    }

    private static Coverage good() {
        return cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 6, 11, 1, 68, 100, true);
    }

    @Test
    void skippedCoverageIsAFailureNotAPass() {
        MdlOracles.coverage(good());
        fails("client operations", () -> MdlOracles.coverage(cover(9_999, 4_500, 2_000, 2_000, 1_499, 520, 25, 6, 11, 1, 68, 100, true)));
        fails("key space", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 511, 25, 6, 11, 1, 68, 100, true)));
        fails("manual flushes", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 19, 6, 11, 1, 68, 100, true)));
        fails("manual compactions", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 4, 11, 1, 68, 100, true)));
        fails("abrupt restarts", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 6, 9, 1, 68, 100, true)));
        fails("automatic compaction", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 6, 11, 0, 68, 100, true)));
        fails("validation phase rejected no request", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 6, 11, 1, 0, 100, true)));
        fails("never rotated", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 6, 11, 1, 68, 0, true)));
        fails("idle", () -> MdlOracles.coverage(cover(10_020, 4_500, 2_000, 2_000, 1_500, 520, 25, 6, 11, 1, 68, 100, false)));
        fails("departs from the documented", () -> MdlOracles.coverage(cover(10_020, 2_000, 4_500, 2_000, 1_500, 520, 25, 6, 11, 1, 68, 100, true)));
        fails("operation mix is incomplete", () -> MdlOracles.coverage(cover(10_020, 8_500, 0, 1_000, 1_000, 520, 25, 6, 11, 1, 68, 100, true)));
    }

    // ---------------- maintenance, restart, automatski compaction ----------------

    private static ManifestView mv(long gen, long next, long through, Long... ids) {
        return new ManifestView(gen, next, through, List.of(ids));
    }

    @Test
    void aRestartMustNotPromoteAnOrphanReuseItsIdLoseTablesSilentlyOrGoBackwards() {
        ManifestView pre = mv(10, 9, 100, 6L, 7L);
        Set<Long> files = Set.of(6L, 7L, 8L);   // 8 je orphan
        MdlOracles.restarted(pre, files, mv(11, 11, 120, 6L, 7L, 9L), 0, "ok");
        fails("orphan file became authoritative", () -> MdlOracles.restarted(pre, files, mv(11, 11, 120, 6L, 7L, 8L), 0, "x"));
        fails("went back", () -> MdlOracles.restarted(pre, files, mv(9, 11, 100, 6L, 7L), 0, "x"));
        fails("high-water mark went back", () -> MdlOracles.restarted(pre, files, mv(11, 11, 99, 6L, 7L), 0, "x"));
        fails("disappeared", () -> MdlOracles.restarted(pre, files, mv(11, 11, 100, 9L), 0, "x"));
        MdlOracles.restarted(pre, files, mv(11, 11, 100, 9L), 1, "a compaction explains the disappearance");
        fails("without a new manifest generation", () -> MdlOracles.restarted(pre, files, mv(10, 9, 100, 6L), 1, "x"));
    }

    @Test
    void orphansAreExactlyTheFilesTheManifestDoesNotNameAndAMissingReferencedFileFails() {
        ManifestView m = mv(3, 5, 10, 2L, 4L);
        assertEquals(Set.of(3L), MdlOracles.orphans(m, Set.of("sst-00000000000000000002.sst", "sst-00000000000000000003.sst", "sst-00000000000000000004.sst"), "x"));
        fails("file is not on the volume", () -> MdlOracles.orphans(m, Set.of("sst-00000000000000000002.sst"), "x"));
        fails("differ from the manifest", () -> MdlOracles.filesMatchManifest(m, Set.of("sst-00000000000000000002.sst"), Set.of(), "x"));
        fails("temporary files", () -> MdlOracles.filesMatchManifest(m, m.files(), Set.of("x.tmp"), "x"));
    }

    @Test
    void anAutomaticCompactionMustBeObservedWithoutAManualCallAndWithExactNumbers() {
        ManifestView before = mv(40, 50, 77, 41L, 42L, 43L);
        ManifestView after = mv(42, 52, 90, 51L);
        MdlOracles.autoCompaction(before, 41, 90, after, 0, 1, 1, 4, "ok");
        fails("not automatic", () -> MdlOracles.autoCompaction(before, 41, 90, after, 1, 1, 1, 4, "x"));
        fails("exactly one automatic", () -> MdlOracles.autoCompaction(before, 41, 90, after, 0, 0, 0, 4, "x"));
        fails("exactly one automatic", () -> MdlOracles.autoCompaction(before, 41, 90, after, 0, 1, 0, 4, "x"));
        fails("merged into one", () -> MdlOracles.autoCompaction(before, 41, 90, mv(42, 52, 90, 51L, 52L), 0, 1, 1, 4, "x"));
        fails("not a new table", () -> MdlOracles.autoCompaction(before, 41, 90, mv(42, 52, 90, 43L), 0, 1, 1, 4, "x"));
        fails("manifest generation", () -> MdlOracles.autoCompaction(before, 41, 90, mv(45, 52, 90, 51L), 0, 1, 1, 4, "x"));
        fails("high-water mark moved", () -> MdlOracles.autoCompaction(before, 41, 90, mv(42, 52, 91, 51L), 0, 1, 1, 4, "x"));
        fails("built wrongly", () -> MdlOracles.autoCompaction(mv(40, 50, 77, 41L, 42L), 41, 90, after, 0, 1, 1, 4, "x"));
    }

    @Test
    void maintenanceResponsesAreCheckedForShapeAndHybridOutputs() {
        String ok = "{\"status\":\"OK\",\"requestId\":\"r\",\"operation\":\"COMPACTION\",\"result\":\"PUBLISHED\",\"inputTableIds\":[1,2],\"outputTableId\":3,\"manifestGeneration\":6}";
        ManifestView before = mv(5, 3, 0, 1L, 2L);
        assertTrue(MdlOracles.compactResponse(raw(200, ok), "r", before, "x").published());
        fails("at least two distinct inputs", () -> MdlOracles.compactResponse(raw(200, ok.replace("[1,2]", "[1]")), "r", before, "x"));
        fails("not a new table", () -> MdlOracles.compactResponse(raw(200, ok.replace("\"outputTableId\":3", "\"outputTableId\":2")), "r", before, "x"));
        fails("did not grow", () -> MdlOracles.compactResponse(raw(200, ok.replace("\"manifestGeneration\":6", "\"manifestGeneration\":5")), "r", before, "x"));
        fails("requestId not echoed", () -> MdlOracles.compactResponse(raw(200, ok), "other", before, "x"));
        fails("expected 200", () -> MdlOracles.flushResponse(error(500, "STORAGE_IO", "r"), "r", "x"));
        String fl = "{\"status\":\"OK\",\"requestId\":\"r\",\"operation\":\"FLUSH\",\"result\":\"PUBLISHED\",\"targetSequence\":4,\"publishedTableIds\":[],\"manifestGeneration\":2,\"flushedThroughSequence\":4}";
        fails("publishedTableIds", () -> MdlOracles.flushResponse(raw(200, fl), "r", "x"));
    }

    @Test
    void idleMeansNoJobNoImmutableMemTableAndNoWalSegmentAwaitingDeletion() {
        Map<String, Object> st = storage(4, 99, 3, 5);
        st.put("maintenance", obj("{\"operation\":\"NONE\",\"phase\":\"IDLE\"}"));
        assertNull(MdlOracles.notIdle(st));
        st.put("maintenance", obj("{\"operation\":\"COMPACTION\",\"phase\":\"WRITE_OUTPUT\"}"));
        assertNotNull(MdlOracles.notIdle(st));
        st.put("maintenance", obj("{\"operation\":\"NONE\",\"phase\":\"IDLE\"}"));
        st.put("immutableMemtable", obj("{\"generation\":1}"));
        assertNotNull(MdlOracles.notIdle(st));
        st.put("immutableMemtable", null);
        st.put("walSegments", List.of(obj("{\"segmentId\":1,\"role\":\"COVERED_PENDING_DELETE\"}")));
        assertNotNull(MdlOracles.notIdle(st));
    }

    @Test
    void anOfflineWalThatNeedsRepairAfterAKillOutsideAnyMutationIsReportedBecauseNothingExplainsIt() {
        MdlOracles.walAfterKill(obj("{\"status\":\"VALID\",\"recovery\":{\"outcome\":\"STARTS\"}}"), "x");
        fails("expected VALID", () -> MdlOracles.walAfterKill(obj("{\"status\":\"TORN_TAIL\",\"recovery\":{\"outcome\":\"STARTS\"}}"), "x"));
        fails("expected VALID", () -> MdlOracles.walAfterKill(obj("{\"status\":\"CORRUPT\",\"recovery\":{\"outcome\":\"FAILS\"}}"), "x"));
    }

    // ---------------- plan i ponovljivost ----------------

    @Test
    void theSameSeedGivesTheSamePlanByteForByteAndADifferentSeedDoesNot() {
        for (String s : SEEDS) {
            long seed = Seed.parse(s);
            assertEquals(MdlPlan.generate(seed).digest(), MdlPlan.generate(seed).digest(), "seed " + s);
        }
        assertNotEquals(MdlPlan.generate(0).digest(), MdlPlan.generate(12345).digest());
        assertNotEquals(MdlPlan.generate(12345).digest(), MdlPlan.generate(-1L).digest());
        assertNotEquals(MdlPlan.generate(12345).digest(), MdlPlan.generate(12346).digest());
        // isti seed, ista operacija i ista vrednost
        MdlPlan a = MdlPlan.generate(12345);
        MdlPlan b = MdlPlan.generate(12345);
        for (int i = 0; i < a.ops().size(); i += 97) {
            assertEquals(MdlPlan.describe(a.ops().get(i)), MdlPlan.describe(b.ops().get(i)));
            if (a.ops().get(i).value() != null) {
                assertArrayEquals(a.ops().get(i).value(), b.ops().get(i).value());
            }
        }
    }

    @Test
    void thePlanMeetsTheDocumentedMinimaForTheThreeRequiredSeeds() {
        for (String s : SEEDS) {
            MdlPlan p = MdlPlan.generate(Seed.parse(s));
            assertTrue(p.ops().size() >= 10_000, s);
            assertTrue(p.keys().size() >= 512, s);
            assertTrue(p.count(MdlPlan.Maint.FLUSH) >= 20 && p.count(MdlPlan.Maint.COMPACT) >= 5 && p.count(MdlPlan.Maint.RESTART) >= 10, s);
            assertEquals(1, p.count(MdlPlan.Maint.AUTO_PROBE), s);
            double total = p.ops().size();
            assertEquals(45.0, 100 * p.count(MdlPlan.Kind.PUT) / total, 3.0, s);
            assertEquals(20.0, 100 * p.count(MdlPlan.Kind.DELETE) / total, 3.0, s);
            assertEquals(20.0, 100 * p.count(MdlPlan.Kind.GET) / total, 3.0, s);
            assertEquals(15.0, 100 * p.count(MdlPlan.Kind.SCAN) / total, 3.0, s);
            assertEquals(new ArrayList<>(new java.util.TreeSet<>(p.keys())), p.keys(), "keys are sorted and distinct, " + s);
            assertTrue(p.keys().stream().allMatch(MdlPlan::validKey), s);
            assertTrue(p.keys().stream().anyMatch(k -> k.length() == 128), "the longest allowed key is in the space, " + s);
            assertTrue(p.schedule().firstKey() >= 50 && p.schedule().lastKey() < p.ops().size() - 50, "maintenance never lands at the very edges, " + s);
            boolean empty = false;
            boolean longer = false;
            boolean binary = false;
            java.util.Set<String> shas = new HashSet<>();
            boolean repeated = false;
            for (MdlPlan.Op o : p.ops()) {
                assertTrue(MdlPlan.validKey(o.key()), s);
                if (o.kind() == MdlPlan.Kind.PUT) {
                    empty |= o.value().length == 0;
                    longer |= o.value().length > 1000;
                    for (byte x : o.value()) {
                        binary |= x == 0 || x < 0;
                    }
                    if (o.value().length > 0) {
                        repeated |= !shas.add(KvClient.sha256(o.value()));
                    }
                    assertTrue(o.value().length <= 262_144, s);
                }
                if (o.kind() == MdlPlan.Kind.SCAN) {
                    assertTrue(o.key().compareTo(o.end()) < 0 && o.limit() >= 1 && o.limit() <= 1000, MdlPlan.describe(o));
                }
            }
            assertTrue(empty && longer && binary && repeated, "empty, long, binary and repeated values all occur, " + s);
        }
    }

    private static ReferenceModel.Entry e(String k, byte[] v) {
        return FakeResponses.e(k, v);
    }
}
