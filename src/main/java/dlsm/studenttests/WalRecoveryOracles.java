package dlsm.studenttests;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static dlsm.studenttests.ScenarioSupport.list;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;

/**
 * Oracle-i scenarija CP1-WAL-005..008 (pad posle force-a, pad pre force-a, više segmenata, ponavljani padovi pri oporavku),
 * odvojeni od mreže i procesa: rade nad pročitanim opažanjima (status skladišta, JSON inspektora, bajtovi odgovora), pa ih
 * {@code WalRecoveryOraclesSelfCheckTest} hrani FABRIKOVANIM pogrešnim opažanjima koja moraju da odbiju
 * ({@link ScenarioFailure}). Svaka poruka imenuje prekršeno pravilo.
 */
final class WalRecoveryOracles {

    private WalRecoveryOracles() {
    }

    // ---------------- CP1-WAL-005: pad posle force-a, pre MemTable ----------------

    /**
     * Hook {@code wal.after-sync.before-memtable} dokazuje uspešan force: posle oporavka ključ MORA postojati sa tačnom vrednošću.
     * Odsustvo nije dvosmislen ishod (za razliku od WAL-006).
     */
    static void syncedMutationRecovered(KvClient.Response r, String requestId, byte[] expected, String what) {
        if (r.status() == 404) {
            throw new ScenarioFailure(what + ": the key is ABSENT after recovery, but the hook proves that the WAL force succeeded; "
                    + "absence loses a durably accepted mutation (I1) and is not an allowed outcome here");
        }
        ScenarioSupport.expectValue(r, requestId, expected, what);
    }

    /** Šta se očekuje od jednog oporavka (statusa skladišta čim je čvor postao spreman). */
    record RecoveryExpectation(long replayed, long tornTails, long highestValidSequence, long activeSegmentAbove,
                               boolean noAppends) {
        /** {@code replayed < 0}: broj ponovo primenjenih zapisa se ne proverava (npr. posle flush-a oporavljene generacije). */
        static RecoveryExpectation of(long replayed, long tornTails, long highestValidSequence, long activeSegmentAbove) {
            return new RecoveryExpectation(replayed, tornTails, highestValidSequence, activeSegmentAbove, true);
        }
    }

    /**
     * Računovodstvo oporavka: bez prijavljenog oštećenja, spreman, ponovo primenjeno tačno očekivano zapisa, sledeći redni broj
     * IZNAD najvećeg važećeg, tačno jedan aktivni WAL sa ID-jem iznad prethodnog i NIJEDNO dopisivanje (replay ne dopisuje
     * kopije oporavljenih zapisa: brojači pokušaja i završenih dopisivanja i upisani bajtovi okvira ostaju 0).
     */
    static void recoveryAccounting(Map<String, Object> storage, RecoveryExpectation e, String when) {
        if (storage.get("lastFatalError") != null) {
            throw new ScenarioFailure(when + ": recovery reported a fatal error " + storage.get("lastFatalError")
                    + " although the log is valid");
        }
        if (!"READY".equals(storage.get("lifecycle"))) {
            throw new ScenarioFailure(when + ": lifecycle is " + storage.get("lifecycle") + ", expected READY");
        }
        long torn = ScenarioSupport.stat(storage, "walTornTailsTruncated");
        if (torn != e.tornTails()) {
            throw new ScenarioFailure(when + ": walTornTailsTruncated is " + torn + ", expected " + e.tornTails()
                    + (e.tornTails() == 0 ? " (a valid or already repaired log must not be truncated)" : ""));
        }
        if (e.replayed() >= 0) {
            long replayed = ScenarioSupport.stat(storage, "walRecordsReplayed");
            if (replayed != e.replayed()) {
                throw new ScenarioFailure(when + ": walRecordsReplayed is " + replayed + ", expected exactly " + e.replayed()
                        + " (every valid record above the high-water mark, each applied once)");
            }
        }
        long next = num(storage.get("nextSequence"), "nextSequence");
        if (next <= e.highestValidSequence()) {
            throw new ScenarioFailure(when + ": nextSequence " + next + " is not above the highest valid sequence "
                    + e.highestValidSequence() + ": a sequence number would be reused");
        }
        long active = ScenarioSupport.activeWalSegmentId(storage);
        if (active <= e.activeSegmentAbove()) {
            throw new ScenarioFailure(when + ": the active WAL segment is " + active + ", expected a NEW one above "
                    + e.activeSegmentAbove() + " (recovery must create a fresh active WAL before readiness and never reuse an ID)");
        }
        if (e.noAppends()) {
            for (String counter : new String[] {"walAppendAttempts", "walAppendsCompleted", "walBytesWritten"}) {
                long v = ScenarioSupport.stat(storage, counter);
                if (v != 0) {
                    throw new ScenarioFailure(when + ": " + counter + " is " + v + " after recovery: the replay appended a copy of "
                            + "recovered records to the log (replay must read, not write)");
                }
            }
        }
    }

    /** Tačna vrednost sledećeg rednog broja (npr. {@code 7} pre {@code PUT(delta)} u WAL-007). */
    static void nextSequenceIs(Map<String, Object> storage, long expected, String when) {
        long next = num(storage.get("nextSequence"), "nextSequence");
        if (next != expected) {
            throw new ScenarioFailure(when + ": nextSequence is " + next + ", expected exactly " + expected);
        }
    }

    /** Sve što inspector prijavi kao okvire svih segmenata: (fajl, redni broj, ključ, vrsta). */
    record FrameInfo(String file, long sequence, String key, String kind) {
    }

    /** Okviri iz {@code inspect wal --frames}; neuspeh ako dokument nije JSON ili nema {@code frames}. */
    static List<FrameInfo> frames(InspectTool.Result r, String what) {
        if (r.json() == null) {
            throw new ScenarioFailure(what + ": inspect wal printed no JSON (exit " + r.exitCode() + ")");
        }
        List<FrameInfo> out = new ArrayList<>();
        for (Object o : list(r.json().get("segments"), "segments")) {
            Map<String, Object> seg = obj(o, "segments[]");
            Object frames = seg.get("frames");
            if (frames == null) {
                if (num(seg.get("recordCount"), "recordCount") > 0) {
                    throw new ScenarioFailure(what + ": run inspect wal with --frames (no frames listed for " + seg.get("file") + ")");
                }
                continue;
            }
            for (Object f : list(frames, "frames")) {
                Map<String, Object> m = obj(f, "frames[]");
                out.add(new FrameInfo(String.valueOf(seg.get("file")), num(m.get("sequence"), "sequence"),
                        String.valueOf(m.get("key")), String.valueOf(m.get("kind"))));
            }
        }
        return out;
    }

    /**
     * Posle oporavka (i čvora koji je ubijen) log ne sme da sadrži kopije: nijedan redni broj dva puta, nijedan iznad najvećeg
     * ranije potvrđenog, ni više okvira od onoga što je bilo upisano (okviri smeju samo da nestanu kada ih pokrije flush).
     */
    static void noReplayCopies(InspectTool.Result r, long highestSequence, long maxFrames, String when) {
        if ("CORRUPT".equals(r.json() == null ? null : r.json().get("status"))) {
            throw new ScenarioFailure(when + ": the log is CORRUPT after recovery: " + r.json().get("recovery"));
        }
        List<FrameInfo> frames = frames(r, when);
        Set<Long> seen = new HashSet<>();
        for (FrameInfo f : frames) {
            if (!seen.add(f.sequence())) {
                throw new ScenarioFailure(when + ": sequence " + f.sequence() + " appears twice in the log (" + f.file()
                        + "): replay appended a duplicate");
            }
            if (f.sequence() > highestSequence) {
                throw new ScenarioFailure(when + ": the log holds sequence " + f.sequence() + " above the highest valid " + highestSequence
                        + ": recovery appended a new record (" + f.file() + ", key " + f.key() + ")");
            }
        }
        if (frames.size() > maxFrames) {
            throw new ScenarioFailure(when + ": the log holds " + frames.size() + " frames, at most " + maxFrames
                    + " were ever written: the log grew during recovery");
        }
    }

    /** Poslednji okvir (po redosledu segmenata i položaju) je tačno zadati ključ, redni broj i vrsta. */
    static void lastFrame(List<FrameInfo> frames, String key, long sequence, String kind, String when) {
        if (frames.isEmpty()) {
            throw new ScenarioFailure(when + ": the log lists no frames");
        }
        FrameInfo last = frames.get(frames.size() - 1);
        if (!last.key().equals(key) || last.sequence() != sequence || !last.kind().equals(kind)) {
            throw new ScenarioFailure(when + ": the last frame is " + last.kind() + " " + last.key() + " @" + last.sequence()
                    + ", expected " + kind + " " + key + " @" + sequence);
        }
    }

    /** Segment bez ijednog zapisa (samo zaglavlje) mora imati tačno 24 bajta; ništa nije dopisano. */
    static void freshActiveSegmentIsEmpty(long sizeBytes, String when) {
        if (sizeBytes != WalFiles.HEADER_LENGTH) {
            throw new ScenarioFailure(when + ": the new active WAL has " + sizeBytes + " bytes, expected only the " + WalFiles.HEADER_LENGTH
                    + "-byte header (the replay must not append recovered records)");
        }
    }

    // ---------------- CP1-WAL-006: pad posle dopisivanja, pre force-a ----------------

    /**
     * Pre oporavka: dopisivanje je završeno, force nije; okruženje je zadržalo kompletan okvir ILI ga nije. Dozvoljena su
     * samo ova dva kompletna stanja fajla (inače je opažanje van modela). Vraća da li je okvir zadržan; test to NE koristi
     * kao očekivanje (samo kao beleška).
     */
    static boolean preSyncInspection(InspectTool.Result r, String walFile, long confirmedRecords, long confirmedLength, long frameLength) {
        if (r.json() == null || r.exitCode() != 0) {
            throw new ScenarioFailure("inspect wal before recovery printed no valid result (exit " + r.exitCode() + ")");
        }
        Map<String, Object> seg = null;
        for (Object o : list(r.json().get("segments"), "segments")) {
            Map<String, Object> s = obj(o, "segments[]");
            if (walFile.equals(s.get("file"))) {
                seg = s;
            }
        }
        if (seg == null) {
            throw new ScenarioFailure("inspect wal does not list " + walFile);
        }
        long size = num(seg.get("sizeBytes"), "sizeBytes");
        long records = num(seg.get("recordCount"), "recordCount");
        boolean complete = "VALID".equals(r.json().get("status")) && "VALID".equals(seg.get("classification"));
        if (complete && records == confirmedRecords && size == confirmedLength) {
            return false;
        }
        if (complete && records == confirmedRecords + 1 && size == confirmedLength + frameLength) {
            return true;
        }
        throw new ScenarioFailure("before recovery the log is " + r.json().get("status") + " with " + records + " records and " + size
                + " bytes; the append had finished, so only the complete frame (" + (confirmedRecords + 1) + " records, "
                + (confirmedLength + frameLength) + " bytes) or its absence (" + confirmedRecords + " records, " + confirmedLength
                + " bytes) is a possible state");
    }

    /**
     * Oporavljeni model posle pada pre force-a: {@code base} je UVEK tačno {@code V}; kandidat je ili tačno {@code C} ili
     * potpuno odsutan. Oracle NE zahteva ni prisustvo ni odsustvo. {@code null} znači NOT_FOUND.
     *
     * @return da li je kandidat prisutan (samo za izveštaj i brojanje replay-a)
     */
    static boolean baseKeptAndCandidateCompleteOrAbsent(byte[] baseObserved, byte[] baseExpected, byte[] candidateObserved,
                                                       byte[] candidateExpected, String when) {
        if (baseObserved == null) {
            throw new ScenarioFailure(when + ": the earlier confirmed base is ABSENT after recovery: a confirmed mutation was lost");
        }
        if (!java.util.Arrays.equals(baseObserved, baseExpected)) {
            throw new ScenarioFailure(when + ": the earlier confirmed base has a different value after recovery");
        }
        if (candidateObserved == null) {
            return false;
        }
        if (!java.util.Arrays.equals(candidateObserved, candidateExpected)) {
            throw new ScenarioFailure(when + ": the candidate is present with " + candidateObserved.length + " bytes that are not exactly C ("
                    + candidateExpected.length + " bytes): only the complete value or absence is allowed, never a partial or other value");
        }
        return true;
    }

    /** Redni broj nove mutacije posle oporavka: veći od svakog zadržanog važećeg okvira. */
    static void sequenceAboveRetained(long assigned, long highestRetained, String when) {
        if (assigned <= highestRetained) {
            throw new ScenarioFailure(when + ": the mutation got sequence " + assigned + " but the log retains a valid frame with sequence "
                    + highestRetained + ": a sequence number was reused");
        }
    }

    // ---------------- CP1-WAL-008: ponavljani padovi tokom oporavka ----------------

    static final String HOOK_MANIFEST = "recovery.after-manifest-load";
    static final String HOOK_TRUNCATE = "recovery.after-wal-tail-truncate";
    static final String HOOK_REPLAY = "recovery.after-wal-replay.before-ready";

    /**
     * Plan padova je ispravan: svaki hook se bar jednom pojavljuje, replay hook bar dvaput (korak 4 zadatka), i prvi pad na
     * {@code recovery.after-wal-tail-truncate} dolazi PRE prvog pada na replay hook-u, jer se završetak odseca samo jednom: kasnije
     * pokretanje vidi već popravljen log, pa hook odsecanja više nije dostižan (pravilo bez pada bi završilo spremnošću).
     */
    static void validCrashPlan(List<String> hooks) {
        int truncate = hooks.indexOf(HOOK_TRUNCATE);
        int firstReplay = hooks.indexOf(HOOK_REPLAY);
        if (!hooks.contains(HOOK_MANIFEST) || truncate < 0 || firstReplay < 0
                || hooks.stream().filter(HOOK_REPLAY::equals).count() < 2) {
            throw new ScenarioFailure("the crash plan " + hooks + " must crash at every recovery hook, the replay hook at least twice");
        }
        if (truncate > firstReplay) {
            throw new ScenarioFailure("the crash plan " + hooks + " puts the replay hook before the tail-truncate hook: the truncate hook "
                    + "could then never be reached again (the tail is repaired in the first run that reaches the replay hook)");
        }
    }

    /**
     * Stanje WAL-a posle jednog pada tokom oporavka (inspector na kopiji, sa {@code --frames}): nijedan okvir nije dodat ni
     * izgubljen (redni brojevi tačno {@code 1..baseRecords}); segment sa podacima ima TAČNO {@code L} bajtova ako je popravka već
     * izvršena (nikad manje: ne sme se skratiti kompletan okvir), a pre popravke {@code L + prefix} sa prekinutim završetkom
     * na {@code L}; broj praznih segmenata je ograničen.
     */
    static void walAfterCrashedRecovery(InspectTool.Result r, String dataSegment, long validLength, long prefix, boolean tailRepaired,
                                        long baseRecords, String when) {
        if (r.json() == null) {
            throw new ScenarioFailure(when + ": inspect wal printed no JSON (exit " + r.exitCode() + ")");
        }
        Object status = r.json().get("status");
        if ("CORRUPT".equals(status)) {
            throw new ScenarioFailure(when + ": the log is CORRUPT after an interrupted recovery: " + r.json().get("recovery"));
        }
        if (tailRepaired && !"VALID".equals(status)) {
            throw new ScenarioFailure(when + ": the tail was already repaired but the log is " + status);
        }
        if (!tailRepaired && !"TORN_TAIL".equals(status)) {
            throw new ScenarioFailure(when + ": no repair has happened yet but the log is " + status + " (expected the untouched TORN_TAIL)");
        }
        Map<String, Object> data = null;
        int empties = 0;
        for (Object o : list(r.json().get("segments"), "segments")) {
            Map<String, Object> seg = obj(o, "segments[]");
            if (dataSegment.equals(seg.get("file"))) {
                data = seg;
            }
            if (num(seg.get("recordCount"), "recordCount") == 0) {
                empties++;
            }
        }
        if (data == null) {
            throw new ScenarioFailure(when + ": the segment " + dataSegment + " with the unflushed records was removed");
        }
        long size = num(data.get("sizeBytes"), "sizeBytes");
        if (tailRepaired) {
            WalOracles.truncatedExactly(size, validLength, when + " (" + dataSegment + ")");
        } else if (size != validLength + prefix) {
            throw new ScenarioFailure(when + ": the segment has " + size + " bytes before any repair, expected the untouched " + (validLength + prefix));
        }
        if (num(data.get("validLength"), "validLength") != validLength) {
            throw new ScenarioFailure(when + ": the valid end of the log is " + data.get("validLength") + ", expected L=" + validLength);
        }
        if (empties > 2) {
            throw new ScenarioFailure(when + ": " + empties + " empty WAL segments accumulated (recovery must retire them)");
        }
        Set<Long> sequences = new TreeSet<>();
        List<FrameInfo> frames = frames(r, when);
        for (FrameInfo f : frames) {
            sequences.add(f.sequence());
        }
        if (frames.size() != baseRecords || sequences.size() != baseRecords || !sequences.equals(range(baseRecords))) {
            throw new ScenarioFailure(when + ": the log holds " + frames.size() + " frames with sequences " + sequences + ", expected exactly 1.."
                    + baseRecords + " once each: recovery added, repeated or removed a complete record");
        }
    }

    private static Set<Long> range(long n) {
        Set<Long> s = new TreeSet<>();
        for (long i = 1; i <= n; i++) {
            s.add(i);
        }
        return s;
    }

    /** Konačno stanje test kopije (opaženi model) mora biti isto što i kontrola bez pada, ključ po ključ i bajt po bajt. */
    static void sameLogicalState(ReferenceModel control, ReferenceModel actual, String when) {
        if (!control.sameState(actual)) {
            throw new ScenarioFailure(when + ": the final state of the repeatedly crashed volume differs from the control recovered "
                    + "without crashes; control " + control.describe() + " vs actual " + actual.describe());
        }
    }
}
