package dlsm.studenttests;

import dlsm.engine.JsonWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Mašinski čitljiv izveštaj {@code reports/<suite>-<seed>.json} (Project_Info 25.3), zapisan atomski. */
final class ReportWriter {

    private ReportWriter() {
    }

    static Path reportPath(Path reportsDir, String suite, String seedText) {
        return reportsDir.resolve(suite + "-" + seedText + ".json");
    }

    static Path write(Path reportsDir, String suite, String seedText, List<String> selected, List<CaseResult> results)
            throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("schemaVersion", 1L);
        root.put("suite", suite);
        root.put("seed", seedText);
        root.put("selectedCaseIds", new ArrayList<Object>(selected));
        List<Object> cases = new ArrayList<>();
        for (CaseResult r : results) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("id", r.id());
            c.put("status", r.status());
            c.put("seed", r.seedText());
            c.put("durationMs", r.durationMs());
            c.put("mode", r.mode());
            c.put("artifactPaths", new ArrayList<Object>(r.artifactPaths()));
            if (!"PASSED".equals(r.status())) {
                c.put("failurePhase", r.failurePhase());
                c.put("diagnostic", r.diagnostic());
                c.put("tracePath", r.tracePath());
                c.put("lastSuccessfulOracle", r.lastSuccessfulOracle());
                c.put("replay", r.replay());
            }
            cases.add(c);
        }
        root.put("cases", cases);
        Files.createDirectories(reportsDir);
        Path target = reportPath(reportsDir, suite, seedText);
        Path tmp = reportsDir.resolve(target.getFileName() + ".tmp");
        Files.writeString(tmp, JsonWriter.write(root), StandardCharsets.UTF_8);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return target;
    }
}
