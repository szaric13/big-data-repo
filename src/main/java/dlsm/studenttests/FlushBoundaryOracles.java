package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.FlushOracles.ManifestView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static dlsm.studenttests.ScenarioSupport.list;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;

/**
 * Oracle-i scenarija CP1-FLS-004..007 (odeljak 29.3), odvojeni od mreže i procesa kao {@link FlushOracles}: rade nad pročitanim
 * opažanjima (status, odgovori, JSON inspektora, imena fajlova, dnevnik) i imaju samoprovere sa fabrikovanim pogrešnim
 * opažanjima ({@code FlushBoundaryOraclesSelfCheckTest}). Invarijante: I3, I4, I5, I6, I9 (CP1 §7); odeljci 18, 19, 23.1, 24, 26.
 */
final class FlushBoundaryOracles {

    private FlushBoundaryOracles() {
    }

    // ================================================================================================================
    // zajedničko
    // ================================================================================================================

    /**
     * Dnevnik procesa mora sadržati {@code failpoint.triggered} za ovaj hook sa ovom generacijom manifesta. Hook-ovi
     * {@code manifest.*} nose {@code manifestGeneration}, a ne {@code requestId} (DESIGN.md 14.9/14.10).
     */
    static void manifestHookReached(String logText, String hook, long manifestGeneration) {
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
                    && Long.valueOf(manifestGeneration).equals(m.get("manifestGeneration"))) {
                return;
            }
        }
        throw new ScenarioFailure("the process log has no failpoint.triggered event for " + hook + " with manifestGeneration " + manifestGeneration
                + ": the stop is not proven to be at the named boundary");
    }

    /** Svi redni brojevi iz zadatog raspona koje WAL na disku mora da drži (za pokrivene i nepokrivene zapise). */
    static Set<Long> range(long first, long last) {
        Set<Long> s = new TreeSet<>();
        for (long q = first; q <= last; q++) {
            s.add(q);
        }
        return s;
    }

    // ================================================================================================================
    // FLS-004: pad posle objavljivanja manifesta, pre brisanja WAL-a
    // ================================================================================================================

    /**
     * Fizičko stanje zaustavljenog volumena posle pada na {@code flush.after-manifest-publish.before-wal-delete}: važeći manifest je
     * {@code G+1} (ili kasnija kompletna generacija) i referencira sve tabele {@code M} i tabelu ovog flush-a, granica pokrivenosti
     * pokriva svaki pokriveni redni broj, fajlovi na disku su tačno oni iz manifesta, nema privremenih fajlova. Stari manifest posle
     * objavljivanja je zabranjen ishod.
     */
    static void publishedBeforeWalDelete(ManifestView m, ManifestView inspected, long attemptId, long lastCovered, Set<String> sst,
                                         Set<String> tmp, String when) {
        if (inspected.generation() <= m.generation()) {
            throw new ScenarioFailure(when + ": the authoritative manifest is still generation " + inspected.generation() + " (M=" + m.generation()
                    + "): the manifest published before the crash is not the authoritative one");
        }
        for (long id : m.tableIds()) {
            if (!inspected.tableIds().contains(id)) {
                throw new ScenarioFailure(when + ": table " + id + " of the earlier manifest is no longer referenced (the key set could be lost)");
            }
        }
        if (!inspected.tableIds().contains(attemptId)) {
            throw new ScenarioFailure(when + ": the manifest does not reference the table " + attemptId + " built by the flush that published it");
        }
        if (inspected.flushedThrough() < lastCovered) {
            throw new ScenarioFailure(when + ": flushedThroughSequence " + inspected.flushedThrough() + " does not cover sequence " + lastCovered
                    + " of the flushed generation (the published table would be replayed as new work)");
        }
        if (!sst.equals(inspected.files())) {
            throw new ScenarioFailure(when + ": the SSTable files on disk " + sst + " differ from the manifest " + inspected.files());
        }
        if (!tmp.isEmpty()) {
            throw new ScenarioFailure(when + ": temporary files remain after the manifest was published: " + tmp);
        }
    }

    /** Očekivan nepokriven rep posle oporavka: broj zapisa u WAL-u iznad granice, broj različitih ključeva i poslednji redni broj. */
    record Tail(long count, long distinctKeys, long last) {
        static final Tail NONE = new Tail(0, 0, 0);
    }

    /**
     * Stanje oporavka posle pada posle objavljivanja (dok je eventualni flush oporavljenog repa zadržan): isti objavljeni manifest,
     * nijedna nova objava, i SAMO nepokriveni zapisi su ponovo primenjeni ({@code walRecordsReplayed == tail.count}): dvostruka primena
     * pokrivenih zapisa je zabranjena. Posle oporavka nema orphan-a ni privremenih fajlova (tabela je referencirana).
     */
    static void recoveryAppliedOnlyTheTail(Map<String, Object> st, ManifestView published, Tail tail, String when) {
        if (st.get("lastFatalError") != null || !"READY".equals(st.get("lifecycle"))) {
            throw new ScenarioFailure(when + ": the node is " + st.get("lifecycle") + " with fatal error " + st.get("lastFatalError") + ", expected READY");
        }
        FlushOracles.sameManifest(published, FlushOracles.fromStatus(st, when), when);
        long publications = ScenarioSupport.stat(st, "flushPublications");
        if (publications != 0) {
            throw new ScenarioFailure(when + ": flushPublications is " + publications + " while nothing may be published yet");
        }
        long replayed = ScenarioSupport.stat(st, "walRecordsReplayed");
        if (replayed != tail.count()) {
            throw new ScenarioFailure(when + ": walRecordsReplayed is " + replayed + ", expected " + tail.count() + ": "
                    + (replayed > tail.count() ? "records covered by flushedThroughSequence " + published.flushedThrough() + " were applied again as new work"
                    : "uncovered records were not replayed"));
        }
        for (String counter : new String[] {"orphanFilesRemoved", "temporaryFilesRemoved"}) {
            if (ScenarioSupport.stat(st, counter) != 0) {
                throw new ScenarioFailure(when + ": " + counter + " is " + ScenarioSupport.stat(st, counter)
                        + ": the table published before the crash is referenced and must not be removed or classified as an orphan");
            }
        }
        Object imm = st.get("immutableMemtable");
        Map<String, Object> active = obj(st.get("activeMemtable"), "activeMemtable");
        if (tail.count() == 0) {
            if (imm != null || num(active.get("entryCount"), "activeMemtable.entryCount") != 0) {
                throw new ScenarioFailure(when + ": the recovered MemTable state is not empty (immutable=" + imm + ", active entries="
                        + active.get("entryCount") + ") although every record is covered: a covered record was applied again");
            }
            return;
        }
        if (imm == null) {
            throw new ScenarioFailure(when + ": there is no recovered generation although " + tail.count() + " uncovered records exist in the WAL");
        }
        Map<String, Object> im = obj(imm, "immutableMemtable");
        if (num(im.get("entryCount"), "immutableMemtable.entryCount") != tail.distinctKeys()
                || num(im.get("maxSequence"), "immutableMemtable.maxSequence") != tail.last()) {
            throw new ScenarioFailure(when + ": the recovered generation has entryCount " + im.get("entryCount") + " and maxSequence " + im.get("maxSequence")
                    + ", expected " + tail.distinctKeys() + " keys up to " + tail.last() + " (only the uncovered tail)");
        }
        if (num(im.get("minSequence"), "immutableMemtable.minSequence") <= published.flushedThrough()) {
            throw new ScenarioFailure(when + ": the recovered generation holds sequence " + im.get("minSequence") + " at or below the high-water mark "
                    + published.flushedThrough() + ": a covered record was applied again");
        }
    }

    /**
     * Čišćenje pokrivenog WAL-a: {@code true} kada nijedan segment nije {@code COVERED_PENDING_DELETE}, nijedan segment ne leži u celini
     * ispod granice pokrivenosti i status se slaže sa fajlovima na disku. Segment označen kao pokriven sa rednim brojem iznad granice je
     * neuspeh (nepokriven WAL se ne označava za brisanje).
     */
    static boolean coveredWalGone(Map<String, Object> st, Set<Long> walIdsOnDisk, long flushedThrough) {
        Set<Long> listed = new TreeSet<>();
        boolean stale = false;
        for (Object o : list(st.get("walSegments"), "walSegments")) {
            Map<String, Object> seg = obj(o, "walSegments[]");
            long id = num(seg.get("segmentId"), "walSegments[].segmentId");
            listed.add(id);
            Object role = seg.get("role");
            Object max = seg.get("maxSequence");
            if ("COVERED_PENDING_DELETE".equals(role)) {
                stale = true;
                if (max != null && num(max, "maxSequence") > flushedThrough) {
                    throw new ScenarioFailure("WAL segment " + id + " is marked covered but holds sequence " + max + " above the high-water mark " + flushedThrough);
                }
            } else if (max != null && num(max, "maxSequence") <= flushedThrough && !"ACTIVE".equals(role)) {
                stale = true;           // pokriven, a još nije obeležen: čeka klasifikaciju/čišćenje
            }
        }
        return !stale && listed.equals(walIdsOnDisk);
    }

    // ================================================================================================================
    // FLS-005: I/O greška pre preimenovanja manifesta
    // ================================================================================================================

    /** Prvi ručni flush mora vratiti {@code STORAGE_IO} (HTTP 500); svaki uspeh posle ubrizgane greške je zabranjen. */
    static void flushStorageIo(KvClient.Response r, String what) {
        if (r.status() == 200) {
            throw new ScenarioFailure(what + ": the flush returned HTTP 200 (result " + r.field("result") + ") although the manifest rename was made to fail: "
                    + "a success must not be reported for a publication that did not happen");
        }
        if (r.status() != 500 || !"STORAGE_IO".equals(r.errorCode())) {
            throw new ScenarioFailure(what + ": expected HTTP 500 STORAGE_IO but got HTTP " + r.status() + " " + r.errorCode());
        }
    }

    /**
     * Stanje posle neuspelog objavljivanja pre preimenovanja: tačni bajtovi {@code MANIFEST.json} su isti (merodavan je i dalje {@code M}),
     * status prikazuje isti manifest i iste tabele (pogled u memoriji se nije pomerio), nema objave, nepromenljiva generacija i dalje
     * postoji, nijedan ulaz iz {@code M} nije obrisan, a svaki nepokriveni redni broj je u WAL-u. Dozvoljen ostatak je samo finalizovan
     * izlaz tabele sa ID-jem od {@code M.nextTableId} naviše (bezbedan za čišćenje, nikad živ).
     */
    static void unchangedAfterFailedPublish(ManifestView m, Map<String, Object> st, long publicationsBefore, byte[] manifestBefore, byte[] manifestNow,
                                            Set<String> sstOnDisk, Set<Long> walIdsOnDisk, Set<Long> unflushed, String when) {
        if (!Arrays.equals(manifestBefore, manifestNow)) {
            throw new ScenarioFailure(when + ": MANIFEST.json changed (" + manifestBefore.length + " -> " + manifestNow.length + " bytes) although the rename was never done: "
                    + "a partial or new manifest became authoritative");
        }
        if (!"READY".equals(st.get("lifecycle")) || st.get("lastFatalError") != null) {
            throw new ScenarioFailure(when + ": the node is " + st.get("lifecycle") + " with fatal error " + st.get("lastFatalError")
                    + ": a failure before the rename leaves the old manifest authoritative and the engine READY (DESIGN.md 14.10)");
        }
        FlushOracles.sameManifest(m, FlushOracles.fromStatus(st, when), when);
        if (ScenarioSupport.stat(st, "flushPublications") != publicationsBefore) {
            throw new ScenarioFailure(when + ": flushPublications is " + ScenarioSupport.stat(st, "flushPublications") + " (was " + publicationsBefore
                    + " before the failed flush): the in-memory view moved without a durable rename");
        }
        if (st.get("immutableMemtable") == null) {
            throw new ScenarioFailure(when + ": the unflushed immutable generation is gone although nothing was published");
        }
        for (String f : m.files()) {
            if (!sstOnDisk.contains(f)) {
                throw new ScenarioFailure(when + ": the entry " + f + " of the authoritative manifest was deleted");
            }
        }
        for (long id : VolumeFiles.finalTableIds(sstOnDisk)) {
            if (!m.tableIds().contains(id) && id < m.nextTableId()) {
                throw new ScenarioFailure(when + ": the unreferenced table " + id + " is below the ID allocation of M (" + m.nextTableId() + ")");
            }
        }
        for (long q : unflushed) {
            FlushOracles.uncoveredWalProtected(st, walIdsOnDisk, q, m.flushedThrough());
        }
    }

    /**
     * Ponovljeni flush posle neuspeha: {@code PUBLISHED} (obavezno po tests/12_FLS.md). {@code NO_OP} je odstupanje sa posebnom
     * porukom: stanje je možda objavljeno u pozadini, ali odgovor ručnog poziva nije {@code PUBLISHED}.
     */
    static void retryPublished(KvClient.Response r, String requestId, long target, ManifestView before) {
        if (r.status() == 200 && "NO_OP".equals(r.field("result"))) {
            throw new ScenarioFailure("the retried flush: result is NO_OP, expected PUBLISHED. The manifest generation in the response is " + r.field("manifestGeneration")
                    + " (earlier " + before.generation() + "): the unflushed generation was published by someone else (the background worker that the failed "
                    + "manual flush had scheduled), so the retry reported no work; tests/12_FLS.md requires the retry to return PUBLISHED");
        }
        FlushOracles.flushPublished(r, requestId, target, before);
    }

    // ================================================================================================================
    // FLS-006: otkaz posle preimenovanja manifesta, pre sinhronizacije direktorijuma
    // ================================================================================================================

    enum Choice { OLD, NEW }

    /** Očekivani {@code M_new}: generacija+1, sve tabele iz {@code M_old} i nova, granica pokrivenosti na poslednjem rednom broju. */
    static ManifestView expectedNew(ManifestView mOld, long attemptId, long lastSequence) {
        List<Long> ids = new ArrayList<>(mOld.tableIds());
        ids.add(attemptId);
        return new ManifestView(mOld.generation() + 1, attemptId + 1, lastSequence, List.copyOf(ids));
    }

    /**
     * Zatečeni kompletan manifest mora biti TAČNO jedan od dva dozvoljena ({@code M_old} ili {@code M_new}): skup od dva modela, nikad
     * samo jedan i nikad treći sintetizovan skup tabela. Poređenje je po generaciji, granici pokrivenosti i skupu tabela.
     */
    static Choice classify(ManifestView mOld, ManifestView mNew, ManifestView found, String when) {
        boolean old = same(mOld, found);
        boolean neu = same(mNew, found);
        if (old) {
            return Choice.OLD;
        }
        if (neu) {
            return Choice.NEW;
        }
        throw new ScenarioFailure(when + ": the manifest found (generation " + found.generation() + ", high-water " + found.flushedThrough() + ", tables "
                + found.tableIds() + ") is neither M_old (generation " + mOld.generation() + ", tables " + mOld.tableIds() + ") nor the complete M_new (generation "
                + mNew.generation() + ", high-water " + mNew.flushedThrough() + ", tables " + mNew.tableIds() + "): a third, synthesized set of tables is forbidden");
    }

    private static boolean same(ManifestView a, ManifestView b) {
        return a.generation() == b.generation() && a.flushedThrough() == b.flushedThrough() && a.tableIds().equals(b.tableIds());
    }

    /** Scenario mora da prođe OBA dozvoljena ishoda (zatečeni i simulirano zadržavanje na drugoj strani), inače nije dokazao ništa o drugom. */
    static void bothOutcomesExercised(Set<Choice> exercised, String when) {
        if (!exercised.contains(Choice.OLD) || !exercised.contains(Choice.NEW)) {
            throw new ScenarioFailure(when + ": only " + exercised + " was exercised, but both complete manifests M_old and M_new are allowed outcomes and both must "
                    + "give the same logical state (an oracle that asserts only one is wrong)");
        }
    }

    /** {@code IO_ERROR} posle preimenovanja: neuspeh bez uspeha, a engine je {@code FAILED} do restarta (objava je neizvesna). */
    static void ambiguousPublishFailed(KvClient.Response flush, Map<String, Object> st, String when) {
        if (flush.status() == 200) {
            throw new ScenarioFailure(when + ": the flush reported HTTP 200 " + flush.field("result") + " although the directory sync failed (the outcome is uncertain)");
        }
        if (!"FAILED".equals(st.get("lifecycle")) || st.get("lastFatalError") == null) {
            throw new ScenarioFailure(when + ": the lifecycle is " + st.get("lifecycle") + " (fatal error " + st.get("lastFatalError")
                    + "), expected FAILED until a restart: the new manifest may or may not be durable");
        }
    }

    /**
     * Nijedan ulaz nije obrisan pre neuspelog force-a direktorijuma: sve tabele iz {@code M_old} su tu, nova tabela je tu, i WAL još drži svaki
     * nepokriveni redni broj.
     */
    static void nothingDeletedBeforeDirectorySync(ManifestView mOld, long attemptId, Set<String> sst, List<WalRecoveryOracles.FrameInfo> frames,
                                                  Set<Long> unflushed, String when) {
        for (String f : mOld.files()) {
            if (!sst.contains(f)) {
                throw new ScenarioFailure(when + ": the old entry " + f + " was deleted before the directory sync succeeded");
            }
        }
        if (!sst.contains(VolumeFiles.sstName(attemptId))) {
            throw new ScenarioFailure(when + ": the new table " + VolumeFiles.sstName(attemptId) + " is missing: neither alternative would be protected");
        }
        FlushOracles.walHoldsUnflushed(frames, unflushed, when);
    }

    // ================================================================================================================
    // FLS-007: backpressure uz PAUSE na flush-u
    // ================================================================================================================

    /** Standardizovana logička veličina zapisa (odeljak 10): 32 + dužina ključa u UTF-8 bajtovima + dužina vrednosti. */
    static long logicalRecordSize(String key, int valueLength) {
        return 32L + key.getBytes(StandardCharsets.UTF_8).length + valueLength;
    }

    /** Aktivna generacija je dostigla prag: potrebna je rotacija i logički zbir nije ispod {@code S}. */
    static void thresholdReached(Map<String, Object> st, long threshold, String when) {
        Map<String, Object> a = obj(st.get("activeMemtable"), "activeMemtable");
        if (!Boolean.TRUE.equals(a.get("rotationRequired")) || num(a.get("logicalBytes"), "activeMemtable.logicalBytes") < threshold) {
            throw new ScenarioFailure(when + ": the active MemTable has " + a.get("logicalBytes") + " logical bytes and rotationRequired=" + a.get("rotationRequired")
                    + ", expected the threshold S=" + threshold + " to be reached (the next write must rotate)");
        }
    }

    /**
     * Tačno jedna aktivna i jedna nepromenljiva MemTable (nikad druga): nepromenljiva postoji, aktivna je njena neposredna naslednica,
     * a WAL ima tačno jedan {@code ACTIVE} i najviše jedan {@code IMMUTABLE} segment.
     */
    static void oneActiveOneImmutable(Map<String, Object> st, long firstImmutableGeneration, String when) {
        Map<String, Object> a = obj(st.get("activeMemtable"), "activeMemtable");
        if (st.get("immutableMemtable") == null) {
            throw new ScenarioFailure(when + ": there is no immutable MemTable while the flush is paused");
        }
        Map<String, Object> im = obj(st.get("immutableMemtable"), "immutableMemtable");
        long ig = num(im.get("generation"), "immutableMemtable.generation");
        long ag = num(a.get("generation"), "activeMemtable.generation");
        if (ig != firstImmutableGeneration || ag != ig + 1) {
            throw new ScenarioFailure(when + ": the immutable generation is " + ig + " and the active " + ag + ", expected immutable " + firstImmutableGeneration
                    + " and active " + (firstImmutableGeneration + 1) + ": a second rotation produced another immutable MemTable");
        }
        int active = 0;
        int immutable = 0;
        for (Object o : list(st.get("walSegments"), "walSegments")) {
            Object role = obj(o, "walSegments[]").get("role");
            if ("ACTIVE".equals(role)) {
                active++;
            } else if ("IMMUTABLE".equals(role)) {
                immutable++;
            }
        }
        if (active != 1 || immutable != 1) {
            throw new ScenarioFailure(when + ": the WAL has " + active + " active and " + immutable + " immutable segment(s), expected exactly one of each");
        }
    }

    /** {@code true} kada status pokazuje backpressure sa bar jednim piscem na čekanju (potrebna rotacija + zauzeto jedino mesto). */
    static boolean backpressureVisible(Map<String, Object> st) {
        Map<String, Object> a = obj(st.get("activeMemtable"), "activeMemtable");
        return st.get("immutableMemtable") != null && Boolean.TRUE.equals(a.get("rotationRequired"))
                && Boolean.TRUE.equals(st.get("writeBackpressure")) && num(st.get("backpressuredWriters"), "backpressuredWriters") >= 1;
    }

    /** Treći PUT još nije dobio redni broj ni potvrdu: niti je odgovor stigao, niti je {@code nextSequence} pomeren. */
    static void waitingWriterNotConfirmed(boolean writerDone, Map<String, Object> st, long expectedNextSequence, String when) {
        if (writerDone) {
            throw new ScenarioFailure(when + ": the third PUT finished before the flush was released: it was confirmed without a safe active WAL/MemTable");
        }
        if (num(st.get("nextSequence"), "nextSequence") != expectedNextSequence) {
            throw new ScenarioFailure(when + ": nextSequence is " + st.get("nextSequence") + ", expected " + expectedNextSequence
                    + ": the waiting write consumed a sequence before backpressure ended");
        }
    }

    /** Šta je tačan kod isteka čekanja: rok zahteva ne duži od backpressure roka daje 504, inače 503 (odluka tima, DESIGN.md). */
    static String expectedTimeoutCode(long requestDeadlineMs, long backpressureTimeoutMs) {
        return requestDeadlineMs <= backpressureTimeoutMs ? "DEADLINE_EXCEEDED" : "NODE_NOT_READY";
    }

    /** Treći PUT mora uspeti u svom roku; istek je neuspeh sa tačno određenim uzrokom (503 backpressure, 504 rok zahteva). */
    static void waitingWriterSucceeded(KvClient.Attempt a, String requestId, long requestDeadlineMs, long backpressureTimeoutMs) {
        if (a.response() == null) {
            throw new ScenarioFailure("the third PUT got no response: " + a.failure());
        }
        KvClient.Response r = a.response();
        if (r.status() == 200) {
            ScenarioSupport.expectOk(r, requestId, "the third PUT");
            return;
        }
        String code = String.valueOf(r.errorCode());
        String expected = expectedTimeoutCode(requestDeadlineMs, backpressureTimeoutMs);
        if (r.status() == 503 && "NODE_NOT_READY".equals(code)) {
            throw new ScenarioFailure("the third PUT failed with 503 NODE_NOT_READY (the backpressure timeout of " + backpressureTimeoutMs
                    + " ms expired) although the flush was released long before: a timeout despite release");
        }
        if (r.status() == 504 && "DEADLINE_EXCEEDED".equals(code)) {
            throw new ScenarioFailure("the third PUT failed with 504 DEADLINE_EXCEEDED (its request deadline of " + requestDeadlineMs
                    + " ms expired) although the flush was released long before: a timeout despite release");
        }
        throw new ScenarioFailure("the third PUT failed with HTTP " + r.status() + " " + code + " (a timeout would be " + expected + ")");
    }

    /** Posle oslobađanja i mirovanja: backpressure je prestao, pisci nisu na čekanju, objava je izbrojana, engine je ispravan. */
    static void backpressureEnded(Map<String, Object> st, long minPublications, String when) {
        if (st.get("lastFatalError") != null || !"READY".equals(st.get("lifecycle"))) {
            throw new ScenarioFailure(when + ": the node is " + st.get("lifecycle") + " with fatal error " + st.get("lastFatalError"));
        }
        if (Boolean.TRUE.equals(st.get("writeBackpressure")) || num(st.get("backpressuredWriters"), "backpressuredWriters") != 0) {
            throw new ScenarioFailure(when + ": backpressure persists after the flush was published (writeBackpressure=" + st.get("writeBackpressure")
                    + ", backpressuredWriters=" + st.get("backpressuredWriters") + ")");
        }
        if (!"SERVING".equals(st.get("engineMode"))) {
            throw new ScenarioFailure(when + ": engineMode is " + st.get("engineMode") + ", expected SERVING after the publication");
        }
        long publications = ScenarioSupport.stat(st, "flushPublications");
        if (publications < minPublications) {
            throw new ScenarioFailure(when + ": flushPublications is " + publications + ", expected at least " + minPublications
                    + ": the paused generation must be published, not dropped");
        }
        if (FlushOracles.fromStatus(st, when).tableIds().isEmpty()) {
            throw new ScenarioFailure(when + ": the manifest references no table after the flush was published");
        }
    }
}
