package dlsm.studenttests;

import dlsm.engine.Json;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Pomoćnik za offline inspector: poziva {@code dlsm.tools.Inspect.run} (isti kod kao {@code ./dbctl inspect}) nad volumenom
 * ili njegovom KOPIJOM i parsira JSON (manifest, wal, sstable). Inspector je samo za čitanje; kopiju volumena zaustavljenog
 * čvora pravi {@link ScenarioContext#copyVolume}. Svaki poziv ulazi u trag (komanda, status, izlazni kod; bez vrednosti).
 */
public final class InspectTool {

    /** Izlazni kod i parsirani dokument; {@code json} je {@code null} ako stdout nije JSON (npr. pogrešna upotreba). */
    public record Result(int exitCode, Map<String, Object> json, String stderr) {
    }

    private final Trace trace;

    public InspectTool(Trace trace) {
        this.trace = trace;
    }

    /** Bilo koji ishod (i oštećenje); poziva se kada scenario očekuje izlazni kod različit od nule. */
    public Result runAny(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = dlsm.tools.Inspect.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        Map<String, Object> json = null;
        String text = out.toString(StandardCharsets.UTF_8);
        if (!text.isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = (Map<String, Object>) Json.parse(text);
                json = parsed;
            } catch (RuntimeException notJson) {
                json = null;
            }
        }
        trace.event("INSPECT", "args", String.join(" ", List.of(args).stream().map(InspectTool::scrub).toList()),
                "exitCode", (long) code, "status", json == null ? null : String.valueOf(json.get("status")));
        return new Result(code, json, err.toString(StandardCharsets.UTF_8));
    }

    /** Putanje volumena iz traga se ne ispisuju (apsolutne putanje domaćina): ostaje samo ime poslednjeg dela. */
    private static String scrub(String arg) {
        return arg.startsWith("/") || arg.matches("^[A-Za-z]:.*") ? "<dir>" : arg;
    }

    private Map<String, Object> require(Result r, String what) {
        if (r.json() == null || r.exitCode() != 0) {
            throw new ScenarioFailure("inspect " + what + " exited with code " + r.exitCode()
                    + (r.json() == null ? "" : " status " + r.json().get("status")) + (r.stderr().isBlank() ? "" : ": " + r.stderr().strip()));
        }
        return r.json();
    }

    public Map<String, Object> manifest(Path volume) {
        return require(runAny("manifest", "--data-dir", volume.toString()), "manifest");
    }

    public Map<String, Object> wal(Path volume, boolean frames) {
        return require(frames ? runAny("wal", "--frames", "--data-dir", volume.toString())
                : runAny("wal", "--data-dir", volume.toString()), "wal");
    }

    /** SSTable po ID-ju iz manifesta; {@code records} dodaje spisak zapisa (ključ, redni broj, vrsta, tombstone). */
    public Map<String, Object> sstable(Path volume, long tableId, boolean records) {
        return require(records ? runAny("sstable", Long.toString(tableId), "--records", "--data-dir", volume.toString())
                : runAny("sstable", Long.toString(tableId), "--data-dir", volume.toString()), "sstable " + tableId);
    }
}
