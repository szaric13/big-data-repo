package dlsm.studenttests;

import dlsm.studenttests.FlushOracles.ManifestView;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** CP1-MDL-002: oracle kampanje padova hranjeni FABRIKOVANIM pogrešnim opažanjima; svaki mora javiti {@link ScenarioFailure}. Plan je čista funkcija seed-a. */
class CrashOraclesSelfCheckTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static ReferenceModel model(String... kv) {
        ReferenceModel m = new ReferenceModel();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(kv[i], b(kv[i + 1]));
        }
        return m;
    }

    private static void fails(Runnable r, String part) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, r::run, "the oracle must report FAILED");
        assertTrue(f.getMessage().contains(part), f.getMessage());
    }

    // ---------------- skup kandidata ----------------

    @Test
    void presenceIsDerivedFromTheHookNameOnly() {
        assertEquals(CrashOracles.Presence.ABSENT, CrashOracles.derive("wal.before-append", "CRASH"));
        assertEquals(CrashOracles.Presence.ABSENT, CrashOracles.derive("wal.after-record-prefix", "CRASH"));
        assertEquals(CrashOracles.Presence.EITHER, CrashOracles.derive("wal.after-append.before-sync", "CRASH"));
        assertEquals(CrashOracles.Presence.PRESENT, CrashOracles.derive("wal.after-sync.before-memtable", "CRASH"));
        assertEquals(CrashOracles.Presence.NO_TARGET, CrashOracles.derive("flush.after-sstable-finalize.before-manifest", "CRASH"));
        fails(() -> CrashOracles.derive("memtable.after-apply.before-response", "IO_ERROR"), "no IO_ERROR mapping");
    }

    @Test
    void aCandidateThatLostAConfirmedMutationIsRejected() {
        ReferenceModel confirmed = model("a", "1", "b", "2");
        ReferenceModel lost = model("a", "1");
        fails(() -> CrashOracles.candidatesBounded(confirmed, List.of(lost), "z", "t"), "confirmed operation is missing");
    }

    @Test
    void aPartialValueOrAnImpossibleMixIsNotACandidate() {
        ReferenceModel confirmed = model("a", "1", "b", "2");
        ReferenceModel mixA = model("a", "1", "b", "2", "k", "new");
        ReferenceModel partial = model("a", "1", "b", "2");
        partial.put("a", b("1-partial"));
        // kandidat koji se razlikuje i na ključu koji nije neizvestan (a) = delimična vrednost ili mešavina
        fails(() -> CrashOracles.candidatesBounded(confirmed, List.of(mixA, partial), "k", "t"), "not the key of the uncertain mutation");
    }

    @Test
    void everythingIsAllowedAfterACrashIsRejectedBecauseTheSetIsBounded() {
        ReferenceModel c = model("a", "1");
        fails(() -> CrashOracles.candidatesBounded(c, List.of(c, c.copy(), c.copy()), "a", "t"), "unbounded set");
        fails(() -> CrashOracles.candidatesBounded(c, List.of(), "a", "t"), "unbounded set");
    }

    @Test
    void aSetThatStaysBranchedAfterTheWholeKeySpaceWasReadIsRejected() {
        ReferenceModel without = model("a", "1");
        ReferenceModel with = model("a", "1", "k", "v");
        fails(() -> CrashOracles.resolved(List.of(without, with), without, null, "t"), "candidates remain");
    }

    @Test
    void aCompleteFrameThatDidNotSurviveOrAMissingOneThatAppearedIsRejected() {
        ReferenceModel without = model("a", "1");
        ReferenceModel with = model("a", "1", "k", "v");
        fails(() -> CrashOracles.resolved(List.of(without), without, Boolean.TRUE, "t"), "must be replayed");
        fails(() -> CrashOracles.resolved(List.of(with), without, Boolean.FALSE, "t"), "cannot appear");
        assertTrue(CrashOracles.resolved(List.of(with), without, Boolean.TRUE, "t"));
        assertFalse(CrashOracles.resolved(List.of(without), without, Boolean.FALSE, "t"));
    }

    // ---------------- dokaz hook-a ----------------

    @Test
    void aHookThatWasNeverLoggedIsNotProof() {
        fails(() -> CrashOracles.hookTriggered("{\"msg\":\"nothing\"}\n", "wal.before-append", "CRASH", "rid", null, null, "t"), "wal.before-append");
    }

    // ---------------- oporavak ----------------

    private static ManifestView mv(long gen, long next, long hw, Long... ids) {
        return new ManifestView(gen, next, hw, List.of(ids));
    }

    private static CrashOracles.Recovered rec(long replayed, long attempts, long torn, long orph, long tmp, long next, long wal, ManifestView m, String mode) {
        return new CrashOracles.Recovered(replayed, attempts, attempts, torn, orph, tmp, next, wal, m, mode);
    }

    private static final CrashOracles.Expected EXP = new CrashOracles.Expected(3, false, 0, 0, 10, 4, mv(5, 6, 7, 1L, 2L));

    @Test
    void aHealthyRecoveryPassesAndEachWrongObservationFails() {
        ManifestView m = mv(5, 6, 7, 1L, 2L);
        CrashOracles.afterRestart(EXP, rec(3, 0, 0, 0, 0, 11, 5, m, "SERVING"), "ok");
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 0, 0, 0, 11, 5, m, "FAILED"), "t"), "SERVING");
        fails(() -> CrashOracles.afterRestart(EXP, rec(2, 0, 0, 0, 0, 11, 5, m, "SERVING"), "t"), "walRecordsReplayed");      // zapis preskočen
        fails(() -> CrashOracles.afterRestart(EXP, rec(4, 0, 0, 0, 0, 11, 5, m, "SERVING"), "t"), "walRecordsReplayed");      // primenjen dvaput
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 2, 0, 0, 0, 11, 5, m, "SERVING"), "t"), "appended to the WAL");     // kopije u WAL-u
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 1, 0, 0, 11, 5, m, "SERVING"), "t"), "walTornTailsTruncated");
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 0, 1, 0, 11, 5, m, "SERVING"), "t"), "orphanFilesRemoved");
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 0, 0, 1, 11, 5, m, "SERVING"), "t"), "temporaryFilesRemoved");
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 0, 0, 0, 12, 5, m, "SERVING"), "t"), "nextSequence");             // razmak ili ponovna upotreba
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 0, 0, 0, 11, 4, m, "SERVING"), "t"), "ID was reused");
        fails(() -> CrashOracles.afterRestart(EXP, rec(3, 0, 0, 0, 0, 11, 5, mv(4, 6, 7, 1L, 2L), "SERVING"), "t"), "went back");
    }

    @Test
    void aWalThatGrowsAcrossARepeatedRecoveryIsRejected() {
        CrashOracles.walNotGrown(10, 10, "t");
        CrashOracles.walNotGrown(10, 8, "t");
        fails(() -> CrashOracles.walNotGrown(10, 11, "t"), "grew");
    }

    @Test
    void anOrphanOrAReusedPublishedIdBecomingLiveIsRejected() {
        ManifestView before = mv(5, 6, 7, 1L, 2L);
        CrashOracles.newTablesAboveEverySeen(Set.of(1L, 2L, 5L), before, mv(6, 7, 7, 1L, 2L, 6L), "ok");
        fails(() -> CrashOracles.newTablesAboveEverySeen(Set.of(1L, 2L, 5L), before, mv(6, 7, 7, 1L, 2L, 5L), "t"), "orphan became live");
    }

    // ---------------- oštećenje i vlasništvo ----------------

    @Test
    void aReducedModelOrADroppedDamageIsRejected() {
        CrashOracles.notDiminished("aa", "aa", "ok");
        fails(() -> CrashOracles.notDiminished("aa", "bb", "t"), "reduced or changed model");
    }

    private static SstPhase2Oracles.Startup startup(String lifecycle, int ready, int traffic) {
        return new SstPhase2Oracles.Startup(lifecycle, ready, new LinkedHashMap<>(), new LinkedHashMap<>(),
                List.of(new SstPhase2Oracles.Reply("GET k", traffic, "NODE_NOT_READY")));
    }

    @Test
    void damageThatLetsTheNodeBecomeReadyOrChangesAFileIsRejected() {
        Map<String, String> same = Map.of("wal/1.wal", "x");
        fails(() -> CrashOracles.refusedStart(startup("READY", 200, 200), same, same, "t"), "READY");
        fails(() -> CrashOracles.refusedStart(startup("FAILED", 503, 503), same, Map.of("wal/1.wal", "y"), "t"), "t");
    }

    @Test
    void aSecondProcessGainingOwnershipIsRejected() {
        Map<String, String> files = Map.of("a", "1");
        CrashOracles.ownershipExclusive(new CrashOracles.Ownership(null, true, -1, false, 200, "READY"), files, files, "ok");
        CrashOracles.ownershipExclusive(new CrashOracles.Ownership("FAILED", false, 503, false, 200, "READY"), files, files, "ok");
        fails(() -> CrashOracles.ownershipExclusive(new CrashOracles.Ownership("READY", false, 200, true, 200, "READY"), files, files, "t"), "READY");
        fails(() -> CrashOracles.ownershipExclusive(new CrashOracles.Ownership("STARTING", false, -1, false, 200, "READY"), files, files, "t"), "neither exited");
        fails(() -> CrashOracles.ownershipExclusive(new CrashOracles.Ownership(null, true, -1, false, 503, "FAILED"), files, files, "t"), "no longer ready");
        fails(() -> CrashOracles.ownershipExclusive(new CrashOracles.Ownership(null, true, -1, false, 200, "READY"), files, Map.of("a", "2"), "t"), "files");
    }

    // ---------------- pokrivenost i ponovljivost ----------------

    private static CrashOracles.Coverage fullCoverage() {
        CrashOracles.Coverage c = new CrashOracles.Coverage();
        for (String h : CrashPlan.CRASH_HOOKS) {
            for (int i = 0; i < 3; i++) {
                c.crash(h, "FLUSH");
                c.crash(h, "COMPACT");
            }
        }
        for (String h : CrashPlan.RECOVERY_HOOKS) {
            c.repeatedRecovery(h, 2);
        }
        for (String h : CrashPlan.IO_HOOKS) {
            c.io(h);
        }
        for (CrashPlan.Damage d : CrashPlan.Damage.values()) {
            c.damage(d.name());
        }
        for (CrashPlan.Guard g : CrashPlan.Guard.values()) {
            c.guard(g.name());
        }
        return c;
    }

    @Test
    void aSkippedFailpointOrTooFewCyclesInTheCoverageMapIsRejected() {
        CrashOracles.coverage(fullCoverage());
        CrashOracles.Coverage skipped = fullCoverage();
        skipped.crashByHook.put("wal.after-record-prefix", 0);
        fails(() -> CrashOracles.coverage(skipped), "never triggered");
        CrashOracles.Coverage few = fullCoverage();
        few.crashCycles = 49;
        fails(() -> CrashOracles.coverage(few), "at least 50");
        CrashOracles.Coverage once = fullCoverage();
        once.recoveryRepeats.put("recovery.after-manifest-load", 1);
        fails(() -> CrashOracles.coverage(once), "repeatedly");
        CrashOracles.Coverage noIo = fullCoverage();
        noIo.ioByHook.put("wal.before-append", 0);
        fails(() -> CrashOracles.coverage(noIo), "IO_ERROR");
        CrashOracles.Coverage noDamage = fullCoverage();
        noDamage.damageByKind.put("MANIFEST", 0);
        fails(() -> CrashOracles.coverage(noDamage), "damage cause");
        CrashOracles.Coverage noGuard = fullCoverage();
        noGuard.guards.put("SECOND_PROCESS", 0);
        fails(() -> CrashOracles.coverage(noGuard), "start-up protection");
    }

    @Test
    void aMissingCatalogHookOrActionIsRejected() {
        Map<String, Set<String>> cat = new LinkedHashMap<>();
        for (String h : CrashPlan.CRASH_HOOKS) {
            cat.put(h, Set.of("PAUSE", "CRASH", "IO_ERROR"));
        }
        CrashOracles.catalog(cat);
        Map<String, Set<String>> missing = new LinkedHashMap<>(cat);
        missing.remove("scan.after-snapshot.before-merge");
        fails(() -> CrashOracles.catalog(missing), "scan.after-snapshot.before-merge");
        Map<String, Set<String>> noCrash = new LinkedHashMap<>(cat);
        noCrash.put("wal.before-append", Set.of("PAUSE", "IO_ERROR"));
        fails(() -> CrashOracles.catalog(noCrash), "PAUSE and CRASH");
    }

    @Test
    void aSeedThatDoesNotGiveTheSamePlanOrCoverageIsRejected() {
        CrashPlan p = CrashPlan.generate(12345);
        CrashOracles.sameCoverageAsPlan(p.expectedCoverage(), new LinkedHashMap<>(p.expectedCoverage()));
        Map<String, Integer> other = new LinkedHashMap<>(p.expectedCoverage());
        other.merge("wal.before-append", 1, Integer::sum);
        fails(() -> CrashOracles.sameCoverageAsPlan(p.expectedCoverage(), other), "cannot reproduce");
        Map<String, Integer> fewer = new LinkedHashMap<>(p.expectedCoverage());
        fewer.remove("wal.before-append");
        fails(() -> CrashOracles.sameCoverageAsPlan(p.expectedCoverage(), fewer), "different hooks");
    }

    // ---------------- plan ----------------

    @Test
    void thePlanIsAPureFunctionOfTheSeedAndMeetsTheMinimaForUnsignedExtremes() {
        for (long seed : new long[] {0L, 12345L, -1L}) {
            CrashPlan a = CrashPlan.generate(seed);
            CrashPlan b = CrashPlan.generate(seed);
            assertEquals(a.canonical(), b.canonical(), "same seed, same plan");
            assertEquals(a.digest(), b.digest());
            assertEquals(a.coverageDigest(), b.coverageDigest());
            assertEquals(a.expectedCoverage(), b.expectedCoverage());
            assertTrue(a.crashCycles() >= CrashPlan.MIN_CRASH_CYCLES, seed + ": " + a.crashCycles());
            for (String h : CrashPlan.CRASH_HOOKS) {
                assertTrue(a.expectedCoverage().getOrDefault(h, 0) >= 1, h);
            }
            for (String h : CrashPlan.RECOVERY_HOOKS) {
                long crashes = a.units().stream().filter(u -> u.hook().equals(h)).mapToLong(CrashPlan.Unit::crashes).sum();
                assertTrue(crashes >= 2, h + " must have a repeated crash");
            }
            assertEquals(CrashPlan.IO_HOOKS.size(), a.io().stream().map(CrashPlan.IoIteration::hook).distinct().count());
            assertEquals(CrashPlan.Damage.values().length, a.damage().stream().map(CrashPlan.DamageIteration::kind).distinct().count());
            assertEquals(CrashPlan.Guard.values().length, a.guards().size());
        }
        assertNotEquals(CrashPlan.generate(0).digest(), CrashPlan.generate(12345).digest(), "the seed drives the plan");
    }
}
