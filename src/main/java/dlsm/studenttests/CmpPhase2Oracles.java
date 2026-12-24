package dlsm.studenttests;

import dlsm.studenttests.CmpOracles.Planted;
import dlsm.studenttests.FlushOracles.ManifestView;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static dlsm.studenttests.ScenarioSupport.*;

/**
 * Oracle za CP1-CMP-004 i CP1-CMP-005 (odeljak 29.5; DESIGN.md 14.13, nastavak). Kao {@link CmpOracles}: čiste funkcije nad opažanjima
 * (status, odgovori, izlaz inspector-a, spiskovi fajlova), bez mreže i procesa, pa ih {@code CmpPhase2OraclesSelfCheckTest} hrani
 * FABRIKOVANIM pogrešnim opažanjima. Nezavisni su od produkcionog koda spajanja/WAL-a/SSTable-a; očekivano stanje potiče iz verzija koje je
 * test upisao. Ni jedan oracle ne poredi ID-jeve tabela da bi odlučio šta je novije ni da li je tabela "nepovezana": jedino merilo je
 * redni broj, a skup izabranih ulaza se poredi po identitetu (ID-jevi iz odgovora) kao SKUP, nikad kao "veći/manji od".
 */
final class CmpPhase2Oracles {

    private CmpPhase2Oracles() {
    }

    // ================================================================================================================
    // CMP-004: pad posle objavljivanja manifesta, pre brisanja ulaza
    // ================================================================================================================

    /**
     * Zaustavljen proces (kopija volumena), pad na {@code compaction.after-manifest-publish.before-input-delete}: manifest je NOV
     * ({@code M - ulazi + izlaz}, generacija tačno +1, high-water i ostalo nepromenjeno), NIJEDAN izabrani ulaz nije u njemu (hibridan
     * manifest je neuspeh), izlaz je referenciran i postoji. Na disku su svi izabrani ulazi još prisutni (hook je PRE brisanja: STRICTER
     * THAN SPEC, spec samo dozvoljava da zaostanu) i nema nijednog trećeg fajla; privremeni direktorijum je prazan.
     */
    static void crashedAfterManifest(ManifestView mOld, ManifestView inspected, Set<Long> inputs, long outputId, Set<String> sstOnDisk,
                                     Set<String> tmpOnDisk, String when) {
        List<Long> still = new ArrayList<>(inspected.tableIds());
        still.retainAll(inputs);
        if (!still.isEmpty()) {
            throw new ScenarioFailure(when + ": the published manifest still references the selected inputs " + still
                    + (inspected.tableIds().contains(outputId) ? " next to the output " + outputId + " (a HYBRID manifest: both sets are live)" : "")
                    + "; the new manifest must reference the output and no selected input");
        }
        Set<Long> expected = new TreeSet<>(mOld.tableIds());
        expected.removeAll(inputs);
        expected.add(outputId);
        if (!new TreeSet<>(inspected.tableIds()).equals(expected)) {
            throw new ScenarioFailure(when + ": the manifest references " + inspected.tableIds() + ", expected exactly " + expected
                    + " (the old set minus the inputs " + inputs + " plus the output " + outputId + ")");
        }
        if (inspected.flushedThrough() != mOld.flushedThrough()) {
            throw new ScenarioFailure(when + ": flushedThroughSequence is " + inspected.flushedThrough() + ", expected the unchanged " + mOld.flushedThrough());
        }
        if (inspected.generation() != mOld.generation() + 1) {
            throw new ScenarioFailure(when + ": the manifest generation is " + inspected.generation() + ", expected exactly one publication (" + (mOld.generation() + 1) + ")");
        }
        Set<String> onDisk = new TreeSet<>(sstOnDisk);
        if (!onDisk.containsAll(inspected.files())) {
            throw new ScenarioFailure(when + ": the referenced output is missing on disk: " + VolumeFiles.sstName(outputId));
        }
        Set<String> expectedFiles = new TreeSet<>(inspected.files());
        expectedFiles.addAll(VolumeFiles.sstNames(new ArrayList<>(inputs)));
        if (!onDisk.equals(expectedFiles)) {
            throw new ScenarioFailure(when + ": the SSTable files on disk are " + onDisk + ", expected the output plus ALL selected inputs " + expectedFiles
                    + " (the hook is before the input deletion, so none may be deleted yet, and nothing else may exist)");
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure(when + ": the temporary directory is not empty: " + tmpOnDisk);
        }
    }

    /**
     * Posle pokretanja (status): manifest je ISTI nov manifest (nikad stari skup ni skup sa ulazima), tabele u statusu su tačno izlaz, a
     * nijedan izabrani ulaz nije u živom skupu čak ni dok njegov fajl još leži na disku; nijedno objavljivanje compaction-a nije izmišljeno za
     * operaciju koju je pad prekinuo ({@code compactionPublications = 0}).
     */
    static void recoveredWithNewManifest(ManifestView mNew, ManifestView recovered, Set<Long> inputs, Map<String, Object> status, String when) {
        liveSetExcludesInputs(recovered, status, inputs, when);
        FlushOracles.sameManifest(mNew, recovered, when);
        if (stat(status, "compactionPublications") != 0) {
            throw new ScenarioFailure(when + ": compactionPublications is " + stat(status, "compactionPublications") + " after a compaction that a crash interrupted; "
                    + "the restarted process must not claim a publication");
        }
    }

    /**
     * Živi skup (manifest i {@code sstables} iz statusa) ne sadrži nijedan izabrani ulaz, ni u jednom trenutku: stari ulaz koji još leži na
     * disku je orphan namenjen samo čišćenju, nikad izvor ({@code sstables} se ne popunjava nabrajanjem direktorijuma).
     */
    static void liveSetExcludesInputs(ManifestView live, Map<String, Object> status, Set<Long> inputs, String when) {
        List<Long> fromManifest = new ArrayList<>(live.tableIds());
        fromManifest.retainAll(inputs);
        if (!fromManifest.isEmpty()) {
            throw new ScenarioFailure(when + ": the authoritative set contains the consumed inputs " + fromManifest
                    + " (an input chosen after the manifest that replaced it was fully published)");
        }
        List<Long> fromStatus = new ArrayList<>();
        for (Map<String, Object> t : SstPhase2Oracles.sstables(status)) {
            long id = num(t.get("tableId"), "sstables[].tableId");
            if (inputs.contains(id)) {
                fromStatus.add(id);
            }
        }
        if (!fromStatus.isEmpty()) {
            throw new ScenarioFailure(when + ": the status lists the consumed inputs " + fromStatus + " as live tables (revived by listing the directory, or counted in both sets)");
        }
    }

    /** Čišćenje je gotovo: na disku su tačno fajlovi manifesta, nijedan privremeni fajl. */
    static void cleanedUp(ManifestView m, Set<String> sstOnDisk, Set<String> tmpOnDisk, String when) {
        if (!new TreeSet<>(sstOnDisk).equals(new TreeSet<>(m.files()))) {
            throw new ScenarioFailure(when + ": the SSTable files on disk are " + sstOnDisk + ", expected exactly the files of the manifest " + m.files());
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure(when + ": temporary files remain: " + tmpOnDisk);
        }
    }

    /** Brojač uklonjenih orphan fajlova jednak je broju zaostalih ulaza na zaustavljenom volumenu (prvi restart) odnosno 0 (kasniji restart). */
    static void orphansRemoved(Map<String, Object> status, long expected, String when) {
        long removed = stat(status, "orphanFilesRemoved");
        if (removed != expected) {
            throw new ScenarioFailure(when + ": orphanFilesRemoved is " + removed + ", expected " + expected);
        }
    }

    // ================================================================================================================
    // CMP-005: trka flush-a i izbora ulaza
    // ================================================================================================================

    /**
     * Fikstura u kojoj redosled ID-jeva i redosled rednih brojeva RAZILAZE: tabele poređane po ID-ju nemaju neopadajući {@code maxSequence}, a
     * tabela sa najnižim ID-jem nosi najviši {@code maxSequence}. Samo tada greška "poređenje po ID-ju tabele" postaje razlikovna.
     */
    static void fixtureDiverges(List<Map<String, Object>> tablesById, String when) {
        if (tablesById.size() < 2) {
            throw new ScenarioFailure(when + ": the divergence fixture needs at least two tables, got " + tablesById.size());
        }
        long previousId = -1;
        long previousMax = -1;
        boolean decreasing = false;
        long lowestIdMax = num(tablesById.get(0).get("maxSequence"), "maxSequence");
        long globalMax = lowestIdMax;
        for (Map<String, Object> t : tablesById) {
            long id = num(t.get("tableId"), "sstables[].tableId");
            long max = num(t.get("maxSequence"), "sstables[].maxSequence");
            if (id <= previousId) {
                throw new ScenarioFailure(when + ": the tables are not listed by ascending ID");
            }
            decreasing |= max < previousMax;
            previousId = id;
            previousMax = max;
            globalMax = Math.max(globalMax, max);
        }
        if (!decreasing || lowestIdMax != globalMax) {
            throw new ScenarioFailure(when + ": the table ID order agrees with the sequence order (" + describeOrder(tablesById) + "); the fixture must put the HIGHEST "
                    + "sequences into the LOWEST table ID, otherwise comparing table IDs instead of sequences is not detectable");
        }
    }

    private static String describeOrder(List<Map<String, Object>> tablesById) {
        List<String> parts = new ArrayList<>();
        for (Map<String, Object> t : tablesById) {
            parts.add("table " + t.get("tableId") + " maxSequence " + t.get("maxSequence"));
        }
        return String.join(", ", parts);
    }

    /** Status dok je compaction pauziran posle izbora: operacija je COMPACTION i izabrani ulazi su tačno očekivani SKUP (identiteti, ne poređenje). */
    static Set<Long> pausedSelection(Map<String, Object> status, Set<Long> publishedBefore, String when) {
        Map<String, Object> mt = obj(status.get("maintenance"), "maintenance");
        if (!"COMPACTION".equals(mt.get("operation"))) {
            throw new ScenarioFailure(when + ": the maintenance operation is " + mt.get("operation") + ", expected COMPACTION (the paused job)");
        }
        Set<Long> selected = new TreeSet<>();
        for (Object o : list(mt.get("inputTableIds"), "maintenance.inputTableIds")) {
            selected.add(num(o, "maintenance.inputTableIds[]"));
        }
        if (!selected.equals(new TreeSet<>(publishedBefore))) {
            throw new ScenarioFailure(when + ": the compaction selected " + selected + ", expected every published table " + publishedBefore);
        }
        return selected;
    }

    /** Ishod ručnog flush-a u trci sa pauziranim compaction-om (sva tri dozvoljena ishoda). */
    enum FlushOutcome {
        BLOCKED_UNTIL_RELEASE, PUBLISHED_WHILE_PAUSED, CONFLICT_THEN_RETRY
    }

    /**
     * Klasifikuje odgovore flush-a. Dozvoljeno: (1) prvi odgovor 200 {@code PUBLISHED} stigao tek posle oslobađanja compaction-a, (2) isti odgovor
     * stigao dok je compaction još pauziran, (3) 409 {@code MAINTENANCE_CONFLICT} pa uspešan ponovni pokušaj. Zabranjeno: {@code NO_OP} (newcomer
     * bi ostao nepokriven ili već izgubljen), bilo koji drugi status, konflikt bez ponovnog pokušaja ili neuspešan ponovni pokušaj, objavljena lista
     * sa više od jedne tabele, {@code targetSequence} koji nije redni broj newcomer-a i {@code flushedThroughSequence} ispod njega.
     *
     * @return ishod; {@code publishedIds} se čita iz odgovora koji je uspeo
     */
    static FlushOutcome classifyFlush(KvClient.Response first, KvClient.Response retry, boolean answeredWhilePaused, long newcomerSequence, String when) {
        KvClient.Response success = first;
        FlushOutcome outcome = answeredWhilePaused ? FlushOutcome.PUBLISHED_WHILE_PAUSED : FlushOutcome.BLOCKED_UNTIL_RELEASE;
        if (first.status() == 409) {
            if (!"MAINTENANCE_CONFLICT".equals(first.errorCode())) {
                throw new ScenarioFailure(when + ": the flush was refused with HTTP 409 " + first.errorCode() + ", expected MAINTENANCE_CONFLICT");
            }
            if (retry == null) {
                throw new ScenarioFailure(when + ": the flush was refused with MAINTENANCE_CONFLICT and the refused operation was never retried");
            }
            success = retry;
            outcome = FlushOutcome.CONFLICT_THEN_RETRY;
        }
        if (success.status() != 200 || !"PUBLISHED".equals(success.field("result"))) {
            throw new ScenarioFailure(when + ": the flush ended with HTTP " + success.status() + " " + success.field("result") + " " + success.errorCode()
                    + ", expected 200 PUBLISHED" + ("NO_OP".equals(success.field("result")) ? " (NO_OP means the newcomer was lost or never covered)" : ""));
        }
        if (publishedFlushIds(success).size() != 1) {
            throw new ScenarioFailure(when + ": the flush published " + publishedFlushIds(success) + ", expected exactly one table holding the newcomer");
        }
        if (num(success.field("targetSequence"), "targetSequence") != newcomerSequence) {
            throw new ScenarioFailure(when + ": the flush target is " + success.field("targetSequence") + ", expected the newcomer's sequence " + newcomerSequence);
        }
        if (num(success.field("flushedThroughSequence"), "flushedThroughSequence") < newcomerSequence) {
            throw new ScenarioFailure(when + ": flushedThroughSequence " + success.field("flushedThroughSequence") + " does not cover the newcomer (" + newcomerSequence + ")");
        }
        return outcome;
    }

    static List<Long> publishedFlushIds(KvClient.Response r) {
        List<Long> ids = new ArrayList<>();
        for (Object o : list(r.field("publishedTableIds"), "publishedTableIds")) {
            ids.add(num(o, "publishedTableIds[]"));
        }
        return ids;
    }

    /**
     * Odgovor compaction-a u trci: {@code PUBLISHED} sa TAČNO izabranim ulazima (SKUP i bez duplikata) i jednim novim izlazom (nije među ulazima i nije
     * ispod {@code nextTableId} iz trenutka izbora). Generacija je {@code pre+1} (compaction objavio prvi) ili {@code pre+2} (flush objavio prvi, pa
     * compaction preračunao nad najnovijim manifestom); sve drugo je neuspeh. ID izlaza se NE poredi sa ID-jem flush tabele (redosled ID-jeva se razlikuje).
     */
    static long compactionResponseInRace(KvClient.Response r, Set<Long> selected, ManifestView before, String when) {
        if (r.status() != 200 || !"PUBLISHED".equals(r.field("result"))) {
            throw new ScenarioFailure(when + ": the compaction ended with HTTP " + r.status() + " " + r.field("result") + " " + r.errorCode() + ", expected 200 PUBLISHED");
        }
        List<Long> in = new ArrayList<>();
        for (Object o : list(r.field("inputTableIds"), "inputTableIds")) {
            in.add(num(o, "inputTableIds[]"));
        }
        if (new TreeSet<>(in).size() != in.size() || !new TreeSet<>(in).equals(new TreeSet<>(selected))) {
            throw new ScenarioFailure(when + ": the response names the inputs " + in + ", expected exactly the selected set " + selected + " once each (a table outside it was replaced, or one was dropped)");
        }
        if (!(r.field("outputTableId") instanceof Long out) || selected.contains(out) || out < before.nextTableId()) {
            throw new ScenarioFailure(when + ": the output table ID " + r.field("outputTableId") + " is not a new one (selected " + selected + ", allocator was at " + before.nextTableId() + ")");
        }
        long generation = num(r.field("manifestGeneration"), "manifestGeneration");
        if (generation != before.generation() + 1 && generation != before.generation() + 2) {
            throw new ScenarioFailure(when + ": the compaction reports manifest generation " + generation + " (before " + before.generation() + "), expected +1 (compaction first) or +2 (flush first)");
        }
        return out;
    }

    /**
     * Konačni manifest posle trke: referencira TAČNO izlaz compaction-a i tabelu(e) flush-a. Zato nijedan izabrani ulaz nije ostao (nije ponovo uveden
     * flush-om ni zadržan), svaki je zamenjen jednim izlazom (nikad dva), flush tabela nije izgubljena zastarelim manifestom, a nijedna tabela van
     * izabranog skupa nije zamenjena. Generacija je tačno +2 (dva atomska objavljivanja; STRICTER THAN SPEC) i high-water je redni broj newcomer-a (flush ga je
     * pokrio, compaction ga nije vratio unazad). {@code nextTableId} je iznad svake tabele.
     */
    static void raceManifest(ManifestView before, Set<Long> selected, long outputId, List<Long> flushIds, long newcomerSequence, ManifestView after, String when) {
        List<Long> reintroduced = new ArrayList<>(after.tableIds());
        reintroduced.retainAll(selected);
        if (!reintroduced.isEmpty()) {
            throw new ScenarioFailure(when + ": the selected inputs " + reintroduced + " are still published (" + (after.tableIds().contains(outputId)
                    ? "a HYBRID manifest: inputs and their output are both live" : "the flush re-introduced them, or the compaction output is missing") + "): they must be replaced exactly once");
        }
        for (long f : flushIds) {
            if (!after.tableIds().contains(f)) {
                throw new ScenarioFailure(when + ": the table " + f + " published by the flush is missing from the final manifest " + after.tableIds()
                        + " (a stale manifest computed from the selection snapshot removed it, the newcomer is lost)");
            }
        }
        if (!after.tableIds().contains(outputId)) {
            throw new ScenarioFailure(when + ": the compaction output " + outputId + " is missing from the final manifest " + after.tableIds());
        }
        Set<Long> expected = new TreeSet<>(flushIds);
        expected.add(outputId);
        if (!new TreeSet<>(after.tableIds()).equals(expected)) {
            throw new ScenarioFailure(when + ": the final manifest references " + after.tableIds() + ", expected exactly the compaction output " + outputId + " and the flush table(s) "
                    + flushIds + " (a table outside the selected set was replaced, or an extra table appeared)");
        }
        if (after.generation() != before.generation() + 2) {
            throw new ScenarioFailure(when + ": the manifest generation is " + after.generation() + ", expected " + (before.generation() + 2) + " (one publication per operation)");
        }
        if (after.flushedThrough() != newcomerSequence) {
            throw new ScenarioFailure(when + ": flushedThroughSequence is " + after.flushedThrough() + ", expected the newcomer's sequence " + newcomerSequence
                    + (after.flushedThrough() < newcomerSequence ? " (the high-water mark went backwards: a stale manifest was published)" : ""));
        }
        long highest = after.tableIds().stream().mapToLong(Long::longValue).max().orElse(0);
        if (after.nextTableId() <= highest) {
            throw new ScenarioFailure(when + ": nextTableId " + after.nextTableId() + " does not lie above the highest table " + highest);
        }
    }

    /** Brojači od reseta: po JEDNO objavljivanje compaction-a i flush-a (izabrani ulazi zamenjeni tačno jednom, newcomer objavljen jednom). */
    static void raceCounters(long compactionPublications, long flushPublications, String when) {
        if (compactionPublications != 1) {
            throw new ScenarioFailure(when + ": compactionPublications grew by " + compactionPublications + ", expected exactly 1 (the selected inputs are replaced exactly once)");
        }
        if (flushPublications != 1) {
            throw new ScenarioFailure(when + ": flushPublications grew by " + flushPublications + ", expected exactly 1 (the newcomer is published once)");
        }
    }

    /**
     * Newcomer je u konačnoj bazi TAČNO jednom: među fizičkim zapisima svih tabela konačnog manifesta ključ postoji u tačno jednoj tabeli, i to u
     * flush tabeli (nikad u izlazu compaction-a), jednom zapisu sa očekivanim rednim brojem, vrstom PUT i dužinom vrednosti (nijedan dupliran ni izgubljen).
     */
    static void newcomerExactlyOnce(Map<Long, TreeMap<String, SstOracles.Physical>> recordsByTable, String key, long sequence, long valueLength, Set<Long> flushIds, String when) {
        List<Long> holders = new ArrayList<>();
        for (Map.Entry<Long, TreeMap<String, SstOracles.Physical>> e : recordsByTable.entrySet()) {
            SstOracles.Physical p = e.getValue().get(key);
            if (p != null) {
                holders.add(e.getKey());
                if (p.sequence() != sequence || p.tombstone() || p.valueLength() != valueLength) {
                    throw new ScenarioFailure(when + ": table " + e.getKey() + " holds " + key + " with sequence " + p.sequence() + (p.tombstone() ? " as a tombstone" : "")
                            + " and " + p.valueLength() + " value bytes, expected the PUT with sequence " + sequence + " and " + valueLength + " bytes");
                }
            }
        }
        if (holders.isEmpty()) {
            throw new ScenarioFailure(when + ": the newcomer " + key + " is in no table of the final manifest: it was LOST (the flush table was dropped)");
        }
        if (holders.size() != 1) {
            throw new ScenarioFailure(when + ": the newcomer " + key + " is stored in " + holders.size() + " tables " + holders + ", expected exactly one (DUPLICATED)");
        }
        if (!flushIds.contains(holders.get(0))) {
            throw new ScenarioFailure(when + ": the newcomer is stored in table " + holders.get(0) + ", which is not a flush table " + flushIds
                    + " (the compaction must build its output from the selected inputs only)");
        }
    }

    /**
     * Fizički izlaz compaction-a nad fikstura-verzijama (BEZ newcomer-a): isti oracle kao CMP-001..003, ali nad fiksturom u kojoj ID-jevi i redni
     * brojevi razilaze, pa pobednik izračunat po ID-ju tabele daje zastarelu verziju ili oživljava tombstone i bude odbijen.
     */
    static void outputOverDivergentFixture(Map<String, Object> inspected, List<Planted> fixtureVersions, String when) {
        CmpOracles.outputTable(inspected, fixtureVersions, when);
    }
}
