package dlsm.studenttests;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;

/**
 * Izvršavač studentskih testova kontrolne tačke 1 ({@code ./dbctl test checkpoint-1 ...}).
 *
 * <pre>
 * student-tests [--list] [--seed N] [--case ID]... [--reports-dir DIR] [--work-dir DIR]
 *               [--public-url URL --admin-url URL] [--server-classpath CP]
 * </pre>
 *
 * Izlazni kod: 0 samo ako su SVI izabrani scenariji PASSED; 1 ako ijedan nije PASSED (FAILED, SKIPPED, NOT_IMPLEMENTED)
 * ili izveštaj nije mogao da se zapiše; 2 greška upotrebe (ništa se ne pokreće, bez izuzetka u izlazu). Izveštaj se
 * zapisuje PRE izlaza različitog od nule.
 */
public final class Main {

    static final String SUITE = "checkpoint-1";

    static final String USAGE = """
            usage: student-tests [--list] [--seed N] [--case ID]... [--reports-dir DIR] [--work-dir DIR]
                                 [--public-url URL --admin-url URL] [--server-classpath CP]
              --list              print the 33 stable scenario IDs and exit (runs nothing)
              --seed N            unsigned 64-bit seed (0..18446744073709551615); generated and printed if omitted
              --case ID           run only this scenario (repeatable); unknown ID is a usage error
              --reports-dir DIR   report directory (default $REPORTS_DIR or ./reports)
              --work-dir DIR      parent of isolated temporary directories (default $DLSM_WORK_DIR or java.io.tmpdir)
              --public-url URL    black-box target public API, e.g. http://standalone:8080 (default $DLSM_PUBLIC_URL)
              --admin-url URL     black-box target admin API, e.g. http://standalone:8082 (default $DLSM_ADMIN_URL)
              --server-classpath  classpath of the production server for child-process scenarios (default: own classpath)
            exit codes: 0 all selected scenarios PASSED, 1 some did not pass, 2 usage error""";

    private Main() {
    }

    private static final class UsageException extends Exception {
        UsageException(String message) {
            super(message);
        }
    }

    private static final class Options {
        boolean list;
        Long seed;
        final List<String> cases = new ArrayList<>();
        Path reportsDir;
        Path workDir;
        String publicUrl;
        String adminUrl;
        String classpath;
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err, System::getenv));
    }

    public static int run(String[] args, PrintStream out, PrintStream err, Function<String, String> env) {
        Options o;
        NodeEndpoint remote;
        try {
            o = parse(args, env);
            remote = endpoint(o);
        } catch (UsageException e) {
            err.println("student-tests: " + e.getMessage());
            err.println(USAGE);
            return 2;
        }
        if (o.list) {
            for (ScenarioDef d : ScenarioRegistry.all()) {
                out.println(d.id());
            }
            return 0;
        }
        long seed;
        if (o.seed != null) {
            seed = o.seed;
        } else {
            seed = new SecureRandom().nextLong();
            err.println("student-tests: no --seed given; generated seed " + Seed.toText(seed)
                    + " (repeat the run with --seed " + Seed.toText(seed) + ")");
        }
        List<ScenarioDef> selected = new ArrayList<>();
        if (o.cases.isEmpty()) {
            selected.addAll(ScenarioRegistry.all());
        } else {
            for (String id : o.cases) {
                selected.add(ScenarioRegistry.find(id));
            }
        }
        List<String> ids = new ArrayList<>();
        for (ScenarioDef d : selected) {
            ids.add(d.id());
        }
        String runId = HexFormat.of().formatHex(randomBytes(4));
        Runner.Config cfg = new Runner.Config(SUITE, o.reportsDir, o.workDir, runId, o.classpath, remote, seed,
                Runner.CASE_TIMEOUT_MS);
        String seedText = Seed.toText(seed);
        err.println("student-tests: suite " + SUITE + ", seed " + seedText + ", " + ids.size() + " scenario(s), run " + runId);
        List<CaseResult> results = new Runner(cfg).run(selected);
        int notPassed = 0;
        for (CaseResult r : results) {
            if (!"PASSED".equals(r.status())) {
                notPassed++;
            }
            out.println(r.status() + " " + r.id() + " (" + r.durationMs() + " ms)"
                    + ("PASSED".equals(r.status()) ? "" : " phase=" + r.failurePhase() + " - " + r.diagnostic()));
        }
        try {
            Path report = ReportWriter.write(o.reportsDir, SUITE, seedText, ids, results);
            err.println("student-tests: report written to " + report);
        } catch (IOException e) {
            err.println("student-tests: cannot write the report: " + e.getMessage());
            return 1;
        }
        out.println((results.size() - notPassed) + "/" + results.size() + " PASSED");
        return notPassed == 0 ? 0 : 1;
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    private static Options parse(String[] args, Function<String, String> env) throws UsageException {
        Options o = new Options();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String name = a;
            String inline = null;
            int eq = a.startsWith("--") ? a.indexOf('=') : -1;
            if (eq > 0) {
                name = a.substring(0, eq);
                inline = a.substring(eq + 1);
            }
            switch (name) {
                case "--list" -> {
                    if (inline != null) {
                        throw new UsageException("--list takes no value");
                    }
                    o.list = true;
                }
                case "--seed", "--case", "--reports-dir", "--work-dir", "--public-url", "--admin-url", "--server-classpath" -> {
                    String value = inline;
                    if (value == null) {
                        if (i + 1 >= args.length) {
                            throw new UsageException(name + " needs a value");
                        }
                        value = args[++i];
                    }
                    assign(o, name, value);
                }
                default -> throw new UsageException("unknown argument '" + a + "'");
            }
        }
        if (o.reportsDir == null) {
            o.reportsDir = Path.of(orDefault(env.apply("REPORTS_DIR"), "reports"));
        }
        if (o.workDir == null) {
            o.workDir = Path.of(orDefault(env.apply("DLSM_WORK_DIR"), System.getProperty("java.io.tmpdir")));
        }
        if (o.publicUrl == null) {
            o.publicUrl = nonEmpty(env.apply("DLSM_PUBLIC_URL"));
        }
        if (o.adminUrl == null) {
            o.adminUrl = nonEmpty(env.apply("DLSM_ADMIN_URL"));
        }
        if (o.classpath == null) {
            o.classpath = System.getProperty("java.class.path");
        }
        return o;
    }

    private static void assign(Options o, String name, String value) throws UsageException {
        switch (name) {
            case "--seed" -> {
                if (o.seed != null) {
                    throw new UsageException("--seed given twice");
                }
                try {
                    o.seed = Seed.parse(value);
                } catch (IllegalArgumentException e) {
                    throw new UsageException("invalid --seed: " + e.getMessage());
                }
            }
            case "--case" -> {
                if (ScenarioRegistry.find(value) == null) {
                    throw new UsageException("unknown scenario ID '" + value + "' (see --list)");
                }
                if (o.cases.contains(value)) {
                    throw new UsageException("--case " + value + " given twice");
                }
                o.cases.add(value);
            }
            case "--reports-dir" -> o.reportsDir = Path.of(requireText(name, value));
            case "--work-dir" -> o.workDir = Path.of(requireText(name, value));
            case "--public-url" -> o.publicUrl = requireText(name, value);
            case "--admin-url" -> o.adminUrl = requireText(name, value);
            case "--server-classpath" -> o.classpath = requireText(name, value);
            default -> throw new UsageException("unknown argument " + name);
        }
    }

    private static String requireText(String name, String value) throws UsageException {
        if (value.isEmpty()) {
            throw new UsageException(name + " must not be empty");
        }
        return value;
    }

    private static String nonEmpty(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static String orDefault(String s, String fallback) {
        return s == null || s.isEmpty() ? fallback : s;
    }

    private static NodeEndpoint endpoint(Options o) throws UsageException {
        if (o.publicUrl == null && o.adminUrl == null) {
            return null;
        }
        if (o.publicUrl == null || o.adminUrl == null) {
            throw new UsageException("--public-url and --admin-url must be given together");
        }
        return new NodeEndpoint(baseUrl("--public-url", o.publicUrl), baseUrl("--admin-url", o.adminUrl));
    }

    private static URI baseUrl(String name, String text) throws UsageException {
        try {
            URI u = URI.create(text);
            if (!"http".equals(u.getScheme()) || u.getHost() == null || (u.getPath() != null && !u.getPath().isEmpty() && !u.getPath().equals("/"))
                    || u.getQuery() != null) {
                throw new UsageException(name + " must look like http://host:port");
            }
            return URI.create("http://" + u.getHost() + (u.getPort() >= 0 ? ":" + u.getPort() : ""));
        } catch (IllegalArgumentException e) {
            throw new UsageException(name + " is not a valid URL");
        }
    }
}
