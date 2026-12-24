package dlsm.studenttests;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static dlsm.studenttests.ScenarioSupport.*;

/**
 * CP1-WAL-002 (nepotpun završni okvir), CP1-WAL-003 (oštećenje kompletnog okvira) i CP1-WAL-004 (ubrizgane greške
 * dopisivanja i force-a), tačno po {@code docs/spec/tests/11_WAL.md}. Logika provere je u {@link WalOracles}, a znanje o
 * rasporedu bajtova u {@link WalFiles} (formula iz specifikacije, bez klasa engine-a). Svi ključevi počinju slovom
 * {@code k}, pa jedno skeniranje {@code [k, l)} obuhvata ceo prostor ključeva scenarija.
 */
final class WalFaultScenarios {

    static final String SCAN_START = "k";
    static final String SCAN_END = "l";
    private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    static final long BUDGET_MS = 20_000;

    private WalFaultScenarios() {
    }

    // ================================================================================================================
    // CP1-WAL-002
    // ================================================================================================================

    /** Jedan presek: dužina strogog prefiksa {@code prefixBytes} i vrsta mutacije koja se prekida. */
    private record Cut(String label, boolean delete, int prefixBytes) {
    }

    /**
     * Za svaki podslučaj nov volumen sa {@code PUT(base1,V1)} i {@code PUT(base2,V2)}; zatim CRASH na
     * {@code wal.after-record-prefix} sa zadatim {@code prefixBytes} za zahtev {@code CP1-WAL-002-torn.s<seed>}. Pre oporavka
     * {@code inspect wal} mora da vidi TORN_TAIL na pomeraju {@code L}. Prvi oporavak je zadržan bootstrap pauzom na
     * {@code recovery.after-wal-tail-truncate}: dok traje, fajl mora imati TAČNO {@code L} bajtova a čvor nije spreman. Posle
     * oba oporavka {@code base1}/{@code base2} su tačni, a nepotpuna mutacija nije primenjena.
     */
    static void cp1Wal002(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        String base1 = key(rnd, "b1");
        String base2 = key(rnd, "b2");
        String tornKey = key(rnd, "tr");
        byte[] v1 = SeedData.bytes(rnd, 1, 48);
        byte[] v2 = rnd.nextInt(5) == 0 ? new byte[0] : SeedData.bytes(rnd, 1, 48);   // prazna vrednost je takođe okvir
        byte[] torn = SeedData.bytes(rnd, 1, 64);
        long putFrame = WalFiles.frameLength(tornKey.length(), torn.length);
        long deleteFrame = WalFiles.frameLength(base1.length(), 0);

        List<Cut> cuts = new ArrayList<>();
        cuts.add(new Cut("inside-guard-min", false, 1));                                     // unutar zaštićenog zaglavlja dužine
        cuts.add(new Cut("inside-guard-max", false, WalFiles.LENGTH_GUARD - 1));            // poslednji bajt pre kraja zaglavlja
        cuts.add(new Cut("right-after-guard", false, WalFiles.LENGTH_GUARD));               // neposredno posle zaštićenog zaglavlja
        cuts.add(new Cut("mid-body", false, WalFiles.LENGTH_GUARD + 1 + rnd.nextInt((int) putFrame - 10)));
        cuts.add(new Cut("one-byte-before-end", false, (int) putFrame - 1));                // jedan bajt pre kraja kompletnog okvira
        cuts.add(new Cut("delete-frame", true, 1 + rnd.nextInt((int) deleteFrame - 1)));    // prekinut DELETE okvir

        for (int i = 0; i < cuts.size(); i++) {
            tornSubcase(c, ops, i, cuts.get(i), base1, base2, tornKey, v1, v2, torn);
        }
        c.oracle("CP1-WAL-002: " + cuts.size() + " cut points repaired exactly to L and idempotent");
    }

    private static void tornSubcase(ScenarioContext c, AtomicInteger ops, int index, Cut cut, String base1, String base2,
                                    String tornKey, byte[] v1, byte[] v2, byte[] tornValue) throws Exception {
        String label = "subcase " + index + " (" + cut.label() + ", prefixBytes=" + cut.prefixBytes() + ")";
        c.phase("SUBCASE_" + index + "_SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();

        CandidateSet.Mutation m1 = CandidateSet.Mutation.put(base1, v1);
        CandidateSet.Mutation m2 = CandidateSet.Mutation.put(base2, v2);
        confirm(c, kv, m1, ops);
        confirm(c, kv, m2, ops);
        ReferenceModel model = new ReferenceModel();
        model.put(base1, v1);
        model.put(base2, v2);
        List<String> keys = List.of(base1, base2, tornKey);

        Map<String, Object> status = kv.storageStatus();
        long walId = activeWalSegmentId(status);
        long expectedL = WalFiles.segmentLength(List.of(m1, m2));       // L po formuli iz specifikacije
        long fileL = WalFiles.size(volume, walId);
        expect2(c, fileL == expectedL, label + ": the active WAL has " + fileL + " bytes, the 30+k+v formula gives L=" + expectedL);
        expect2(c, segmentSize(status, walId) == expectedL, label + ": status reports another size of the active segment than L=" + expectedL);
        c.note("walSegmentId", walId);
        c.note("L", expectedL);
        byte[] before = Files.readAllBytes(WalFiles.walFile(volume, walId));

        CandidateSet.Mutation tornMutation = cut.delete() ? CandidateSet.Mutation.delete(base1) : CandidateSet.Mutation.put(tornKey, tornValue);
        long frameLength = WalFiles.frameLength(tornMutation);
        expect2(c, cut.prefixBytes() >= 1 && cut.prefixBytes() <= frameLength - 1,
                label + ": the cut must be a strict prefix of the " + frameLength + "-byte frame");

        c.phase("SUBCASE_" + index + "_CRASH");
        String rid = c.namedRequestId("torn");
        String token = c.failpointToken("crash-" + index);
        FailpointClient fp = c.failpoints(n1);
        fp.arm(token, FailpointClient.Rule.crash("wal.after-record-prefix").forRequest(rid).parameter("prefixBytes", (long) cut.prefixBytes()));
        KvClient.Attempt attempt = cut.delete() ? kv.tryDelete(base1, rid) : kv.tryPut(tornKey, tornValue, rid);
        if (attempt.outcome() != ClientOutcome.CONNECTION_LOST) {
            throw new ScenarioFailure(label + ": the client must lose the connection when the process crashes mid-append, got "
                    + attempt.outcome() + (attempt.response() != null ? " HTTP " + attempt.response().status() : ""));
        }
        c.awaitCrash(n1, BUDGET_MS, attempt);
        c.oracle("CP1-WAL-002 " + label + ": the process stopped on its own (no orderly shutdown, no client response)");

        c.phase("SUBCASE_" + index + "_INSPECT");
        Path walFile = WalFiles.walFile(volume, walId);
        long onDisk = Files.size(walFile);
        expect2(c, onDisk == expectedL + cut.prefixBytes(), label + ": the log has " + onDisk + " bytes after the crash, expected L + prefixBytes = "
                + (expectedL + cut.prefixBytes()));
        byte[] after = Files.readAllBytes(walFile);
        expect2(c, java.util.Arrays.equals(before, java.util.Arrays.copyOf(after, (int) expectedL)),
                label + ": the first L bytes changed: an earlier complete frame was touched");
        Path copy = c.copyVolume(n1, "pre-recovery-" + index);
        InspectTool.Result inspected = c.inspect().runAny("wal", "--frames", "--data-dir", copy.toString());
        WalOracles.tornTailInspection(inspected, WalFiles.fileName(walId), expectedL, cut.prefixBytes(), frameLength, 2, 2);
        WalOracles.framesAtOffsets(inspected, WalFiles.fileName(walId), WalFiles.layout(List.of(m1, m2)));
        c.oracle("CP1-WAL-002 " + label + ": inspect wal reports TORN_TAIL at L=" + expectedL);

        c.phase("SUBCASE_" + index + "_FIRST_RECOVERY");
        String holdToken = c.failpointToken("hold-" + index);
        String rules = "[{\"token\":\"" + holdToken + "\",\"name\":\"recovery.after-wal-tail-truncate\",\"action\":\"PAUSE\","
                + "\"pauseTimeoutMs\":40000}]";
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS.withBootstrapFailpoints(rules), volume);
        FailpointClient fp2 = c.failpoints(n2);
        c.awaitLifecycle(n2, Set.of("RECOVERING"), BUDGET_MS);   // admin server odgovara; oporavak je zadržan bootstrap pravilom
        fp2.awaitState(holdToken, "TRIGGERED", BUDGET_MS);       // hook je posle popravke i force-a popravke (26.2)
        WalOracles.truncatedExactly(Files.size(walFile), expectedL, label + ", while recovery is held after the truncation");
        expect2(c, "RECOVERING".equals(n2.client().lifecycle()) && !n2.client().ready(),
                label + ": the node must not be ready before the replay has finished");
        String heldRid = c.requestId(ops.getAndIncrement());
        WalOracles.notReady(n2.client().get(base1, heldRid), heldRid, label + ": GET while recovery is held");
        fp2.release(holdToken);
        c.awaitReady(n2);
        KvClient kv2 = n2.client();
        verifyModel(c, kv2, model, keys, ops, label + " after the first recovery");
        Map<String, Object> st2 = kv2.storageStatus();
        WalOracles.tornTailsTruncated(st2, 1, label + " first recovery");
        WalOracles.noCorruptionReported(st2, label + " first recovery");
        expect2(c, stat(st2, "walRecordsReplayed") == 2, label + ": recovery must replay exactly the 2 complete frames, got "
                + stat(st2, "walRecordsReplayed"));
        expect2(c, num(st2.get("nextSequence"), "nextSequence") >= 3, label + ": nextSequence must be above the highest valid sequence 2");
        if (Files.exists(walFile)) {
            WalOracles.truncatedExactly(Files.size(walFile), expectedL, label + " (the repaired old segment still exists)");
        }
        c.oracle("CP1-WAL-002 " + label + ": truncated exactly to L, one repair counted, base values intact, torn mutation absent");

        c.phase("SUBCASE_" + index + "_SECOND_RECOVERY");
        c.kill(n2);
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, volume);
        c.awaitReady(n3);
        verifyModel(c, n3.client(), model, keys, ops, label + " after the second recovery");
        Map<String, Object> st3 = n3.client().storageStatus();
        WalOracles.tornTailsTruncated(st3, 0, label + " second recovery");
        WalOracles.noCorruptionReported(st3, label + " second recovery");
        if (Files.exists(walFile)) {
            WalOracles.truncatedExactly(Files.size(walFile), expectedL, label + " (second recovery)");
        }
        c.kill(n3);
        Path finalCopy = c.copyVolume(n3, "post-recovery-" + index);
        WalOracles.walRepaired(c.inspect().runAny("wal", "--data-dir", finalCopy.toString()), WalFiles.fileName(walId), expectedL, 2);
        c.oracle("CP1-WAL-002 " + label + ": the second recovery is idempotent (no further truncation)");
    }

    // ================================================================================================================
    // CP1-WAL-003
    // ================================================================================================================

    /** Jedna izmena: tačno jedan bajt na {@code offset}; {@code reportedOffset} je pomeraj koji dijagnostika mora da navede. */
    private record Damage(String label, long offset, int newByte, long reportedOffset, Set<String> categories) {
    }

    private static final Set<String> CHECKSUM = Set.of("CHECKSUM");
    private static final Set<String> FRAMING = Set.of("FRAMING");
    private static final Set<String> KIND_SWAP = Set.of("FRAMING", "CHECKSUM");
    private static final Set<String> HEADER_MAGIC = Set.of("FORMAT", "FRAMING");
    private static final Set<String> HEADER_FIELD = Set.of("CHECKSUM", "FORMAT", "FRAMING", "CONSISTENCY");

    /**
     * Najmanje tri mutacije samo u WAL-u, SIGKILL, pa za svaki podslučaj KOPIJA volumena sa tačno jednim izmenjenim bajtom
     * (dužina fajla ista). Čvor mora da pređe u FAILED sa dijagnostikom i pomerajem, spremnost je 503, javni KV 503, WAL se ne
     * skraćuje ni ne menja, a {@code inspect wal} prijavljuje CORRUPT. Ponovljeno pokretanje daje istu dijagnostiku.
     */
    static void cp1Wal003(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);

        int count = 3 + rnd.nextInt(3);                       // 3..5 mutacija samo u WAL-u
        List<CandidateSet.Mutation> muts = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (i == 0 || i == count - 1) {
                String k = key(rnd, "w" + i);
                keys.add(k);
                muts.add(CandidateSet.Mutation.put(k, SeedData.bytes(rnd, 1, 40)));        // prvi i poslednji: PUT sa vrednošću
            } else if (i == 1) {
                muts.add(CandidateSet.Mutation.delete(keys.get(0)));                        // brisanje
            } else {
                int r = rnd.nextInt(3);
                if (r == 0) {
                    muts.add(CandidateSet.Mutation.delete(keys.get(rnd.nextInt(keys.size()))));
                } else {
                    String k = key(rnd, "w" + i);
                    keys.add(k);
                    muts.add(CandidateSet.Mutation.put(k, r == 1 ? SeedData.bytes(rnd, 1, 40) : new byte[0]));
                }
            }
        }
        for (CandidateSet.Mutation m : muts) {
            confirm(c, kv, m, ops);
        }
        Map<String, Object> status = kv.storageStatus();
        long walId = activeWalSegmentId(status);
        List<WalFiles.Frame> frames = WalFiles.layout(muts);
        long total = WalFiles.segmentLength(muts);
        expect2(c, segmentSize(status, walId) == total && WalFiles.size(n1.dataDir(), walId) == total,
                "the active WAL must have exactly " + total + " bytes (24 + the sum of 30+k+v)");
        c.expect(((Map<?, ?>) status.get("manifest")).get("sstableCount").equals(0L), "the mutations must live only in the WAL (no SSTable yet)");
        c.note("walSegmentId", walId);
        c.note("walLength", total);

        c.phase("SIGKILL");
        c.expect(c.kill(n1) != 0, "a killed process must not exit with code 0");
        Path pristine = c.copyVolume(n1, "pristine");
        Path pristineFile = WalFiles.walFile(pristine, walId);
        byte[] original = Files.readAllBytes(pristineFile);
        InspectTool.Result clean = c.inspect().runAny("wal", "--frames", "--data-dir", pristine.toString());
        WalOracles.framesAtOffsets(clean, WalFiles.fileName(walId), frames);
        c.oracle("CP1-WAL-003: the untouched log is VALID and its frame boundaries match the 30+k+v layout");

        List<Damage> damages = damages(rnd, frames, original);
        int index = 0;
        for (Damage d : damages) {
            damageSubcase(c, ops, n1, walId, keys, original.length, d, index++);
        }
        c.oracle("CP1-WAL-003: " + damages.size() + " single-byte damages detected, refused, never repaired");
    }

    private static List<Damage> damages(SplittableRandom rnd, List<WalFiles.Frame> frames, byte[] original) {
        int last = frames.size() - 1;
        int inner = rnd.nextInt(last);                        // unutrašnji okvir: iza njega postoji kompletan zapis
        List<Integer> valueFrames = new ArrayList<>();
        for (int i = 0; i < last; i++) {
            if (!frames.get(i).mutation().isDelete() && frames.get(i).valueLength() >= 1) {
                valueFrames.add(i);
            }
        }
        WalFiles.Frame fi = frames.get(inner);
        WalFiles.Frame fv = frames.get(valueFrames.get(rnd.nextInt(valueFrames.size())));
        WalFiles.Frame fl = frames.get(last);                 // fizički poslednji, ali potpuno prisutan
        List<Damage> out = new ArrayList<>();
        out.add(keyDamage(rnd, fi, original, indexOf(frames, fi)));
        long valueAt = fv.valueOffset() + rnd.nextInt(fv.valueLength());
        out.add(new Damage("a-value-byte(frame " + indexOf(frames, fv) + ")", valueAt, xor(rnd, original[(int) valueAt]), fv.offset(), CHECKSUM));
        long kindAt = fi.offset() + WalFiles.OFF_KIND;
        out.add(new Damage("a-kind-swap(frame " + indexOf(frames, fi) + ")", kindAt, original[(int) kindAt] == 1 ? 2 : 1, fi.offset(), KIND_SWAP));
        long seqLow = fi.offset() + WalFiles.OFF_SEQUENCE + 7;
        out.add(new Damage("a-sequence-byte(frame " + indexOf(frames, fi) + ")", seqLow, (original[(int) seqLow] + 64) & 0xFF, fi.offset(), CHECKSUM));
        long crcAt = fi.crcOffset() + rnd.nextInt(4);
        out.add(new Damage("b-stored-crc(frame " + indexOf(frames, fi) + ")", crcAt, xor(rnd, original[(int) crcAt]), fi.offset(), CHECKSUM));
        long guardAt = fi.offset() + rnd.nextInt(WalFiles.LENGTH_GUARD);
        out.add(new Damage("c-length-guard(frame " + indexOf(frames, fi) + ")", guardAt, xor(rnd, original[(int) guardAt]), fi.offset(), FRAMING));
        long lastGuard = fl.offset() + WalFiles.OFF_COMPLEMENT + rnd.nextInt(4);
        out.add(new Damage("c-length-guard-last(frame " + last + ")", lastGuard, xor(rnd, original[(int) lastGuard]), fl.offset(), FRAMING));
        long lastCrc = fl.crcOffset() + rnd.nextInt(4);
        out.add(new Damage("b-stored-crc-last(frame " + last + ")", lastCrc, xor(rnd, original[(int) lastCrc]), fl.offset(), CHECKSUM));
        long lastValue = fl.valueOffset() + rnd.nextInt(fl.valueLength());
        out.add(new Damage("a-value-byte-last(frame " + last + ")", lastValue, xor(rnd, original[(int) lastValue]), fl.offset(), CHECKSUM));
        long magicAt = rnd.nextInt(8);
        out.add(new Damage("d-header-magic", magicAt, xor(rnd, original[(int) magicAt]), 0, HEADER_MAGIC));
        long versionAt = 8 + rnd.nextInt(2);
        out.add(new Damage("d-header-version", versionAt, xor(rnd, original[(int) versionAt]), 0, HEADER_FIELD));
        long idAt = 12 + rnd.nextInt(8);
        out.add(new Damage("d-header-segment-id", idAt, xor(rnd, original[(int) idAt]), 0, HEADER_FIELD));
        long headerCrcAt = 20 + rnd.nextInt(4);
        out.add(new Damage("d-header-crc", headerCrcAt, xor(rnd, original[(int) headerCrcAt]), 0, HEADER_FIELD));
        return out;
    }

    private static int indexOf(List<WalFiles.Frame> frames, WalFiles.Frame f) {
        return frames.indexOf(f);
    }

    private static Damage keyDamage(SplittableRandom rnd, WalFiles.Frame f, byte[] original, int frameIndex) {
        long at = f.keyOffset() + rnd.nextInt(f.keyLength());
        int old = original[(int) at] & 0xFF;
        int replacement;
        do {
            replacement = ALPHABET.charAt(rnd.nextInt(ALPHABET.length()));
        } while (replacement == old);
        return new Damage("a-key-byte(frame " + frameIndex + ")", at, replacement, f.offset(), CHECKSUM);
    }

    /** Novi bajt različit od starog (XOR sa maskom 1..255), da izmena nikad ne bude prazna. */
    private static int xor(SplittableRandom rnd, byte old) {
        return ((old & 0xFF) ^ (1 + rnd.nextInt(255))) & 0xFF;
    }

    private static void damageSubcase(ScenarioContext c, AtomicInteger ops, ScenarioContext.TargetNode stopped, long walId,
                                      List<String> keys, long originalLength, Damage d, int index) throws Exception {
        String label = "subcase " + index + " (" + d.label() + ")";
        c.phase("SUBCASE_" + index + "_MUTATE");
        Path volume = c.copyVolume(stopped, "damaged-" + index);
        Path walFile = WalFiles.walFile(volume, walId);
        FileMutator.Change change = c.mutateFile(stopped, walFile, d.offset(), d.newByte());
        c.expect(change.fileLength() == originalLength, label + ": the file length must not change");
        c.expect(change.oldByte() != change.newByte(), label + ": the mutation must change the byte");
        c.note("changedFile", change.file());
        c.note("changedOffset", change.offset());
        Map<String, String> digestBefore = WalFiles.walTreeDigest(volume);
        long sizeBefore = Files.size(walFile);

        InspectTool.Result inspected = c.inspect().runAny("wal", "--data-dir", volume.toString());
        WalOracles.corruptInspection(inspected, WalFiles.fileName(walId), d.reportedOffset(), d.categories());
        c.oracle("CP1-WAL-003 " + label + ": inspect wal reports CORRUPT at offset " + d.reportedOffset());

        for (int attempt = 1; attempt <= 2; attempt++) {                 // drugi pokušaj: dijagnostika je stabilna
            c.phase("SUBCASE_" + index + "_START_" + attempt);
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, volume);
            c.awaitLifecycle(n, Set.of("FAILED"), BUDGET_MS);
            KvClient kv = n.client();
            KvClient.Response ready = kv.adminGet("/health/ready");
            c.expect(ready.status() == 503 && "NODE_NOT_READY".equals(ready.errorCode()),
                    label + ": /health/ready must stay 503 NODE_NOT_READY, got " + ready.status() + " " + ready.errorCode());
            WalOracles.failedNodeStatus(kv.nodeStatus(), WalFiles.fileName(walId), d.reportedOffset(), d.categories());
            Map<String, Object> storage = kv.storageStatus();
            c.expect("FAILED".equals(storage.get("engineMode")), label + ": the storage engine mode must be FAILED, got " + storage.get("engineMode"));
            c.oracle("CP1-WAL-003 " + label + ": lifecycle FAILED with framing/checksum diagnostics and the file offset");

            for (String key : keys) {
                String rid = c.requestId(ops.getAndIncrement());
                WalOracles.notReady(kv.get(key, rid), rid, label + ": GET " + key + " must not expose earlier valid keys");
            }
            String scanRid = c.requestId(ops.getAndIncrement());
            WalOracles.notReady(kv.scan(SCAN_START, SCAN_END, 100, scanRid), scanRid, label + ": SCAN");
            String putRid = c.requestId(ops.getAndIncrement());
            WalOracles.notReady(kv.put(keys.get(0), new byte[] {1}, putRid), putRid, label + ": PUT");
            String delRid = c.requestId(ops.getAndIncrement());
            WalOracles.notReady(kv.delete(keys.get(0), delRid), delRid, label + ": DELETE");
            c.oracle("CP1-WAL-003 " + label + ": public KV traffic is refused with 503");

            c.kill(n);
            WalOracles.notShrunk(sizeBefore, Files.size(walFile), label + " (start " + attempt + ")");
            WalOracles.walUntouched(digestBefore, WalFiles.walTreeDigest(volume), label + " (start " + attempt + ")");
        }
        WalOracles.corruptInspection(c.inspect().runAny("wal", "--data-dir", volume.toString()), WalFiles.fileName(walId),
                d.reportedOffset(), d.categories());
        c.oracle("CP1-WAL-003 " + label + ": the damaged WAL is byte-identical after two failed starts and still CORRUPT");
    }

    // ================================================================================================================
    // CP1-WAL-004
    // ================================================================================================================

    /** Podslučaj ubrizgane greške: hook, vrsta prefiksa i očekivani efekat na brojače i fajl. */
    private enum Fault {
        BEFORE_APPEND("wal.before-append"),
        PREFIX_IN_GUARD("wal.after-record-prefix"),
        PREFIX_IN_BODY("wal.after-record-prefix"),
        BEFORE_SYNC("wal.after-append.before-sync");

        final String hook;

        Fault(String hook) {
            this.hook = hook;
        }
    }

    /**
     * Tri nezavisna podslučaja (četiri, jer se strogi prefiks proba i unutar zaštićenog zaglavlja i u telu okvira):
     * {@code IO_ERROR} na {@code wal.before-append}, {@code wal.after-record-prefix} i {@code wal.after-append.before-sync}
     * za zahtev {@code CP1-WAL-004-candidate.s<seed>}. Kandidat nikad ne dobija uspeh ni vidljivost, čvor prelazi u FAILED,
     * naredna mutacija je odbijena bez dopisivanja, a posle restarta kandidat je odsutan (a, b) odnosno odsutan ili tačno
     * {@code C} (c).
     */
    static void cp1Wal004(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        int index = 0;
        for (Fault f : Fault.values()) {
            faultSubcase(c, rnd, ops, f, index++);
        }
        c.oracle("CP1-WAL-004: all " + Fault.values().length + " injected I/O failures were refused, never visible, and recovered correctly");
    }

    private static void faultSubcase(ScenarioContext c, SplittableRandom rnd, AtomicInteger ops, Fault fault, int index) throws Exception {
        String label = "subcase " + index + " (" + fault.name() + " at " + fault.hook + ")";
        c.phase("SUBCASE_" + index + "_SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();

        String baseKey = key(rnd, "base");
        String candidateKey = key(rnd, "cand");
        byte[] baseValue = SeedData.bytes(rnd, 1, 48);
        byte[] candidateValue = SeedData.bytes(rnd, 1, 64);
        List<CandidateSet.Mutation> confirmed = new ArrayList<>();
        confirmed.add(CandidateSet.Mutation.put(baseKey, baseValue));
        int extra = rnd.nextInt(3);                              // redni poziv upisa koji otkazuje zavisi od seed-a
        for (int i = 0; i < extra; i++) {
            confirmed.add(CandidateSet.Mutation.put(key(rnd, "x" + i), SeedData.bytes(rnd, 0, 32)));
        }
        for (CandidateSet.Mutation m : confirmed) {
            confirm(c, kv, m, ops);
        }
        long beforeLength = WalFiles.segmentLength(confirmed);
        Map<String, Object> status = kv.storageStatus();
        long walId = activeWalSegmentId(status);
        expect2(c, segmentSize(status, walId) == beforeLength && WalFiles.size(volume, walId) == beforeLength,
                label + ": the log must have " + beforeLength + " bytes before the injected failure");
        StatsWindow window = StatsWindow.open(kv);             // resetovana epoha brojača

        CandidateSet.Mutation candidate = CandidateSet.Mutation.put(candidateKey, candidateValue);
        long frameLength = WalFiles.frameLength(candidate);
        FailpointClient.Rule rule = FailpointClient.Rule.of(fault.hook, "IO_ERROR").forRequest(c.namedRequestId("candidate"));
        long prefix = 0;
        if (fault == Fault.PREFIX_IN_GUARD) {
            prefix = 1 + rnd.nextInt(WalFiles.LENGTH_GUARD - 1);                    // 1..7: unutar zaštićenog zaglavlja dužine
        } else if (fault == Fault.PREFIX_IN_BODY) {
            prefix = WalFiles.LENGTH_GUARD + rnd.nextInt((int) frameLength - WalFiles.LENGTH_GUARD);   // 8..F-1
        }
        if (prefix > 0) {
            rule = rule.parameter("prefixBytes", prefix);
        }
        String rid = c.namedRequestId("candidate");
        String token = c.failpointToken("io-" + index);
        FailpointClient fp = c.failpoints(n1);

        c.phase("SUBCASE_" + index + "_FAULT");
        fp.arm(token, rule);
        KvClient.Attempt attempt = kv.tryPut(candidateKey, candidateValue, rid);
        WalOracles.failedMutation(attempt, rid, label + ": PUT(candidate)");
        fp.awaitState(token, "TRIGGERED", BUDGET_MS);            // dokaz da je operacija stigla na ovaj hook
        c.oracle("CP1-WAL-004 " + label + ": the candidate never got a success response");

        String candidateGet = c.requestId(ops.getAndIncrement());
        WalOracles.candidateNotVisible(kv.get(candidateKey, candidateGet), candidateGet, label + ": GET(candidate) in the live process");
        String baseGet = c.requestId(ops.getAndIncrement());
        WalOracles.baseNeverWrong(kv.get(baseKey, baseGet), baseGet, baseValue, label + ": GET(base) in the live process");
        boolean nextIsDelete = rnd.nextBoolean();
        String nextRid = c.namedRequestId("next");
        KvClient.Attempt next = nextIsDelete ? kv.tryDelete(baseKey, nextRid) : kv.tryPut(key(rnd, "next"), new byte[] {7}, nextRid);
        WalOracles.laterMutationRefused(next, nextRid, label + ": the next " + (nextIsDelete ? "DELETE" : "PUT"));
        c.expect(!kv.ready() && "FAILED".equals(kv.lifecycle()), label + ": the node must be FAILED (not ready) after the write path failed");
        Map<String, Object> failed = kv.storageStatus();
        c.expect("FAILED".equals(failed.get("engineMode")) && failed.get("lastFatalError") != null,
                label + ": the engine mode must be FAILED with lastFatalError, got " + failed.get("engineMode") + " / " + failed.get("lastFatalError"));
        c.oracle("CP1-WAL-004 " + label + ": FAILED for writes, the later mutation was refused");

        c.phase("SUBCASE_" + index + "_PHYSICAL");
        long extraBytes = fault == Fault.BEFORE_APPEND ? 0 : fault == Fault.BEFORE_SYNC ? frameLength : prefix;
        Map<String, Long> delta = new LinkedHashMap<>();
        for (String counter : new String[] {"walAppendAttempts", "walAppendsCompleted", "walForceAttempts", "walForcesSucceeded", "walBytesWritten"}) {
            delta.put(counter, window.delta(failed, counter));
        }
        WalOracles.WalDelta expectedDelta = switch (fault) {
            case BEFORE_APPEND -> new WalOracles.WalDelta(1, 0, 0, 0, 0);
            case PREFIX_IN_GUARD, PREFIX_IN_BODY -> new WalOracles.WalDelta(1, 0, 0, 0, prefix);
            case BEFORE_SYNC -> new WalOracles.WalDelta(1, 1, 1, 0, frameLength);
        };
        WalOracles.walDelta(delta, expectedDelta, label + " (counters since the reset, after the refused later mutation)");
        long onDisk = WalFiles.size(volume, walId);
        expect2(c, onDisk == beforeLength + extraBytes, label + ": the log has " + onDisk + " bytes, expected " + (beforeLength + extraBytes)
                + " (no byte of the later mutation may be appended behind the failure)");
        expect2(c, segmentSize(failed, walId) == onDisk, label + ": the status size of the segment differs from the file size");
        c.oracle("CP1-WAL-004 " + label + ": counters and file size match the injected failure point");

        c.phase("SUBCASE_" + index + "_KILL");
        c.expect(c.kill(n1) != 0, "a killed process must not exit with code 0");
        Path copy = c.copyVolume(n1, "pre-restart-" + index);
        InspectTool.Result inspected = c.inspect().runAny("wal", "--frames", "--data-dir", copy.toString());
        long count = confirmed.size();
        String walFile = WalFiles.fileName(walId);
        switch (fault) {
            case BEFORE_APPEND -> WalOracles.validInspection(inspected, walFile, count, count, beforeLength);
            case PREFIX_IN_GUARD, PREFIX_IN_BODY -> WalOracles.tornTailInspection(inspected, walFile, beforeLength, prefix, frameLength, count, count);
            case BEFORE_SYNC -> WalOracles.validInspection(inspected, walFile, count + 1, count + 1, beforeLength + frameLength);
        }
        c.oracle("CP1-WAL-004 " + label + ": inspect wal agrees with the physical effect of the failure");

        c.phase("SUBCASE_" + index + "_RESTART");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        CandidateSet models = new CandidateSet();
        for (CandidateSet.Mutation m : confirmed) {
            models.apply(m, ClientOutcome.SUCCESS, false);
        }
        if (fault == Fault.BEFORE_SYNC) {
            models.apply(candidate, ClientOutcome.NO_RESPONSE, false);   // force je otkazao: ishod trajnosti je nepoznat
        }
        List<String> allKeys = new ArrayList<>();
        for (CandidateSet.Mutation m : confirmed) {
            allKeys.add(m.key());
        }
        allKeys.add(candidateKey);
        for (String key : allKeys) {
            String getRid = c.requestId(ops.getAndIncrement());
            models.observeGet(key, WalOracles.observedValue(kv2.get(key, getRid), getRid, label + " GET " + key + " after the restart"));
        }
        c.expect(models.exact(), label + ": the observations must resolve to one complete model");
        ReferenceModel resolved = models.only();
        verifyScan(c, kv2, resolved, SCAN_START, SCAN_END, 100, ops.getAndIncrement(), label + " after the restart");
        boolean present = resolved.get(candidateKey) != null;
        if (fault != Fault.BEFORE_SYNC && present) {
            throw new ScenarioFailure(label + ": the candidate must be absent after the restart, but it is present");
        }
        Map<String, Object> st2 = kv2.storageStatus();
        WalOracles.noCorruptionReported(st2, label + " restart");
        WalOracles.tornTailsTruncated(st2, fault == Fault.PREFIX_IN_GUARD || fault == Fault.PREFIX_IN_BODY ? 1 : 0, label + " restart");
        long replayed = stat(st2, "walRecordsReplayed");
        c.expect(replayed == count + (present ? 1 : 0), label + ": replayed " + replayed + " records, expected " + (count + (present ? 1 : 0)));
        long nextSequence = num(st2.get("nextSequence"), "nextSequence");
        c.expect(nextSequence >= count + 1 + (present ? 1 : 0), label + ": nextSequence " + nextSequence
                + " must be above every valid retained frame (" + (count + (present ? 1 : 0)) + ")");
        c.note("candidatePresentAfterRestart", present);
        String afterKey = key(rnd, "after");
        byte[] afterValue = SeedData.bytes(rnd, 1, 16);
        String afterRid = c.requestId(ops.getAndIncrement());
        expectOk(kv2.put(afterKey, afterValue, afterRid), afterRid, label + ": PUT after the restart");
        resolved.put(afterKey, afterValue);
        c.expect(num(kv2.storageStatus().get("nextSequence"), "nextSequence") == nextSequence + 1,
                label + ": the first mutation after the restart must take exactly sequence " + nextSequence);
        verifyKey(c, kv2, resolved, afterKey, ops.getAndIncrement(), label + " after the new mutation");
        c.oracle("CP1-WAL-004 " + label + ": after the restart the model is " + (present ? "{base, candidate=C}" : "{base}")
                + " and writes work again");
    }

    // ================================================================================================================
    // zajedničko
    // ================================================================================================================

    static void confirm(ScenarioContext c, KvClient kv, CandidateSet.Mutation m, AtomicInteger ops) throws Exception {
        String rid = c.requestId(ops.getAndIncrement());
        if (m.isDelete()) {
            expectOk(kv.delete(m.key(), rid), rid, "DELETE " + m.key());
        } else {
            expectOk(kv.put(m.key(), m.value(), rid), rid, "PUT " + m.key());
        }
    }

    static void verifyModel(ScenarioContext c, KvClient kv, ReferenceModel model, List<String> keys, AtomicInteger ops,
                                    String when) throws IOException, InterruptedException {
        for (String key : keys) {
            verifyKey(c, kv, model, key, ops.getAndIncrement(), when);
        }
        verifyScan(c, kv, model, SCAN_START, SCAN_END, 100, ops.getAndIncrement(), when);
    }

    /** Veličina zadatog WAL segmenta iz {@code walSegments} statusa. */
    static long segmentSize(Map<String, Object> storageStatus, long segmentId) {
        for (Object o : list(storageStatus.get("walSegments"), "walSegments")) {
            Map<String, Object> seg = obj(o, "walSegments[]");
            if (Long.valueOf(segmentId).equals(seg.get("segmentId"))) {
                return num(seg.get("sizeBytes"), "walSegments[].sizeBytes");
            }
        }
        throw new ScenarioFailure("walSegments does not list segment " + segmentId);
    }

    private static void expect2(ScenarioContext c, boolean condition, String message) {
        c.expect(condition, message);
    }

    /** Ključ koji počinje slovom {@code k} (jedno skeniranje [k, l) obuhvata sve), sa oznakom i slučajnim nastavkom iz seed-a. */
    static String key(SplittableRandom rnd, String tag) {
        StringBuilder sb = new StringBuilder("k").append(tag);
        int n = 2 + rnd.nextInt(5);
        for (int i = 0; i < n; i++) {
            sb.append(ALPHABET.charAt(rnd.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
