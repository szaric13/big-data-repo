package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.FlushOracles.ManifestView;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static dlsm.studenttests.ScenarioSupport.*;

/**
 * Oracle za CP1-CMP-001..003 (odeljak 29.5; DESIGN.md 14.13). Čiste funkcije nad opažanjima (odgovori, status, izlaz inspector-a, spiskovi
 * fajlova): nema mreže ni procesa, pa ih samoprovere ({@code CmpOraclesSelfCheckTest}) hrane FABRIKOVANIM pogrešnim opažanjima. Očekivano
 * stanje se računa iz upisanih verzija ({@link Planted}), nikad iz produkcionog koda spajanja/WAL-a/SSTable-a: pobednik je verzija sa NAJVEĆIM
 * rednim brojem, a redni broj je onaj koji je engine javio u statusu posle potvrđene mutacije.
 */
final class CmpOracles {

    private CmpOracles() {
    }

    /** Jedna potvrđena verzija ključa: redni broj (iz statusa), vrednost ({@code null} = tombstone). */
    record Planted(String key, long sequence, byte[] value) {
        boolean tombstone() {
            return value == null;
        }
    }

    /** Pobednik po ključu = NAJVEĆI redni broj (nikad redosled tabela ni ID tabele); dva zapisa sa istim rednim brojem su greška postavke. */
    static TreeMap<String, Planted> winners(List<Planted> versions) {
        TreeMap<String, Planted> out = new TreeMap<>();
        Set<Long> seen = new TreeSet<>();
        for (Planted v : versions) {
            if (!seen.add(v.sequence())) {
                throw new ScenarioFailure("SETUP", "two mutations got the same sequence " + v.sequence());
            }
            Planted best = out.get(v.key());
            if (best == null || v.sequence() > best.sequence()) {
                out.put(v.key(), v);
            }
        }
        return out;
    }

    /** Logičko živo stanje: samo pobednici koji nisu tombstone. */
    static ReferenceModel liveModel(Map<String, Planted> winners) {
        ReferenceModel m = new ReferenceModel();
        for (Planted v : winners.values()) {
            if (!v.tombstone()) {
                m.put(v.key(), v.value());
            }
        }
        return m;
    }

    // ================================================================================================================
    // odgovor, manifest i brojači compaction-a
    // ================================================================================================================

    /**
     * Odgovor ručnog compaction-a: {@code PUBLISHED}, SVI izabrani ulazi tačno jednom (skup i bez duplikata), JEDAN nov izlazni ID koji nije među
     * ulazima i nije ispod {@code nextTableId} iz manifesta pre compaction-a, i generacija manifesta tačno za jedan veća (jedan atomski
     * manifest: dva uzastopna objavljivanja bi na trenutak dala hibridan skup; dodatak STRICTER THAN SPEC).
     *
     * @return ID izlazne tabele
     */
    static long publishedResponse(KvClient.Response r, Set<Long> expectedInputs, ManifestView before, String when) {
        if (r.status() != 200 || !"PUBLISHED".equals(r.field("result"))) {
            throw new ScenarioFailure(when + ": the manual compaction returned HTTP " + r.status() + " " + r.field("result") + " " + r.errorCode()
                    + ", expected 200 PUBLISHED");
        }
        List<Long> in = new ArrayList<>();
        for (Object o : list(r.field("inputTableIds"), "inputTableIds")) {
            in.add(num(o, "inputTableIds[]"));
        }
        if (new LinkedHashSet<>(in).size() != in.size()) {
            throw new ScenarioFailure(when + ": the response names an input table twice: " + in);
        }
        if (!new TreeSet<>(in).equals(new TreeSet<>(expectedInputs))) {
            throw new ScenarioFailure(when + ": the response names the inputs " + in + ", expected exactly the published tables " + expectedInputs);
        }
        if (!(r.field("outputTableId") instanceof Long out)) {
            throw new ScenarioFailure(when + ": the response names no single output table ID: " + r.field("outputTableId"));
        }
        if (expectedInputs.contains(out) || out < before.nextTableId()) {
            throw new ScenarioFailure(when + ": the output table ID " + out + " is not new (inputs " + expectedInputs + ", the manifest allocator was at "
                    + before.nextTableId() + ")");
        }
        long gen = num(r.field("manifestGeneration"), "manifestGeneration");
        if (gen != before.generation() + 1) {
            throw new ScenarioFailure(when + ": the compaction advanced the manifest generation " + before.generation() + " -> " + gen
                    + ", expected exactly one atomic publication (+1)");
        }
        return out;
    }

    /** Ponovljen compaction sa manje od dve tabele: {@code NO_OP}, bez ulaza i izlaza (varijacija nastavnog osoblja). */
    static void noOpResponse(KvClient.Response r, String when) {
        if (r.status() != 200 || !"NO_OP".equals(r.field("result"))) {
            throw new ScenarioFailure(when + ": a compaction of fewer than two tables must be 200 NO_OP, got HTTP " + r.status() + " " + r.field("result"));
        }
        if (!list(r.field("inputTableIds"), "inputTableIds").isEmpty() || r.field("outputTableId") != null) {
            throw new ScenarioFailure(when + ": a NO_OP compaction must name no input and no output, got " + r.field("inputTableIds") + " / " + r.field("outputTableId"));
        }
    }

    /**
     * Manifest posle compaction-a: tačno ({@code pre - ulazi + izlaz}); nijedan ulaz nije ostao ni uz izlaz (hibridan manifest); high-water
     * NEPROMENJEN (compaction samo reorganizuje objavljene podatke); generacija veća; {@code nextTableId} iznad izlaza.
     */
    static void manifestAfter(ManifestView before, ManifestView after, Set<Long> inputs, long output, String when) {
        Set<Long> expected = new TreeSet<>(before.tableIds());
        expected.removeAll(inputs);
        expected.add(output);
        if (!new TreeSet<>(after.tableIds()).equals(expected)) {
            List<Long> both = new ArrayList<>(after.tableIds());
            both.retainAll(inputs);
            throw new ScenarioFailure(when + ": the manifest references " + after.tableIds() + ", expected exactly " + expected
                    + (both.isEmpty() ? "" : " (a HYBRID manifest: the consumed inputs " + both + " are still published, next to the output)"));
        }
        if (after.flushedThrough() != before.flushedThrough()) {
            throw new ScenarioFailure(when + ": flushedThroughSequence moved " + before.flushedThrough() + " -> " + after.flushedThrough()
                    + "; a compaction reorganizes already published data and must not move the high-water mark");
        }
        if (after.generation() <= before.generation()) {
            throw new ScenarioFailure(when + ": the manifest generation did not advance past " + before.generation());
        }
        if (after.nextTableId() <= output) {
            throw new ScenarioFailure(when + ": nextTableId " + after.nextTableId() + " does not lie above the output ID " + output);
        }
    }

    /** Manifest se nije promenio uopšte (NO_OP, restart, oporavak posle pada): ista generacija, granica, tabele. */
    static void manifestUnchanged(ManifestView before, ManifestView after, String when) {
        FlushOracles.sameManifest(before, after, when);
    }

    /** Brojači od reseta: pokušaj i objavljivanje compaction-a po JEDAN; nijedan flush (nije bilo ničega za flush). */
    static void counters(long attemptsDelta, long publicationsDelta, long flushAttemptsDelta, long flushPublicationsDelta, String when) {
        if (attemptsDelta != 1) {
            throw new ScenarioFailure(when + ": compactionAttempts grew by " + attemptsDelta + ", expected exactly 1");
        }
        if (publicationsDelta != 1) {
            throw new ScenarioFailure(when + ": compactionPublications grew by " + publicationsDelta + ", expected exactly 1");
        }
        if (flushAttemptsDelta != 0 || flushPublicationsDelta != 0) {
            throw new ScenarioFailure(when + ": the flush counters moved (attempts +" + flushAttemptsDelta + ", publications +" + flushPublicationsDelta
                    + ") although nothing was flushed");
        }
    }

    /** Aktivna i nepromenljiva MemTable moraju biti prazne (postavka CMP-001: nijedan nepovezan upis ne sme da stigne do izlaza). */
    static void memtablesEmpty(Map<String, Object> status, String when) {
        Map<String, Object> active = obj(status.get("activeMemtable"), "activeMemtable");
        if (!Long.valueOf(0).equals(active.get("entryCount"))) {
            throw new ScenarioFailure(when + ": the active MemTable holds " + active.get("entryCount") + " entries, expected an empty one");
        }
        if (status.get("immutableMemtable") != null) {
            throw new ScenarioFailure(when + ": an immutable MemTable exists: " + status.get("immutableMemtable"));
        }
    }

    // ================================================================================================================
    // fizički izlaz (inspect sstable --records)
    // ================================================================================================================

    /**
     * Izlazna tabela, pregledana nezavisnim inspector-om: važeća, UREĐENA (strogo rastući ključevi onim redom kojim su zapisani), tačno JEDAN
     * zapis po ključu unije, svaki sa NAJVEĆIM rednim brojem među ulazima, istog tipa (PUT/tombstone) i dužine vrednosti kao pobednik; tombstone
     * zapisi su zadržani i nisu prazan PUT; indeks i filter su novi i usklađeni sa zapisima (footer, indeks, Bloom brojevi).
     */
    static void outputTable(Map<String, Object> inspected, List<Planted> allInputVersions, String when) {
        TreeMap<String, Planted> expected = winners(allInputVersions);
        if (!"VALID".equals(inspected.get("status"))) {
            throw new ScenarioFailure(when + ": the output table is " + inspected.get("status") + " (" + inspected.get("problem") + "), expected VALID");
        }
        List<?> records = list(inspected.get("records"), "records");
        String previous = null;
        TreeMap<String, Map<String, Object>> byKey = new TreeMap<>();
        for (Object o : records) {
            Map<String, Object> rec = obj(o, "records[]");
            String key = String.valueOf(rec.get("key"));
            if (previous != null && previous.compareTo(key) >= 0) {
                throw new ScenarioFailure(when + ": the records are not strictly ascending (" + previous + " then " + key + "): "
                        + (previous.equals(key) ? "key " + key + " is stored more than once (a stale version was kept)" : "the output is not ordered"));
            }
            previous = key;
            byKey.put(key, rec);
        }
        if (!byKey.keySet().equals(expected.keySet())) {
            Set<String> missing = new TreeSet<>(expected.keySet());
            missing.removeAll(byKey.keySet());
            Set<String> extra = new TreeSet<>(byKey.keySet());
            extra.removeAll(expected.keySet());
            throw new ScenarioFailure(when + ": the output stores keys " + byKey.keySet() + ", expected " + expected.keySet()
                    + (missing.isEmpty() ? "" : "; missing " + missing + (missing.stream().anyMatch(k -> expected.get(k).tombstone())
                    ? " (a dropped TOMBSTONE: tombstones must be kept, I8)" : "")) + (extra.isEmpty() ? "" : "; unexpected " + extra));
        }
        for (Map.Entry<String, Planted> e : expected.entrySet()) {
            Map<String, Object> rec = byKey.get(e.getKey());
            Planted v = e.getValue();
            long sequence = num(rec.get("sequence"), "records[].sequence");
            if (sequence != v.sequence()) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " is stored with sequence " + sequence + ", the highest input sequence is " + v.sequence()
                        + (sequence < v.sequence() ? " (a STALE version won: the winner must be chosen by sequence, not by table order or table ID)" : ""));
            }
            boolean tombstone = Boolean.TRUE.equals(rec.get("tombstone"));
            if (tombstone != v.tombstone()) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " is " + (tombstone ? "a tombstone" : "a value") + " in the output, expected "
                        + (v.tombstone() ? "a tombstone (a tombstone is not an empty PUT and must not be dropped, I8)" : "a value"));
            }
            if (!"DELETE".equals(String.valueOf(rec.get("kind"))) == tombstone) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " has kind " + rec.get("kind") + " but tombstone=" + tombstone);
            }
            long length = num(rec.get("valueLength"), "records[].valueLength");
            long expectedLength = v.tombstone() ? 0 : v.value().length;
            if (length != expectedLength) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " has a value of " + length + " bytes, expected " + expectedLength
                        + " (a partial or foreign value)");
            }
        }
        structure(inspected, expected, when);
    }

    /** Footer, indeks i Bloom brojevi izlaza se slažu sa zapisima; sume su OK; granice rednih brojeva su granice pobednika. */
    private static void structure(Map<String, Object> inspected, TreeMap<String, Planted> expected, String when) {
        Map<String, Object> footer = obj(inspected.get("footer"), "footer");
        Map<String, Object> header = obj(inspected.get("header"), "header");
        if (!"OK".equals(header.get("checksum")) || !"OK".equals(footer.get("checksum"))) {
            throw new ScenarioFailure(when + ": the header/footer checksums are " + header.get("checksum") + "/" + footer.get("checksum") + ", expected OK");
        }
        Map<String, Object> sums = obj(inspected.get("checksums"), "checksums");
        for (String part : List.of("header", "footer", "index", "bloom")) {
            if (!"OK".equals(sums.get(part))) {
                throw new ScenarioFailure(when + ": the " + part + " checksum is " + sums.get(part) + ", expected OK");
            }
        }
        if (!Long.valueOf(expected.size()).equals(footer.get("entryCount"))) {
            throw new ScenarioFailure(when + ": the footer counts " + footer.get("entryCount") + " entries, expected " + expected.size() + " (one per key, tombstones included)");
        }
        long min = expected.values().stream().mapToLong(Planted::sequence).min().orElseThrow();
        long max = expected.values().stream().mapToLong(Planted::sequence).max().orElseThrow();
        if (!Long.valueOf(min).equals(footer.get("minSequence")) || !Long.valueOf(max).equals(footer.get("maxSequence"))) {
            throw new ScenarioFailure(when + ": the output covers sequences " + footer.get("minSequence") + ".." + footer.get("maxSequence") + ", expected " + min + ".." + max);
        }
        if (!expected.firstKey().equals(footer.get("minKey")) || !expected.lastKey().equals(footer.get("maxKey"))) {
            throw new ScenarioFailure(when + ": the output covers keys " + footer.get("minKey") + ".." + footer.get("maxKey") + ", expected " + expected.firstKey() + ".." + expected.lastKey());
        }
        Map<String, Object> bloom = obj(inspected.get("bloom"), "bloom");
        if (!Long.valueOf(expected.size()).equals(bloom.get("entryCount"))) {
            throw new ScenarioFailure(when + ": the Bloom filter was built for " + bloom.get("entryCount") + " entries, expected " + expected.size()
                    + " (every key including the tombstone keys)");
        }
        List<?> index = list(inspected.get("index"), "index");
        Map<String, Object> data = obj(obj(inspected.get("regions"), "regions").get("data"), "regions.data");
        if (index.isEmpty() || !Long.valueOf(index.size()).equals(footer.get("blockCount"))) {
            throw new ScenarioFailure(when + ": the sparse index has " + index.size() + " entries, the footer counts " + footer.get("blockCount") + " blocks");
        }
        long cursor = num(data.get("offset"), "regions.data.offset");
        String previous = null;
        for (int i = 0; i < index.size(); i++) {
            Map<String, Object> b = obj(index.get(i), "index[]");
            String first = String.valueOf(b.get("firstKey"));
            if (previous != null && previous.compareTo(first) >= 0) {
                throw new ScenarioFailure(when + ": the sparse index is not strictly ascending (" + previous + " then " + first + ")");
            }
            if (i == 0 && !first.equals(expected.firstKey())) {
                throw new ScenarioFailure(when + ": the first index entry is " + first + ", expected the first key " + expected.firstKey());
            }
            if (num(b.get("offset"), "index[].offset") != cursor) {
                throw new ScenarioFailure(when + ": index entry " + i + " starts at " + b.get("offset") + ", expected the contiguous offset " + cursor);
            }
            cursor += num(b.get("length"), "index[].length");
            previous = first;
        }
        if (cursor != num(data.get("offset"), "regions.data.offset") + num(data.get("length"), "regions.data.length")) {
            throw new ScenarioFailure(when + ": the index blocks end at " + cursor + " but the data region ends at "
                    + (num(data.get("offset"), "o") + num(data.get("length"), "l")));
        }
    }

    /**
     * Direktna proba filtera izlaza (produkcioni Bloom reader, refleksija): SVAKI ključ izlaza, uključujući tombstone ključeve, mora dobiti
     * "možda prisutan". Izostavljen tombstone ključ bi dao lažno negativan odgovor koji sakriva brisanje (I8).
     */
    static void bloomHoldsEveryKey(Map<String, Boolean> maybePresent, Set<String> requiredKeys, Set<String> tombstoneKeys, String when) {
        for (String key : requiredKeys) {
            Boolean v = maybePresent.get(key);
            if (v == null) {
                throw new ScenarioFailure(when + ": the Bloom filter was not asked about the key " + key);
            }
            if (!v) {
                throw new ScenarioFailure(when + ": the Bloom filter of the output answers 'definitely absent' for the key " + key
                        + (tombstoneKeys.contains(key) ? " (a TOMBSTONE key was left out of the filter, I8)" : "")
                        + "; a false negative can hide a stored value or a deletion");
            }
        }
    }

    // ================================================================================================================
    // fajlovi na disku posle compaction-a
    // ================================================================================================================

    /**
     * Posle objavljivanja: svaki {@code .sst} na disku je ili u manifestu ili je (zaostali) izabrani ulaz namenjen samo čišćenju; izlaz postoji;
     * nijedan treći fajl; privremeni direktorijum je prazan. Zaostali ulazi su DOZVOLJENI (čitaoci), ali nikad u manifestu.
     *
     * @return zaostali ulazni fajlovi (za izveštaj)
     */
    static Set<String> filesAfterPublication(ManifestView after, Set<Long> inputs, Set<String> sstOnDisk, Set<String> tmpOnDisk, String when) {
        Set<String> referenced = after.files();
        if (!sstOnDisk.containsAll(referenced)) {
            Set<String> missing = new TreeSet<>(referenced);
            missing.removeAll(sstOnDisk);
            throw new ScenarioFailure(when + ": referenced SSTable files are missing on disk: " + missing);
        }
        Set<String> lingering = new TreeSet<>(sstOnDisk);
        lingering.removeAll(referenced);
        Set<String> inputFiles = VolumeFiles.sstNames(new ArrayList<>(inputs));
        if (!inputFiles.containsAll(lingering)) {
            Set<String> foreign = new TreeSet<>(lingering);
            foreign.removeAll(inputFiles);
            throw new ScenarioFailure(when + ": SSTable files " + foreign + " exist beside the manifest " + referenced + " and are not consumed inputs");
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure(when + ": the temporary directory is not empty after the publication: " + tmpOnDisk);
        }
        return lingering;
    }

    // ================================================================================================================
    // CMP-003: pad posle finalizacije izlaza, pre manifesta
    // ================================================================================================================

    /**
     * Dnevnik procesa mora sadržati {@code failpoint.triggered} za tačno ovaj hook i ovaj izlazni ID ({@code compaction.*} hook-ovi nose
     * {@code outputTableId}, ne {@code requestId}): dokaz da je pad na traženoj granici.
     */
    static void hookReached(String logText, String hook, long outputTableId) {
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
                    && Long.valueOf(outputTableId).equals(m.get("outputTableId"))) {
                return;
            }
        }
        throw new ScenarioFailure("the process log has no failpoint.triggered event for " + hook + " with outputTableId " + outputTableId
                + ": the stop is not proven to be at the named boundary");
    }

    /**
     * Zaustavljen proces (kopija volumena), posle finalizacije izlaza: manifest je NEPROMENJEN {@code M}; svi izabrani ulazi su na disku i u
     * {@code M}; finalizovani izlaz postoji kao konačan fajl, ali ga {@code M} ne referencira; privremeni direktorijum je prazan.
     */
    static void crashedBeforeManifest(ManifestView m, ManifestView inspected, Set<String> sstOnDisk, Set<String> tmpOnDisk, long outputId, String when) {
        FlushOracles.sameManifest(m, inspected, when);
        if (inspected.tableIds().contains(outputId)) {
            throw new ScenarioFailure(when + ": the manifest references the output table " + outputId + ", which was finalized but never published");
        }
        Set<String> expected = new TreeSet<>(m.files());
        expected.add(VolumeFiles.sstName(outputId));
        if (!sstOnDisk.equals(expected)) {
            throw new ScenarioFailure(when + ": the SSTable files on disk are " + sstOnDisk + ", expected exactly all inputs " + m.files()
                    + " plus the finalized, unpublished output " + VolumeFiles.sstName(outputId));
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure(when + ": the temporary directory is not empty after the final rename of the output: " + tmpOnDisk);
        }
    }

    /**
     * Posle oporavka: manifest je i dalje {@code M}; svi izabrani ulazi su živi (u manifestu i na disku); finalizovani izlaz je klasifikovan i
     * uklonjen kao orphan ({@code orphanFilesRemoved = 1}), nikad učitan kao živ; nijedno uspešno objavljivanje compaction-a nije izmišljeno
     * ({@code compactionPublications = 0}); nijedan fajl van {@code M} na disku.
     */
    static void recoveredAfterCrash(ManifestView m, ManifestView recovered, Set<String> sstOnDisk, Set<String> tmpOnDisk, long outputId,
                                    Map<String, Object> status, String when) {
        FlushOracles.sameManifest(m, recovered, when);
        if (recovered.tableIds().contains(outputId)) {
            throw new ScenarioFailure(when + ": the recovered node serves the unpublished output " + outputId + " as a live table (an orphan loaded as live)");
        }
        if (!sstOnDisk.equals(m.files())) {
            throw new ScenarioFailure(when + ": after recovery the SSTable files on disk are " + sstOnDisk + ", expected exactly the files of M " + m.files()
                    + " (every input kept, the orphan " + VolumeFiles.sstName(outputId) + " removed)");
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure(when + ": temporary files remain after recovery: " + tmpOnDisk);
        }
        long publications = stat(status, "compactionPublications");
        if (publications != 0) {
            throw new ScenarioFailure(when + ": compactionPublications is " + publications + " after a compaction that was interrupted by a crash; "
                    + "recovery must not claim a successful publication");
        }
        long orphans = stat(status, "orphanFilesRemoved");
        if (orphans != 1) {
            throw new ScenarioFailure(when + ": orphanFilesRemoved is " + orphans + ", expected exactly 1 (the finalized, unpublished output)");
        }
    }

    /** Novi pokušaj posle oporavka (dodatak): izlaz mora biti nov ID, iznad napuštenog (rezervisani ID se preskače, ne ponovo koristi). */
    static void retryAfterRecovery(long abandonedOutputId, long newOutputId, String when) {
        if (newOutputId <= abandonedOutputId) {
            throw new ScenarioFailure(when + ": the retried compaction reuses or undercuts the abandoned output ID " + abandonedOutputId + " (new " + newOutputId + ")");
        }
    }
}
