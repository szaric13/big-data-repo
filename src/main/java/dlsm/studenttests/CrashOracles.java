package dlsm.studenttests;

import dlsm.studenttests.FlushOracles.ManifestView;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static dlsm.studenttests.ScenarioSupport.list;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;

/**
 * Oracle kampanje padova CP1-MDL-002 (odeljak 29.6). ČISTE funkcije nad opažanjima (JSON inspektora, imena i otisci fajlova, dnevnik procesa,
 * brojači iz statusa): nemaju mreže ni procesa, pa ih {@code CrashOraclesSelfCheckTest} hrani FABRIKOVANIM pogrešnim opažanjima. Nijedna klasa
 * produkcionog WAL/MemTable/SSTable/merge koda se ne poziva: očekivanja dolaze iz specifikacije (tabele matrice za {@code CRASH} i {@code IO_ERROR})
 * i iz formule o dužini okvira ({@link WalFiles}). Svaki red matrice je jedna metoda; poruke imenuju hook i pravilo koje je prekršeno.
 */
final class CrashOracles {

    private CrashOracles() {
    }

    // ================================================================================================================
    // logički ishod: izvođenje skupa kandidata PRE oporavka
    // ================================================================================================================

    /** Šta hook dokazuje o ciljnoj mutaciji (matrica "Obavezni logički ishod"). */
    enum Presence {
        /** Mutacija nikad nije dopisana (hook je pre dopisivanja ili pre kompletnog okvira): ostaje samo kandidat BEZ mutacije. */
        ABSENT,
        /** Kompletan okvir je dopisan, force nije dokazan: dva kompletna kandidata (odsutna ili potpuno primenjena). */
        EITHER,
        /** Force je uspeo: ostaje samo kandidat SA mutacijom. */
        PRESENT,
        /** Nijedna mutacija nije u toku (održavanje, skeniranje, oporavak). */
        NO_TARGET
    }

    /** Izvodi se isključivo iz imena hook-a i akcije (CRASH ili IO_ERROR), nikad iz odgovora oporavka. */
    static Presence derive(String hook, String action) {
        boolean io = "IO_ERROR".equals(action);
        return switch (hook) {
            case "wal.before-append", "wal.after-record-prefix", "rotation.after-new-wal-sync.before-switch", "rotation.after-switch.before-flush" ->
                    Presence.ABSENT;
            case "wal.after-append.before-sync" -> Presence.EITHER;
            case "wal.after-sync.before-memtable", "memtable.after-apply.before-response" -> {
                if (io) {
                    throw new ScenarioFailure("SETUP", hook + " has no IO_ERROR mapping in 26.1");
                }
                yield Presence.PRESENT;
            }
            default -> Presence.NO_TARGET;
        };
    }

    /**
     * Skup kandidata je kompletan i ograničen: najviše dva stanja, a sva se razlikuju SAMO na ključu neizvesne mutacije. Svaka potvrđena operacija
     * je zato prisutna u SVIM kandidatima ("sve je dozvoljeno posle pada" i delimična vrednost se ovde ne mogu predstaviti).
     */
    static void candidatesBounded(ReferenceModel confirmed, List<ReferenceModel> candidates, String uncertainKey, String when) {
        if (candidates.isEmpty() || candidates.size() > CandidateSet.MAX_CANDIDATES) {
            throw new ScenarioFailure(when + ": the candidate set has " + candidates.size() + " states, expected 1.." + CandidateSet.MAX_CANDIDATES
                    + " (an unbounded set would accept any outcome)");
        }
        Set<String> keys = new TreeSet<>();
        for (ReferenceModel.Entry e : confirmed.scan(MdlPlan.BOTTOM, MdlPlan.TOP, Integer.MAX_VALUE)) {
            keys.add(e.key());
        }
        for (ReferenceModel c : candidates) {
            for (ReferenceModel.Entry e : c.scan(MdlPlan.BOTTOM, MdlPlan.TOP, Integer.MAX_VALUE)) {
                keys.add(e.key());
            }
        }
        for (String key : keys) {
            if (key.equals(uncertainKey)) {
                continue;
            }
            for (ReferenceModel c : candidates) {
                if (!ReferenceModel.same(confirmed.get(key), c.get(key))) {
                    throw new ScenarioFailure(when + ": candidate differs from the confirmed model on " + key
                            + ", which is not the key of the uncertain mutation (" + uncertainKey + "): a confirmed operation is missing from a candidate");
                }
            }
        }
    }

    /**
     * Posle oporavka koji treba da bude zdrav: stvarno stanje je tačno jedan KOMPLETAN kandidat. Posle čitanja celog prostora ključeva skup mora biti
     * razrešen (neobjašnjeno grananje je zabranjeno), a prisustvo mutacije mora odgovarati onome što je fizički postojalo pre oporavka
     * ({@code frameCompleteOnDisk}, samo za kandidata sa dvosmislenošću).
     */
    static boolean resolved(List<ReferenceModel> remaining, ReferenceModel withoutTarget, Boolean frameCompleteOnDisk, String when) {
        if (remaining.size() != 1) {
            throw new ScenarioFailure(when + ": " + remaining.size() + " candidates remain after the whole key space was read; the outcome must be resolved "
                    + "(unexplained branching of the candidate set is forbidden)");
        }
        boolean present = !remaining.get(0).sameState(withoutTarget);
        if (frameCompleteOnDisk != null && frameCompleteOnDisk != present) {
            throw new ScenarioFailure(when + ": the target mutation is " + (present ? "present" : "absent") + " after recovery although its WAL frame was "
                    + (frameCompleteOnDisk ? "complete" : "not complete") + " on disk before recovery (a complete valid frame must be replayed; a missing one cannot appear)");
        }
        return present;
    }

    // ================================================================================================================
    // dokaz da je hook zaista stigao (dnevnik procesa)
    // ================================================================================================================

    /**
     * Dnevnik procesa ({@code failpoint.triggered}) dokazuje da je hook aktiviran sa traženom akcijom, i da je to JEDINI hook koji je aktiviran u tom
     * procesu (pad pri drugom hook-u bi pokrio pogrešnu granicu). {@code requestId} ili {@code contextKey} sužavaju dokaz na tačan zahtev/kontekst.
     */
    static void hookTriggered(String log, String hook, String action, String requestId, String contextKey, Long contextValue, String when) {
        int matching = 0;
        for (String line : log.split("\\R")) {
            if (!line.contains("\"event\":\"failpoint.triggered\"")) {
                continue;
            }
            if (!line.contains("\"failpoint\":\"" + hook + "\"")) {
                throw new ScenarioFailure(when + ": a different failpoint was triggered in this process: " + line);
            }
            if (!line.contains("\"failpointAction\":\"" + action + "\"")) {
                throw new ScenarioFailure(when + ": the failpoint " + hook + " was triggered with a different action: " + line);
            }
            if (requestId != null && !line.contains("\"requestId\":\"" + requestId + "\"")) {
                throw new ScenarioFailure(when + ": the failpoint " + hook + " was triggered by another request: " + line);
            }
            if (contextKey != null && !line.contains("\"" + contextKey + "\":" + contextValue)) {
                throw new ScenarioFailure(when + ": the failpoint " + hook + " was triggered with another " + contextKey + ", expected " + contextValue + ": " + line);
            }
            matching++;
        }
        if (matching == 0) {
            throw new ScenarioFailure(when + ": the process log has no failpoint.triggered record for " + hook + " (" + action + "): the hook was not proven reached");
        }
    }

    /** Proces koji je pao pri oporavku nikad nije prijavio spremnost (nema {@code engine.opened}). */
    static void neverReported(String log, String when) {
        if (log.contains("\"event\":\"engine.opened\"") || log.contains("\"event\":\"node.ready\"")) {
            throw new ScenarioFailure(when + ": the node reported readiness before the recovery hook crash (a partial recovery must never be READY)");
        }
    }

    // ================================================================================================================
    // fizičke slike (pre pada i posle pada)
    // ================================================================================================================

    /** Imena i otisci fajlova volumena; {@code digests} su SHA-256 svih običnih fajlova po relativnoj putanji. */
    record Disk(Map<String, String> digests, Map<String, Long> walSizes, Set<String> sst, Set<String> tmp) {

        static Disk read(Path volume) throws IOException {
            Map<String, Long> wal = new TreeMap<>();
            for (String n : VolumeFiles.names(VolumeFiles.walDir(volume))) {
                wal.put(n, Files.size(VolumeFiles.walDir(volume).resolve(n)));
            }
            return new Disk(SstDamage.digests(volume), wal, VolumeFiles.names(VolumeFiles.sstDir(volume)), VolumeFiles.names(VolumeFiles.tmpDir(volume)));
        }

        Set<Long> sstIds() {
            return VolumeFiles.finalTableIds(sst);
        }

        long tmpTableFiles() {
            return tmp.stream().filter(n -> n.startsWith("sst-")).count();
        }
    }

    record Frame(long offset, long totalLength, long sequence, String kind, long keyLength, long valueLength) {
    }

    record Seg(long id, String file, long size, String classification, long recordCount, Long validLength, Long tornStart, Long tornIncomplete, Long tornDeclared,
               List<Frame> frames) {
    }

    /** WAL iz {@code inspect wal --frames}: status, segmenti i pravilo skraćivanja. */
    record WalView(String status, String recovery, Long truncAt, Long truncBytes, List<Seg> segments) {

        static WalView parse(Map<String, Object> json, String when) {
            if (json == null) {
                throw new ScenarioFailure(when + ": inspect wal printed no JSON");
            }
            List<Seg> segs = new ArrayList<>();
            for (Object o : list(json.get("segments"), "segments")) {
                Map<String, Object> s = obj(o, "segments[]");
                List<Frame> frames = new ArrayList<>();
                if (s.get("frames") instanceof List<?> fl) {
                    for (Object f : fl) {
                        Map<String, Object> m = obj(f, "frames[]");
                        if (m.get("sequence") instanceof Long seq) {
                            frames.add(new Frame(num(m.get("offset"), "offset"), num(m.get("totalLength"), "totalLength"), seq, String.valueOf(m.get("kind")),
                                    num(m.get("keyLength"), "keyLength"), num(m.get("valueLength"), "valueLength")));
                        }
                    }
                }
                Map<String, Object> torn = s.get("tornTail") instanceof Map<?, ?> ? obj(s.get("tornTail"), "tornTail") : null;
                segs.add(new Seg(num(s.get("id"), "id"), String.valueOf(s.get("file")), num(s.get("sizeBytes"), "sizeBytes"), String.valueOf(s.get("classification")),
                        num(s.get("recordCount"), "recordCount"), s.get("validLength") instanceof Long v ? v : null,
                        torn == null ? null : num(torn.get("frameStartOffset"), "frameStartOffset"),
                        torn == null ? null : num(torn.get("incompleteBytes"), "incompleteBytes"),
                        torn == null || !(torn.get("declaredFrameLength") instanceof Long d) ? null : d, frames));
            }
            Map<String, Object> rec = obj(json.get("recovery"), "recovery");
            Long at = null;
            Long bytes = null;
            if (rec.get("truncatesTail") instanceof Map<?, ?>) {
                Map<String, Object> t = obj(rec.get("truncatesTail"), "truncatesTail");
                at = num(t.get("atOffset"), "atOffset");
                bytes = num(t.get("bytes"), "bytes");
            }
            return new WalView(String.valueOf(json.get("status")), String.valueOf(rec.get("outcome")), at, bytes, segs);
        }

        Seg segment(long id) {
            for (Seg s : segments) {
                if (s.id() == id) {
                    return s;
                }
            }
            return null;
        }

        long totalRecords() {
            return segments.stream().mapToLong(Seg::recordCount).sum();
        }

        /** Broj kompletnih okvira sa rednim brojem IZNAD praga: to je tačno ono što oporavak sme da primeni (nezavisno od engine-a). */
        long framesAbove(long highWater) {
            long n = 0;
            for (Seg s : segments) {
                for (Frame f : s.frames()) {
                    if (f.sequence() > highWater) {
                        n++;
                    }
                }
            }
            return n;
        }

        boolean torn() {
            return "TORN_TAIL".equals(status);
        }

        long maxId() {
            return segments.stream().mapToLong(Seg::id).max().orElse(0);
        }
    }

    /** Stanje JEDNOG ŽIVOG mirnog čvora neposredno pre okidanja (status + fajlovi + inspektor nad snimkom). */
    record Pre(ManifestView manifest, String manifestSha, Disk disk, WalView wal, long nextSequence, long activeWalId) {

        long activeSize() {
            return disk.walSizes().get(WalFiles.fileName(activeWalId));
        }
    }

    /** Stanje kopije volumena ZAUSTAVLJENOG procesa (posle pada). {@code manifest} je {@code null} ako inspektor ne prijavi važeći manifest. */
    record Post(ManifestView manifest, String manifestSha, Disk disk, WalView wal) {
    }

    /** Ciljna mutacija u toku (samo za hook-ove mutacije). */
    record Target(String key, boolean delete, long valueLength, long prefixBytes, long expectedSequence) {

        long frameLength() {
            return WalFiles.frameLength(key.length(), delete ? 0 : (int) valueLength);
        }
    }

    private static boolean walPreserved(Pre pre, Post post) {
        for (Map.Entry<String, Long> e : pre.disk().walSizes().entrySet()) {
            Long now = post.disk().walSizes().get(e.getKey());
            if (now == null || !now.equals(e.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static void requireWalPreserved(Pre pre, Post post, String hook) {
        for (Map.Entry<String, Long> e : pre.disk().walSizes().entrySet()) {
            Long now = post.disk().walSizes().get(e.getKey());
            if (now == null) {
                throw new ScenarioFailure(hook + ": the WAL file " + e.getKey() + " was deleted although its records are not covered yet");
            }
            if (!now.equals(e.getValue())) {
                throw new ScenarioFailure(hook + ": the WAL file " + e.getKey() + " changed size " + e.getValue() + " -> " + now);
            }
        }
    }

    private static void requireManifestUnchanged(Pre pre, Post post, String hook) {
        if (!pre.manifestSha().equals(post.manifestSha())) {
            throw new ScenarioFailure(hook + ": MANIFEST.json changed although this boundary precedes the manifest publication (the old manifest must stay authoritative)");
        }
    }

    // ================================================================================================================
    // matrica CRASH, fizički deo
    // ================================================================================================================

    /** Hook-ovi mutacije: šta je fizički upisano u aktivni segment. Vraća {@code true} ako je kompletan okvir ostao u WAL-u. */
    static boolean walCrash(String hook, Pre pre, Post post, Target t) {
        long id = pre.activeWalId();
        Seg seg = post.wal().segment(id);
        if (seg == null) {
            throw new ScenarioFailure(hook + ": the active WAL segment " + id + " is missing after the crash");
        }
        long before = pre.activeSize();
        long frame = t.frameLength();
        long records = pre.wal().segment(id) == null ? 0 : pre.wal().segment(id).recordCount();
        for (Seg other : post.wal().segments()) {
            Long preSize = pre.disk().walSizes().get(other.file());
            if (other.id() != id && preSize != null && other.size() != preSize) {
                throw new ScenarioFailure(hook + ": the earlier WAL segment " + other.file() + " changed (" + preSize + " -> " + other.size() + ")");
            }
        }
        switch (hook) {
            case "wal.before-append" -> {
                if (seg.size() != before) {
                    throw new ScenarioFailure(hook + ": the segment has " + seg.size() + " bytes, expected " + before + ": a byte of the target frame exists although the crash precedes the append");
                }
                requireValid(hook, post.wal(), seg, records);
                return false;
            }
            case "wal.after-record-prefix" -> {
                if (seg.size() != before + t.prefixBytes()) {
                    throw new ScenarioFailure(hook + ": the segment has " + seg.size() + " bytes, expected exactly " + (before + t.prefixBytes())
                            + " (the earlier frames plus a strict prefix of " + t.prefixBytes() + " of " + frame + " bytes)");
                }
                if (!post.wal().torn() || !"TORN_TAIL".equals(seg.classification()) || seg.tornStart() == null || seg.tornStart() != before
                        || seg.tornIncomplete() == null || seg.tornIncomplete() != t.prefixBytes()) {
                    throw new ScenarioFailure(hook + ": the inspector must report a torn tail starting at " + before + " with " + t.prefixBytes() + " bytes, got status "
                            + post.wal().status() + " start " + seg.tornStart() + " bytes " + seg.tornIncomplete());
                }
                if (t.prefixBytes() >= 8 && (seg.tornDeclared() == null || seg.tornDeclared() != frame)) {
                    throw new ScenarioFailure(hook + ": the prefix includes the length guard, which must declare the frame length " + frame + ", got " + seg.tornDeclared());
                }
                if (seg.recordCount() != records) {
                    throw new ScenarioFailure(hook + ": the earlier complete frames changed (" + records + " -> " + seg.recordCount() + ")");
                }
                if (post.wal().truncAt() == null || post.wal().truncAt() != before) {
                    throw new ScenarioFailure(hook + ": the recovery rule would cut at " + post.wal().truncAt() + ", expected exactly the start of the target frame " + before);
                }
                return false;
            }
            case "wal.after-append.before-sync" -> {
                if (seg.size() == before) {
                    requireValid(hook, post.wal(), seg, records);
                    return false;
                }
                if (seg.size() != before + frame) {
                    throw new ScenarioFailure(hook + ": the segment has " + seg.size() + " bytes: neither without the target (" + before + ") nor with the complete frame ("
                            + (before + frame) + "); a partial frame is not allowed at this boundary");
                }
                requireValid(hook, post.wal(), seg, records + 1);
                lastFrame(hook, seg, t);
                return true;
            }
            case "wal.after-sync.before-memtable", "memtable.after-apply.before-response" -> {
                if (seg.size() != before + frame) {
                    throw new ScenarioFailure(hook + ": the segment has " + seg.size() + " bytes, expected " + (before + frame)
                            + ": the forced complete frame must be on disk (the mutation is durable)");
                }
                requireValid(hook, post.wal(), seg, records + 1);
                lastFrame(hook, seg, t);
                return true;
            }
            default -> throw new ScenarioFailure("SETUP", hook + " is not a mutation hook");
        }
    }

    private static void requireValid(String hook, WalView wal, Seg seg, long records) {
        if (!"VALID".equals(wal.status()) || !"VALID".equals(seg.classification()) || !"STARTS".equals(wal.recovery())) {
            throw new ScenarioFailure(hook + ": the WAL must be VALID (no invented corruption and no torn tail), got " + wal.status() + "/" + seg.classification());
        }
        if (seg.recordCount() != records) {
            throw new ScenarioFailure(hook + ": the segment has " + seg.recordCount() + " complete frames, expected " + records);
        }
    }

    private static void lastFrame(String hook, Seg seg, Target t) {
        if (seg.frames().isEmpty()) {
            throw new ScenarioFailure("SETUP", hook + ": the inspector gave no frames (run it with --frames)");
        }
        Frame f = seg.frames().get(seg.frames().size() - 1);
        if (f.sequence() != t.expectedSequence() || f.keyLength() != t.key().length() || f.valueLength() != (t.delete() ? 0 : t.valueLength())
                || !f.kind().equals(t.delete() ? "DELETE" : "PUT") || f.totalLength() != t.frameLength()) {
            throw new ScenarioFailure(hook + ": the last complete frame (sequence " + f.sequence() + ", " + f.kind() + ", key " + f.keyLength() + " B, value " + f.valueLength()
                    + " B) is not the target mutation (sequence " + t.expectedSequence() + ", " + (t.delete() ? "DELETE" : "PUT") + ", key " + t.key().length() + " B, value "
                    + (t.delete() ? 0 : t.valueLength()) + " B)");
        }
    }

    /** Rotacija pre dopisivanja ciljne mutacije: stari aktivni WAL nepromenjen, prazan nov segment sa većim ID-jem, manifest i tabele netaknuti. */
    static void rotationCrash(String hook, Pre pre, Post post) {
        requireManifestUnchanged(pre, post, hook);
        if (!pre.disk().sst().equals(post.disk().sst())) {
            throw new ScenarioFailure(hook + ": the SSTable files changed " + pre.disk().sst() + " -> " + post.disk().sst() + " although no flush ran yet");
        }
        requireWalPreserved(pre, post, hook);
        List<Seg> added = new ArrayList<>();
        for (Seg s : post.wal().segments()) {
            if (!pre.disk().walSizes().containsKey(s.file())) {
                added.add(s);
            }
        }
        if (added.size() != 1) {
            throw new ScenarioFailure(hook + ": expected exactly one new WAL segment, found " + added.size());
        }
        Seg fresh = added.get(0);
        if (fresh.id() <= pre.wal().maxId() || fresh.size() != WalFiles.HEADER_LENGTH || fresh.recordCount() != 0 || !"VALID".equals(fresh.classification())) {
            throw new ScenarioFailure(hook + ": the new segment " + fresh.file() + " must be a complete empty segment (header only, " + WalFiles.HEADER_LENGTH + " bytes) with an ID above "
                    + pre.wal().maxId() + ", got size " + fresh.size() + " records " + fresh.recordCount() + " " + fresh.classification());
        }
        if (!"VALID".equals(post.wal().status())) {
            throw new ScenarioFailure(hook + ": the WAL must be VALID, got " + post.wal().status());
        }
    }

    /** Prekinuto čitanje ne stvara mutaciju: nijedan bajt nijednog fajla se nije promenio. */
    static void scanCrash(String hook, Pre pre, Post post) {
        filesIdentical(pre.disk().digests(), post.disk().digests(), hook + " (an interrupted read must not change any file)");
    }

    static void filesIdentical(Map<String, String> before, Map<String, String> after, String when) {
        SstPhase2Oracles.filesUntouched(before, after, when);
    }

    /** Oblik održavanja: flush ili compaction, i ulazi compaction-a (svi objavljeni ID-jevi). */
    record Shape(boolean compaction, Set<Long> inputs) {
    }

    /**
     * Red matrice za hook-ove skladišta/održavanja. {@code orphanValid} je ishod {@code inspect sstable} nad jedinim novim konačnim fajlom (ili {@code null}
     * ako se ne proverava). Vraća ID novog konačnog fajla ili -1.
     */
    static long maintenanceCrash(String hook, Pre pre, Post post, Shape shape, Boolean orphanValid) {
        Set<Long> newFinal = new TreeSet<>(post.disk().sstIds());
        newFinal.removeAll(pre.disk().sstIds());
        Set<Long> newTmp = new TreeSet<>(VolumeFiles.tempTableIds(post.disk().tmp()));
        newTmp.removeAll(VolumeFiles.tempTableIds(pre.disk().tmp()));
        requireWalPreserved(pre, post, hook);
        Set<Long> oldTables = new TreeSet<>(pre.manifest().tableIds());
        switch (hook) {
            case "sstable.after-write.before-sync", "sstable.after-sync.before-rename" -> {
                requireManifestUnchanged(pre, post, hook);
                if (!newFinal.isEmpty()) {
                    throw new ScenarioFailure(hook + ": a final .sst name " + newFinal + " exists before the atomic rename (the temporary name must still be the only one)");
                }
                if (newTmp.size() > 1) {
                    throw new ScenarioFailure(hook + ": more than one new temporary table file: " + newTmp);
                }
                return -1;
            }
            case "sstable.after-rename.before-directory-sync" -> {
                requireManifestUnchanged(pre, post, hook);
                if (newFinal.size() > 1) {
                    throw new ScenarioFailure(hook + ": more than one new final .sst: " + newFinal);
                }
                for (long id : newFinal) {
                    if (pre.manifest().tableIds().contains(id) || (post.manifest() != null && post.manifest().tableIds().contains(id))) {
                        throw new ScenarioFailure(hook + ": the manifest depends on the unsynced final name " + id);
                    }
                }
                return newFinal.isEmpty() ? -1 : newFinal.iterator().next();
            }
            case "manifest.after-temp-sync.before-rename", "flush.after-sstable-finalize.before-manifest", "compaction.after-output-finalize.before-manifest" -> {
                requireManifestUnchanged(pre, post, hook);
                if (newFinal.size() != 1) {
                    throw new ScenarioFailure(hook + ": expected exactly one finalized unreferenced output, found " + newFinal);
                }
                long out = newFinal.iterator().next();
                if (orphanValid != null && !orphanValid) {
                    throw new ScenarioFailure(hook + ": the finalized output " + out + " must be a complete valid table (force of file and directory succeeded before this boundary)");
                }
                inputsPresent(hook, pre, post);
                return out;
            }
            case "compaction.after-selection.before-output" -> {
                requireManifestUnchanged(pre, post, hook);
                if (!newFinal.isEmpty() || !newTmp.isEmpty()) {
                    throw new ScenarioFailure(hook + ": an output file exists (" + newFinal + " / " + newTmp + ") although the output build has not started");
                }
                inputsPresent(hook, pre, post);
                return -1;
            }
            case "manifest.after-rename.before-directory-sync" -> {
                if (post.manifest() == null) {
                    throw new ScenarioFailure(hook + ": no complete valid manifest after the crash (the old or the new one must be complete)");
                }
                if (newFinal.size() != 1) {
                    throw new ScenarioFailure(hook + ": expected exactly one finalized output, found " + newFinal);
                }
                long out = newFinal.iterator().next();
                inputsPresent(hook, pre, post);
                ManifestView m = post.manifest();
                boolean isOld = m.generation() == pre.manifest().generation() && new TreeSet<>(m.tableIds()).equals(oldTables) && m.flushedThrough() == pre.manifest().flushedThrough();
                Set<Long> expectedNew = expectedNewTables(oldTables, shape, out);
                boolean isNew = m.generation() == pre.manifest().generation() + 1 && new TreeSet<>(m.tableIds()).equals(expectedNew);
                if (isOld == isNew) {
                    throw new ScenarioFailure(hook + ": the manifest is neither exactly the complete old (generation " + pre.manifest().generation() + ", tables " + oldTables
                            + ") nor exactly the complete new one (generation " + (pre.manifest().generation() + 1) + ", tables " + expectedNew + "): generation " + m.generation()
                            + ", tables " + m.tableIds());
                }
                return out;
            }
            case "flush.after-manifest-publish.before-wal-delete", "compaction.after-manifest-publish.before-input-delete" -> {
                if (newFinal.size() != 1) {
                    throw new ScenarioFailure(hook + ": expected exactly one published output file, found " + newFinal);
                }
                long out = newFinal.iterator().next();
                ManifestView m = post.manifest();
                if (m == null) {
                    throw new ScenarioFailure(hook + ": the published manifest is not complete and valid");
                }
                Set<Long> expectedNew = expectedNewTables(oldTables, shape, out);
                if (m.generation() != pre.manifest().generation() + 1 || !new TreeSet<>(m.tableIds()).equals(expectedNew)) {
                    throw new ScenarioFailure(hook + ": the new manifest must be generation " + (pre.manifest().generation() + 1) + " with tables " + expectedNew + ", got generation "
                            + m.generation() + " tables " + m.tableIds());
                }
                if (hook.startsWith("flush.") && m.flushedThrough() != pre.nextSequence() - 1) {
                    throw new ScenarioFailure(hook + ": the high-water mark must cover the whole flushed generation (" + (pre.nextSequence() - 1) + "), got " + m.flushedThrough());
                }
                if (hook.startsWith("compaction.") && m.flushedThrough() != pre.manifest().flushedThrough()) {
                    throw new ScenarioFailure(hook + ": compaction must not move the high-water mark (" + pre.manifest().flushedThrough() + " -> " + m.flushedThrough() + ")");
                }
                inputsPresent(hook, pre, post);
                return out;
            }
            default -> throw new ScenarioFailure("SETUP", hook + " is not a maintenance hook");
        }
    }

    static Set<Long> expectedNewTables(Set<Long> oldTables, Shape shape, long output) {
        Set<Long> s = new TreeSet<>(oldTables);
        if (shape.compaction()) {
            s.removeAll(shape.inputs());
        }
        s.add(output);
        return s;
    }

    /** Nijedan ulaz nije obrisan pre objavljivanja (i, na ovim granicama, ni posle: brisanje dolazi tek posle hook-a). */
    private static void inputsPresent(String hook, Pre pre, Post post) {
        for (String f : pre.disk().sst()) {
            if (!post.disk().sst().contains(f)) {
                throw new ScenarioFailure(hook + ": the SSTable file " + f + " was deleted at this boundary although nothing may be deleted before it");
            }
        }
    }

    // ================================================================================================================
    // matrica CRASH za oporavak (pad pri pokretanju)
    // ================================================================================================================

    /** Stanje zaustavljenog volumena PRE pokretanja koje će pasti (otisci i WAL iz inspektora). */
    record Stopped(Disk disk, WalView wal) {
    }

    static void recoveryCrash(String hook, Stopped before, Stopped after, String log) {
        neverReported(log, hook);
        switch (hook) {
            case "recovery.after-manifest-load" ->
                    filesIdentical(before.disk().digests(), after.disk().digests(), hook + " (nothing may be cleaned, truncated or replayed before this boundary)");
            case "recovery.after-wal-tail-truncate" -> {
                if (!before.wal().torn() || before.wal().truncAt() == null) {
                    throw new ScenarioFailure("SETUP", hook + ": the volume before this restart had no torn tail, so the boundary is not reachable");
                }
                long cut = before.wal().truncAt();
                Seg tornBefore = null;
                for (Seg s : before.wal().segments()) {
                    if ("TORN_TAIL".equals(s.classification())) {
                        tornBefore = s;
                    }
                }
                Seg now = after.wal().segment(tornBefore.id());
                if (now == null || now.size() != cut) {
                    throw new ScenarioFailure(hook + ": the repaired segment must be exactly " + cut + " bytes (durable repair), got " + (now == null ? "missing" : now.size() + ""));
                }
                if (!"VALID".equals(after.wal().status()) || now.recordCount() != tornBefore.recordCount()) {
                    throw new ScenarioFailure(hook + ": after the repair the WAL must be VALID with the same " + tornBefore.recordCount() + " complete frames (no further complete frame may be cut), got "
                            + after.wal().status() + " with " + now.recordCount());
                }
                for (Map.Entry<String, String> e : before.disk().digests().entrySet()) {
                    if (!e.getKey().equals("lsm/wal/" + tornBefore.file()) && !e.getValue().equals(after.disk().digests().get(e.getKey()))) {
                        throw new ScenarioFailure(hook + ": " + e.getKey() + " changed or disappeared before the boundary where only the tail repair is durable");
                    }
                }
            }
            case "recovery.after-wal-replay.before-ready" -> {
                if (after.wal().totalRecords() > before.wal().totalRecords()) {
                    throw new ScenarioFailure(hook + ": the WAL grew from " + before.wal().totalRecords() + " to " + after.wal().totalRecords()
                            + " complete frames: replayed records must not be appended as new frames");
                }
                if (after.wal().maxId() <= before.wal().maxId()) {
                    throw new ScenarioFailure(hook + ": the new active segment must have an ID above every earlier one (" + before.wal().maxId() + "), the highest now is " + after.wal().maxId());
                }
                Seg fresh = after.wal().segment(after.wal().maxId());
                if (fresh.recordCount() != 0 || fresh.size() != WalFiles.HEADER_LENGTH) {
                    throw new ScenarioFailure(hook + ": the new active segment holds " + fresh.recordCount() + " frames / " + fresh.size() + " bytes, expected an empty header-only segment");
                }
                String manifest = "lsm/MANIFEST.json";
                if (!before.disk().digests().get(manifest).equals(after.disk().digests().get(manifest))) {
                    throw new ScenarioFailure(hook + ": MANIFEST.json changed during an interrupted recovery");
                }
            }
            default -> throw new ScenarioFailure("SETUP", hook + " is not a recovery hook");
        }
    }

    // ================================================================================================================
    // posle oporavka bez otkaza
    // ================================================================================================================

    /** Opažanja iz statusa neposredno po spremnosti (pre ijedne klijentske mutacije). */
    record Recovered(long replayed, long appendAttempts, long appendsCompleted, long tornTailsTruncated, long orphansRemoved, long tmpRemoved,
                     long nextSequence, long activeWalId, ManifestView manifest, String engineMode) {
    }

    /** Očekivanja izvedena iz kopije volumena PRE oporavka i iz poznatog broja trajnih mutacija; ne iz odgovora oporavka. */
    record Expected(long replay, boolean tornTail, long orphans, long tmpFiles, long durableMutations, long maxWalIdSeen, ManifestView preManifest) {

        /** Izvodi se iz {@link Post}-a kopije zaustavljenog volumena (inspektor + imena fajlova). */
        static Expected from(Post stopped, long durableMutations, long maxWalIdSeen) {
            ManifestView m = stopped.manifest();
            Set<Long> orphan = new TreeSet<>(stopped.disk().sstIds());
            orphan.removeAll(m.tableIds());
            return new Expected(stopped.wal().framesAbove(m.flushedThrough()), stopped.wal().torn(), orphan.size(), stopped.disk().tmp().size(), durableMutations,
                    Math.max(maxWalIdSeen, stopped.wal().maxId()), m);
        }
    }

    static void afterRestart(Expected e, Recovered r, String when) {
        if (!"SERVING".equals(r.engineMode())) {
            throw new ScenarioFailure(when + ": the engine mode after the restart is " + r.engineMode() + ", expected SERVING (no unexplained FAILED for a supported interrupted end)");
        }
        if (r.appendAttempts() != 0 || r.appendsCompleted() != 0) {
            throw new ScenarioFailure(when + ": the recovery appended to the WAL (" + r.appendAttempts() + " attempts, " + r.appendsCompleted() + " completed): replayed records must never be written again as new frames");
        }
        if (r.replayed() != e.replay()) {
            throw new ScenarioFailure(when + ": walRecordsReplayed is " + r.replayed() + ", but the volume held exactly " + e.replay()
                    + " complete frames above the high-water mark " + e.preManifest().flushedThrough() + " (a covered record must not be applied twice, an uncovered one must not be skipped)");
        }
        if (r.tornTailsTruncated() != (e.tornTail() ? 1 : 0)) {
            throw new ScenarioFailure(when + ": walTornTailsTruncated is " + r.tornTailsTruncated() + ", expected " + (e.tornTail() ? 1 : 0));
        }
        if (r.orphansRemoved() != e.orphans()) {
            throw new ScenarioFailure(when + ": orphanFilesRemoved is " + r.orphansRemoved() + ", expected " + e.orphans() + " unreferenced final .sst file(s) on the stopped volume");
        }
        if (r.tmpRemoved() != e.tmpFiles()) {
            throw new ScenarioFailure(when + ": temporaryFilesRemoved is " + r.tmpRemoved() + ", expected " + e.tmpFiles() + " file(s) in tmp/ on the stopped volume");
        }
        if (r.nextSequence() != e.durableMutations() + 1) {
            throw new ScenarioFailure(when + ": nextSequence is " + r.nextSequence() + " but " + e.durableMutations() + " mutations are durable, so it must be exactly "
                    + (e.durableMutations() + 1) + " (above every retained complete frame, no reuse, no gap)");
        }
        if (r.activeWalId() <= e.maxWalIdSeen()) {
            throw new ScenarioFailure(when + ": the new active WAL segment " + r.activeWalId() + " does not exceed every segment ID ever seen (" + e.maxWalIdSeen() + "): an ID was reused");
        }
        if (r.manifest().generation() < e.preManifest().generation() || r.manifest().flushedThrough() < e.preManifest().flushedThrough()) {
            throw new ScenarioFailure(when + ": the manifest went back (generation " + e.preManifest().generation() + " -> " + r.manifest().generation() + ", high-water "
                    + e.preManifest().flushedThrough() + " -> " + r.manifest().flushedThrough() + ")");
        }
    }

    /** Ponovljeni oporavak ne uvećava WAL kopijama: ukupan broj kompletnih okvira se ne povećava. */
    static void walNotGrown(long before, long after, String when) {
        if (after > before) {
            throw new ScenarioFailure(when + ": the WAL grew from " + before + " to " + after + " complete frames across a recovery (replayed records were written as copies)");
        }
    }

    /** Nijedan novi ID tabele nije ispod ili jednak ID-ju koji je ikad bio objavljen u manifestu (objavljen ID se ne koristi ponovo; obrisan orphan može ponovo dobiti ID). */
    static void newTablesAboveEverySeen(Set<Long> seenBefore, ManifestView before, ManifestView after, String when) {
        long highest = seenBefore.stream().mapToLong(Long::longValue).max().orElse(0);
        highest = Math.max(highest, before.nextTableId() - 1);
        for (long id : after.tableIds()) {
            if (!before.tableIds().contains(id) && id <= highest) {
                throw new ScenarioFailure(when + ": the table " + id + " became authoritative although files up to ID " + highest + " existed and it was not published before: an orphan became live or an ID was reused");
            }
        }
    }

    // ================================================================================================================
    // IO_ERROR: neposredni rezultat
    // ================================================================================================================

    /** Neuspeh mutacije: nema uspeha, odgovor je 500 STORAGE_IO ili je veza prekinuta; nikad 2xx. */
    static void ioMutationRefused(KvClient.Attempt a, String hook) {
        if (a.response() == null) {
            throw new ScenarioFailure(hook + ": the node did not answer the mutation (" + a.failure() + "); an injected I/O error must be answered with an error, not a lost connection");
        }
        int s = a.response().status();
        if (s / 100 == 2) {
            throw new ScenarioFailure(hook + ": the mutation succeeded (HTTP " + s + ") although its storage call was forced to fail");
        }
        if (s != 500 || !"STORAGE_IO".equals(a.response().errorCode())) {
            throw new ScenarioFailure(hook + ": the failed mutation must be answered 500 STORAGE_IO, got " + s + " " + a.response().errorCode());
        }
    }

    /** Neuspeh održavanja: 500 STORAGE_IO (nikad uspeh). */
    static void ioMaintenanceFailed(KvClient.Response r, String hook) {
        if (r.status() / 100 == 2) {
            throw new ScenarioFailure(hook + ": the maintenance reported success (HTTP " + r.status() + ") although its storage call was forced to fail");
        }
        if (r.status() != 500 || !"STORAGE_IO".equals(r.errorCode())) {
            throw new ScenarioFailure(hook + ": the failed maintenance must be answered 500 STORAGE_IO, got " + r.status() + " " + r.errorCode());
        }
    }

    /** Posle IO greške: put upisa je FAILED (WAL i objavljivanje manifesta posle preimenovanja) ili čvor ostaje spreman (ostali). */
    static void ioEngineMode(String hook, String lifecycle, String engineMode) {
        boolean mustFail = hook.startsWith("wal.") || hook.equals("manifest.after-rename.before-directory-sync");
        if (mustFail && (!"FAILED".equals(engineMode) || !"FAILED".equals(lifecycle))) {
            throw new ScenarioFailure(hook + ": the write path must become FAILED (lifecycle " + lifecycle + ", engine " + engineMode + ")");
        }
        if (!mustFail && ("FAILED".equals(engineMode) || "FAILED".equals(lifecycle))) {
            throw new ScenarioFailure(hook + ": the node must stay ready after a failed maintenance attempt that kept the old authority (lifecycle " + lifecycle + ", engine " + engineMode + ")");
        }
    }

    /** Fizički efekat IO greške WAL-a: tačan broj bajtova iza prethodnih okvira (0, strogi prefiks ili kompletan okvir). */
    static void ioWalBytes(String hook, long before, long after, Target t) {
        long expected = switch (hook) {
            case "wal.before-append" -> before;
            case "wal.after-record-prefix" -> before + t.prefixBytes();
            case "wal.after-append.before-sync" -> before + t.frameLength();
            default -> throw new ScenarioFailure("SETUP", hook + " is not a WAL IO hook");
        };
        if (after != expected) {
            throw new ScenarioFailure(hook + ": the active segment has " + after + " bytes, expected " + expected);
        }
    }

    /** Stari manifest i svi ulazi ostaju (IO greška pre objavljivanja): isti bajtovi MANIFEST.json i nijedan SSTable fajl nije obrisan. */
    static void ioKeepsOldAuthority(String hook, Pre pre, String manifestShaNow, Set<String> sstNow) {
        if (!pre.manifestSha().equals(manifestShaNow)) {
            throw new ScenarioFailure(hook + ": MANIFEST.json changed after a failed attempt that precedes the publication");
        }
        for (String f : pre.disk().sst()) {
            if (!sstNow.contains(f)) {
                throw new ScenarioFailure(hook + ": the protecting input " + f + " was deleted after a failed attempt");
            }
        }
    }

    // ================================================================================================================
    // oštećenje kloniranog volumena i zaštita pokretanja
    // ================================================================================================================

    /**
     * Posle neuspelog pokretanja nad oštećenim klonom: nikakav zdrav umanjen model. Zdrav izvorni snapshot se obnavlja tek posle opaženog FAILED, pa
     * se tada ceo model (digest) mora podudarati sa onim pre oštećenja: odbijanje nije proizvelo ni manji ni izmenjen model.
     */
    static void notDiminished(String modelDigestBefore, String modelDigestRestored, String when) {
        if (!modelDigestBefore.equals(modelDigestRestored)) {
            throw new ScenarioFailure(when + ": the restored healthy volume serves a different model (digest " + modelDigestRestored + ") than before the damage (" + modelDigestBefore
                    + "): a reduced or changed model must never be served");
        }
    }

    /** Odbijeno pokretanje (oštećenje ili zaštita): izričito FAILED i nijedan fajl izmenjen. */
    static void refusedStart(SstPhase2Oracles.Startup s, Map<String, String> before, Map<String, String> after, String when) {
        SstPhase2Oracles.startupRefused(s, when);
        SstPhase2Oracles.filesUntouched(before, after, when);
    }

    /** Drugi proces nad posedovanim volumenom: nikad READY, i nijedan javni zahtev opslužen; prvobitni vlasnik ostaje spreman sa nepromenjenim fajlovima. */
    record Ownership(String secondLifecycle, boolean secondExited, int secondReadyHttp, boolean secondServedTraffic, int ownerReadyHttp, String ownerLifecycle) {
    }

    static void ownershipExclusive(Ownership o, Map<String, String> ownerBefore, Map<String, String> ownerAfter, String when) {
        if ("READY".equals(o.secondLifecycle())) {
            throw new ScenarioFailure(when + ": the second process became READY on a volume owned by another process");
        }
        if (!o.secondExited() && !"FAILED".equals(o.secondLifecycle())) {
            throw new ScenarioFailure(when + ": the second process neither exited nor reported FAILED (lifecycle " + o.secondLifecycle() + ")");
        }
        if (o.secondServedTraffic() || o.secondReadyHttp() == 200) {
            throw new ScenarioFailure(when + ": the second process served requests (ready HTTP " + o.secondReadyHttp() + ") over a volume it does not own");
        }
        if (o.ownerReadyHttp() != 200 || !"READY".equals(o.ownerLifecycle())) {
            throw new ScenarioFailure(when + ": the original owner is no longer ready (HTTP " + o.ownerReadyHttp() + ", lifecycle " + o.ownerLifecycle() + "): the exclusive ownership may only refuse the second process");
        }
        SstPhase2Oracles.filesUntouched(ownerBefore, ownerAfter, when + " (the files of the owner)");
    }

    // ================================================================================================================
    // pokrivenost i ponovljivost
    // ================================================================================================================

    /** Izvršena pokrivenost: ono što je kampanja zaista opazila (ne ono što je planirano). */
    static final class Coverage {
        final Map<String, Integer> crashByHook = new LinkedHashMap<>();
        final Map<String, Set<String>> crashViaByHook = new LinkedHashMap<>();
        final Map<String, Integer> recoveryRepeats = new LinkedHashMap<>();
        final Map<String, Integer> ioByHook = new LinkedHashMap<>();
        final Map<String, Integer> damageByKind = new LinkedHashMap<>();
        final Map<String, Integer> guards = new LinkedHashMap<>();
        final Map<String, Integer> candidateRows = new LinkedHashMap<>();
        int crashCycles;
        int ioIterations;
        int damageIterations;
        int guardCases;

        Coverage() {
            for (String h : CrashPlan.CRASH_HOOKS) {
                crashByHook.put(h, 0);
            }
            for (String h : CrashPlan.IO_HOOKS) {
                ioByHook.put(h, 0);
            }
            for (CrashPlan.Damage d : CrashPlan.Damage.values()) {
                damageByKind.put(d.name(), 0);
            }
            for (CrashPlan.Guard g : CrashPlan.Guard.values()) {
                guards.put(g.name(), 0);
            }
        }

        void crash(String hook, String via) {
            crashByHook.merge(hook, 1, Integer::sum);
            crashViaByHook.computeIfAbsent(hook, k -> new TreeSet<>()).add(via);
            crashCycles++;
        }

        void repeatedRecovery(String hook, int crashesOnThisHook) {
            recoveryRepeats.merge(hook, crashesOnThisHook, Math::max);
        }

        void io(String hook) {
            ioByHook.merge(hook, 1, Integer::sum);
            ioIterations++;
        }

        void damage(String kind) {
            damageByKind.merge(kind, 1, Integer::sum);
            damageIterations++;
        }

        void guard(String g) {
            guards.merge(g, 1, Integer::sum);
            guardCases++;
        }

        void row(String hook) {
            candidateRows.merge(hook, 1, Integer::sum);
        }
    }

    /**
     * Završna provera pokrivenosti: nedostajući/nedostignut obavezni hook, I/O mapiranje, uzrok oštećenja ili podslučaj zaštite je PAD testa, a ne
     * preskakanje. Zahteva i najmanje 50 CRASH ciklusa, ponovljen pad na svakom recovery hook-u i {@code sstable.*}/{@code manifest.*} i preko flush-a i
     * preko compaction-a.
     */
    static void coverage(Coverage c) {
        List<String> missing = new ArrayList<>();
        for (String h : CrashPlan.CRASH_HOOKS) {
            if (c.crashByHook.getOrDefault(h, 0) < 1) {
                missing.add(h);
            }
        }
        if (!missing.isEmpty()) {
            throw new ScenarioFailure("the required failpoint(s) were never triggered with CRASH in a state where the boundary is reachable: " + missing);
        }
        if (c.crashCycles < CrashPlan.MIN_CRASH_CYCLES) {
            throw new ScenarioFailure("only " + c.crashCycles + " crash/restart cycles, at least " + CrashPlan.MIN_CRASH_CYCLES + " are required");
        }
        for (String h : CrashPlan.RECOVERY_HOOKS) {
            if (c.recoveryRepeats.getOrDefault(h, 0) < 2) {
                throw new ScenarioFailure("the recovery hook " + h + " was not crashed repeatedly (at least two crashes are required), got " + c.recoveryRepeats.getOrDefault(h, 0));
            }
        }
        for (String h : CrashPlan.CRASH_HOOKS) {
            if (h.startsWith("sstable.") || h.startsWith("manifest.")) {
                Set<String> via = c.crashViaByHook.getOrDefault(h, Set.of());
                if (!via.contains("FLUSH") || !via.contains("COMPACT")) {
                    throw new ScenarioFailure(h + " was crashed only via " + via + "; both a flush and a compaction must reach it");
                }
            }
        }
        List<String> noIo = new ArrayList<>();
        for (String h : CrashPlan.IO_HOOKS) {
            if (c.ioByHook.getOrDefault(h, 0) < 1) {
                noIo.add(h);
            }
        }
        if (!noIo.isEmpty()) {
            throw new ScenarioFailure("the required IO_ERROR mapping(s) were never exercised: " + noIo);
        }
        for (CrashPlan.Damage d : CrashPlan.Damage.values()) {
            if (c.damageByKind.getOrDefault(d.name(), 0) < 1) {
                throw new ScenarioFailure("the damage cause " + d + " was never exercised on a cloned volume");
            }
        }
        for (CrashPlan.Guard g : CrashPlan.Guard.values()) {
            if (c.guards.getOrDefault(g.name(), 0) < 1) {
                throw new ScenarioFailure("the start-up protection case " + g + " was never exercised");
            }
        }
    }

    /** Katalog čvora mora sadržati svako obavezno ime sa PAUSE i CRASH i svako IO_ERROR mapiranje sa IO_ERROR (odsustvo je neuspeh pri ocenjivanju). */
    static void catalog(Map<String, Set<String>> actionsByName) {
        for (String h : CrashPlan.CRASH_HOOKS) {
            Set<String> a = actionsByName.get(h);
            if (a == null) {
                throw new ScenarioFailure("the failpoint catalog does not list the required name " + h);
            }
            if (!a.contains("PAUSE") || !a.contains("CRASH")) {
                throw new ScenarioFailure("the catalog lists " + h + " without PAUSE and CRASH: " + a);
            }
        }
        for (String h : CrashPlan.IO_HOOKS) {
            if (!actionsByName.get(h).contains("IO_ERROR")) {
                throw new ScenarioFailure("the catalog lists " + h + " without IO_ERROR, which 26.1 requires: " + actionsByName.get(h));
            }
        }
    }

    /** Isti seed daje isti plan i istu mapu pokrivenosti: poređenje izvršene i očekivane mape (ponovljivost traga). */
    static void sameCoverageAsPlan(Map<String, Integer> expected, Map<String, Integer> executed) {
        if (!new LinkedHashSet<>(expected.keySet()).equals(new LinkedHashSet<>(executed.keySet()))) {
            throw new ScenarioFailure("the coverage map names different hooks than the plan");
        }
        for (Map.Entry<String, Integer> e : expected.entrySet()) {
            if (!e.getValue().equals(executed.get(e.getKey()))) {
                throw new ScenarioFailure("the executed coverage of " + e.getKey() + " is " + executed.get(e.getKey()) + " but the plan for this seed has " + e.getValue()
                        + ": the trace cannot reproduce the plan");
            }
        }
    }
}
