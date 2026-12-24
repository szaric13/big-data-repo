package dlsm.studenttests;

import dlsm.engine.JsonWriter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Snimač traga operacija jednog scenarija (zahtevi, odgovori, procesi, failpoint pravila, vreme). Vrednosti
 * korisnika se ne upisuju: samo dužina i SHA-256. Vreme je monotono (ms od početka scenarija).
 */
public final class Trace {

    private final long startNanos = System.nanoTime();
    private final List<Object> events = new ArrayList<>();

    /** Dodaje događaj; {@code kv} su naizmenično ime polja i vrednost (String, Long/Integer, Boolean, Map, List, null). */
    public synchronized void event(String type, Object... kv) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("tMs", (System.nanoTime() - startNanos) / 1_000_000L);
        e.put("type", type);
        e.put("thread", Thread.currentThread().getName());   // uloga niti (runner, klijent, admin, ...)
        for (int i = 0; i + 1 < kv.length; i += 2) {
            Object v = kv[i + 1];
            if (v instanceof Number n && !(v instanceof Long)) {
                v = n.longValue();
            }
            e.put((String) kv[i], v);
        }
        events.add(e);
    }

    public synchronized int size() {
        return events.size();
    }

    public synchronized String toJson(Map<String, Object> header) {
        Map<String, Object> root = new LinkedHashMap<>(header);
        root.put("events", new ArrayList<>(events));
        return JsonWriter.write(root);
    }
}
