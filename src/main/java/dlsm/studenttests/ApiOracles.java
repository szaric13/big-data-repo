package dlsm.studenttests;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.ScenarioSupport.*;

/**
 * Oracle-i scenarija CP1-API-002..005 izdvojeni od mreže: rade nad opažanjima (odgovori, JSON inspector-a), pa ih
 * samoprovere mogu hraniti FABRIKOVANIM pogrešnim opažanjima i dokazati da javljaju neuspeh. Ne pozivaju produkcioni
 * kod za razrešavanje zapisa, spajanje ni dekodiranje; čitaju samo JSON koji su inspector i API već proizveli.
 */
final class ApiOracles {

    private ApiOracles() {
    }

    // ------------------------------------------------------------------ CP1-API-002

    /**
     * Fizički oracle brisanja (CP1-API-002): objavljene SSTable pokazuju tombstone za svaki obrisani ključ (i za nikad
     * stvoren), nijedan nije kodiran kao prazan PUT, najviši zapis ključa je baš taj tombstone sa očekivanim rednim brojem
     * (veći od rednog broja starog PUT-a), a high-water mark manifesta pokriva sve redne brojeve brisanja. Stari PUT sme
     * da nedostaje (zamenjen u istoj MemTable generaciji), ali nikad ne sme imati viši redni broj od tombstone zapisa.
     *
     * @param tombstoneSequences ključ → redni broj POSLEDNJEG brisanja tog ključa (iz statusa, ne iz inspector-a)
     * @param lastPutSequence    redni broj starog PUT-a za {@code alpha}
     */
    static void checkDeleteRecords(Map<String, Object> manifest, List<Map<String, Object>> sstables,
                                   Map<String, Long> tombstoneSequences, long lastPutSequence) {
        if (!"VALID".equals(manifest.get("status"))) {
            throw new ScenarioFailure("the manifest is not VALID: " + manifest.get("status"));
        }
        long highWater = num(manifest.get("flushedThroughSequence"), "manifest.flushedThroughSequence");
        long maxDelete = tombstoneSequences.values().stream().mapToLong(Long::longValue).max().orElseThrow();
        if (highWater < maxDelete) {
            throw new ScenarioFailure("the manifest high-water mark " + highWater + " does not cover the DELETE sequence " + maxDelete);
        }
        for (Map.Entry<String, Long> e : tombstoneSequences.entrySet()) {
            if (e.getValue() <= lastPutSequence) {
                throw new ScenarioFailure("DELETE " + e.getKey() + " got sequence " + e.getValue()
                        + ", which is not above the old PUT's sequence " + lastPutSequence);
            }
        }
        if (sstables.isEmpty()) {
            throw new ScenarioFailure("no published SSTable was inspected, so no tombstone can be shown");
        }
        for (Map.Entry<String, Long> e : tombstoneSequences.entrySet()) {
            String key = e.getKey();
            Map<String, Object> best = null;
            long bestSeq = -1;
            for (Map<String, Object> table : sstables) {
                if (!"VALID".equals(table.get("status"))) {
                    throw new ScenarioFailure("SSTable " + table.get("tableId") + " is not VALID: " + table.get("status"));
                }
                if (!(table.get("records") instanceof List<?> records)) {
                    throw new ScenarioFailure("the inspector output of SSTable " + table.get("tableId") + " has no records");
                }
                for (Object o : records) {
                    Map<String, Object> rec = obj(o, "records[]");
                    if (key.equals(rec.get("key"))) {
                        long seq = num(rec.get("sequence"), "records[].sequence");
                        if (seq > bestSeq) {
                            bestSeq = seq;
                            best = rec;
                        }
                    }
                }
            }
            if (best == null) {
                throw new ScenarioFailure("no tombstone for " + key + " in any published SSTable (its DELETE left no record)");
            }
            boolean tombstone = Boolean.TRUE.equals(best.get("tombstone")) && "DELETE".equals(best.get("kind"));
            if (!tombstone) {
                boolean emptyPut = "PUT".equals(best.get("kind")) && Long.valueOf(0).equals(best.get("valueLength"));
                throw new ScenarioFailure(emptyPut
                        ? "the DELETE of " + key + " is encoded as an empty PUT (sequence " + bestSeq + "), not as a tombstone"
                        : "the newest record of " + key + " (sequence " + bestSeq + ") is a PUT: the deleted value is alive in the table");
            }
            if (bestSeq != e.getValue()) {
                throw new ScenarioFailure("the tombstone of " + key + " has sequence " + bestSeq + ", expected the last DELETE's " + e.getValue());
            }
        }
    }

    // ------------------------------------------------------------------ CP1-API-003

    /** Činjenice o postavci koje oracle koristi da imenuje zabranjeni ishod. */
    record Scan003Facts(String excludedUpper, String deletedKey, String emptyKey, String staleKey, byte[] staleValue) {
    }

    /**
     * Oracle jednog skeniranja iz CP1-API-003: tačna lista, a kada se ne poklapa, poruka imenuje ZABRANJENI ishod
     * (isključena gornja granica uključena, obrisan ključ vraćen ili uračunat u limit, izostavljena prazna vrednost,
     * zastarela vrednost, duplikat, redosled ubacivanja).
     */
    static void checkScan003(KvClient.Response r, String requestId, List<ReferenceModel.Entry> expected, String label,
                             Scan003Facts f) {
        String forbidden = null;
        if (r.status() == 200 && r.json() != null && r.field("items") instanceof List<?> items) {
            List<ReferenceModel.Entry> actual = null;
            try {
                actual = decodeItems(items, label);
            } catch (ScenarioFailure ignored) {
                // neispravna stavka prijavljuje checkScan
            }
            if (actual != null) {
                forbidden = classify(actual, expected, f);
            }
        }
        try {
            checkScan(r, requestId, expected, label);
        } catch (ScenarioFailure e) {
            throw new ScenarioFailure(forbidden == null ? e.getMessage() : "forbidden outcome (" + forbidden + "): " + e.getMessage());
        }
    }

    private static String classify(List<ReferenceModel.Entry> actual, List<ReferenceModel.Entry> expected, Scan003Facts f) {
        List<String> keys = keysOf(actual);
        List<String> want = keysOf(expected);
        if (new java.util.HashSet<>(keys).size() != keys.size()) {
            return "duplicate keys";
        }
        List<String> sorted = new ArrayList<>(keys);
        java.util.Collections.sort(sorted);
        if (!sorted.equals(keys)) {
            return "not sorted by key, e.g. insertion order";
        }
        if (keys.contains(f.excludedUpper()) && !want.contains(f.excludedUpper())) {
            return "the exclusive upper bound " + f.excludedUpper() + " is included";
        }
        if (keys.contains(f.deletedKey())) {
            return "the deleted key " + f.deletedKey() + " is returned";
        }
        if (want.contains(f.emptyKey()) && !keys.contains(f.emptyKey()) && actual.size() <= expected.size()) {
            return "the key with the empty value " + f.emptyKey() + " is omitted";
        }
        for (ReferenceModel.Entry e : actual) {
            if (e.key().equals(f.staleKey()) && java.util.Arrays.equals(e.value(), f.staleValue())) {
                return "the overwritten value of " + f.staleKey() + " is returned";
            }
        }
        if (actual.size() < expected.size() && !want.contains(f.deletedKey())) {
            return "the deleted key was counted toward the limit: fewer items than the limit allows";
        }
        return null;
    }

    // ------------------------------------------------------------------ CP1-API-004

    /**
     * Logički oracle konkurentnih upisa istog ključa: završna vrednost mora biti vrednost nekog upisa koji NIJE sledbenik
     * drugog uspešnog upisa u poretku prethodjenja (završen pre poziva drugog, ili dokazano linearizovan pre njega, npr.
     * zbog TRIGGERED failpoint-a). Redosled završetka odgovora se ne ocenjuje. Svaki upis mora biti uspešan (nijedan se ne
     * sme izgubiti ni ostati neizvestan u ovom scenariju), a dokaz mora biti u skladu sa tikovima.
     *
     * @param valueById vrednosti po ID-ju operacije
     * @param proven    parovi {pre, posle} ID-jeva: dokazano {@code pre} linearizovan pre pozivanja {@code posle}
     */
    static void checkWriteOrder(List<OpLog.Op> ops, Map<String, byte[]> valueById, List<String[]> proven, byte[] observedFinal,
                                String label) {
        for (OpLog.Op op : ops) {
            if (!op.completed()) {
                throw new ScenarioFailure(label + ": operation " + op.id() + " never completed");
            }
            if (op.outcome() != ClientOutcome.SUCCESS) {
                throw new ScenarioFailure(label + ": operation " + op.id() + " did not succeed (" + op.outcome()
                        + "); a successful mutation must not be lost");
            }
        }
        java.util.Set<String> hasSuccessor = new java.util.HashSet<>();
        for (OpLog.Op x : ops) {
            for (OpLog.Op y : ops) {
                if (x != y && x.completedTick() < y.invokedTick()) {
                    hasSuccessor.add(x.id());
                }
            }
        }
        for (String[] edge : proven) {
            OpLog.Op before = ops.stream().filter(o -> o.id().equals(edge[0])).findFirst()
                    .orElseThrow(() -> new ScenarioFailure(label + ": unknown operation " + edge[0]));
            OpLog.Op after = ops.stream().filter(o -> o.id().equals(edge[1])).findFirst()
                    .orElseThrow(() -> new ScenarioFailure(label + ": unknown operation " + edge[1]));
            if (before.invokedTick() > after.invokedTick()) {
                throw new ScenarioFailure(label + ": the proof says " + edge[0] + " precedes " + edge[1] + " but " + edge[1]
                        + " was invoked first");
            }
            hasSuccessor.add(edge[0]);
        }
        List<String> candidates = new ArrayList<>();
        boolean matches = false;
        for (OpLog.Op op : ops) {
            if (!hasSuccessor.contains(op.id())) {
                candidates.add(op.id());
                if (java.util.Arrays.equals(valueById.get(op.id()), observedFinal)) {
                    matches = true;
                }
            }
        }
        if (!matches) {
            String stale = ops.stream().filter(o -> hasSuccessor.contains(o.id()) && java.util.Arrays.equals(valueById.get(o.id()), observedFinal))
                    .map(OpLog.Op::id).findFirst().orElse(null);
            throw new ScenarioFailure(label + ": the final value is "
                    + (stale == null ? "the value of no write (a lost or corrupted mutation)" : "the value of " + stale
                    + ", which was linearized before a later write")
                    + "; the only allowed last writes are " + candidates);
        }
    }

    /**
     * Fizički oracle WAL-a konkurentnih upisa: svi okviri ključa su kompletni i uspešni, u strogo rastućem redosledu rednih
     * brojeva (po fizičkom položaju i preko segmenata), tačno u očekivanom redosledu dužina vrednosti (A pre B), bez
     * oštećenja i bez prekinutog završetka, i nijedan drugi okvir ne postoji.
     */
    static void checkWalFrames(Map<String, Object> wal, String key, List<Integer> valueLengthsInOrder) {
        if (!"VALID".equals(wal.get("status"))) {
            throw new ScenarioFailure("the WAL is not VALID: " + wal.get("status") + " (interleaved or torn bytes?)");
        }
        List<Map<String, Object>> frames = new ArrayList<>();
        long lastSeq = -1;
        for (Object so : list(wal.get("segments"), "segments")) {
            Map<String, Object> seg = obj(so, "segments[]");
            if (!"VALID".equals(seg.get("classification"))) {
                throw new ScenarioFailure("WAL segment " + seg.get("id") + " is " + seg.get("classification"));
            }
            if (!(seg.get("frames") instanceof List<?> fl)) {
                throw new ScenarioFailure("the WAL inspection has no frame list (use --frames)");
            }
            for (Object fo : fl) {
                frames.add(obj(fo, "frames[]"));
            }
        }
        if (frames.size() != valueLengthsInOrder.size()) {
            throw new ScenarioFailure("expected " + valueLengthsInOrder.size() + " complete WAL frames, found " + frames.size());
        }
        for (int i = 0; i < frames.size(); i++) {
            Map<String, Object> f = frames.get(i);
            if (Boolean.TRUE.equals(f.get("damaged")) || !"OK".equals(f.get("checksum"))) {
                throw new ScenarioFailure("WAL frame " + i + " is damaged or has a bad checksum");
            }
            if (!key.equals(f.get("key")) || !"PUT".equals(f.get("kind"))) {
                throw new ScenarioFailure("WAL frame " + i + " is not a PUT of " + key + ": " + f.get("kind") + " " + f.get("key"));
            }
            long seq = num(f.get("sequence"), "frames[].sequence");
            if (seq <= lastSeq) {
                throw new ScenarioFailure("WAL sequences are not strictly increasing: " + lastSeq + " then " + seq);
            }
            lastSeq = seq;
            if (!Long.valueOf(valueLengthsInOrder.get(i)).equals(f.get("valueLength"))) {
                throw new ScenarioFailure("WAL frame " + i + " has value length " + f.get("valueLength") + ", expected "
                        + valueLengthsInOrder.get(i) + " (the earlier write must have the smaller sequence)");
            }
        }
    }

    /** SSTable (pregled sa {@code --records}) mora da sadrži za ključ tačno jedan PUT sa očekivanim rednim brojem i dužinom. */
    static void checkWinnerRecord(Map<String, Object> sstable, String key, long sequence, int valueLength) {
        if (!"VALID".equals(sstable.get("status")) || !(sstable.get("records") instanceof List<?> records)) {
            throw new ScenarioFailure("the SSTable inspection is not VALID with records");
        }
        List<Map<String, Object>> mine = new ArrayList<>();
        for (Object o : records) {
            Map<String, Object> r = obj(o, "records[]");
            if (key.equals(r.get("key"))) {
                mine.add(r);
            }
        }
        if (mine.size() != 1) {
            throw new ScenarioFailure("the table must hold exactly one record for " + key + ", found " + mine.size());
        }
        Map<String, Object> r = mine.get(0);
        if (!"PUT".equals(r.get("kind")) || !Long.valueOf(sequence).equals(r.get("sequence"))
                || !Long.valueOf(valueLength).equals(r.get("valueLength"))) {
            throw new ScenarioFailure("the winner record of " + key + " is " + r.get("kind") + " sequence " + r.get("sequence")
                    + " length " + r.get("valueLength") + ", expected the PUT with sequence " + sequence + " length " + valueLength);
        }
    }

    // ------------------------------------------------------------------ CP1-API-005

    /**
     * Oracle pauziranog skeniranja: mora biti TAČNO uhvaćeni snapshot. Ako nije, poruka imenuje zabranjeni ishod: nemoguća
     * mešavina dva stanja, stanje posle kasnijih mutacija, dupliran ključ.
     */
    static void checkSnapshotScan(KvClient.Response r, String requestId, List<ReferenceModel.Entry> snapshot,
                                  List<ReferenceModel.Entry> later, String label) {
        String forbidden = null;
        if (r.status() == 200 && r.json() != null && r.field("items") instanceof List<?> items) {
            try {
                List<ReferenceModel.Entry> actual = decodeItems(items, label);
                List<String> keys = keysOf(actual);
                if (new java.util.HashSet<>(keys).size() != keys.size()) {
                    forbidden = "duplicate key";
                } else if (sameKeysAndValues(actual, later) && !sameKeysAndValues(actual, snapshot)) {
                    forbidden = "the paused SCAN shows the state after the later mutations, not its own snapshot";
                } else if (!sameKeysAndValues(actual, snapshot)) {
                    java.util.Set<String> union = new java.util.TreeSet<>(keysOf(snapshot));
                    union.addAll(keysOf(later));
                    if (keys.containsAll(union) && union.size() > Math.max(snapshot.size(), later.size())) {
                        forbidden = "impossible mix of two states that never existed together";
                    }
                }
            } catch (ScenarioFailure ignored) {
                // neispravna stavka: prijavljuje checkScan
            }
        }
        try {
            checkScan(r, requestId, snapshot, label);
        } catch (ScenarioFailure e) {
            throw new ScenarioFailure(forbidden == null ? e.getMessage() : "forbidden outcome (" + forbidden + "): " + e.getMessage());
        }
    }

    private static boolean sameKeysAndValues(List<ReferenceModel.Entry> x, List<ReferenceModel.Entry> y) {
        if (x.size() != y.size()) {
            return false;
        }
        for (int i = 0; i < x.size(); i++) {
            if (!x.get(i).key().equals(y.get(i).key()) || !java.util.Arrays.equals(x.get(i).value(), y.get(i).value())) {
                return false;
            }
        }
        return true;
    }
}
