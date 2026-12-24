package dlsm.studenttests;

import dlsm.engine.Json;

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
 * Oracle-i scenarija CP1-FLS-* (odeljak 29.3), odvojeni od mreže i procesa: rade nad pročitanim opažanjima (status skladišta,
 * odgovor ručnog flush-a, JSON inspektora, spisak fajlova, dnevnik procesa), pa ih {@code FlushOraclesSelfCheckTest} hrani
 * FABRIKOVANIM pogrešnim opažanjima koja moraju da odbiju ({@link ScenarioFailure}). Svaka poruka imenuje prekršeno pravilo.
 * Invarijante: I3, I4, I5, I6, I9 (CP1 §7); formati i granice: odeljci 18, 23.1, 24, 26.
 */
final class FlushOracles {

    private FlushOracles() {
    }

    // ---------------- pogled na manifest ----------------

    /** Manifest kako ga vidi status ili inspektor: generacija, granica pokrivenosti i uređen skup ID-jeva tabela. */
    record ManifestView(long generation, long nextTableId, long flushedThrough, List<Long> tableIds) {

        Set<String> files() {
            return VolumeFiles.sstNames(tableIds);
        }

        Map<String, Object> describe() {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("generation", generation);
            m.put("flushedThroughSequence", flushedThrough);
            m.put("tableIds", new ArrayList<Object>(tableIds));
            return m;
        }
    }

    /** Poslednja verzija jednog ključa u jednoj generaciji (zapis koji flush mora da upiše): redni broj, vrsta, dužina vrednosti. */
    record Version(long sequence, boolean tombstone, long valueLength) {
    }

    /** Manifest iz {@code /admin/v1/storage/status}; interno nekonzistentan odgovor (§24) je neuspeh. */
    static ManifestView fromStatus(Map<String, Object> st, String when) {
        Map<String, Object> m = obj(st.get("manifest"), "manifest");
        List<?> tables = list(st.get("sstables"), "sstables");
        long count = num(m.get("sstableCount"), "manifest.sstableCount");
        if (count != tables.size()) {
            throw new ScenarioFailure(when + ": the status is internally inconsistent: manifest.sstableCount is " + count
                    + " but sstables lists " + tables.size() + " tables");
        }
        List<Long> ids = new ArrayList<>();
        for (Object o : tables) {
            long id = num(obj(o, "sstables[]").get("tableId"), "sstables[].tableId");
            if (!ids.isEmpty() && id <= ids.get(ids.size() - 1)) {
                throw new ScenarioFailure(when + ": sstables is not strictly ordered by table ID (" + ids + " then " + id + ")");
            }
            ids.add(id);
        }
        return new ManifestView(num(m.get("generation"), "manifest.generation"), num(m.get("nextTableId"), "manifest.nextTableId"),
                num(m.get("flushedThroughSequence"), "manifest.flushedThroughSequence"), List.copyOf(ids));
    }

    /** Manifest iz {@code inspect manifest}: mora biti važeći, a svaka referencirana tabela ispravna. */
    static ManifestView fromInspect(Map<String, Object> json, String when) {
        if (json == null) {
            throw new ScenarioFailure(when + ": inspect manifest printed no JSON");
        }
        if (!"VALID".equals(json.get("status"))) {
            throw new ScenarioFailure(when + ": the manifest is " + json.get("status") + ", expected VALID (a complete manifest)");
        }
        Map<String, Object> validation = obj(json.get("validation"), "validation");
        if (!Boolean.TRUE.equals(validation.get("valid"))) {
            throw new ScenarioFailure(when + ": the manifest is not valid: " + validation.get("problem"));
        }
        List<Long> ids = new ArrayList<>();
        for (Object o : list(json.get("tables"), "tables")) {
            Map<String, Object> t = obj(o, "tables[]");
            if (!"OK".equals(t.get("status"))) {
                throw new ScenarioFailure(when + ": the referenced table " + t.get("tableId") + " is " + t.get("status")
                        + " (" + t.get("problem") + ")");
            }
            ids.add(num(t.get("tableId"), "tables[].tableId"));
        }
        return new ManifestView(num(json.get("generation"), "generation"), num(json.get("nextTableId"), "nextTableId"),
                num(json.get("flushedThroughSequence"), "flushedThroughSequence"), List.copyOf(ids));
    }

    /**
     * Isti merodavni manifest: generacija, granica pokrivenosti i tačan skup tabela. {@code nextTableId} se ne poredi, jer
     * ID rezervisan pre pada nije bio u trajnom manifestu (§18.3).
     */
    static void sameManifest(ManifestView expected, ManifestView actual, String when) {
        if (expected.generation() != actual.generation()) {
            throw new ScenarioFailure(when + ": the authoritative manifest has generation " + actual.generation() + ", expected the unchanged "
                    + expected.generation() + " (a publication that was never completed must not change it)");
        }
        if (expected.flushedThrough() != actual.flushedThrough()) {
            throw new ScenarioFailure(when + ": flushedThroughSequence is " + actual.flushedThrough() + ", expected the unchanged "
                    + expected.flushedThrough() + ": the high-water mark moved without a published manifest (a table that exists "
                    + "but is not referenced covers nothing, I4)");
        }
        if (!expected.tableIds().equals(actual.tableIds())) {
            throw new ScenarioFailure(when + ": the manifest references tables " + actual.tableIds() + ", expected exactly "
                    + expected.tableIds());
        }
    }

    // ---------------- FLS-001: odgovori ručnog flush-a ----------------

    private static void envelope(KvClient.Response r, String requestId, String what) {
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure(what + ": expected HTTP 200 but got " + r.status() + (r.errorCode() != null ? " " + r.errorCode() : ""));
        }
        if (!"OK".equals(r.field("status")) || !"FLUSH".equals(r.field("operation"))) {
            throw new ScenarioFailure(what + ": the body is not an OK FLUSH result (status=" + r.field("status") + ", operation="
                    + r.field("operation") + ")");
        }
        if (requestId != null && !requestId.equals(r.field("requestId"))) {
            throw new ScenarioFailure(what + ": requestId not echoed (sent " + requestId + ", got " + r.field("requestId") + ")");
        }
    }

    private static List<Long> publishedIds(KvClient.Response r, String what) {
        List<Long> ids = new ArrayList<>();
        for (Object o : list(r.field("publishedTableIds"), "publishedTableIds")) {
            ids.add(num(o, "publishedTableIds[]"));
        }
        return ids;
    }

    /**
     * Prvi flush: {@code PUBLISHED}, {@code targetSequence == T}, neprazna lista objavljenih tabela, generacija veća od prethodne i
     * {@code flushedThroughSequence >= T} (smeju premašiti T: mutacije prihvaćene posle preuzimanja cilja, §23.1).
     */
    static void flushPublished(KvClient.Response r, String requestId, long target, ManifestView before) {
        String what = "the first flush";
        envelope(r, requestId, what);
        if (!"PUBLISHED".equals(r.field("result"))) {
            throw new ScenarioFailure(what + ": result is " + r.field("result") + ", expected PUBLISHED (there were unflushed mutations)");
        }
        if (num(r.field("targetSequence"), "targetSequence") != target) {
            throw new ScenarioFailure(what + ": targetSequence is " + r.field("targetSequence") + ", expected the highest mutation sequence T=" + target);
        }
        if (publishedIds(r, what).isEmpty()) {
            throw new ScenarioFailure(what + ": PUBLISHED with an empty publishedTableIds list");
        }
        long generation = num(r.field("manifestGeneration"), "manifestGeneration");
        if (generation <= before.generation()) {
            throw new ScenarioFailure(what + ": manifestGeneration " + generation + " did not grow above " + before.generation()
                    + " although a manifest was published");
        }
        long through = num(r.field("flushedThroughSequence"), "flushedThroughSequence");
        if (through < target) {
            throw new ScenarioFailure(what + ": flushedThroughSequence " + through + " is below the target " + target
                    + ": the unflushed mutations are not covered");
        }
    }

    /** Flush bez posla: {@code NO_OP}, prazna lista tabela, nepromenjena generacija i granica pokrivenosti, cilj već pokriven. */
    static void flushNoOp(KvClient.Response r, String requestId, ManifestView current) {
        String what = "the repeated flush without new mutations";
        envelope(r, requestId, what);
        if (!"NO_OP".equals(r.field("result"))) {
            throw new ScenarioFailure(what + ": result is " + r.field("result") + ", expected NO_OP (the target was already covered)");
        }
        List<Long> ids = publishedIds(r, what);
        if (!ids.isEmpty()) {
            throw new ScenarioFailure(what + ": NO_OP lists published tables " + ids + ", expected an empty list");
        }
        long generation = num(r.field("manifestGeneration"), "manifestGeneration");
        if (generation != current.generation()) {
            throw new ScenarioFailure(what + ": the manifest generation changed from " + current.generation() + " to " + generation
                    + " on a call that had nothing to publish");
        }
        long through = num(r.field("flushedThroughSequence"), "flushedThroughSequence");
        if (through != current.flushedThrough()) {
            throw new ScenarioFailure(what + ": flushedThroughSequence changed from " + current.flushedThrough() + " to " + through);
        }
        long target = num(r.field("targetSequence"), "targetSequence");
        if (target > through) {
            throw new ScenarioFailure(what + ": NO_OP with targetSequence " + target + " above flushedThroughSequence " + through
                    + " (the target was not covered)");
        }
    }

    /** NO_OP ne izmišlja posao: nema novog pokušaja ni objave (§24), ista tabela i isti fajlovi. */
    static void noOpDidNoWork(Map<String, Object> before, Map<String, Object> after, Set<String> sstBefore, Set<String> sstAfter) {
        for (String counter : new String[] {"flushAttempts", "flushPublications"}) {
            long b = ScenarioSupport.stat(before, counter);
            long a = ScenarioSupport.stat(after, counter);
            if (a != b) {
                throw new ScenarioFailure("the NO_OP flush changed " + counter + " from " + b + " to " + a + ": a manual NO_OP must not start or publish anything");
            }
        }
        if (!sstBefore.equals(sstAfter)) {
            throw new ScenarioFailure("the NO_OP flush changed the SSTable files " + sstBefore + " -> " + sstAfter);
        }
        sameManifest(fromStatus(before, "before the NO_OP flush"), fromStatus(after, "after the NO_OP flush"), "after the NO_OP flush");
    }

    /**
     * Stanje posle objavljivanja (čvor miruje): manifest iz statusa je onaj koji je flush vratio, objavljene tabele su tačno
     * navedene, nema nepromenljive MemTable, svaka tabela iz manifesta postoji, a nijedan {@code .sst} fajl nije van manifesta.
     */
    static ManifestView publishedState(Map<String, Object> st, KvClient.Response flush, long target, Set<String> sstOnDisk, Set<String> tmpOnDisk) {
        ManifestView m = fromStatus(st, "after the flush");
        if (!"READY".equals(st.get("lifecycle"))) {
            throw new ScenarioFailure("after the flush the lifecycle is " + st.get("lifecycle") + ", expected READY");
        }
        if (m.generation() != num(flush.field("manifestGeneration"), "manifestGeneration")) {
            throw new ScenarioFailure("the status shows manifest generation " + m.generation() + " but the flush returned " + flush.field("manifestGeneration"));
        }
        if (m.tableIds().isEmpty()) {
            throw new ScenarioFailure("the manifest references no SSTable after a PUBLISHED flush");
        }
        for (long id : publishedIds(flush, "flush")) {
            if (!m.tableIds().contains(id)) {
                throw new ScenarioFailure("the flush reports table " + id + " as published but the manifest references " + m.tableIds());
            }
        }
        if (m.flushedThrough() < target) {
            throw new ScenarioFailure("the manifest high-water mark " + m.flushedThrough() + " is below the flush target " + target);
        }
        if (st.get("immutableMemtable") != null) {
            throw new ScenarioFailure("an immutable MemTable is still present after the flush completed: " + st.get("immutableMemtable"));
        }
        if (!sstOnDisk.equals(m.files())) {
            throw new ScenarioFailure("the SSTable files on disk " + sstOnDisk + " differ from the manifest " + m.files()
                    + ": a file that exists but is not published, or a published file that is missing (I4)");
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure("temporary files remain after the flush completed: " + tmpOnDisk);
        }
        return m;
    }

    /**
     * Uloge WAL segmenata posle objavljivanja: samo {@code ACTIVE} i {@code COVERED_PENDING_DELETE} (nikad {@code IMMUTABLE});
     * pokriveni segment ne sme sadržati redni broj iznad granice pokrivenosti.
     * @return {@code true} kada više nema pokrivenog segmenta na čekanju brisanja i status se slaže sa fajlovima na disku
     */
    static boolean coveredWalCleaned(Map<String, Object> st, Set<Long> walIdsOnDisk, long flushedThrough) {
        Set<Long> listed = new TreeSet<>();
        boolean pending = false;
        for (Object o : list(st.get("walSegments"), "walSegments")) {
            Map<String, Object> seg = obj(o, "walSegments[]");
            long id = num(seg.get("segmentId"), "walSegments[].segmentId");
            Object role = seg.get("role");
            listed.add(id);
            if ("ACTIVE".equals(role)) {
                continue;
            }
            if (!"COVERED_PENDING_DELETE".equals(role)) {
                throw new ScenarioFailure("WAL segment " + id + " has role " + role + " after the flush completed: expected ACTIVE or COVERED_PENDING_DELETE");
            }
            pending = true;
            if (seg.get("maxSequence") != null && num(seg.get("maxSequence"), "maxSequence") > flushedThrough) {
                throw new ScenarioFailure("WAL segment " + id + " is marked covered but holds sequence " + seg.get("maxSequence")
                        + " above the high-water mark " + flushedThrough);
            }
        }
        return !pending && listed.equals(walIdsOnDisk);
    }

    /** Svaki nepokriveni redni broj mora biti u nekom WAL segmentu koji status navodi i koji postoji na disku (nepokriven WAL se ne briše). */
    static void uncoveredWalProtected(Map<String, Object> st, Set<Long> walIdsOnDisk, long sequence, long flushedThrough) {
        if (sequence <= flushedThrough) {
            throw new ScenarioFailure("sequence " + sequence + " is covered by the high-water mark " + flushedThrough + ", it is not an uncovered mutation");
        }
        for (Object o : list(st.get("walSegments"), "walSegments")) {
            Map<String, Object> seg = obj(o, "walSegments[]");
            if (seg.get("minSequence") == null || seg.get("maxSequence") == null) {
                continue;
            }
            long min = num(seg.get("minSequence"), "minSequence");
            long max = num(seg.get("maxSequence"), "maxSequence");
            long id = num(seg.get("segmentId"), "segmentId");
            if (min <= sequence && sequence <= max) {
                if ("COVERED_PENDING_DELETE".equals(seg.get("role"))) {
                    throw new ScenarioFailure("sequence " + sequence + " is above the high-water mark " + flushedThrough
                            + " but its segment " + id + " is marked COVERED_PENDING_DELETE");
                }
                if (!walIdsOnDisk.contains(id)) {
                    throw new ScenarioFailure("the WAL segment " + id + " that holds the uncovered sequence " + sequence + " is not on disk");
                }
                return;
            }
        }
        throw new ScenarioFailure("no WAL segment protects the uncovered sequence " + sequence + " (high-water mark " + flushedThrough
                + "): an uncovered WAL was deleted");
    }

    /** Čitanje jednog flush-ovanog ključa mora da pročita bar jedan blok podataka (dokaz da podatke ne daje MemTable). */
    static void keyReadBlocks(String key, long blocksRead, String when) {
        if (blocksRead < 1) {
            throw new ScenarioFailure(when + ": GET " + key + " read " + blocksRead + " SSTable data blocks; after the flush the value can only come from a block "
                    + "(a MemTable that did not pass the flush would hide a missing transfer)");
        }
    }

    /** Skeniranje flush-ovanog stanja čita blokove tabele ({@code rangeScanBlocksRead}, uključen i u {@code sstableDataBlocksRead}). */
    static void scanReadBlocks(long rangeScanBlocks, long totalDelta, String when) {
        if (rangeScanBlocks < 1) {
            throw new ScenarioFailure(when + ": SCAN read " + rangeScanBlocks + " range-scan blocks; the flushed state must be served from SSTable blocks");
        }
        if (totalDelta < rangeScanBlocks) {
            throw new ScenarioFailure(when + ": sstableDataBlocksRead grew by " + totalDelta + ", less than rangeScanBlocksRead " + rangeScanBlocks
                    + " (the range-scan blocks are included in the total)");
        }
    }

    /** Sadržaj tabele iz {@code inspect sstable --records}: tačno jedna (poslednja) verzija svakog ključa, uključujući tombstone. */
    static void sstableHoldsFinalVersions(Map<String, Object> inspected, long tableId, Map<String, Version> expected, String when) {
        if (inspected == null || !"VALID".equals(inspected.get("status"))) {
            throw new ScenarioFailure(when + ": table " + tableId + " is " + (inspected == null ? "not inspectable" : inspected.get("status")));
        }
        Map<String, Version> actual = new java.util.LinkedHashMap<>();
        for (Object o : list(inspected.get("records"), "records")) {
            Map<String, Object> r = obj(o, "records[]");
            String key = String.valueOf(r.get("key"));
            Version v = new Version(num(r.get("sequence"), "sequence"), "DELETE".equals(r.get("kind")), num(r.get("valueLength"), "valueLength"));
            if (Boolean.TRUE.equals(r.get("tombstone")) != v.tombstone()) {
                throw new ScenarioFailure(when + ": record " + key + " has inconsistent kind/tombstone fields");
            }
            if (actual.put(key, v) != null) {
                throw new ScenarioFailure(when + ": key " + key + " appears twice in table " + tableId + " (at most one record per key)");
            }
        }
        if (!actual.equals(expected)) {
            throw new ScenarioFailure(when + ": table " + tableId + " holds " + actual + ", expected exactly the last version of every key " + expected);
        }
    }

    // ---------------- FLS-002 / FLS-003: pad pre objavljivanja ----------------

    /** Klijent koji je poslao flush zahtev koji je trebalo da obori proces nije smeo da dobije odgovor (ni uspeh ni izmišljenu grešku). */
    static void noResponse(KvClient.Attempt attempt, String what) {
        if (attempt.response() != null) {
            throw new ScenarioFailure(what + ": the client received HTTP " + attempt.response().status() + " " + attempt.response().errorCode()
                    + " (result " + attempt.response().field("result") + "); the maintenance request must not succeed and the process must stop "
                    + "without answering (a failpoint filter that matches nothing lets the flush finish)");
        }
        if (!attempt.outcome().uncertain()) {
            throw new ScenarioFailure(what + ": unexpected client outcome " + attempt.outcome());
        }
    }

    /**
     * Dnevnik procesa mora sadržati događaj {@code failpoint.triggered} za tačno ovaj hook i ovu tabelu: dokaz da je pad nastao na
     * traženoj granici (a ne iz drugog razloga). Hook-ovi flush/sstable/manifest nose {@code tableId}, ne {@code requestId}.
     */
    static void hookReached(String logText, String hook, long tableId) {
        for (String line : logText.split("\n")) {
            String t = line.strip();
            if (!t.startsWith("{")) {
                continue;
            }
            Object parsed;
            try {
                parsed = Json.parse(t);
            } catch (RuntimeException notJson) {
                continue;
            }
            if (parsed instanceof Map<?, ?> m && "failpoint.triggered".equals(m.get("event")) && hook.equals(m.get("failpoint"))
                    && Long.valueOf(tableId).equals(m.get("tableId"))) {
                return;
            }
        }
        throw new ScenarioFailure("the process log has no failpoint.triggered event for " + hook + " with tableId " + tableId
                + ": the stop is not proven to be at the named boundary");
    }

    /**
     * Fizičko stanje pada PRE konačnog imena (hook {@code sstable.after-write.before-sync} ili {@code sstable.after-sync.before-rename}),
     * na kopiji volumena zaustavljenog procesa: merodavni manifest je tačno {@code M}, na disku nema nijednog konačnog {@code .sst}
     * van {@code M}, a privremeni fajlovi (odsutni, delimični ili kompletni: njihov sadržaj se ne tumači) pripadaju samo tabeli
     * ovog pokušaja.
     */
    static void abandonedBeforeFinalName(ManifestView m, ManifestView inspected, Set<String> sst, Set<String> tmp, long attemptId, String when) {
        sameManifest(m, inspected, when);
        if (!sst.equals(m.files())) {
            throw new ScenarioFailure(when + ": the SSTable files on disk " + sst + " differ from the manifest M " + m.files()
                    + ": a finalized table must not exist before the rename (and no referenced table may be missing)");
        }
        for (String name : tmp) {
            if (!VolumeFiles.tempTableIds(Set.of(name)).equals(Set.of(attemptId))) {
                throw new ScenarioFailure(when + ": the temporary directory holds " + name + ", which is not a temporary output of table " + attemptId);
            }
        }
    }

    /** Fizičko stanje pada POSLE konačnog imena, pre manifesta (hook {@code flush.after-sstable-finalize.before-manifest}): orphan. */
    static void orphanBeforeManifest(ManifestView m, ManifestView inspected, Set<String> sst, Set<String> tmp, long orphanId, String when) {
        sameManifest(m, inspected, when);
        if (inspected.tableIds().contains(orphanId)) {
            throw new ScenarioFailure(when + ": the manifest M references table " + orphanId + ", which was finalized but never published");
        }
        Set<String> expected = new TreeSet<>(m.files());
        expected.add(VolumeFiles.sstName(orphanId));
        if (!sst.equals(expected)) {
            throw new ScenarioFailure(when + ": the SSTable files on disk are " + sst + ", expected exactly M's files plus the finalized orphan "
                    + VolumeFiles.sstName(orphanId));
        }
        if (!tmp.isEmpty()) {
            throw new ScenarioFailure(when + ": the temporary directory is not empty after the final rename: " + tmp);
        }
    }

    /** Svaki nepokriveni redni broj mora biti u WAL-u tačno jednom (stari WAL štiti podatke dok se manifest ne objavi). */
    static void walHoldsUnflushed(List<WalRecoveryOracles.FrameInfo> frames, Set<Long> unflushed, String when) {
        Set<Long> seen = new HashSet<>();
        for (WalRecoveryOracles.FrameInfo f : frames) {
            if (unflushed.contains(f.sequence()) && !seen.add(f.sequence())) {
                throw new ScenarioFailure(when + ": sequence " + f.sequence() + " appears twice in the WAL");
            }
        }
        Set<Long> missing = new TreeSet<>(unflushed);
        missing.removeAll(seen);
        if (!missing.isEmpty()) {
            throw new ScenarioFailure(when + ": the WAL no longer holds the unflushed sequences " + missing
                    + ": the old WAL must protect them until a manifest is published");
        }
    }

    /** Šta se očekuje od oporavka posle pada pre objavljivanja, opaženo dok je flush oporavljene generacije zadržan. */
    record HeldRecovery(long unflushedCount, long distinctKeys, long lastSequence, long tempFilesBefore, long orphansBefore) {
    }

    /**
     * Stanje oporavka dok je flush oporavljene generacije zadržan na hook-u: merodavni manifest je ISTI {@code M} (generacija,
     * granica pokrivenosti i skup tabela; nijedna objava), bez ijedne objave flush-a (brojač), svaki nepokriveni zapis je ponovo
     * primenjen jednom iz WAL-a, privremeni fajlovi i orphan uklonjeni tačno koliko ih je bilo, a nepokriveni WAL i dalje postoji.
     */
    static void heldRecoveryState(Map<String, Object> st, ManifestView m, HeldRecovery h, Set<Long> walIdsOnDisk, String when) {
        if (st.get("lastFatalError") != null || !"READY".equals(st.get("lifecycle"))) {
            throw new ScenarioFailure(when + ": the node is " + st.get("lifecycle") + " with fatal error " + st.get("lastFatalError") + ", expected READY");
        }
        sameManifest(m, fromStatus(st, when), when);
        long publications = ScenarioSupport.stat(st, "flushPublications");
        if (publications != 0) {
            throw new ScenarioFailure(when + ": flushPublications is " + publications + " while the recovery flush is held: the manifest changed without it");
        }
        long replayed = ScenarioSupport.stat(st, "walRecordsReplayed");
        if (replayed != h.unflushedCount()) {
            throw new ScenarioFailure(when + ": walRecordsReplayed is " + replayed + ", expected exactly " + h.unflushedCount()
                    + " (every record above the high-water mark, each applied once)");
        }
        long temp = ScenarioSupport.stat(st, "temporaryFilesRemoved");
        if (temp != h.tempFilesBefore()) {
            throw new ScenarioFailure(when + ": temporaryFilesRemoved is " + temp + ", expected " + h.tempFilesBefore()
                    + " (every abandoned temporary file removed by recovery, none other)");
        }
        long orphans = ScenarioSupport.stat(st, "orphanFilesRemoved");
        if (orphans != h.orphansBefore()) {
            throw new ScenarioFailure(when + ": orphanFilesRemoved is " + orphans + ", expected " + h.orphansBefore());
        }
        Object imm = st.get("immutableMemtable");
        if (imm == null) {
            throw new ScenarioFailure(when + ": there is no recovered immutable generation although the unflushed records were replayed from the WAL");
        }
        Map<String, Object> im = obj(imm, "immutableMemtable");
        if (num(im.get("maxSequence"), "immutableMemtable.maxSequence") != h.lastSequence()
                || num(im.get("entryCount"), "immutableMemtable.entryCount") != h.distinctKeys()) {
            throw new ScenarioFailure(when + ": the recovered generation has entryCount " + im.get("entryCount") + " and maxSequence " + im.get("maxSequence")
                    + ", expected " + h.distinctKeys() + " keys up to sequence " + h.lastSequence());
        }
        uncoveredWalProtected(st, walIdsOnDisk, m.flushedThrough() + 1, m.flushedThrough());
        uncoveredWalProtected(st, walIdsOnDisk, h.lastSequence(), m.flushedThrough());
    }

    /** Dok je flush oporavljene generacije zadržan: na disku su tačno tabele iz {@code M}; privremeno je samo izlaz TOG flush-a (ID iznad ID-ja napuštenog pokušaja). */
    static void heldRecoveryFiles(ManifestView m, Set<String> sst, Set<String> tmp, long attemptId, String when) {
        if (!sst.equals(m.files())) {
            throw new ScenarioFailure(when + ": the SSTable files on disk are " + sst + ", expected exactly M's " + m.files()
                    + " (the abandoned output must be removed and never published)");
        }
        for (String name : tmp) {
            Set<Long> ids = VolumeFiles.tempTableIds(Set.of(name));
            if (ids.size() != 1 || ids.iterator().next() <= attemptId) {
                throw new ScenarioFailure(when + ": the temporary directory still holds " + name
                        + " (the abandoned attempt used table " + attemptId + "; only the held recovery flush may have a temporary file, with a larger ID)");
            }
        }
    }

    /**
     * Posle završenog flush-a oporavljene generacije: tabele iz {@code M} su sve tu, tačno jedna nova tabela sa ID-jem IZNAD ID-ja
     * napuštenog pokušaja (§18.3: dodela prelazi iznad pronađenih ID-jeva), nikad sa tim ID-jem; jedna objava; granica pokrivenosti
     * je poslednji redni broj.
     */
    static void recoveryFlushPublished(ManifestView m, ManifestView fin, long attemptId, long lastSequence, String when) {
        if (fin.tableIds().contains(attemptId)) {
            throw new ScenarioFailure(when + ": the manifest references table " + attemptId + ", the ID of the abandoned attempt: an unpublished output became live "
                    + "or its ID was reused (the allocation must pass above every ID found before cleanup, §18.3)");
        }
        for (long id : m.tableIds()) {
            if (!fin.tableIds().contains(id)) {
                throw new ScenarioFailure(when + ": table " + id + " of the earlier manifest M is no longer referenced");
            }
        }
        List<Long> added = new ArrayList<>(fin.tableIds());
        added.removeAll(m.tableIds());
        if (added.size() != 1) {
            throw new ScenarioFailure(when + ": the recovery flush added tables " + added + ", expected exactly one");
        }
        if (added.get(0) <= attemptId) {
            throw new ScenarioFailure(when + ": the new table has ID " + added.get(0) + ", not above the abandoned attempt's " + attemptId
                    + " (an ID found in sst/ or tmp/ before cleanup must be skipped, §18.3)");
        }
        if (fin.generation() != m.generation() + 1) {
            throw new ScenarioFailure(when + ": the generation is " + fin.generation() + ", expected " + (m.generation() + 1) + " (one publication)");
        }
        if (fin.flushedThrough() != lastSequence) {
            throw new ScenarioFailure(when + ": flushedThroughSequence is " + fin.flushedThrough() + ", expected " + lastSequence);
        }
    }

    /** Svaka ranije objavljena tabela je i dalje referencirana, a granica pokrivenosti ne opada (posle restarta; kasniji flush je dozvoljen). */
    static void manifestRetains(ManifestView earlier, ManifestView now, String when) {
        for (long id : earlier.tableIds()) {
            if (!now.tableIds().contains(id)) {
                throw new ScenarioFailure(when + ": table " + id + " was published earlier but is not referenced now");
            }
        }
        if (now.generation() < earlier.generation() || now.flushedThrough() < earlier.flushedThrough()) {
            throw new ScenarioFailure(when + ": the manifest moved backwards (generation " + earlier.generation() + " -> " + now.generation()
                    + ", high-water " + earlier.flushedThrough() + " -> " + now.flushedThrough() + ")");
        }
    }
}
