package dlsm.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Zajednička osnova testova compaction-a: pomoćne funkcije i stalni skup podataka sa prepisivanjem i brisanjem. */
abstract class CompactionTestSupport extends EngineTestSupport {

    static final List<String> UNIVERSE = List.of("alpha", "beta", "gamma", "delta", "epsilon", "zeta");

    EngineConfig cfgAt(Path dir) {
        return new EngineConfig(dir, "standalone", Engine.DEFAULT_MEMTABLE_MAX_BYTES, Duration.ofSeconds(5), false);
    }

    static List<String> names(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            s.forEach(p -> out.add(p.getFileName().toString()));
        }
        Collections.sort(out);
        return out;
    }

    static List<String> sstNames(long... ids) {
        List<String> out = new ArrayList<>();
        for (long id : ids) {
            out.add(DataLayout.sstFileName(id));
        }
        return out;
    }

    static String str(Optional<byte[]> v) {
        return v.map(x -> new String(x, StandardCharsets.UTF_8)).orElse(null);
    }

    /** Ceo SCAN kao mapa (ključ -> vrednost), rastuće. */
    static Map<String, String> contents(Engine engine) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Engine.KeyValue kv : engine.scan("a", "zzzzzz", 1_000_000)) {
            out.put(kv.key(), new String(kv.value(), StandardCharsets.UTF_8));
        }
        return out;
    }

    /** GET za svaki ključ skupa (i nepostojeće): ključ -> vrednost ili null. */
    static Map<String, String> getAll(Engine engine, Iterable<String> keys) {
        Map<String, String> out = new TreeMap<>();
        for (String k : keys) {
            out.put(k, str(engine.get(k)));
        }
        return out;
    }

    /** Tačan tekstualni otisak svih odgovora (SCAN + GET), za poređenje "identično" pre i posle. */
    static String fingerprint(Engine engine, Iterable<String> keys) {
        return contents(engine) + "|" + getAll(engine, keys);
    }

    /**
     * Četiri objavljene tabele (četiri flush-a) sa prepisivanjem i brisanjem; vraća model očekivanog sadržaja.
     * Ključevi: alpha, beta, gamma, delta, epsilon; zeta ne postoji.
     */
    static Map<String, String> buildFourTables(Engine e) {
        e.put("alpha", b("A1"));
        e.put("beta", b("B1"));
        e.put("gamma", b("G1"));
        e.flush();
        e.put("alpha", b("A2"));
        e.delete("beta");
        e.put("delta", b("D1"));
        e.flush();
        e.delete("gamma");
        e.put("epsilon", b("E1"));
        e.put("beta", b("B3"));
        e.flush();
        e.put("alpha", b("A4"));
        e.delete("delta");
        e.flush();
        Map<String, String> model = new LinkedHashMap<>();
        model.put("alpha", "A4");
        model.put("beta", "B3");
        model.put("epsilon", "E1");
        return model;
    }

    static List<InternalRecord> drain(java.util.Iterator<InternalRecord> it) {
        List<InternalRecord> out = new ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }

    static String show(InternalRecord r) {
        return r.key() + "@" + r.sequence() + "=" + (r.kind() == InternalRecord.Kind.DELETE ? "DELETE"
                : new String(r.value(), StandardCharsets.UTF_8));
    }
}
