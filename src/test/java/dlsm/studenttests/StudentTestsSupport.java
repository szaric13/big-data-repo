package dlsm.studenttests;

import dlsm.engine.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Pomoćne metode: pokretanje {@link Main} u istom procesu sa hvatanjem izlaza. */
final class StudentTestsSupport {

    private StudentTestsSupport() {
    }

    record Result(int code, String out, String err) {
        List<String> outLines() {
            return out.isBlank() ? List.of() : List.of(out.strip().split("\\R"));
        }
    }

    static final List<String> EXPECTED_IDS = List.of(
            "CP1-API-001", "CP1-API-002", "CP1-API-003", "CP1-API-004", "CP1-API-005",
            "CP1-WAL-001", "CP1-WAL-002", "CP1-WAL-003", "CP1-WAL-004", "CP1-WAL-005", "CP1-WAL-006", "CP1-WAL-007", "CP1-WAL-008",
            "CP1-FLS-001", "CP1-FLS-002", "CP1-FLS-003", "CP1-FLS-004", "CP1-FLS-005", "CP1-FLS-006", "CP1-FLS-007",
            "CP1-SST-001", "CP1-SST-002", "CP1-SST-003", "CP1-SST-004", "CP1-SST-005", "CP1-SST-006",
            "CP1-CMP-001", "CP1-CMP-002", "CP1-CMP-003", "CP1-CMP-004", "CP1-CMP-005",
            "CP1-MDL-001", "CP1-MDL-002");

    static Result run(String... args) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        int code = Main.run(args, new PrintStream(o, true, StandardCharsets.UTF_8), new PrintStream(e, true, StandardCharsets.UTF_8),
                name -> null);
        return new Result(code, o.toString(StandardCharsets.UTF_8), e.toString(StandardCharsets.UTF_8));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> readJson(Path file) throws IOException {
        return (Map<String, Object>) Json.parse(Files.readString(file, StandardCharsets.UTF_8));
    }

    static Path repoRoot() {
        return Path.of("").toAbsolutePath();
    }
}
