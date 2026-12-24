package dlsm.studenttests;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Nezavisan referentni model (CP1 28.3): {@code TreeMap<String, byte[]>} sa zaštitnim kopijama. Ne koristi nijednu klasu
 * engine-a. Prazan niz bajtova ostaje prisutan; DELETE uklanja ključ iz logičke mape; SCAN je poluotvoren {@code [start,end)}
 * u ASCII redosledu (String.compareTo je za ASCII isti kao poređenje neoznačenih bajtova).
 */
public final class ReferenceModel {

    public record Entry(String key, byte[] value) {
    }

    private final TreeMap<String, byte[]> map = new TreeMap<>();

    public void put(String key, byte[] value) {
        map.put(key, value.clone());
    }

    public void delete(String key) {
        map.remove(key);
    }

    /** @return bajtovi ili {@code null} ako je ključ odsutan */
    public byte[] get(String key) {
        byte[] v = map.get(key);
        return v == null ? null : v.clone();
    }

    public List<Entry> scan(String start, String end, int limit) {
        List<Entry> out = new ArrayList<>();
        if (start.compareTo(end) >= 0) {
            return out;
        }
        for (Map.Entry<String, byte[]> e : map.subMap(start, true, end, false).entrySet()) {
            if (out.size() >= limit) {
                break;
            }
            out.add(new Entry(e.getKey(), e.getValue().clone()));
        }
        return out;
    }

    public int size() {
        return map.size();
    }

    /** Nezavisna kopija (za skup kandidata). */
    public ReferenceModel copy() {
        ReferenceModel c = new ReferenceModel();
        for (Map.Entry<String, byte[]> e : map.entrySet()) {
            c.map.put(e.getKey(), e.getValue().clone());
        }
        return c;
    }

    /** Isti ključevi i tačno isti bajtovi. */
    public boolean sameState(ReferenceModel other) {
        if (map.size() != other.map.size()) {
            return false;
        }
        for (Map.Entry<String, byte[]> e : map.entrySet()) {
            if (!Arrays.equals(e.getValue(), other.map.get(e.getKey()))) {
                return false;
            }
        }
        return true;
    }

    /** Sažetak stanja: ključ → dužina i SHA-256 (vrednosti korisnika se ne ispisuju). */
    public Map<String, Object> describe() {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, byte[]> e : map.entrySet()) {
            Map<String, Object> v = new java.util.LinkedHashMap<>();
            v.put("length", (long) e.getValue().length);
            v.put("sha256", KvClient.sha256(e.getValue()));
            out.put(e.getKey(), v);
        }
        return out;
    }

    public static boolean same(byte[] a, byte[] b) {
        return Arrays.equals(a, b);
    }
}
