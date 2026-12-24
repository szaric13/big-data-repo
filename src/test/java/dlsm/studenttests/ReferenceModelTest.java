package dlsm.studenttests;

import org.junit.jupiter.api.Test;

import java.util.List;

import static dlsm.studenttests.CandidateSet.Mutation;
import static org.junit.jupiter.api.Assertions.*;

/** Referentni model (CP1 28.3) i skup kandidata: sekvencijalni slučajevi, granice [start,end), limit, prazna vrednost, pad. */
class ReferenceModelTest {

    private static byte[] b(int... v) {
        byte[] out = new byte[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = (byte) v[i];
        }
        return out;
    }

    @Test
    void putKeepsAProtectiveCopyOfTheBytes() {
        ReferenceModel m = new ReferenceModel();
        byte[] v = b(1, 2, 3);
        m.put("k", v);
        v[0] = 9;
        assertArrayEquals(b(1, 2, 3), m.get("k"));
        m.get("k")[1] = 9;
        assertArrayEquals(b(1, 2, 3), m.get("k"), "get must hand out a copy too");
    }

    @Test
    void emptyValueStaysPresentAndDeleteRemovesTheKey() {
        ReferenceModel m = new ReferenceModel();
        m.put("e", new byte[0]);
        assertNotNull(m.get("e"), "empty is a value, never null");
        assertEquals(0, m.get("e").length);
        assertEquals(1, m.scan("a", "z", 10).size());
        m.delete("e");
        assertNull(m.get("e"));
        assertEquals(0, m.scan("a", "z", 10).size());
        m.delete("never-existed");           // brisanje nepostojećeg je dozvoljeno
        assertEquals(0, m.size());
    }

    @Test
    void laterPutWinsAndPutAfterDeleteRevivesTheKey() {
        ReferenceModel m = new ReferenceModel();
        m.put("k", b(1));
        m.put("k", b(2));
        assertArrayEquals(b(2), m.get("k"));
        m.delete("k");
        m.put("k", b(3));
        assertArrayEquals(b(3), m.get("k"));
    }

    @Test
    void scanIsHalfOpenOrderedAndLimitCountsOnlyLiveItems() {
        ReferenceModel m = new ReferenceModel();
        for (String k : List.of("a", "alpha", "beta", "delta", "epsilon", "omega", "zulu")) {
            m.put(k, k.getBytes());
        }
        m.delete("beta");
        assertEquals(List.of("alpha", "delta", "epsilon"), keys(m.scan("alpha", "omega", 100)), "lower inclusive, upper exclusive");
        assertEquals(List.of("alpha", "delta"), keys(m.scan("alpha", "omega", 2)), "the deleted beta must not use up the limit");
        assertEquals(List.of("a"), keys(m.scan("a", "alpha", 100)));
        assertEquals(List.of("omega"), keys(m.scan("omega", "zulu", 100)));
        assertEquals(List.of(), keys(m.scan("alpha", "alpha", 100)), "start == end is empty");
        assertEquals(List.of(), keys(m.scan("omega", "alpha", 100)), "start > end is empty");
        assertEquals(List.of(), keys(m.scan("alpha", "omega", 0)), "limit 0 is empty");
    }

    @Test
    void scanOrderIsByUnsignedAsciiNotByInsertion() {
        ReferenceModel m = new ReferenceModel();
        for (String k : List.of("b", "B", "a", "A", "0")) {
            m.put(k, b(1));
        }
        assertEquals(List.of("0", "A", "B", "a", "b"), keys(m.scan("0", "z", 10)));
    }

    @Test
    void sameStateAndCopyAreIndependent() {
        ReferenceModel m = new ReferenceModel();
        m.put("k", b(1));
        ReferenceModel c = m.copy();
        assertTrue(m.sameState(c));
        c.put("k", b(2));
        assertFalse(m.sameState(c));
        assertArrayEquals(b(1), m.get("k"));
    }

    private static List<String> keys(List<ReferenceModel.Entry> entries) {
        return entries.stream().map(ReferenceModel.Entry::key).toList();
    }

    // ---------------- skup kandidata ----------------

    @Test
    void successAppliesTheMutationToEveryCandidateAndAnExplicitFailureChangesNothing() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.put("k", b(1)), ClientOutcome.SUCCESS, false);
        s.apply(Mutation.put("k", b(2)), ClientOutcome.EXPLICIT_FAILURE, false);
        assertTrue(s.exact());
        assertArrayEquals(b(1), s.only().get("k"));
    }

    @Test
    void anUncertainOutcomeKeepsBothCompleteCandidatesNeverAPartialValue() {
        for (ClientOutcome o : List.of(ClientOutcome.TIMEOUT, ClientOutcome.CONNECTION_LOST, ClientOutcome.NO_RESPONSE)) {
            CandidateSet s = new CandidateSet();
            s.apply(Mutation.put("k", b(1)), ClientOutcome.SUCCESS, false);
            s.apply(Mutation.put("k", b(2)), o, false);
            assertEquals(2, s.size(), o.name());
            List<byte[]> values = s.candidates().stream().map(m -> m.get("k")).toList();
            assertTrue(values.stream().anyMatch(v -> java.util.Arrays.equals(v, b(1))), "the state without the mutation");
            assertTrue(values.stream().anyMatch(v -> java.util.Arrays.equals(v, b(2))), "the state with the complete mutation");
        }
    }

    @Test
    void aProvenWalForceKeepsOnlyTheCandidateWithTheMutation() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.put("k", b(1)), ClientOutcome.SUCCESS, false);
        s.apply(Mutation.put("k", b(2)), ClientOutcome.CONNECTION_LOST, true);
        assertTrue(s.exact());
        assertArrayEquals(b(2), s.only().get("k"));
    }

    @Test
    void anUncertainDeleteOfAnAbsentKeyCollapsesToOneCandidate() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.delete("ghost"), ClientOutcome.TIMEOUT, false);
        assertTrue(s.exact(), "both states are identical, so there is nothing to disambiguate");
    }

    @Test
    void aSecondUncertainMutationNeedsALinearizabilityCheckerAndIsRefused() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.put("a", b(1)), ClientOutcome.TIMEOUT, false);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> s.apply(Mutation.put("b", b(2)), ClientOutcome.TIMEOUT, false));
        assertTrue(e.getMessage().contains("linearizability"), e.getMessage());
    }

    @Test
    void observationsEliminateInconsistentCandidatesAndAnImpossibleOneFails() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.put("k", b(1)), ClientOutcome.SUCCESS, false);
        s.apply(Mutation.put("k", b(2)), ClientOutcome.NO_RESPONSE, false);
        s.observeGet("k", b(2));
        assertTrue(s.exact());
        assertArrayEquals(b(2), s.only().get("k"));
        ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> s.observeGet("k", b(7)));
        assertTrue(f.getMessage().contains("none of the"), f.getMessage());
    }

    @Test
    void scanObservationAlsoEliminatesCandidates() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.put("a", b(1)), ClientOutcome.SUCCESS, false);
        s.apply(Mutation.delete("a"), ClientOutcome.TIMEOUT, false);
        s.observeScan("a", "z", 10, List.of());
        assertTrue(s.exact());
        assertNull(s.only().get("a"));
    }

    @Test
    void explicitFailureTogetherWithAProvenForceIsContradictory() {
        CandidateSet s = new CandidateSet();
        assertThrows(IllegalArgumentException.class, () -> s.apply(Mutation.put("k", b(1)), ClientOutcome.EXPLICIT_FAILURE, true));
    }

    @Test
    void theReportSummaryNeverContainsUserValues() {
        CandidateSet s = new CandidateSet();
        s.apply(Mutation.put("k", "secret-value".getBytes()), ClientOutcome.TIMEOUT, false);
        String text = s.describe().toString();
        assertFalse(text.contains("secret-value"));
        assertTrue(text.contains("sha256"));
    }

    @Test
    void outcomesAreClassifiedFromHttpAndConnectionFailures() {
        assertEquals(ClientOutcome.SUCCESS, ClientOutcome.of(FakeResponses.raw(200, "{\"status\":\"OK\"}")));
        assertEquals(ClientOutcome.EXPLICIT_FAILURE, ClientOutcome.of(FakeResponses.raw(400, "{\"code\":\"INVALID_REQUEST\"}")));
        assertEquals(ClientOutcome.EXPLICIT_FAILURE, ClientOutcome.of(FakeResponses.raw(503, "{\"code\":\"NODE_NOT_READY\"}")));
        assertEquals(ClientOutcome.TIMEOUT, ClientOutcome.of(FakeResponses.raw(504, "{\"code\":\"DEADLINE_EXCEEDED\"}")));
        assertEquals(ClientOutcome.NO_RESPONSE, ClientOutcome.of(FakeResponses.raw(500, "{\"code\":\"STORAGE_IO\"}")));
        assertEquals(ClientOutcome.TIMEOUT, ClientOutcome.of(new java.net.http.HttpTimeoutException("slow")));
        assertEquals(ClientOutcome.CONNECTION_LOST, ClientOutcome.of(new java.io.IOException("reset")));
        assertTrue(ClientOutcome.TIMEOUT.uncertain() && ClientOutcome.CONNECTION_LOST.uncertain() && ClientOutcome.NO_RESPONSE.uncertain());
        assertFalse(ClientOutcome.SUCCESS.uncertain() || ClientOutcome.EXPLICIT_FAILURE.uncertain());
    }
}
