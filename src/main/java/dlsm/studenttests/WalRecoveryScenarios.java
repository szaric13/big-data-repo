package dlsm.studenttests;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static dlsm.studenttests.ScenarioSupport.*;
import static dlsm.studenttests.WalFaultScenarios.BUDGET_MS;
import static dlsm.studenttests.WalFaultScenarios.confirm;
import static dlsm.studenttests.WalFaultScenarios.key;
import static dlsm.studenttests.WalFaultScenarios.segmentSize;

/**
 * CP1-WAL-005 (pad posle force-a, pre MemTable), CP1-WAL-006 (pad posle dopisivanja, pre force-a), CP1-WAL-007 (replay više
 * WAL segmenata redom) i CP1-WAL-008 (ponavljani padovi tokom oporavka), tačno po {@code docs/spec/tests/11_WAL.md}. Logika
 * provere je u {@link WalRecoveryOracles} i {@link WalOracles}; bajtovi su iz {@link WalFiles} (formula iz specifikacije) i
 * {@link WalVolumeBuilder} (nezavisan graditelj po FORMAT.md). Ključevi koje specifikacija imenuje ({@code alpha}, {@code beta},
 * {@code gamma}, {@code delta}) su doslovni; ostali ključevi i sve vrednosti potiču iz seed-a. Skeniranje {@code [a, z)}
 * obuhvata i doslovne i seed ključeve (počinju slovom {@code k}).
 */
final class WalRecoveryScenarios {

    private static final String SCAN_FROM = "a";
    private static final String SCAN_TO = "z";

    private WalRecoveryScenarios() {
    }

    // ================================================================================================================
    // CP1-WAL-005
    // ================================================================================================================

    /**
     * Čist čvor bez {@code alpha}; {@code CRASH} na {@code wal.after-sync.before-memtable} za zahtev {@code CP1-WAL-005-put.s<seed>}.
     * {@code PUT(alpha,A)} ne dobija nikakav odgovor; pre oporavka log sadrži kompletan okvir; prvi restart mora vratiti tačno {@code A},
     * ponovo primeniti zapis jednom (bez dopisivanja kopije), podići sledeći redni broj iznad njega i stvoriti nov aktivni WAL pre
     * spremnosti; drugi restart daje isto. Hook dokazuje uspešan force, pa odsustvo {@code alpha} nije dozvoljeno.
     */
    static void cp1Wal005(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();

        List<CandidateSet.Mutation> confirmed = new ArrayList<>();
        ReferenceModel model = new ReferenceModel();
        List<String> keys = new ArrayList<>(List.of("alpha"));
        int earlier = rnd.nextInt(4);                              // raniji potvrđeni zapisi (varijacija nastavnog osoblja)
        for (int i = 0; i < earlier; i++) {
            String k = key(rnd, "e" + i);
            byte[] v = SeedData.bytes(rnd, 0, 32);
            confirm(c, kv, CandidateSet.Mutation.put(k, v), ops);
            confirmed.add(CandidateSet.Mutation.put(k, v));
            model.put(k, v);
            keys.add(k);
        }
        String absentRid = c.requestId(ops.getAndIncrement());
        expectNotFound(kv.get("alpha", absentRid), absentRid, "GET alpha on the clean node (it must not exist yet)");

        byte[] a = SeedData.bytes(rnd, 1, 64);
        CandidateSet.Mutation alphaPut = CandidateSet.Mutation.put("alpha", a);
        List<CandidateSet.Mutation> withAlpha = new ArrayList<>(confirmed);
        withAlpha.add(alphaPut);
        long count = confirmed.size();                              // potvrđeni zapisi pre alpha: redni brojevi 1..count
        Map<String, Object> status = kv.storageStatus();
        long walId = activeWalSegmentId(status);
        long confirmedLength = WalFiles.segmentLength(confirmed);
        c.expect(segmentSize(status, walId) == confirmedLength && WalFiles.size(volume, walId) == confirmedLength,
                "the active WAL must have " + confirmedLength + " bytes before PUT(alpha)");
        c.note("walSegmentId", walId);
        c.note("sequenceOfAlpha", count + 1);

        c.phase("CRASH");
        String rid = c.namedRequestId("put");
        FailpointClient fp = c.failpoints(n1);
        fp.arm(c.failpointToken("crash-after-sync"), FailpointClient.Rule.crash("wal.after-sync.before-memtable").forRequest(rid));
        KvClient.Attempt attempt = kv.tryPut("alpha", a, rid);
        noAnswer(attempt, "PUT(alpha,A) at wal.after-sync.before-memtable");
        c.awaitCrash(n1, BUDGET_MS, attempt);
        c.oracle("CP1-WAL-005: the process stopped on its own and PUT(alpha) got no response (neither success nor an invented error)");

        c.phase("PRE_RECOVERY_INSPECT");
        byte[] before = Files.readAllBytes(WalFiles.walFile(volume, walId));
        Path copy = c.copyVolume(n1, "pre-recovery");
        InspectTool.Result inspected = c.inspect().runAny("wal", "--frames", "--data-dir", copy.toString());
        long totalLength = WalFiles.segmentLength(withAlpha);
        WalOracles.validInspection(inspected, WalFiles.fileName(walId), count + 1, count + 1, totalLength);
        WalOracles.framesAtOffsets(inspected, WalFiles.fileName(walId), WalFiles.layout(withAlpha));
        WalRecoveryOracles.lastFrame(WalRecoveryOracles.frames(inspected, "pre-recovery log"), "alpha", count + 1, "PUT", "pre-recovery log");
        c.oracle("CP1-WAL-005: before recovery the log holds the complete valid frame of alpha (sequence " + (count + 1) + ")");

        c.phase("FIRST_RESTART");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        Map<String, Object> st2 = kv2.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st2, WalRecoveryOracles.RecoveryExpectation.of(count + 1, 0, count + 1, walId),
                "first recovery");
        long newActive = activeWalSegmentId(st2);
        WalRecoveryOracles.freshActiveSegmentIsEmpty(WalFiles.size(volume, newActive), "first recovery, segment " + newActive);
        c.note("firstRecoveryActiveWal", newActive);
        String alphaRid = c.requestId(ops.getAndIncrement());
        WalRecoveryOracles.syncedMutationRecovered(kv2.get("alpha", alphaRid), alphaRid, a, "GET alpha after the first restart");
        model.put("alpha", a);
        verifyAll(c, kv2, model, keys, ops, "after the first restart");
        c.oracle("CP1-WAL-005: alpha=A after the first restart; the record was replayed once, nothing was appended, a new active WAL exists");

        c.phase("SECOND_RESTART");
        c.kill(n2);
        Path copy2 = c.copyVolume(n2, "after-first-recovery");
        WalRecoveryOracles.noReplayCopies(c.inspect().runAny("wal", "--frames", "--data-dir", copy2.toString()), count + 1, count + 1,
                "after the first recovery");
        Path oldFile = WalFiles.walFile(volume, walId);
        if (Files.exists(oldFile) && !Arrays.equals(before, Files.readAllBytes(oldFile))) {
            throw new ScenarioFailure("the old segment " + WalFiles.fileName(walId) + " changed during recovery: existing bytes are never rewritten");
        }
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, volume);
        c.awaitReady(n3);
        Map<String, Object> st3 = n3.client().storageStatus();
        WalRecoveryOracles.recoveryAccounting(st3, WalRecoveryOracles.RecoveryExpectation.of(-1, 0, count + 1, newActive), "second recovery");
        String alphaRid2 = c.requestId(ops.getAndIncrement());
        WalRecoveryOracles.syncedMutationRecovered(n3.client().get("alpha", alphaRid2), alphaRid2, a, "GET alpha after the second restart");
        verifyAll(c, n3.client(), model, keys, ops, "after the second restart");
        c.oracle("CP1-WAL-005: alpha=A after the second restart as well; sequence numbers and WAL IDs were not reused");
    }

    // ================================================================================================================
    // CP1-WAL-006
    // ================================================================================================================

    /**
     * Čist čvor sa potvrđenim {@code PUT(base,V)}; {@code CRASH} na {@code wal.after-append.before-sync} za zahtev
     * {@code CP1-WAL-006-put.s<seed>}. Posle prvog restarta {@code base=V}, a kandidat je ili tačno {@code C} ili odsutan (test NE
     * tvrdi ni jedno ni drugo). {@code PUT(after,R)} dobija redni broj iznad svakog zadržanog okvira; posle drugog restarta sve
     * potvrđeno opstaje, a kandidat ostaje u istom razrešenom stanju.
     */
    static void cp1Wal006(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();

        String baseKey = key(rnd, "base");
        String candKey = key(rnd, "cand");
        String afterKey = key(rnd, "after");
        byte[] v = SeedData.bytes(rnd, 1, 48);
        byte[] cand = SeedData.bytes(rnd, 1, 64);
        byte[] r = SeedData.bytes(rnd, 0, 48);
        List<CandidateSet.Mutation> confirmed = new ArrayList<>();
        confirmed.add(CandidateSet.Mutation.put(baseKey, v));
        int extra = rnd.nextInt(3);                                 // još potvrđenih zapisa (varijacija: vrsta/veličina zapisa)
        for (int i = 0; i < extra; i++) {
            confirmed.add(rnd.nextBoolean() ? CandidateSet.Mutation.put(key(rnd, "x" + i), SeedData.bytes(rnd, 0, 40))
                    : CandidateSet.Mutation.delete(key(rnd, "d" + i)));
        }
        ReferenceModel model = new ReferenceModel();
        List<String> keys = new ArrayList<>(List.of(baseKey, candKey, afterKey));
        for (CandidateSet.Mutation m : confirmed) {
            confirm(c, kv, m, ops);
            m.applyTo(model);
            if (!keys.contains(m.key())) {
                keys.add(m.key());
            }
        }
        long count = confirmed.size();
        Map<String, Object> status = kv.storageStatus();
        long walId = activeWalSegmentId(status);
        long confirmedLength = WalFiles.segmentLength(confirmed);
        c.expect(segmentSize(status, walId) == confirmedLength, "the active WAL must have " + confirmedLength + " bytes before the candidate");
        c.note("walSegmentId", walId);

        c.phase("CRASH");
        CandidateSet.Mutation candidate = CandidateSet.Mutation.put(candKey, cand);
        String rid = c.namedRequestId("put");
        c.failpoints(n1).arm(c.failpointToken("crash-before-sync"), FailpointClient.Rule.crash("wal.after-append.before-sync").forRequest(rid));
        KvClient.Attempt attempt = kv.tryPut(candKey, cand, rid);
        noAnswer(attempt, "PUT(candidate,C) at wal.after-append.before-sync");
        c.awaitCrash(n1, BUDGET_MS, attempt);
        c.oracle("CP1-WAL-006: the process stopped on its own and PUT(candidate) got no response");

        c.phase("PRE_RECOVERY_INSPECT");
        Path copy = c.copyVolume(n1, "pre-recovery");
        InspectTool.Result inspected = c.inspect().runAny("wal", "--frames", "--data-dir", copy.toString());
        boolean frameRetained = WalRecoveryOracles.preSyncInspection(inspected, WalFiles.fileName(walId), count, confirmedLength,
                WalFiles.frameLength(candidate));
        c.note("candidateFrameRetainedByTheEnvironment", frameRetained);       // samo beleška: ishod nije obavezan

        c.phase("FIRST_RESTART");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        String baseRid = c.requestId(ops.getAndIncrement());
        byte[] baseObserved = WalOracles.observedValue(kv2.get(baseKey, baseRid), baseRid, "GET base after the restart");
        String candRid = c.requestId(ops.getAndIncrement());
        byte[] candObserved = WalOracles.observedValue(kv2.get(candKey, candRid), candRid, "GET candidate after the restart");
        boolean present = WalRecoveryOracles.baseKeptAndCandidateCompleteOrAbsent(baseObserved, model.get(baseKey), candObserved, cand,
                "first restart");
        c.note("candidatePresentAfterFirstRestart", present);                  // zabeleženo, ne očekivano
        ReferenceModel resolved = model.copy();
        if (present) {
            candidate.applyTo(resolved);
        }
        verifyAllWithRange(c, kv2, resolved, keys, ops, "after the first restart");
        Map<String, Object> st2 = kv2.storageStatus();
        long highestRetained = count + (present ? 1 : 0);
        WalRecoveryOracles.recoveryAccounting(st2, WalRecoveryOracles.RecoveryExpectation.of(highestRetained, 0, highestRetained, walId),
                "first recovery");
        long nextBefore = num(st2.get("nextSequence"), "nextSequence");
        c.oracle("CP1-WAL-006: base=V kept; candidate is " + (present ? "exactly C" : "absent") + " (both are allowed); next sequence "
                + nextBefore + " is above every retained frame");

        c.phase("AFTER_MUTATION");
        String afterRid = c.requestId(ops.getAndIncrement());
        expectOk(kv2.put(afterKey, r, afterRid), afterRid, "PUT(after,R)");
        resolved.put(afterKey, r);
        Map<String, Object> st2b = kv2.storageStatus();
        long assigned = nextBefore;                                              // zahtev dobija tekući nextSequence
        c.expect(num(st2b.get("nextSequence"), "nextSequence") == nextBefore + 1,
                "PUT(after) must consume exactly the next sequence " + nextBefore);
        c.expect(Long.valueOf(assigned).equals(partition0(kv2.nodeStatus()).get("lastAcceptedSequence")),
                "PUT(after) must get the sequence " + assigned);
        WalRecoveryOracles.sequenceAboveRetained(assigned, highestRetained, "PUT(after,R)");

        c.phase("SECOND_RESTART");
        c.kill(n2);
        Path copy2 = c.copyVolume(n2, "before-second-restart");
        List<WalRecoveryOracles.FrameInfo> frames = WalRecoveryOracles.frames(c.inspect().runAny("wal", "--frames", "--data-dir",
                copy2.toString()), "log before the second restart");
        WalRecoveryOracles.noReplayCopies(c.inspect().runAny("wal", "--frames", "--data-dir", copy2.toString()), assigned,
                highestRetained + 1, "before the second restart");
        for (WalRecoveryOracles.FrameInfo f : frames) {
            if (f.sequence() != assigned) {
                WalRecoveryOracles.sequenceAboveRetained(assigned, f.sequence(), "PUT(after,R) versus the retained frame of " + f.key());
            }
        }
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, volume);
        c.awaitReady(n3);
        KvClient kv3 = n3.client();
        verifyAllWithRange(c, kv3, resolved, keys, ops, "after the second restart");
        Map<String, Object> st3 = kv3.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st3, WalRecoveryOracles.RecoveryExpectation.of(-1, 0, assigned, activeWalSegmentId(st2)),
                "second recovery");
        c.oracle("CP1-WAL-006: base=V and after=R survive; the candidate stays " + (present ? "C" : "absent") + "; no sequence was reused");
    }

    // ================================================================================================================
    // CP1-WAL-007
    // ================================================================================================================

    private enum Order {
        DUPLICATE, DECREASING
    }

    /**
     * Pripremljen volumen (nezavisni graditelj, {@link WalVolumeBuilder}): prazan manifest generacije 0 i segmenti {@code 2, 5, 9} sa
     * zapisima po zadatku; fajlovi se stvaraju redosledom koji nije redosled ID-jeva. Važeći skup: {@code alpha=A3, beta=NOT_FOUND,
     * gamma=G}, tačno šest ponovo primenjenih zapisa, {@code nextSequence=7} pre {@code PUT(delta,D)}, nov aktivni WAL iznad 9; posle
     * ubijanja i restarta i {@code delta=D}. Nezavisni podslučajevi: dupliran i opadajući redni broj preko granice segmenata (sa
     * važećim uokvirivanjem i CRC-om) ostaju nespremni, sa dijagnostikom ORDERING na tačnom segmentu i pomeraju, bez izmene fajlova.
     */
    static void cp1Wal007(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        byte[] a1 = SeedData.bytes(rnd, 1, 40);
        byte[] b1 = SeedData.bytes(rnd, 1, 40);
        byte[] a2 = SeedData.distinct(rnd, 1, 40, List.of(a1));
        byte[] g = SeedData.bytes(rnd, 0, 40);
        byte[] a3 = SeedData.distinct(rnd, 1, 40, List.of(a1, a2));
        byte[] d = SeedData.bytes(rnd, 1, 40);
        List<List<Integer>> orders = List.of(List.of(2, 0, 1), List.of(1, 2, 0), List.of(2, 1, 0), List.of(0, 2, 1), List.of(1, 0, 2));
        List<Integer> creationOrder = orders.get(rnd.nextInt(orders.size()));      // nikad rastući: listanje ≠ redosled ID-jeva
        c.note("segmentCreationOrder", creationOrder.toString());

        // ---- važeći skup ----
        c.phase("VALID_SET_PREPARE");
        List<WalVolumeBuilder.Segment> valid = segments(a1, b1, a2, g, a3);
        Path volume = c.isolatedDir("prepared-valid").resolve("data");
        WalVolumeBuilder.build(volume, "standalone", valid, creationOrder);
        Map<String, String> digests = WalFiles.walTreeDigest(volume);
        InspectTool.Result prepared = c.inspect().runAny("wal", "--frames", "--data-dir", volume.toString());
        requireValidPrepared(prepared, valid);
        c.oracle("CP1-WAL-007: the prepared volume (independent builder) is VALID: segments 2, 5, 9 with sequences 1..6 in order");

        c.phase("VALID_SET_START");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        Map<String, Object> st = kv.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st, WalRecoveryOracles.RecoveryExpectation.of(6, 0, 6, 9), "recovery of the prepared set");
        WalRecoveryOracles.nextSequenceIs(st, 7, "recovery of the prepared set (before PUT(delta))");
        long active = activeWalSegmentId(st);
        c.note("activeWalAfterRecovery", active);
        WalRecoveryOracles.freshActiveSegmentIsEmpty(WalFiles.size(volume, active), "recovery of the prepared set");
        originalsUntouched(volume, digests, active, "recovery of the prepared set");

        ReferenceModel model = new ReferenceModel();
        model.put("alpha", a3);
        model.put("gamma", g);
        List<String> keys = List.of("alpha", "beta", "gamma", "delta");
        verifyKey(c, kv, model, "alpha", ops.getAndIncrement(), "after recovery");
        verifyKey(c, kv, model, "beta", ops.getAndIncrement(), "after recovery (the tombstone at sequence 4 wins over B1)");
        verifyKey(c, kv, model, "gamma", ops.getAndIncrement(), "after recovery");
        verifyKey(c, kv, model, "delta", ops.getAndIncrement(), "after recovery (never written)");
        verifyScan(c, kv, model, SCAN_FROM, SCAN_TO, 100, ops.getAndIncrement(), "after recovery");
        c.oracle("CP1-WAL-007: alpha=A3 (highest sequence 6, not A1/A2), beta absent, gamma=G; exactly 6 records replayed, nextSequence=7, "
                + "active WAL " + active + " > 9");

        c.phase("DELTA_AND_RESTART");
        String dRid = c.requestId(ops.getAndIncrement());
        expectOk(kv.put("delta", d, dRid), dRid, "PUT(delta,D)");
        model.put("delta", d);
        WalRecoveryOracles.nextSequenceIs(kv.storageStatus(), 8, "after PUT(delta)");
        c.expect(Long.valueOf(7).equals(partition0(kv.nodeStatus()).get("lastAcceptedSequence")), "PUT(delta) must get sequence 7");
        c.kill(n1);
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        c.awaitReady(n2);
        verifyAllWithRange(c, n2.client(), model, keys, ops, "after the restart following PUT(delta)");
        WalRecoveryOracles.recoveryAccounting(n2.client().storageStatus(), WalRecoveryOracles.RecoveryExpectation.of(-1, 0, 7, active),
                "second recovery");
        c.oracle("CP1-WAL-007: after the kill and restart delta=D as well; the next sequence is above 7");

        // ---- nevažeći redosled preko granice segmenata ----
        boolean firstAtLowerBoundary = rnd.nextBoolean();
        invalidOrderSubcase(c, ops, 0, Order.DUPLICATE, firstAtLowerBoundary, creationOrder, a1, b1, a2, g, a3);
        invalidOrderSubcase(c, ops, 1, Order.DECREASING, !firstAtLowerBoundary, creationOrder, a1, b1, a2, g, a3);
        c.oracle("CP1-WAL-007: duplicate and decreasing sequence numbers across segment boundaries were refused with ORDERING diagnostics");
    }

    /** Segmenti 2, 5, 9 iz zadatka (prvi zapisi segmenata 5 i 9 imaju redne brojeve 3 i 5). */
    private static List<WalVolumeBuilder.Segment> segments(byte[] a1, byte[] b1, byte[] a2, byte[] g, byte[] a3) {
        return segmentsWith(a1, b1, a2, g, a3, 3, 5);
    }

    private static List<WalVolumeBuilder.Segment> segmentsWith(byte[] a1, byte[] b1, byte[] a2, byte[] g, byte[] a3, long firstOf5,
                                                               long firstOf9) {
        return List.of(
                new WalVolumeBuilder.Segment(2, List.of(WalVolumeBuilder.Rec.put(1, "alpha", a1), WalVolumeBuilder.Rec.put(2, "beta", b1))),
                new WalVolumeBuilder.Segment(5, List.of(WalVolumeBuilder.Rec.put(firstOf5, "alpha", a2), WalVolumeBuilder.Rec.delete(4, "beta"))),
                new WalVolumeBuilder.Segment(9, List.of(WalVolumeBuilder.Rec.put(firstOf9, "gamma", g), WalVolumeBuilder.Rec.put(6, "alpha", a3))));
    }

    private static void invalidOrderSubcase(ScenarioContext c, AtomicInteger ops, int index, Order order, boolean lowerBoundary,
                                            List<Integer> creationOrder, byte[] a1, byte[] b1, byte[] a2, byte[] g, byte[] a3)
            throws Exception {
        // granica 2 -> 5: prvi zapis segmenta 5 (inače 3) postaje 2 (dupliran) ili 1 (opadajući); granica 5 -> 9: prvi zapis segmenta 9 (inače 5)
        // postaje 4 (dupliran) ili 3 (opadajući). Redni brojevi unutar segmenta ostaju strogo rastući, pa je prvi problem baš granica.
        long first5 = 3;
        long first9 = 5;
        long badId;
        if (lowerBoundary) {
            first5 = order == Order.DUPLICATE ? 2 : 1;
            badId = 5;
        } else {
            first9 = order == Order.DUPLICATE ? 4 : 3;
            badId = 9;
        }
        String label = "invalid order subcase " + index + " (" + order + " at the boundary before segment " + badId + ")";
        c.phase("INVALID_" + index + "_PREPARE");
        List<WalVolumeBuilder.Segment> segs = segmentsWith(a1, b1, a2, g, a3, first5, first9);
        Path volume = c.isolatedDir("prepared-invalid-" + index).resolve("data");
        WalVolumeBuilder.build(volume, "standalone", segs, creationOrder);
        WalVolumeBuilder.Segment bad = segs.stream().filter(s -> s.id() == badId).findFirst().orElseThrow();
        long badOffset = WalVolumeBuilder.frameOffset(bad, 0);
        String badFile = WalVolumeBuilder.walFileName(badId);
        c.note("firstInvalidSegment", badFile);
        c.note("firstInvalidOffset", badOffset);
        Map<String, String> digestBefore = WalFiles.walTreeDigest(volume);
        Set<String> ordering = Set.of("ORDERING");

        c.phase("INVALID_" + index + "_INSPECT");
        WalOracles.corruptInspection(c.inspect().runAny("wal", "--data-dir", volume.toString()), badFile, badOffset, ordering);
        c.oracle("CP1-WAL-007 " + label + ": inspect wal reports CORRUPT/ORDERING at " + badFile + " offset " + badOffset);

        for (int attempt = 1; attempt <= 2; attempt++) {
            c.phase("INVALID_" + index + "_START_" + attempt);
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, volume);
            c.awaitLifecycle(n, Set.of("FAILED"), BUDGET_MS);
            KvClient kv = n.client();
            KvClient.Response ready = kv.adminGet("/health/ready");
            c.expect(ready.status() == 503 && "NODE_NOT_READY".equals(ready.errorCode()),
                    label + ": /health/ready must stay 503 NODE_NOT_READY, got " + ready.status() + " " + ready.errorCode());
            WalOracles.failedNodeStatus(kv.nodeStatus(), badFile, badOffset, ordering);
            c.expect("FAILED".equals(kv.storageStatus().get("engineMode")), label + ": the storage engine mode must be FAILED");
            for (String k : List.of("alpha", "beta", "gamma")) {
                String rid = c.requestId(ops.getAndIncrement());
                WalOracles.notReady(kv.get(k, rid), rid, label + ": GET " + k + " (nothing may be applied in a guessed order)");
            }
            String putRid = c.requestId(ops.getAndIncrement());
            WalOracles.notReady(kv.put("delta", new byte[] {1}, putRid), putRid, label + ": PUT");
            c.kill(n);
            WalOracles.walUntouched(digestBefore, WalFiles.walTreeDigest(volume), label + " (start " + attempt + ")");
        }
        c.oracle("CP1-WAL-007 " + label + ": FAILED with ORDERING at " + badFile + " offset " + badOffset
                + ", not ready, no KV traffic, WAL directory byte-identical (nothing sorted, nothing applied, no new segment)");
    }

    private static void requireValidPrepared(InspectTool.Result r, List<WalVolumeBuilder.Segment> segs) {
        if (r.json() == null || r.exitCode() != 0 || !"VALID".equals(r.json().get("status"))) {
            throw new ScenarioFailure("the independently built volume is not VALID for inspect wal: status "
                    + (r.json() == null ? null : r.json().get("status")) + " exit " + r.exitCode()
                    + " (the test data builder disagrees with FORMAT.md)");
        }
        List<WalRecoveryOracles.FrameInfo> frames = WalRecoveryOracles.frames(r, "prepared volume");
        List<Long> sequences = frames.stream().map(WalRecoveryOracles.FrameInfo::sequence).toList();
        if (!sequences.equals(List.of(1L, 2L, 3L, 4L, 5L, 6L))) {
            throw new ScenarioFailure("the prepared volume lists sequences " + sequences + " in segment ID order, expected 1..6");
        }
        for (WalVolumeBuilder.Segment s : segs) {
            List<CandidateSet.Mutation> muts = new ArrayList<>();
            for (WalVolumeBuilder.Rec rec : s.records()) {
                muts.add(rec.delete() ? CandidateSet.Mutation.delete(rec.key()) : CandidateSet.Mutation.put(rec.key(), rec.value()));
            }
            WalOracles.framesAtOffsets(r, WalVolumeBuilder.walFileName(s.id()), WalFiles.layout(muts));
        }
    }

    /** Pripremljeni segmenti koji još postoje posle oporavka su bajt-identični (replay čita, ne piše); novi je samo aktivni. */
    private static void originalsUntouched(Path volume, Map<String, String> original, long activeId, String when) throws IOException {
        for (Map.Entry<String, String> e : original.entrySet()) {
            Path p = WalFiles.walDir(volume).resolve(e.getKey());
            try {
                byte[] bytes = Files.readAllBytes(p);
                if (!(bytes.length + ":" + WalFiles.sha256(bytes)).equals(e.getValue())) {
                    throw new ScenarioFailure(when + ": the prepared segment " + e.getKey() + " was modified by recovery");
                }
            } catch (NoSuchFileException retired) {
                // dozvoljeno: oporavak sme da povuče segmente koje pokriva objavljena SSTable
            }
        }
        try (var files = Files.list(WalFiles.walDir(volume))) {
            for (Path p : (Iterable<Path>) files::iterator) {
                String name = p.getFileName().toString();
                if (!original.containsKey(name) && !name.equals(WalFiles.fileName(activeId))) {
                    throw new ScenarioFailure(when + ": unexpected WAL file " + name + " (the replay must not write copies of recovered records)");
                }
            }
        }
    }

    // ================================================================================================================
    // CP1-WAL-008
    // ================================================================================================================

    /**
     * Nekoliko potvrđenih osnovnih mutacija, pa strogo prekinut završni okvir ({@code wal.after-record-prefix}, {@code CRASH},
     * {@code prefixBytes} iz seed-a). PRE bilo kog oporavka volumen se klonira: kontrola se oporavlja normalno; testna kopija se
     * pokreće redom sa bootstrap {@code CRASH} pravilima na hook-ovima oporavka (redosled i broj iz seed-a, uz pravilo da prvi pad na
     * odsecanju prethodi prvom padu na replay hook-u), a na kraju bez pravila. Konačno stanje mora biti isto kao kontrola.
     */
    static void cp1Wal008(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();

        List<CandidateSet.Mutation> confirmed = new ArrayList<>();
        ReferenceModel model = new ReferenceModel();
        String k0 = key(rnd, "a");
        String k1 = key(rnd, "b");
        String k2 = key(rnd, "c");
        confirmed.add(CandidateSet.Mutation.put(k0, SeedData.bytes(rnd, 1, 40)));
        confirmed.add(CandidateSet.Mutation.put(k1, new byte[0]));                         // prazna vrednost
        confirmed.add(CandidateSet.Mutation.put(k2, SeedData.binaryDistinct(rnd, 3, 40, List.of())));   // binarna vrednost
        confirmed.add(CandidateSet.Mutation.put(k0, SeedData.bytes(rnd, 1, 40)));          // prepisivanje
        confirmed.add(CandidateSet.Mutation.delete(k1));                                   // brisanje
        int more = rnd.nextInt(3);
        for (int i = 0; i < more; i++) {
            confirmed.add(CandidateSet.Mutation.put(key(rnd, "m" + i), SeedData.bytes(rnd, 0, 40)));
        }
        List<String> keys = new ArrayList<>();
        for (CandidateSet.Mutation m : confirmed) {
            confirm(c, kv, m, ops);
            m.applyTo(model);
            if (!keys.contains(m.key())) {
                keys.add(m.key());
            }
        }
        String tornKey = key(rnd, "tr");
        byte[] tornValue = SeedData.bytes(rnd, 1, 64);
        keys.add(tornKey);
        long count = confirmed.size();
        long length = WalFiles.segmentLength(confirmed);
        Map<String, Object> status = kv.storageStatus();
        long walId = activeWalSegmentId(status);
        String walFile = WalFiles.fileName(walId);
        c.expect(segmentSize(status, walId) == length && WalFiles.size(volume, walId) == length,
                "the active WAL must have " + length + " bytes (L) before the torn frame");
        CandidateSet.Mutation torn = CandidateSet.Mutation.put(tornKey, tornValue);
        long frameLength = WalFiles.frameLength(torn);
        long prefix = 1 + rnd.nextInt((int) frameLength - 1);                              // strogi prefiks: 1..F-1
        c.note("walSegmentId", walId);
        c.note("L", length);
        c.note("prefixBytes", prefix);

        c.phase("TORN_TAIL_CRASH");
        String rid = c.namedRequestId("torn");
        c.failpoints(n1).arm(c.failpointToken("crash-prefix"),
                FailpointClient.Rule.crash("wal.after-record-prefix").forRequest(rid).parameter("prefixBytes", prefix));
        KvClient.Attempt attempt = kv.tryPut(tornKey, tornValue, rid);
        noAnswer(attempt, "PUT(torn) at wal.after-record-prefix");
        c.awaitCrash(n1, BUDGET_MS, attempt);
        long onDisk = WalFiles.size(volume, walId);
        c.expect(onDisk == length + prefix, "after the crash the log has " + onDisk + " bytes, expected L + prefixBytes = " + (length + prefix));

        c.phase("CLONE_BEFORE_ANY_RECOVERY");
        Map<String, String> crashedDigest = WalFiles.walTreeDigest(volume);
        Path controlVolume = c.copyVolume(n1, "control");
        Path multiVolume = c.copyVolume(n1, "multi-crash");
        WalOracles.walUntouched(crashedDigest, WalFiles.walTreeDigest(controlVolume), "the control clone");
        WalOracles.walUntouched(crashedDigest, WalFiles.walTreeDigest(multiVolume), "the multi-crash clone");
        WalOracles.tornTailInspection(c.inspect().runAny("wal", "--frames", "--data-dir", multiVolume.toString()), walFile, length, prefix,
                frameLength, count, count);
        c.oracle("CP1-WAL-008: both clones were taken before any recovery and carry the TORN_TAIL at L=" + length);

        c.phase("CONTROL_RECOVERY");
        ScenarioContext.TargetNode nc = c.startNode(NodeOptions.DEFAULTS, controlVolume);
        c.awaitReady(nc);
        Map<String, Object> stControl = nc.client().storageStatus();
        WalRecoveryOracles.recoveryAccounting(stControl, WalRecoveryOracles.RecoveryExpectation.of(count, 1, count, walId), "control recovery");
        long controlNext = num(stControl.get("nextSequence"), "nextSequence");
        verifyAllWithRange(c, nc.client(), model, keys, ops, "control recovery");
        ReferenceModel controlModel = observeScan(c, nc.client(), ops, "control scan");
        c.kill(nc);
        c.oracle("CP1-WAL-008: the control copy recovered without crashes (tail truncated once, " + count + " records replayed) and matches the model");

        c.phase("REPEATED_RECOVERY_CRASHES");
        List<String> plan = crashPlan(rnd);
        WalRecoveryOracles.validCrashPlan(plan);
        c.note("crashPlan", plan.toString());
        boolean repaired = false;
        long maxSegmentId = walId;
        for (int i = 0; i < plan.size(); i++) {
            String hook = plan.get(i);
            String label = "crash run " + i + " at " + hook;
            String rules = "[{\"token\":\"" + c.failpointToken("boot-" + i) + "\",\"name\":\"" + hook + "\",\"action\":\"CRASH\","
                    + "\"afterHits\":0,\"maxTriggers\":1,\"filters\":{}}]";
            ScenarioContext.TargetNode crashing = c.startNode(NodeOptions.DEFAULTS.withBootstrapFailpoints(rules), multiVolume);
            awaitRecoveryCrash(crashing, hook, label);
            c.awaitCrash(crashing, BUDGET_MS);
            if (hook.equals(WalRecoveryOracles.HOOK_TRUNCATE) || hook.equals(WalRecoveryOracles.HOOK_REPLAY)) {
                repaired = true;           // odsecanje je izvršeno i forsirano pre oba hook-a (26.2); ranije nije
            }
            Path snapshot = c.copyVolume(crashing, "after-crash-" + i);
            InspectTool.Result inspected = c.inspect().runAny("wal", "--frames", "--data-dir", snapshot.toString());
            WalRecoveryOracles.walAfterCrashedRecovery(inspected, walFile, length, prefix, repaired, count, label);
            long fileSize = Files.size(WalFiles.walFile(multiVolume, walId));
            if (repaired) {
                WalOracles.truncatedExactly(fileSize, length, label + " (" + walFile + " on the volume)");
            }
            for (Object o : list(inspected.json().get("segments"), "segments")) {
                maxSegmentId = Math.max(maxSegmentId, num(obj(o, "segments[]").get("id"), "id"));
            }
            c.oracle("CP1-WAL-008 " + label + ": crashed before readiness; the log keeps exactly " + count + " complete frames, "
                    + (repaired ? "tail repaired to exactly L" : "tail untouched"));
        }

        c.phase("FINAL_START_WITHOUT_RULES");
        ScenarioContext.TargetNode nf = c.startNode(NodeOptions.DEFAULTS, multiVolume);   // bez bootstrap pravila
        c.awaitReady(nf);
        KvClient kvf = nf.client();
        Map<String, Object> stFinal = kvf.storageStatus();
        WalRecoveryOracles.recoveryAccounting(stFinal, WalRecoveryOracles.RecoveryExpectation.of(count, 0, count, maxSegmentId), "final recovery");
        verifyAllWithRange(c, kvf, model, keys, ops, "final recovery");
        ReferenceModel finalModel = observeScan(c, kvf, ops, "final scan");
        WalRecoveryOracles.sameLogicalState(controlModel, finalModel, "final state versus control");
        c.expect(num(stFinal.get("nextSequence"), "nextSequence") == controlNext,
                "the final nextSequence " + stFinal.get("nextSequence") + " differs from the control's " + controlNext);
        String extraRid = c.requestId(ops.getAndIncrement());
        expectOk(kvf.put(key(rnd, "extra"), new byte[] {9}, extraRid), extraRid, "PUT on the usable active WAL after the final recovery");
        c.expect(num(kvf.storageStatus().get("nextSequence"), "nextSequence") == controlNext + 1, "the extra mutation must take sequence " + controlNext);
        c.kill(nf);
        WalRecoveryOracles.noReplayCopies(c.inspect().runAny("wal", "--frames", "--data-dir", c.copyVolume(nf, "final").toString()),
                controlNext, count + 1, "after the final recovery");
        c.oracle("CP1-WAL-008: after " + plan.size() + " interrupted recoveries the final state equals the control; the torn mutation is absent");
    }

    /** Plan padova: prvo odsecanje pre prvog replay hook-a, replay bar dvaput, 1..2 pada na manifestu na proizvoljnim mestima. */
    private static List<String> crashPlan(SplittableRandom rnd) {
        List<String> plan = new ArrayList<>(List.of(WalRecoveryOracles.HOOK_TRUNCATE, WalRecoveryOracles.HOOK_REPLAY, WalRecoveryOracles.HOOK_REPLAY));
        int manifestCrashes = 1 + rnd.nextInt(2);
        for (int i = 0; i < manifestCrashes; i++) {
            plan.add(rnd.nextInt(plan.size() + 1), WalRecoveryOracles.HOOK_MANIFEST);
        }
        if (rnd.nextBoolean()) {                                   // dodatni replay pad, uvek posle odsecanja
            int from = plan.indexOf(WalRecoveryOracles.HOOK_TRUNCATE) + 1;
            plan.add(from + rnd.nextInt(plan.size() - from + 1), WalRecoveryOracles.HOOK_REPLAY);
        }
        return plan;
    }

    /**
     * Čeka da proces padne na zadatom hook-u; ako se pre toga pojavi spremnost ili FAILED, to je neuspeh (spremnost tokom međukoraka
     * oporavka je zabranjena, a pravilo koje nije dostignuto znači da je oporavak završen bez tog koraka).
     */
    private static void awaitRecoveryCrash(ScenarioContext.TargetNode node, String hook, String label) throws Exception {
        Await.until(label + ": the process to crash at " + hook, BUDGET_MS, () -> {
            if (!node.child().alive()) {
                return Await.Polled.done(Boolean.TRUE);
            }
            if (node.client().ready()) {
                throw new ScenarioFailure(label + ": the node became READY although recovery was armed to crash at " + hook
                        + ": readiness must never be exposed during intermediate recovery, and the hook must be reached");
            }
            String lifecycle = node.client().lifecycle();
            if ("FAILED".equals(lifecycle)) {
                throw new ScenarioFailure(label + ": recovery FAILED instead of crashing at " + hook);
            }
            return Await.Polled.pending("lifecycle=" + lifecycle);
        });
    }

    // ================================================================================================================
    // zajedničko
    // ================================================================================================================

    /** Klijent ne sme da dobije nikakav odgovor od procesa koji pada (ni uspeh ni izmišljenu grešku). */
    private static void noAnswer(KvClient.Attempt attempt, String what) {
        if (attempt.response() != null) {
            throw new ScenarioFailure(what + ": the client received HTTP " + attempt.response().status() + " " + attempt.response().errorCode()
                    + "; the process must stop without answering (no success and no invented error)");
        }
        if (!attempt.outcome().uncertain()) {
            throw new ScenarioFailure(what + ": unexpected client outcome " + attempt.outcome());
        }
    }

    private static void verifyAll(ScenarioContext c, KvClient kv, ReferenceModel model, List<String> keys, AtomicInteger ops, String when)
            throws IOException, InterruptedException {
        verifyAllWithRange(c, kv, model, keys, ops, when);
    }

    private static void verifyAllWithRange(ScenarioContext c, KvClient kv, ReferenceModel model, List<String> keys, AtomicInteger ops,
                                           String when) throws IOException, InterruptedException {
        for (String key : keys) {
            verifyKey(c, kv, model, key, ops.getAndIncrement(), when);
        }
        verifyScan(c, kv, model, SCAN_FROM, SCAN_TO, 100, ops.getAndIncrement(), when);
    }

    /** Opaženo skeniranje {@code [a, z)} kao model (za poređenje kontrole i test kopije); ispravnost formata proverava {@code expectOk}. */
    private static ReferenceModel observeScan(ScenarioContext c, KvClient kv, AtomicInteger ops, String what)
            throws IOException, InterruptedException {
        String rid = c.requestId(ops.getAndIncrement());
        KvClient.Response r = kv.scan(SCAN_FROM, SCAN_TO, 100, rid);
        expectOk(r, rid, what, false);
        ReferenceModel m = new ReferenceModel();
        for (ReferenceModel.Entry e : decodeItems(list(r.field("items"), "items"), what)) {
            m.put(e.key(), e.value());
        }
        return m;
    }
}
