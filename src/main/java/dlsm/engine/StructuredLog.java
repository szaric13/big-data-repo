package dlsm.engine;

import java.io.PrintStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Strukturirani log (CP1 odeljak 27): JEDAN zapis po događaju, jedna JSON linija sa imenovanim poljima. Polja (gde su
 * primenljiva): {@code event}, {@code nodeId}, {@code lifecycle}, {@code operation}, {@code sequence}, {@code walSegment},
 * {@code sstableId}, {@code manifestGeneration}, {@code maintenancePhase}, {@code failpoint}, {@code failpointAction},
 * {@code corruptionCategory}, {@code file}, {@code offset}, {@code cause}, {@code causeMessage}. NIKAD ne sadrži vrednosti
 * korisnika (ni ključeve): u log idu samo redni brojevi, ID-jevi, imena fajlova i pomeraji.
 *
 * <p>Zapis se PO PODRAZUMEVANJU ispisuje na standardni izlaz kao JSON Lines (Project_Info 20.3): svaka linija ima
 * {@code timestamp} (UTC, ISO-8601; samo dijagnostika, nikad uređenje), {@code level} ({@code INFO|WARN|ERROR}),
 * stabilan {@code event} i {@code nodeId} (ako ga događaj nema, upisuje se identitet čvora iz
 * {@link #defaultNodeId}), pa ostala polja. Isti događaji idu i u sve registrovane {@linkplain #addSink sink-ove}
 * (testovi i gornji sloj proveravaju polja, ne slobodan tekst).
 */
public final class StructuredLog {

    private static final List<Consumer<Event>> SINKS = new CopyOnWriteArrayList<>();
    private static final Object OUT_LOCK = new Object();
    private static volatile PrintStream out = System.out;
    private static volatile String defaultNodeId = "unknown";

    private StructuredLog() {
    }

    /** Jedan događaj: ime, nivo i polja u redosledu emitovanja. */
    public record Event(System.Logger.Level level, String event, Map<String, Object> fields) {
        public Event {
            fields = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }

        public Object get(String field) {
            return fields.get(field);
        }

        /** Jedna JSON linija sa {@code event} kao prvim poljem. */
        public String toJson() {
            StringBuilder sb = new StringBuilder("{\"event\":");
            quote(sb, event);
            for (Map.Entry<String, Object> e : fields.entrySet()) {
                sb.append(',');
                quote(sb, e.getKey());
                sb.append(':');
                Object v = e.getValue();
                if (v == null) {
                    sb.append("null");
                } else if (v instanceof Number || v instanceof Boolean) {
                    sb.append(v);
                } else {
                    quote(sb, v.toString());
                }
            }
            return sb.append('}').toString();
        }
    }

    /** Zamenjuje izlaz logova (podrazumevano {@code System.out}); {@code null} vraća standardni izlaz. */
    public static void setOutput(PrintStream stream) {
        out = stream == null ? System.out : stream;
    }

    /** Identitet čvora koji se upisuje u događaje koji sami ne nose {@code nodeId}. */
    public static void defaultNodeId(String nodeId) {
        defaultNodeId = nodeId;
    }

    private static String levelName(System.Logger.Level level) {
        return switch (level) {
            case WARNING -> "WARN";
            case ERROR -> "ERROR";
            case INFO -> "INFO";
            default -> level.name();
        };
    }

    /** Jedna linija za izlaz: {@code timestamp}, {@code level}, {@code event}, {@code nodeId}, pa ostala polja. */
    static String line(Event e, Instant now) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("timestamp", now.toString());
        all.put("level", levelName(e.level()));
        all.put("event", e.event());
        Object node = e.fields().get("nodeId");
        all.put("nodeId", node == null ? defaultNodeId : node);
        e.fields().forEach((k, v) -> {
            if (!k.equals("nodeId")) {
                all.put(k, v);
            }
        });
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> f : all.entrySet()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            quote(sb, f.getKey());
            sb.append(':');
            Object v = f.getValue();
            if (v == null) {
                sb.append("null");
            } else if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                quote(sb, v.toString());
            }
        }
        return sb.append('}').toString();
    }

    /** Registruje sink; zatvaranje vraćenog objekta ga uklanja. */
    public static AutoCloseable addSink(Consumer<Event> sink) {
        SINKS.add(sink);
        return () -> SINKS.remove(sink);
    }

    /** {@code kv}: naizmenično ime polja i vrednost; polja sa {@code null} vrednošću ostaju (kao JSON null). */
    public static void emit(System.Logger.Level level, String event, Object... kv) {
        if (kv.length % 2 != 0) {
            throw new IllegalArgumentException("fields must come as name/value pairs");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            fields.put((String) kv[i], kv[i + 1]);
        }
        Event e = new Event(level, event, fields);
        String text = line(e, Instant.now());
        synchronized (OUT_LOCK) {
            PrintStream o = out;
            o.println(text);
            o.flush();
        }
        for (Consumer<Event> sink : SINKS) {
            sink.accept(e);
        }
    }

    /** Polja uzroka: samo ime tipa i poruka izuzetka, bez stack trace-a. */
    static Object[] cause(Throwable t, Object... more) {
        List<Object> kv = new ArrayList<>(List.of(more));
        if (t != null) {
            kv.add("cause");
            kv.add(t.getClass().getSimpleName());
            kv.add("causeMessage");
            kv.add(t.getMessage());
            CorruptionInfo c = CorruptionInfo.find(t);
            if (c != null) {
                kv.add("corruptionCategory");
                kv.add(c.category().name());
                kv.add("file");
                kv.add(c.file());
                kv.add("offset");
                kv.add(c.offset());
            }
        }
        return kv.toArray();
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
