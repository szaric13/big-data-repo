package dlsm.studenttests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static dlsm.studenttests.ScenarioSupport.list;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;

/**
 * Oracle za CP1-SST-001..003 (odeljak 29.4, {@code docs/spec/tests/13_SST.md}). Sve su čiste funkcije nad opažanjima
 * (odgovor, razlika brojača, raspored tabele iz inspector-a), bez mreže i bez klasa engine-a, pa ih
 * {@code SstOraclesSelfCheckTest} hrani FABRIKOVANIM pogrešnim opažanjima. Invarijante: I3, I7, I8 (CP1 §7); format i pravila
 * pretrage: odeljci 17.3-17.5.
 *
 * <p>Očekivani blok se računa NEZAVISNO od engine-a: linearnim prolazom kroz stavke retkog indeksa koje vraća inspector
 * (najveći prvi ključ {@code <=} traženi ključ). Pročitani bajtovi se porede sa dužinama TIH blokova, pa pretraga koja
 * počinje od nultog bloka, čita pogrešan blok ili ceo fajl ne može da prođe.
 */
final class SstOracles {

    /** Najviše toliko kandidata za blok po tabeli po GET-u (17.4: "najviše jedan, dva za dokumentovan dizajn granica"). */
    static final int MAX_CANDIDATES = 2;

    private SstOracles() {
    }

    // ---------------- raspored tabele (inspector) ----------------

    /** Jedna stavka retkog indeksa: prvi ključ bloka, offset i kodirana dužina bloka. */
    record Block(String firstKey, long offset, long length) {
    }

    /** Granice, veličina i retki indeks jedne tabele kako ih prijavljuje {@code inspect sstable}. */
    record Layout(long tableId, String minKey, String maxKey, long entryCount, long sizeBytes, List<Block> blocks) {

        int blockCount() {
            return blocks.size();
        }

        /** Nezavisna pretraga prethodnika: poslednja stavka indeksa čiji je prvi ključ {@code <= key}; -1 ako je key ispred svih. */
        int floorIndex(String key) {
            int result = -1;
            for (int i = 0; i < blocks.size(); i++) {
                if (blocks.get(i).firstKey().compareTo(key) <= 0) {
                    result = i;
                } else {
                    break;
                }
            }
            return result;
        }

        boolean inRange(String key) {
            return key.compareTo(minKey) >= 0 && key.compareTo(maxKey) <= 0;
        }

        Map<String, Object> describeBlock(int index) {
            Block b = blocks.get(index);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("index", (long) index);
            m.put("firstKey", b.firstKey());
            m.put("offset", b.offset());
            m.put("length", b.length());
            return m;
        }
    }

    /** Raspored iz {@code inspect sstable} (status {@code VALID}); stavke indeksa moraju strogo rasti i tačno popunjavati oblast podataka. */
    static Layout layoutFromInspect(Map<String, Object> json, String when) {
        if (json == null || !"VALID".equals(json.get("status"))) {
            throw new ScenarioFailure(when + ": the table is " + (json == null ? "not inspectable" : json.get("status")) + ", expected VALID");
        }
        Map<String, Object> footer = obj(json.get("footer"), "footer");
        List<Block> blocks = new ArrayList<>();
        for (Object o : list(json.get("index"), "index")) {
            Map<String, Object> e = obj(o, "index[]");
            blocks.add(new Block(String.valueOf(e.get("firstKey")), num(e.get("offset"), "index[].offset"), num(e.get("length"), "index[].length")));
        }
        long blockCount = num(footer.get("blockCount"), "footer.blockCount");
        if (blockCount != blocks.size()) {
            throw new ScenarioFailure(when + ": the footer declares " + blockCount + " blocks but the index lists " + blocks.size());
        }
        for (int i = 1; i < blocks.size(); i++) {
            Block prev = blocks.get(i - 1);
            Block cur = blocks.get(i);
            if (cur.firstKey().compareTo(prev.firstKey()) <= 0) {
                throw new ScenarioFailure(when + ": index keys are not strictly ascending at entry " + i);
            }
            if (cur.offset() != prev.offset() + prev.length()) {
                throw new ScenarioFailure(when + ": index entry " + i + " does not start where entry " + (i - 1) + " ends");
            }
        }
        return new Layout(num(json.get("tableId"), "tableId"), String.valueOf(footer.get("minKey")), String.valueOf(footer.get("maxKey")),
                num(footer.get("entryCount"), "footer.entryCount"), num(json.get("sizeBytes"), "sizeBytes"), List.copyOf(blocks));
    }

    /** Fizički zapis jednog ključa u tabeli (iz {@code inspect sstable --records}). */
    record Physical(long sequence, boolean tombstone, long valueLength) {
    }

    /** Svi fizički zapisi tabele po ključu; dupliran ključ (više od jednog zapisa po ključu) je neuspeh. */
    static TreeMap<String, Physical> recordsFromInspect(Map<String, Object> json, String when) {
        TreeMap<String, Physical> out = new TreeMap<>();
        for (Object o : list(json.get("records"), "records")) {
            Map<String, Object> r = obj(o, "records[]");
            String key = String.valueOf(r.get("key"));
            boolean tombstone = Boolean.TRUE.equals(r.get("tombstone"));
            if (out.put(key, new Physical(num(r.get("sequence"), "sequence"), tombstone, num(r.get("valueLength"), "valueLength"))) != null) {
                throw new ScenarioFailure(when + ": key " + key + " has more than one record in the table");
            }
        }
        return out;
    }

    // ---------------- brojači ----------------

    /** Razlike brojača skladišta u jednom mernom intervalu. */
    record Counters(long blocks, long bytes, long rangeScanBlocks, long bloomNegative, long bloomPositive) {

        static Counters of(StatsWindow win, Map<String, Object> status) {
            return new Counters(win.delta(status, "sstableDataBlocksRead"), win.delta(status, "sstableDataBytesRead"),
                    win.delta(status, "rangeScanBlocksRead"), win.delta(status, "bloomNegativeSkips"), win.delta(status, "bloomPositiveProbes"));
        }

        Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sstableDataBlocksRead", blocks);
            m.put("sstableDataBytesRead", bytes);
            m.put("rangeScanBlocksRead", rangeScanBlocks);
            m.put("bloomNegativeSkips", bloomNegative);
            m.put("bloomPositiveProbes", bloomPositive);
            return m;
        }
    }

    /**
     * Pročitani bajtovi moraju biti tačno dužine kandidatskih blokova: jedan blok = blok prethodnika; dva = prethodnik i njegov
     * neposredni sused (dokumentovani granični raspored). Svaki drugi zbir znači pogrešan blok, skeniranje ili pun fajl.
     */
    static void candidateBytes(Layout layout, String key, long blocks, long bytes, String when) {
        int f = layout.floorIndex(key);
        if (f < 0) {
            throw new ScenarioFailure(when + ": the key " + key + " precedes every index entry, so there is no candidate block");
        }
        long own = layout.blocks().get(f).length();
        List<Long> allowed = new ArrayList<>();
        if (blocks == 1) {
            allowed.add(own);
        } else if (blocks == 2) {
            if (f > 0) {
                allowed.add(own + layout.blocks().get(f - 1).length());
            }
            if (f + 1 < layout.blockCount()) {
                allowed.add(own + layout.blocks().get(f + 1).length());
            }
        }
        if (!allowed.contains(bytes)) {
            throw new ScenarioFailure(when + ": " + blocks + " block read(s) moved " + bytes + " data bytes, but the predecessor index entry "
                    + layout.describeBlock(f) + " allows " + allowed + " (the block that holds " + key + " and at most one neighbour); "
                    + "the search read a wrong block or more than the framed candidate");
        }
    }

    private static void atMostTwoCandidates(Layout layout, long blocks, String key, String when) {
        if (blocks > MAX_CANDIDATES) {
            throw new ScenarioFailure(when + ": GET " + key + " read " + blocks + " data blocks; more than " + MAX_CANDIDATES
                    + " candidate blocks per table is forbidden"
                    + (blocks >= layout.blockCount() ? " (the table has only " + layout.blockCount() + " blocks: the whole file was read)" : ""));
        }
    }

    /**
     * GET ključa koji fizički postoji u tabeli (vrednost, prazna vrednost ili tombstone): Bloom je pozitivan tačno jednom, a čita se
     * najviše dva validirana kandidata za blok; bajtovi odgovaraju blokovima prethodnika. Bloom negativ za sačuvan ključ je lažno
     * negativan rezultat (I8 za tombstone).
     */
    static void storedKeyLookup(Layout layout, String key, Counters c, String when) {
        if (!layout.inRange(key)) {
            throw new ScenarioFailure(when + ": the test input " + key + " is outside the table range [" + layout.minKey() + "," + layout.maxKey() + "]");
        }
        noScanCounters(c, key, when);
        if (c.bloomNegative() != 0) {
            throw new ScenarioFailure(when + ": GET " + key + " (stored in the table) was Bloom-negative (" + c.bloomNegative()
                    + "): a false negative hides a stored record");
        }
        if (c.bloomPositive() != 1) {
            throw new ScenarioFailure(when + ": GET " + key + " counted " + c.bloomPositive() + " Bloom positive probes, expected exactly 1 for the single table");
        }
        if (c.blocks() < 1) {
            throw new ScenarioFailure(when + ": GET " + key + " read no data block; a stored key can only be proven by a validated candidate block");
        }
        atMostTwoCandidates(layout, c.blocks(), key, when);
        candidateBytes(layout, key, c.blocks(), c.bytes(), when);
    }

    /** Odsutan ključ unutar opsega: tačno jedna konsultacija; Bloom negativ i nula blokova, ILI lažno pozitivan i najviše dva čitanja. */
    static void absentInRangeLookup(Layout layout, String key, Counters c, String when) {
        if (!layout.inRange(key)) {
            throw new ScenarioFailure(when + ": the test input " + key + " is outside the table range [" + layout.minKey() + "," + layout.maxKey() + "]");
        }
        noScanCounters(c, key, when);
        if (c.bloomNegative() + c.bloomPositive() != 1) {
            throw new ScenarioFailure(when + ": GET " + key + " (inside the range) counted " + c.bloomNegative() + " negative and "
                    + c.bloomPositive() + " positive Bloom results, expected exactly one consultation of the single table");
        }
        if (c.bloomNegative() == 1) {
            if (c.blocks() != 0 || c.bytes() != 0) {
                throw new ScenarioFailure(when + ": GET " + key + " was Bloom-negative but still read " + c.blocks() + " blocks / " + c.bytes()
                        + " bytes; a negative result must prevent any data block read");
            }
            return;
        }
        if (c.blocks() < 1) {
            throw new ScenarioFailure(when + ": GET " + key + " was Bloom-positive but read no block; absence must be established by checking the candidate block");
        }
        atMostTwoCandidates(layout, c.blocks(), key, when);
        candidateBytes(layout, key, c.blocks(), c.bytes(), when);
    }

    /** Ključ van opsega: ne čita nijedan blok (Bloom ne mora biti konsultovan). */
    static void outOfRangeLookup(Layout layout, String key, Counters c, String when) {
        if (layout.inRange(key)) {
            throw new ScenarioFailure(when + ": the test input " + key + " is inside the table range [" + layout.minKey() + "," + layout.maxKey() + "]");
        }
        noScanCounters(c, key, when);
        if (c.blocks() != 0 || c.bytes() != 0) {
            throw new ScenarioFailure(when + ": GET " + key + " (outside the table range) read " + c.blocks() + " blocks / " + c.bytes()
                    + " bytes; the key range must discard it without any block read");
        }
    }

    private static void noScanCounters(Counters c, String key, String when) {
        if (c.rangeScanBlocks() != 0) {
            throw new ScenarioFailure(when + ": a point GET of " + key + " counted " + c.rangeScanBlocks() + " range-scan blocks");
        }
    }

    // ---------------- I7: oštećen blok nije odsustvo ----------------

    /** Odgovor na GET ključa čiji je blok oštećen NAKON pokretanja: izričita greška skladišta, nikad {@code NOT_FOUND} ni vrednost. */
    static void corruptedBlockRead(KvClient.Response r, String key, String when) {
        if (r.status() == 404) {
            throw new ScenarioFailure(when + ": GET " + key + " returned 404 " + r.errorCode()
                    + " although its data block fails the checksum; corruption must never be reported as absence (I7)");
        }
        if (r.status() == 200) {
            throw new ScenarioFailure(when + ": GET " + key + " returned a value (HTTP 200) from a block that fails the checksum (I7)");
        }
        if (r.status() != 500 || !"STORAGE_IO".equals(r.errorCode())) {
            throw new ScenarioFailure(when + ": GET " + key + " returned HTTP " + r.status() + " " + r.errorCode()
                    + ", expected an explicit storage error (500 STORAGE_IO) for the corrupted block");
        }
    }

    // ---------------- SST-001: priprema ----------------

    /** Tabela mora imati dovoljno blokova da bi čitanje celog fajla bilo vidljivo (više od dva kandidata) i tačne granice ključeva. */
    static void sst001Layout(Layout layout, String first, String last, long keys, String when) {
        if (!layout.minKey().equals(first) || !layout.maxKey().equals(last)) {
            throw new ScenarioFailure(when + ": the table bounds are [" + layout.minKey() + "," + layout.maxKey() + "], expected [" + first + "," + last + "]");
        }
        if (layout.entryCount() != keys) {
            throw new ScenarioFailure(when + ": the table holds " + layout.entryCount() + " physical entries, expected " + keys);
        }
        if (layout.blockCount() <= MAX_CANDIDATES + 1) {
            throw new ScenarioFailure("SETUP", when + ": the table has only " + layout.blockCount() + " data blocks; the scenario needs more than "
                    + (MAX_CANDIDATES + 1) + " so that a whole-file read is distinguishable from a bounded lookup");
        }
    }

    // ---------------- SST-002: Bloom ----------------

    /** Fizički sadržaj tabele odgovara pripremljenom (nezavisnom) planu: svaki planirani ključ tačno jednom, tombstone i prazne vrednosti kako je planirano. */
    static void physicalMatchesPlan(Map<String, Physical> actual, Set<String> plannedKeys, Set<String> tombstoneKeys, Set<String> emptyValueKeys,
                                    long minimumKeys, String when) {
        if (!actual.keySet().equals(plannedKeys)) {
            throw new ScenarioFailure(when + ": the table stores " + actual.size() + " keys but the plan has " + plannedKeys.size()
                    + " (first difference: " + firstDifference(actual.keySet(), plannedKeys) + ")");
        }
        if (actual.size() < minimumKeys) {
            throw new ScenarioFailure("SETUP", when + ": the table stores " + actual.size() + " keys, the scenario requires at least " + minimumKeys);
        }
        for (Map.Entry<String, Physical> e : actual.entrySet()) {
            boolean planned = tombstoneKeys.contains(e.getKey());
            if (e.getValue().tombstone() != planned) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " is " + (e.getValue().tombstone() ? "a tombstone" : "a value")
                        + " in the table but the plan says " + (planned ? "tombstone" : "value"));
            }
            if (emptyValueKeys.contains(e.getKey()) && (e.getValue().tombstone() || e.getValue().valueLength() != 0)) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " should hold an empty value");
            }
        }
        if (tombstoneKeys.isEmpty() || emptyValueKeys.isEmpty()) {
            throw new ScenarioFailure("SETUP", when + ": the plan must contain both tombstones and empty values");
        }
    }

    private static String firstDifference(Set<String> a, Set<String> b) {
        for (String k : a) {
            if (!b.contains(k)) {
                return "unplanned " + k;
            }
        }
        for (String k : b) {
            if (!a.contains(k)) {
                return "missing " + k;
            }
        }
        return "none";
    }

    /** Skup odsutnih ključeva: dovoljno, različiti, strogo unutar opsega tabele i nijedan nije sačuvan. */
    static void absentSet(Layout layout, List<String> absent, Set<String> stored, long minimum, String when) {
        if (absent.size() < minimum) {
            throw new ScenarioFailure("SETUP", when + ": only " + absent.size() + " absent keys, the scenario requires at least " + minimum);
        }
        Set<String> seen = new java.util.HashSet<>();
        for (String k : absent) {
            if (!seen.add(k)) {
                throw new ScenarioFailure("SETUP", when + ": the absent key " + k + " is generated twice");
            }
            if (stored.contains(k)) {
                throw new ScenarioFailure("SETUP", when + ": the 'absent' key " + k + " is physically stored");
            }
            if (k.compareTo(layout.minKey()) <= 0 || k.compareTo(layout.maxKey()) >= 0) {
                throw new ScenarioFailure("SETUP", when + ": the absent key " + k + " is not strictly inside (" + layout.minKey() + "," + layout.maxKey() + ")");
            }
        }
    }

    /** Direktna proba filtera: svaki fizički sačuvan ključ (i tombstone) mora dobiti "možda prisutan". */
    static void noFalseNegatives(Map<String, Boolean> maybePresent, Set<String> tombstoneKeys, String when) {
        for (Map.Entry<String, Boolean> e : maybePresent.entrySet()) {
            if (!e.getValue()) {
                throw new ScenarioFailure(when + ": the production Bloom reader answers 'definitely absent' for the stored key " + e.getKey()
                        + (tombstoneKeys.contains(e.getKey()) ? " (a TOMBSTONE: tombstone keys must be built into the filter, I8)" : "")
                        + "; a false negative can hide a stored value or tombstone");
            }
        }
    }

    /**
     * Statistika {@code M} GET-ova odsutnih ključeva nad jednom tabelom: {@code neg + pos = M} (odbacivanje van opsega se ne računa),
     * {@code pos / M <= 0.05}, nijedan blok posle negativne probe ({@code blocks <= 2 * pos}).
     */
    static void bloomStatistics(long m, Counters c, String when) {
        if (c.bloomNegative() + c.bloomPositive() > m) {
            throw new ScenarioFailure(when + ": bloomNegativeSkips + bloomPositiveProbes = " + (c.bloomNegative() + c.bloomPositive()) + " exceeds the "
                    + m + " lookups: something other than a consultation (e.g. a discard by key range) is being counted as a Bloom result");
        }
        if (c.bloomNegative() + c.bloomPositive() != m) {
            throw new ScenarioFailure(when + ": bloomNegativeSkips + bloomPositiveProbes = " + (c.bloomNegative() + c.bloomPositive()) + ", expected exactly M="
                    + m + " for one consulted table");
        }
        if (c.bloomPositive() * 20 > m) {
            throw new ScenarioFailure(when + ": " + c.bloomPositive() + " of " + m + " absent keys were Bloom-positive ("
                    + String.format("%.2f%%", 100.0 * c.bloomPositive() / m) + "), above the allowed 5%: the filter is not a bounded probabilistic filter");
        }
        if (c.blocks() > 2L * c.bloomPositive()) {
            throw new ScenarioFailure(when + ": sstableDataBlocksRead " + c.blocks() + " exceeds 2 * bloomPositiveProbes (" + 2L * c.bloomPositive()
                    + "): data blocks were read after a negative Bloom result");
        }
        if (c.rangeScanBlocks() != 0) {
            throw new ScenarioFailure(when + ": point lookups counted " + c.rangeScanBlocks() + " range-scan blocks");
        }
    }

    /** Brojač pozitivnih proba mora biti jednak broju odsutnih ključeva koje produkcioni filter (offline, na kopiji) proglašava "možda prisutnim". */
    static void deterministicPositives(long offlinePositives, long countedPositives, String when) {
        if (offlinePositives != countedPositives) {
            throw new ScenarioFailure(when + ": the running node counted " + countedPositives + " Bloom positives but the same production filter, probed offline, says "
                    + offlinePositives + ": the filter result depends on process state (e.g. a random per-process seed) or the counter is wrong");
        }
    }

    // ---------------- SST-003: velika tabela ----------------

    /** Velika tabela: dovoljno ključeva i blokova, retki (ne pun) indeks: tačno jedna stavka po bloku i bitno manje stavki nego ključeva. */
    static void largeTable(Layout layout, long minKeys, long minBlocks, String when) {
        if (layout.entryCount() < minKeys) {
            throw new ScenarioFailure("SETUP", when + ": the table holds " + layout.entryCount() + " entries, the scenario requires at least " + minKeys);
        }
        if (layout.blockCount() < minBlocks) {
            throw new ScenarioFailure("SETUP", when + ": the table has " + layout.blockCount() + " data blocks, the scenario requires at least " + minBlocks);
        }
        if (layout.blockCount() * 2L > layout.entryCount()) {
            throw new ScenarioFailure(when + ": the index has " + layout.blockCount() + " entries for " + layout.entryCount()
                    + " keys; a sparse index holds one entry per block, not (nearly) one per key");
        }
    }

    /** Pre pretrage nijedan ključ nije u memoriji: aktivna MemTable prazna, nema nepromenljive. */
    static void nothingInMemory(Map<String, Object> storageStatus, String when) {
        Map<String, Object> active = obj(storageStatus.get("activeMemtable"), "activeMemtable");
        if (num(active.get("entryCount"), "activeMemtable.entryCount") != 0) {
            throw new ScenarioFailure(when + ": the active MemTable holds " + active.get("entryCount") + " entries; the lookup would not prove the table path");
        }
        if (storageStatus.get("immutableMemtable") != null) {
            throw new ScenarioFailure(when + ": an immutable MemTable exists: " + storageStatus.get("immutableMemtable"));
        }
    }

    /**
     * Čitanja validacije pri pokretanju (odeljak 24: "se računa") nastupaju PRE resetovanja: kumulativni brojač pre reseta nije manji
     * od broja blokova tabele, a razlika posle reseta ih ne sadrži.
     */
    static void startupReadsPrecedeReset(Layout layout, long blocksBeforeReset, String when) {
        if (blocksBeforeReset < layout.blockCount()) {
            throw new ScenarioFailure(when + ": before the counter reset only " + blocksBeforeReset + " data blocks were counted, but start-up validation must stream all "
                    + layout.blockCount() + " blocks of the table (17.3) and count them (24)");
        }
    }

    /**
     * GET jednog prisutnog ključa u velikoj tabeli: jedno čitanje kandidata (ili najviše dva), bajtovi su dužine tih blokova (ne veličine
     * tabele), prisutan ključ je Bloom pozitivan jednom. Početak od nultog bloka ili skeniranje bi prekoračili ovaj okvir.
     */
    static void boundedPresentLookup(Layout layout, String key, Counters c, String when) {
        storedKeyLookup(layout, key, c, when);
        if (c.bytes() * 10 >= layout.sizeBytes()) {
            throw new ScenarioFailure(when + ": GET " + key + " read " + c.bytes() + " bytes of a " + layout.sizeBytes()
                    + "-byte table; the work must be bounded by the framed block, not by the table size");
        }
    }

    // ---------------- ključevi za SST-003 ----------------

    /** Opis stavke indeksa koja je prethodnik traženog ključa (za trag i odbranu: "koja stavka indeksa i offset su korišćeni"). */
    static Map<String, Object> predecessor(Layout layout, String key) {
        int f = layout.floorIndex(key);
        if (f < 0) {
            throw new ScenarioFailure("the key " + key + " has no predecessor in the sparse index");
        }
        Map<String, Object> m = layout.describeBlock(f);
        m.put("key", key);
        return m;
    }
}
