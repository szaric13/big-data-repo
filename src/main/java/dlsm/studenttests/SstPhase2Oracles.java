package dlsm.studenttests;

import dlsm.studenttests.SstOracles.Block;
import dlsm.studenttests.SstOracles.Counters;
import dlsm.studenttests.SstOracles.Layout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dlsm.studenttests.ScenarioSupport.list;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;

/**
 * Oracle za CP1-SST-004..006 ({@code docs/spec/tests/13_SST.md}). Čiste funkcije nad opažanjima (odgovori, razlike brojača, izlaz
 * inspector-a, sažeci fajlova), bez mreže i bez klasa engine-a; {@code SstPhase2OraclesSelfCheckTest} ih hrani FABRIKOVANIM
 * pogrešnim opažanjima. Invarijante: SST-004 I3/I8, SST-005 I3/I8, SST-006 I4/I7/I9.
 *
 * <p>Provere označene "STROŽE OD SPECIFIKACIJE" nisu tekst docs/spec; svaka je izvedena iz zabranjenog ishoda ili iz logičke nužnosti
 * i navedena je u DESIGN.md 14.12.
 */
final class SstPhase2Oracles {

    private SstPhase2Oracles() {
    }

    // ================================================================================================================
    // SST-004: opseg blizu kraja velike tabele
    // ================================================================================================================

    /** Fizički zapis po redosledu u fajlu: ključ, da li je tombstone i indeks bloka koji ga sadrži. */
    record Located(String key, boolean tombstone, int block) {
    }

    /** Zapisi iz {@code inspect sstable --records}, po fizičkom položaju; blok se određuje po {@code blockOffset} i stavkama indeksa. */
    static List<Located> locatedFromInspect(Map<String, Object> json, Layout layout, String when) {
        Map<Long, Integer> byOffset = new HashMap<>();
        for (int i = 0; i < layout.blocks().size(); i++) {
            byOffset.put(layout.blocks().get(i).offset(), i);
        }
        List<Located> out = new ArrayList<>();
        String previous = null;
        for (Object o : list(json.get("records"), "records")) {
            Map<String, Object> r = obj(o, "records[]");
            String key = String.valueOf(r.get("key"));
            Integer block = byOffset.get(num(r.get("blockOffset"), "records[].blockOffset"));
            if (block == null) {
                throw new ScenarioFailure(when + ": record " + key + " claims block offset " + r.get("blockOffset") + " which no index entry has");
            }
            if (previous != null && key.compareTo(previous) <= 0) {
                throw new ScenarioFailure(when + ": records are not in strictly ascending key order at " + key);
            }
            previous = key;
            out.add(new Located(key, Boolean.TRUE.equals(r.get("tombstone")), block));
        }
        return out;
    }

    /**
     * Plan skeniranja izračunat iz fizičkog rasporeda PRE izvršavanja: žive ključeve ({@code limit} prvih, tombstone se preskače i ne
     * troši limit), prvi blok (prethodnik početnog ključa u indeksu) i poslednji blok koji sadrži poslednji tražen zapis.
     */
    record ScanPlan(String start, String end, int limit, List<String> expectedKeys, int firstBlock, int lastBlock, int tombstonesSkipped) {

        int neededBlocks() {
            return lastBlock - firstBlock + 1;
        }

        Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("start", start);
            m.put("end", end);
            m.put("limit", (long) limit);
            m.put("firstBlock", (long) firstBlock);
            m.put("lastBlock", (long) lastBlock);
            m.put("neededBlocks", (long) neededBlocks());
            m.put("tombstonesSkipped", (long) tombstonesSkipped);
            return m;
        }
    }

    static ScanPlan planScan(Layout layout, List<Located> records, String start, String end, int limit, String when) {
        List<String> live = new ArrayList<>();
        int skipped = 0;
        int lastBlock = -1;
        for (Located r : records) {
            if (r.key().compareTo(start) < 0) {
                continue;
            }
            if (r.key().compareTo(end) >= 0 || live.size() >= limit) {
                break;
            }
            lastBlock = r.block();
            if (r.tombstone()) {
                skipped++;
            } else {
                live.add(r.key());
            }
        }
        if (live.size() < limit) {
            throw new ScenarioFailure("SETUP", when + ": the physical table has only " + live.size() + " live keys in [" + start + "," + end + "), the plan needs " + limit);
        }
        int first = Math.max(0, layout.floorIndex(start));
        return new ScanPlan(start, end, limit, List.copyOf(live), first, lastBlock, skipped);
    }

    /** Početni blok je u poslednjih 10% blokova tabele, a iza opsega ima još blokova (da bi poslednji blok bio unutar tabele). */
    static void windowNearTheEnd(Layout layout, ScanPlan plan, String when) {
        if (plan.firstBlock() * 10L < layout.blockCount() * 9L) {
            throw new ScenarioFailure("SETUP", when + ": the candidate block " + plan.firstBlock() + " is not in the last 10% of the table's " + layout.blockCount() + " blocks");
        }
        if (plan.lastBlock() >= layout.blockCount()) {
            throw new ScenarioFailure("SETUP", when + ": the window runs past the last block");
        }
    }

    /**
     * Brojači jednog ograničenog skeniranja. Spec: {@code rangeScanBlocksRead} nije veći od utvrđenog raspona plus jedan granični blok,
     * uključen je u ukupan broj blokova i znatno je manji od broja blokova tabele.
     *
     * <p>STROŽE OD SPECIFIKACIJE (označeno): (1) donja granica, jer se zapisi iz blokova raspona ne mogu vratiti bez čitanja tih blokova
     * (nulti/izmišljeni brojač); (2) ukupno čitanje blokova je JEDNAKO čitanju za skeniranje (pojedinačni GET po ključu je zabranjen);
     * (3) skeniranje ne konsultuje Bloom filtere (odeljak 24); (4) pročitani bajtovi su tačno dužine blokova raspona (+ jedan sused);
     * (5) "znatno manji" je tumačen kao najviše 10% blokova tabele.
     */
    static void rangeScanCounters(Layout layout, ScanPlan plan, Counters c, String when) {
        int needed = plan.neededBlocks();
        if (c.rangeScanBlocks() > needed + 1) {
            throw new ScenarioFailure(when + ": rangeScanBlocksRead " + c.rangeScanBlocks() + " exceeds the " + needed + " blocks [" + plan.firstBlock() + ".." + plan.lastBlock()
                    + "] that the results require plus one boundary block; the scan walked a region it did not need"
                    + (c.rangeScanBlocks() >= layout.blockCount() ? " (the whole table was read)" : ""));
        }
        if (c.rangeScanBlocks() < needed) {
            throw new ScenarioFailure(when + ": rangeScanBlocksRead " + c.rangeScanBlocks() + " is below the " + needed + " blocks [" + plan.firstBlock() + ".." + plan.lastBlock()
                    + "] that hold the returned keys (STRICTER THAN SPEC: the counter cannot be lower than the blocks the answer came from)");
        }
        if (c.rangeScanBlocks() * 10L > layout.blockCount()) {
            throw new ScenarioFailure(when + ": rangeScanBlocksRead " + c.rangeScanBlocks() + " is not much smaller than the table's " + layout.blockCount()
                    + " blocks (interpretation: at most 10%)");
        }
        if (c.blocks() < c.rangeScanBlocks()) {
            throw new ScenarioFailure(when + ": sstableDataBlocksRead " + c.blocks() + " does not include the " + c.rangeScanBlocks() + " range-scan blocks");
        }
        if (c.blocks() != c.rangeScanBlocks()) {
            throw new ScenarioFailure(when + ": sstableDataBlocksRead " + c.blocks() + " differs from rangeScanBlocksRead " + c.rangeScanBlocks()
                    + ": other block reads happened inside the scan window, e.g. point lookups per returned key (STRICTER THAN SPEC)");
        }
        if (c.bloomNegative() + c.bloomPositive() != 0) {
            throw new ScenarioFailure(when + ": the range scan consulted Bloom filters " + (c.bloomNegative() + c.bloomPositive())
                    + " time(s); scans must not (odeljak 24) and per-key GETs are forbidden (STRICTER THAN SPEC)");
        }
        long sum = 0;
        for (int i = plan.firstBlock(); i <= plan.lastBlock(); i++) {
            sum += layout.blocks().get(i).length();
        }
        List<Long> allowed = new ArrayList<>();
        if (c.rangeScanBlocks() == needed) {
            allowed.add(sum);
        } else {
            if (plan.firstBlock() > 0) {
                allowed.add(sum + layout.blocks().get(plan.firstBlock() - 1).length());
            }
            if (plan.lastBlock() + 1 < layout.blockCount()) {
                allowed.add(sum + layout.blocks().get(plan.lastBlock() + 1).length());
            }
        }
        if (!allowed.contains(c.bytes())) {
            throw new ScenarioFailure(when + ": the scan moved " + c.bytes() + " data bytes, but blocks [" + plan.firstBlock() + ".." + plan.lastBlock() + "] frame " + sum
                    + " bytes (allowed " + allowed + "): wrong blocks were read (STRICTER THAN SPEC)");
        }
    }

    // ================================================================================================================
    // SST-005: spajanje izvora (I3/I8)
    // ================================================================================================================

    enum Source { SSTABLE_1, SSTABLE_2, IMMUTABLE, ACTIVE, SSTABLE_3_PUBLISHED, COMPACTED }

    /** Jedna potvrđena verzija ključa: redni broj mutacije (iz statusa), vrednost ({@code null} = tombstone) i izvor u trenutku pauze. */
    record Version(String key, long sequence, byte[] value, Source source) {
        boolean tombstone() {
            return value == null;
        }
    }

    /** Pobednik po ključu = verzija sa NAJVEĆIM rednim brojem, nikad prema položaju izvora ili ID-ju tabele. */
    static TreeMap<String, Version> winners(List<Version> versions) {
        TreeMap<String, Version> out = new TreeMap<>();
        Set<Long> seen = new TreeSet<>();
        for (Version v : versions) {
            if (!seen.add(v.sequence())) {
                throw new ScenarioFailure("SETUP", "two mutations got the same sequence " + v.sequence());
            }
            out.merge(v.key(), v, (a, b) -> a.sequence() > b.sequence() ? a : b);
        }
        return out;
    }

    /** Logičko stanje: pobednici koji nisu tombstone, uređeno po ključu. */
    static ReferenceModel liveModel(TreeMap<String, Version> winners) {
        ReferenceModel m = new ReferenceModel();
        for (Version v : winners.values()) {
            if (!v.tombstone()) {
                m.put(v.key(), v.value());
            }
        }
        return m;
    }

    /** Spec: aktivna za alpha/gamma, nepromenljiva za beta/delta, starija SSTable za epsilon (zeta je samo u aktivnoj). */
    static void winnerSourcesAsSpecified(TreeMap<String, Version> winners, Map<String, Source> expected, String when) {
        for (Map.Entry<String, Source> e : expected.entrySet()) {
            Version v = winners.get(e.getKey());
            if (v == null || v.source() != e.getValue()) {
                throw new ScenarioFailure("SETUP", when + ": the winner of " + e.getKey() + " comes from " + (v == null ? "nowhere" : v.source().name())
                        + " (sequence " + (v == null ? "-" : v.sequence()) + "), the scenario needs " + e.getValue());
            }
        }
    }

    private static Map<String, Object> memtable(Map<String, Object> status, String name, String when) {
        Object o = status.get(name);
        if (!(o instanceof Map<?, ?>)) {
            throw new ScenarioFailure(when + ": the status has no " + name + " (" + o + ")");
        }
        return obj(o, name);
    }

    private static void sequenceRange(Map<String, Object> table, long min, long max, String what, String when) {
        Object lo = table.get("minSequence");
        Object hi = table.get("maxSequence");
        if (!Long.valueOf(min).equals(lo) || !Long.valueOf(max).equals(hi)) {
            throw new ScenarioFailure(when + ": " + what + " covers sequences " + lo + ".." + hi + ", expected " + min + ".." + max
                    + " (the sources do not hold the versions this scenario planted)");
        }
    }

    static List<Map<String, Object>> sstables(Map<String, Object> status) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : list(status.get("sstables"), "sstables")) {
            out.add(obj(o, "sstables[]"));
        }
        return out;
    }

    /**
     * Tokom pauze flush-a: aktivna i nepromenljiva MemTable sa tačno planiranim opsezima rednih brojeva, najmanje dve objavljene SSTable
     * (tačno planirane), a održavanje je flush. Rasponi rednih brojeva dokazuju koji izvor drži koju verziju (pobednik = najveći redni broj).
     */
    static void pausedSources(Map<String, Object> status, List<Long> tableIds, long[][] tableRanges, long[] immutableRange, long immutableEntries,
                              long[] activeRange, long activeEntries, String when) {
        Map<String, Object> active = memtable(status, "activeMemtable", when);
        Map<String, Object> immutable = memtable(status, "immutableMemtable", when);
        if (!Long.valueOf(activeEntries).equals(active.get("entryCount"))) {
            throw new ScenarioFailure(when + ": the active MemTable holds " + active.get("entryCount") + " entries, expected " + activeEntries);
        }
        sequenceRange(active, activeRange[0], activeRange[1], "the active MemTable", when);
        if (!Long.valueOf(immutableEntries).equals(immutable.get("entryCount"))) {
            throw new ScenarioFailure(when + ": the immutable MemTable holds " + immutable.get("entryCount") + " entries, expected " + immutableEntries);
        }
        sequenceRange(immutable, immutableRange[0], immutableRange[1], "the immutable MemTable", when);
        List<Map<String, Object>> tables = sstables(status);
        if (tables.size() < 2) {
            throw new ScenarioFailure(when + ": only " + tables.size() + " published SSTable(s), expected at least two");
        }
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> t : tables) {
            ids.add(num(t.get("tableId"), "sstables[].tableId"));
        }
        if (!ids.equals(tableIds)) {
            throw new ScenarioFailure(when + ": the published tables are " + ids + ", expected " + tableIds);
        }
        for (int i = 0; i < tables.size(); i++) {
            sequenceRange(tables.get(i), tableRanges[i][0], tableRanges[i][1], "SSTable " + ids.get(i), when);
        }
        Map<String, Object> mt = obj(status.get("maintenance"), "maintenance");
        if (!"FLUSH".equals(mt.get("operation"))) {
            throw new ScenarioFailure(when + ": maintenance is " + mt.get("operation") + "/" + mt.get("phase") + ", expected the paused FLUSH");
        }
    }

    /** Posle objavljivanja nepromenljive generacije: nema nepromenljive MemTable, treća tabela pokriva njene redne brojeve, aktivna je ista. */
    static void afterFlushSources(Map<String, Object> status, List<Long> publishedIds, long[] thirdRange, long[] activeRange, long activeEntries, String when) {
        if (status.get("immutableMemtable") != null) {
            throw new ScenarioFailure(when + ": an immutable MemTable still exists after the flush was published: " + status.get("immutableMemtable"));
        }
        Map<String, Object> active = memtable(status, "activeMemtable", when);
        if (!Long.valueOf(activeEntries).equals(active.get("entryCount"))) {
            throw new ScenarioFailure(when + ": the active MemTable holds " + active.get("entryCount") + " entries, expected " + activeEntries);
        }
        sequenceRange(active, activeRange[0], activeRange[1], "the active MemTable", when);
        List<Map<String, Object>> tables = sstables(status);
        List<Long> ids = new ArrayList<>();
        for (Map<String, Object> t : tables) {
            ids.add(num(t.get("tableId"), "sstables[].tableId"));
        }
        if (!ids.equals(publishedIds)) {
            throw new ScenarioFailure(when + ": the published tables are " + ids + ", expected " + publishedIds);
        }
        sequenceRange(tables.get(tables.size() - 1), thirdRange[0], thirdRange[1], "the newly published SSTable " + ids.get(ids.size() - 1), when);
    }

    /** Odgovor ručnog compaction-a: PUBLISHED nad tačno objavljenim tabelama, novi izlaz, jedan izlaz u statusu sa spojenim opsegom. */
    static void compactionPublished(KvClient.Response r, List<Long> inputs, long generationBefore, Map<String, Object> statusAfter,
                                    long minSequence, long maxSequence, long entryCount, String when) {
        if (r.status() != 200 || !"PUBLISHED".equals(r.field("result"))) {
            throw new ScenarioFailure(when + ": the manual compaction returned HTTP " + r.status() + " " + r.field("result") + " " + r.errorCode() + ", expected PUBLISHED");
        }
        List<Long> in = new ArrayList<>();
        for (Object o : list(r.field("inputTableIds"), "inputTableIds")) {
            in.add(num(o, "inputTableIds[]"));
        }
        if (!new TreeSet<>(in).equals(new TreeSet<>(inputs))) {
            throw new ScenarioFailure(when + ": the compaction consumed " + in + ", expected exactly the published tables " + inputs);
        }
        long out = num(r.field("outputTableId"), "outputTableId");
        if (inputs.contains(out)) {
            throw new ScenarioFailure(when + ": the compaction output reuses the input table ID " + out);
        }
        if (num(r.field("manifestGeneration"), "manifestGeneration") <= generationBefore) {
            throw new ScenarioFailure(when + ": the manifest generation did not advance past " + generationBefore);
        }
        List<Map<String, Object>> tables = sstables(statusAfter);
        if (tables.size() != 1 || !Long.valueOf(out).equals(tables.get(0).get("tableId"))) {
            throw new ScenarioFailure(when + ": after the compaction the published set is " + tables.stream().map(t -> t.get("tableId")).toList() + ", expected only " + out);
        }
        sequenceRange(tables.get(0), minSequence, maxSequence, "the compaction output " + out, when);
        if (!Long.valueOf(entryCount).equals(tables.get(0).get("entryCount"))) {
            throw new ScenarioFailure(when + ": the compaction output holds " + tables.get(0).get("entryCount") + " entries, expected " + entryCount
                    + " (one per key, tombstones kept)");
        }
    }

    /**
     * Fizički sadržaj izlaza compaction-a (inspector): po jedan zapis za svaki ključ unije, sa NAJVEĆIM rednim brojem među ulazima,
     * tombstone zapisi zadržani (I8). Pobednik po redosledu tabela umesto po rednom broju ne bi prošao.
     */
    static void compactedRecords(Map<String, SstOracles.Physical> actual, List<Version> allInputVersions, String when) {
        TreeMap<String, Version> expected = winners(allInputVersions);
        if (!actual.keySet().equals(expected.keySet())) {
            throw new ScenarioFailure(when + ": the output stores keys " + actual.keySet() + ", expected " + expected.keySet());
        }
        for (Map.Entry<String, Version> e : expected.entrySet()) {
            SstOracles.Physical p = actual.get(e.getKey());
            Version v = e.getValue();
            if (p.sequence() != v.sequence()) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " is stored with sequence " + p.sequence() + ", the highest input sequence is " + v.sequence()
                        + " (the winner must be chosen by sequence, not by table order)");
            }
            if (p.tombstone() != v.tombstone()) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " is " + (p.tombstone() ? "a tombstone" : "a value") + " in the output, expected "
                        + (v.tombstone() ? "a tombstone (tombstones are kept, I8)" : "a value"));
            }
            long len = v.tombstone() ? 0 : v.value().length;
            if (!v.tombstone() && p.valueLength() != len) {
                throw new ScenarioFailure(when + ": key " + e.getKey() + " has a value of " + p.valueLength() + " bytes, expected " + len);
            }
        }
    }

    // ================================================================================================================
    // SST-006: oštećenje objavljenog stanja
    // ================================================================================================================

    /** Uzroci iz 13_SST.md ("Dozvoljeni ishodi"); engine ih ne imenuje isto, pa se prepoznaju iz izlaza inspector-a (vidi {@link #inspectorProblem}). */
    enum Cause { MANIFEST_INVALID, REFERENCED_FILE_MISSING, MANIFEST_TABLE_MISMATCH, DATA_BLOCK, INDEX, BLOOM, FOOTER, TRUNCATED_REGION }

    /** Oblasti jedne tabele iz {@code inspect sstable} ({@code regions}); poslednja oblast se završava krajem fajla. */
    record Regions(long dataOffset, long dataLength, long indexOffset, long indexLength, long bloomOffset, long bloomLength, long footerOffset, long footerLength) {
        long fileLength() {
            return footerOffset + footerLength;
        }
    }

    static Regions regionsFromInspect(Map<String, Object> json, String when) {
        if (json == null || !(json.get("regions") instanceof Map<?, ?>)) {
            throw new ScenarioFailure("SETUP", when + ": inspect sstable reports no regions");
        }
        Map<String, Object> r = obj(json.get("regions"), "regions");
        Map<String, Object> d = obj(r.get("data"), "regions.data");
        Map<String, Object> i = obj(r.get("index"), "regions.index");
        Map<String, Object> b = obj(r.get("bloom"), "regions.bloom");
        Map<String, Object> f = obj(r.get("footer"), "regions.footer");
        return new Regions(num(d.get("offset"), "data.offset"), num(d.get("length"), "data.length"), num(i.get("offset"), "index.offset"), num(i.get("length"), "index.length"),
                num(b.get("offset"), "bloom.offset"), num(b.get("length"), "bloom.length"), num(f.get("offset"), "footer.offset"), num(f.get("length"), "footer.length"));
    }

    /**
     * Šta je ovaj podslučaj promenio: uzrok, tabela (ID, ime fajla, položaj u manifestu), izmenjeno polje manifesta, izmenjeni bajt
     * ({@code offset}, -1 ako nije bajt), nova dužina fajla (-1 ako nije skraćivanje), blok koji sadrži izmenjeni bajt i oblasti tabele.
     */
    record Expectation(Cause cause, long tableId, String tableFile, int tableIndex, String manifestField, long offset, long newLength, Block block, Regions regions) {

        String subjectFile() {
            return switch (cause) {
                case MANIFEST_INVALID, REFERENCED_FILE_MISSING, MANIFEST_TABLE_MISMATCH -> "MANIFEST.json";
                default -> tableFile;
            };
        }

        boolean tableIsDamaged() {
            return cause == Cause.DATA_BLOCK || cause == Cause.INDEX || cause == Cause.BLOOM || cause == Cause.FOOTER || cause == Cause.TRUNCATED_REGION;
        }
    }

    /** Izlazni kodovi i JSON oba inspector-a nad oštećenom kopijom; {@code sstableJson} je {@code null} kada podslučaj ne gleda tabelu. */
    record Inspected(int manifestExit, Map<String, Object> manifestJson, int sstableExit, Map<String, Object> sstableJson) {
    }

    /** Uzrok kako ga vidi inspector (isti potpuni validator kao pri pokretanju): kategorija, razlog i pomeraj ({@code null} ako ga nema). */
    record Problem(String category, String reason, Long offset, String field, Long table) {
    }

    private static void exitIs(String what, int actual, int expected, String when) {
        if (actual == 0) {
            throw new ScenarioFailure(when + ": " + what + " returned exit code 0 for a damaged volume (the damage went unnoticed)");
        }
        if (actual != expected) {
            throw new ScenarioFailure(when + ": " + what + " returned exit code " + actual + ", expected " + expected);
        }
    }

    private static boolean within(long value, long offset, long length) {
        return value >= offset && value < offset + length;
    }

    /**
     * Inspector manifesta i SSTable moraju odbiti oštećenje različitim kodom od nule i imenovati tačan uzrok (tabela, polje, oblast).
     * Za oštećenje tabele (a-e) oblast koju prijavljuje {@code inspect sstable} mora biti ona koju je test promenio.
     */
    static Problem inspectorProblem(Expectation e, Inspected in, String when) {
        Map<String, Object> mj = in.manifestJson();
        if (mj == null) {
            throw new ScenarioFailure(when + ": inspect manifest printed no JSON");
        }
        Map<String, Object> validation = obj(mj.get("validation"), "validation");
        if (Boolean.TRUE.equals(validation.get("valid"))) {
            throw new ScenarioFailure(when + ": inspect manifest calls the damaged volume valid (" + e.cause() + ")");
        }
        if (!(validation.get("problem") instanceof Map<?, ?>)) {
            throw new ScenarioFailure(when + ": inspect manifest is not valid but names no problem");
        }
        Map<String, Object> p = obj(validation.get("problem"), "validation.problem");
        String kind = String.valueOf(p.get("kind"));
        String category = String.valueOf(p.get("category"));
        String reason = String.valueOf(p.get("reason"));
        Object field = p.get("field");
        Object table = p.get("table");
        String where = "table " + e.tableId() + " at " + "sstables[" + e.tableIndex() + "]";
        switch (e.cause()) {
            case MANIFEST_INVALID -> {
                exitIs("inspect manifest", in.manifestExit(), 3, when);
                if (!kind.equals("INVALID_MANIFEST") || table != null) {
                    throw new ScenarioFailure(when + ": inspect manifest reports " + kind + " for table " + table + ", expected a manifest-level INVALID_MANIFEST");
                }
            }
            case REFERENCED_FILE_MISSING -> {
                exitIs("inspect manifest", in.manifestExit(), 4, when);
                exitIs("inspect sstable " + e.tableId(), in.sstableExit(), 4, when);
                if (!kind.equals("MISSING_TABLE") || !Long.valueOf(e.tableId()).equals(table) || !("sstables[" + e.tableIndex() + "].file").equals(field)) {
                    throw new ScenarioFailure(when + ": inspect manifest reports " + kind + " for table " + table + " field " + field + ", expected MISSING_TABLE of " + where + ".file");
                }
            }
            case MANIFEST_TABLE_MISMATCH -> {
                exitIs("inspect manifest", in.manifestExit(), 3, when);
                if (in.sstableExit() != 0) {
                    throw new ScenarioFailure("SETUP", when + ": the table itself must stay valid (inspect sstable exit " + in.sstableExit() + "): only the manifest may lie");
                }
                if (!kind.equals("METADATA_MISMATCH") || !Long.valueOf(e.tableId()).equals(table) || !("sstables[" + e.tableIndex() + "]." + e.manifestField()).equals(field)) {
                    throw new ScenarioFailure(when + ": inspect manifest reports " + kind + " for table " + table + " field " + field + ", expected METADATA_MISMATCH of "
                            + where + "." + e.manifestField());
                }
            }
            default -> {
                exitIs("inspect manifest", in.manifestExit(), 3, when);
                exitIs("inspect sstable " + e.tableId(), in.sstableExit(), 3, when);
                if (!kind.equals("CORRUPT_TABLE") || !Long.valueOf(e.tableId()).equals(table)) {
                    throw new ScenarioFailure(when + ": inspect manifest reports " + kind + " for table " + table + ", expected CORRUPT_TABLE of table " + e.tableId());
                }
                Map<String, Object> sj = in.sstableJson();
                if (sj == null || !"CORRUPT".equals(sj.get("status")) || !(sj.get("problem") instanceof Map<?, ?>)) {
                    throw new ScenarioFailure(when + ": inspect sstable " + e.tableId() + " does not report CORRUPT with a problem: " + (sj == null ? null : sj.get("status")));
                }
                Map<String, Object> sp = obj(sj.get("problem"), "problem");
                String stage = String.valueOf(sp.get("stage"));
                Long offset = sp.get("offset") instanceof Long l ? l : null;
                regionMatches(e, stage, offset, num(sj.get("sizeBytes"), "sizeBytes"), when);
                if (!category.equals(String.valueOf(sp.get("category")))) {
                    throw new ScenarioFailure(when + ": inspect manifest says " + category + " but inspect sstable says " + sp.get("category") + " for the same table");
                }
                return new Problem(category, reason, offset, String.valueOf(field), (Long) table);
            }
        }
        return new Problem(category, reason, null, field == null ? null : String.valueOf(field), table instanceof Long l ? l : null);
    }

    /** Oblast koju prijavljuje inspector ({@code stage}, {@code offset}) mora biti ona koju je test izmenio. */
    private static void regionMatches(Expectation e, String stage, Long offset, long sizeBytes, String when) {
        Regions r = e.regions();
        switch (e.cause()) {
            case DATA_BLOCK -> {
                if (!stage.startsWith("block@") || offset == null || !within(offset, e.block().offset(), e.block().length())) {
                    throw new ScenarioFailure(when + ": inspect sstable reports stage " + stage + " offset " + offset + ", expected the data block [" + e.block().offset() + ","
                            + (e.block().offset() + e.block().length()) + ") that holds the changed byte " + e.offset());
                }
            }
            case INDEX -> requireStage(stage, "index", offset, r.indexOffset(), r.indexLength(), when);
            case BLOOM -> requireStage(stage, "bloom", offset, r.bloomOffset(), r.bloomLength(), when);
            case FOOTER -> requireStage(stage, "footer", offset, r.footerOffset(), r.footerLength(), when);
            case TRUNCATED_REGION -> {
                if (sizeBytes != e.newLength()) {
                    throw new ScenarioFailure(when + ": inspect sstable examined a file of " + sizeBytes + " bytes, the truncated file has " + e.newLength());
                }
                if (offset != null && offset > e.newLength()) {
                    throw new ScenarioFailure(when + ": inspect sstable reports offset " + offset + " beyond the truncated end " + e.newLength());
                }
            }
            default -> {
            }
        }
    }

    private static void requireStage(String stage, String expected, Long offset, long regionOffset, long regionLength, String when) {
        if (!stage.equals(expected) || offset == null || !within(offset, regionOffset, regionLength)) {
            throw new ScenarioFailure(when + ": inspect sstable reports stage " + stage + " offset " + offset + ", expected the " + expected + " region ["
                    + regionOffset + "," + (regionOffset + regionLength) + ") that was changed");
        }
    }

    /** Opažanje jednog neuspelog pokretanja: životni ciklus, HTTP spremnosti, statusi i odgovori javnog saobraćaja. */
    record Reply(String what, int status, String code) {
    }

    record Startup(String lifecycle, int readyHttp, Map<String, Object> nodeStatus, Map<String, Object> storageStatus, List<Reply> traffic) {
    }

    /**
     * Pokretanje oštećenog volumena: čvor je {@code FAILED}, nije spreman, i NIJEDAN javni zahtev (GET/SCAN/PUT/DELETE, ni za ključeve
     * neoštećene tabele) ne dobija odgovor osim {@code 503 NODE_NOT_READY} (bez {@code NOT_FOUND}, bez vrednosti, bez delimičnog opsluživanja).
     */
    static void startupRefused(Startup s, String when) {
        if ("READY".equals(s.lifecycle())) {
            throw new ScenarioFailure(when + ": the node became READY although the published state is damaged (I9)");
        }
        if (!"FAILED".equals(s.lifecycle())) {
            throw new ScenarioFailure(when + ": the lifecycle is " + s.lifecycle() + ", expected FAILED");
        }
        if (s.readyHttp() != 503) {
            throw new ScenarioFailure(when + ": /health/ready returned HTTP " + s.readyHttp() + ", expected 503");
        }
        Object mode = s.storageStatus().get("engineMode");
        if (!"FAILED".equals(mode)) {
            throw new ScenarioFailure(when + ": the storage engine mode is " + mode + ", expected FAILED");
        }
        if (s.traffic().isEmpty()) {
            throw new ScenarioFailure("SETUP", when + ": no traffic was probed");
        }
        for (Reply r : s.traffic()) {
            if (r.status() == 404 && "NOT_FOUND".equals(r.code())) {
                throw new ScenarioFailure(when + ": " + r.what() + " returned 404 NOT_FOUND: damage must be a failure of the database, not an absent key (I7)");
            }
            if (r.status() / 100 == 2) {
                throw new ScenarioFailure(when + ": " + r.what() + " was served with HTTP " + r.status() + ": a partial database (the undamaged subset) is being served");
            }
            if (r.status() != 503 || !"NODE_NOT_READY".equals(r.code())) {
                throw new ScenarioFailure(when + ": " + r.what() + " returned HTTP " + r.status() + " " + r.code() + ", expected 503 NODE_NOT_READY");
            }
        }
    }

    /**
     * Posle neuspelog pokretanja svi fajlovi su bajt-identični: referencirani fajl nije obrisan kao orphan, nije nastao nov (prazan ili
     * "best effort") manifest, nijedan zamenski fajl, nikakva popravka.
     */
    static void filesUntouched(Map<String, String> before, Map<String, String> after, String when) {
        for (Map.Entry<String, String> e : before.entrySet()) {
            String now = after.get(e.getKey());
            if (now == null) {
                throw new ScenarioFailure(when + ": " + e.getKey() + " was deleted by the failed start (a referenced file must not be removed as an orphan)");
            }
            if (!now.equals(e.getValue())) {
                throw new ScenarioFailure(when + ": " + e.getKey() + " was modified by the failed start (no repair, rebuild or best-effort manifest is allowed)");
            }
        }
        for (String name : after.keySet()) {
            if (!before.containsKey(name)) {
                throw new ScenarioFailure(when + ": the failed start created " + name + " (e.g. an empty or reconstructed manifest or a replacement table)");
            }
        }
    }

    private static final Pattern FIELD_LIST = Pattern.compile("\\[([^\\]]*)\\]");

    /** Polja koja se razlikuju između dva opisa tabele u poruci ("file says X[a=1, b=2], manifest says Y[a=1, b=3]"); {@code null} ako oblik nije prepoznat. */
    static Set<String> differingFields(String message) {
        Matcher m = FIELD_LIST.matcher(message == null ? "" : message);
        List<Map<String, String>> records = new ArrayList<>();
        while (m.find()) {
            Map<String, String> kv = new LinkedHashMap<>();
            for (String part : m.group(1).split(",\\s*")) {
                int eq = part.indexOf('=');
                if (eq > 0) {
                    kv.put(part.substring(0, eq).trim(), part.substring(eq + 1).trim());
                }
            }
            if (!kv.isEmpty()) {
                records.add(kv);
            }
        }
        if (records.size() != 2) {
            return null;
        }
        Set<String> diff = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : records.get(0).entrySet()) {
            String other = records.get(1).get(e.getKey());
            if (other != null && !other.equals(e.getValue())) {
                diff.add(e.getKey());
            }
        }
        return diff;
    }

    /**
     * Dijagnostika pokretanja imenuje isti uzrok kao inspector: kod greške, fajl, kategorija i (za blok podataka) pomeraj; poruka sadrži
     * razlog koji je prijavio inspector i ime tabele; za neslaganje manifesta razlika opisa tabele je TAČNO izmenjeno polje.
     * Ovde se strukturisanim poljima engine-a ({@code diagnostics.category/file/offset}) ne traži ništa što ona ne nose: oblast (indeks,
     * Bloom, footer) i polje manifesta nose se u tekstu poruke i u izlazu inspector-a (ograničenje prijavljeno u DESIGN.md 14.12).
     */
    static void startupNamesTheCause(Expectation e, Map<String, Object> nodeStatus, Problem inspector, String when) {
        Object fatal = nodeStatus.get("lastFatalError");
        if (!(fatal instanceof Map<?, ?> f) || !(f.get("code") instanceof String code) || code.isBlank()) {
            throw new ScenarioFailure(when + ": a FAILED node must report lastFatalError with a code, got " + fatal);
        }
        String message = String.valueOf(f.get("message"));
        String expectedCode = e.tableIsDamaged() ? "SSTABLE_CORRUPT" : "MANIFEST_INVALID";
        if (!expectedCode.equals(code)) {
            throw new ScenarioFailure(when + ": lastFatalError.code is " + code + ", expected " + expectedCode + " for " + e.cause());
        }
        Map<String, Object> diag = obj(nodeStatus.get("diagnostics"), "diagnostics");
        if (!e.subjectFile().equals(diag.get("file"))) {
            throw new ScenarioFailure(when + ": the diagnostics name file " + diag.get("file") + ", expected " + e.subjectFile());
        }
        if (!inspector.category().equals(String.valueOf(diag.get("category")))) {
            throw new ScenarioFailure(when + ": the start-up category is " + diag.get("category") + " but the inspector, which shares the validator, reports " + inspector.category());
        }
        if (e.cause() == Cause.DATA_BLOCK && !Long.valueOf(inspector.offset() == null ? -1 : inspector.offset()).equals(diag.get("offset"))) {
            throw new ScenarioFailure(when + ": the start-up diagnostics report offset " + diag.get("offset") + ", the inspector reports the damaged block at " + inspector.offset());
        }
        if (e.cause() != Cause.MANIFEST_TABLE_MISMATCH && !message.contains(inspector.reason())) {
            throw new ScenarioFailure(when + ": the start-up message \"" + message + "\" does not contain the reason the inspector gives (\"" + inspector.reason() + "\"): the two disagree on the cause");
        }
        if (e.cause() != Cause.MANIFEST_INVALID && !message.contains(e.tableFile())) {
            throw new ScenarioFailure(when + ": the start-up message does not name the table file " + e.tableFile() + ": " + message);
        }
        if (e.cause() == Cause.MANIFEST_TABLE_MISMATCH) {
            Set<String> diff = differingFields(message);
            if (diff == null) {
                throw new ScenarioFailure(when + ": the start-up message does not describe the table and manifest sides, so the exact manifest field cannot be identified: " + message);
            }
            if (!diff.equals(Set.of(e.manifestField()))) {
                throw new ScenarioFailure(when + ": the start-up message shows differences in " + diff + ", the only changed manifest field is " + e.manifestField());
            }
        }
    }

    /** Zapis {@code startup.failed} iz dnevnika procesa slaže se sa statusom (mašinski čitljiv trag istog neuspeha). */
    static void startupLogAgrees(String logText, Map<String, Object> nodeStatus, String when) {
        String line = null;
        for (String l : logText.split("\\R")) {
            if (l.contains("\"event\":\"startup.failed\"")) {
                line = l;
            }
        }
        if (line == null) {
            throw new ScenarioFailure(when + ": the process log has no startup.failed record");
        }
        Map<String, Object> fatal = obj(nodeStatus.get("lastFatalError"), "lastFatalError");
        Map<String, Object> diag = obj(nodeStatus.get("diagnostics"), "diagnostics");
        for (String[] pair : new String[][] {{"errorCode", String.valueOf(fatal.get("code"))}, {"corruptionCategory", String.valueOf(diag.get("category"))},
                {"file", String.valueOf(diag.get("file"))}}) {
            if (!line.contains("\"" + pair[0] + "\":\"" + pair[1] + "\"")) {
                throw new ScenarioFailure(when + ": the startup.failed log record disagrees with the status on " + pair[0] + " (" + pair[1] + "): " + line);
            }
        }
    }
}
