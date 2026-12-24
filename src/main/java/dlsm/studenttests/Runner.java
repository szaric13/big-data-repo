package dlsm.studenttests;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Izvršava izabrane scenarije jedan po jedan; svaki ima tačno jednu stavku rezultata, čak i kad priprema ne uspe. */
final class     Runner {

    /** Referentni budžet za uobičajen pojedinačni test (Project_Info 26.1). */
    static final long CASE_TIMEOUT_MS = 90_000;

    record Config(String suite, Path reportsDir, Path workDir, String runId, String serverClasspath, NodeEndpoint remote,
                  long seed, long caseTimeoutMs) {
    }

    private final Config cfg;

    Runner(Config cfg) {
        this.cfg = cfg;
    }

    /** Rok scenarija: njegov sopstveni (kampanja padova, DESIGN.md 14.15) ako je veći od zajedničkog roka, inače zajednički. */
    private long budgetOf(ScenarioDef def) {
        return Math.max(cfg.caseTimeoutMs(), def.budgetMs());
    }

    List<CaseResult> run(List<ScenarioDef> selected) {
        List<CaseResult> results = new ArrayList<>();
        for (ScenarioDef def : selected) {
            results.add(runCase(def));
        }
        return results;
    }

    private ExecutionMode chooseMode(ScenarioDef def) {
        if (cfg.remote() != null && def.modes().contains(ExecutionMode.COMPOSE_URL)) {
            return ExecutionMode.COMPOSE_URL;
        }
        if (def.modes().contains(ExecutionMode.CHILD_PROCESS)) {
            return ExecutionMode.CHILD_PROCESS;
        }
        return null;
    }

    private CaseResult runCase(ScenarioDef def) {
        long t0 = System.nanoTime();
        Trace trace = new Trace();
        ExecutionMode mode = chooseMode(def);
        ScenarioContext ctx = new ScenarioContext(def.id(), cfg.seed(), mode == null ? ExecutionMode.CHILD_PROCESS : mode,
                cfg.workDir(), cfg.runId(), cfg.serverClasspath(), cfg.remote(), trace);
        String status = "PASSED";
        String phase = null;
        String diagnostic = null;
        List<Path> logs = List.of();
        trace.event("CASE_START", "id", def.id(), "mode", mode == null ? null : mode.name());
        ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "student-test-" + def.id());
            t.setDaemon(true);
            return t;
        });
        try {
            if (mode == null) {
                status = "FAILED";
                phase = "SETUP";
                diagnostic = "scenario supports no execution mode that is available in this run";
            } else {
                Future<?> f = exec.submit(() -> {
                    def.body().run(ctx);
                    return null;
                });
                try {
                    f.get(budgetOf(def), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    f.cancel(true);
                    status = "FAILED";
                    phase = ctx.phase();
                    diagnostic = "scenario exceeded its time budget of " + budgetOf(def) / 1000 + " s";
                } catch (ExecutionException e) {
                    Throwable t = e.getCause();
                    status = "FAILED";
                    phase = t instanceof ScenarioFailure sf && sf.phase() != null ? sf.phase() : ctx.phase();
                    diagnostic = describe(t);
                } catch (InterruptedException e) {
                    f.cancel(true);
                    Thread.currentThread().interrupt();
                    status = "FAILED";
                    phase = ctx.phase();
                    diagnostic = "runner was interrupted";
                }
            }
        } finally {
            exec.shutdownNow();
            logs = ctx.childLogs();
            trace.event("CASE_END", "status", status, "phase", phase);
            copyAndCleanup(ctx, logs);
        }
        long durationMs = (System.nanoTime() - t0) / 1_000_000L;
        return finish(def, mode, status, phase, diagnostic, durationMs, trace, logs, ctx);
    }

    /** Kopira dnevnike procesa dece u artefakte (pre brisanja direktorijuma), pa čisti resurse ovog pokretanja. */
    private void copyAndCleanup(ScenarioContext ctx, List<Path> logs) {
        try {
            Path dir = artifactDir(ctx.caseId());
            Files.createDirectories(dir);
            for (Path log : logs) {
                Files.copy(log, dir.resolve(log.getFileName().toString()), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            // artefakti su najbolji pokušaj; trag se zapisuje zasebno i greška tada postaje vidljiva
        } finally {
            ctx.cleanup();
        }
    }

    private Path artifactDir(String id) {
        return cfg.reportsDir().resolve("artifacts").resolve(id);
    }

    private String relative(String id, String file) {
        Path name = cfg.reportsDir().getFileName();
        return (name == null ? "reports" : name.toString()) + "/artifacts/" + id + "/" + file;
    }

    private CaseResult finish(ScenarioDef def, ExecutionMode mode, String status, String phase, String diagnostic,
                              long durationMs, Trace trace, List<Path> logs, ScenarioContext ctx) {
        String replay = "./dbctl test checkpoint-1 --case " + def.id() + " --seed " + Seed.toText(cfg.seed());
        List<String> artifacts = new ArrayList<>();
        String tracePath = relative(def.id(), "trace.json");
        String finalStatus = status;
        String finalPhase = phase;
        String finalDiag = diagnostic;
        try {
            Path dir = artifactDir(def.id());
            Files.createDirectories(dir);
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("schemaVersion", 1L);
            header.put("suite", cfg.suite());
            header.put("caseId", def.id());
            header.put("title", def.title());
            header.put("seed", Seed.toText(cfg.seed()));
            header.put("mode", mode == null ? null : mode.name());
            header.put("status", status);
            header.put("failurePhase", phase);
            header.put("diagnostic", diagnostic);
            header.put("durationMs", durationMs);
            header.put("lastSuccessfulOracle", ctx.lastOracle());
            header.put("config", new ArrayList<Object>(ctx.nodeConfigs()));
            header.put("references", ctx.references());
            header.put("replay", replay);
            Files.writeString(dir.resolve("trace.json"), trace.toJson(header), StandardCharsets.UTF_8);
            artifacts.add(tracePath);
            for (Path log : logs) {
                if (Files.isRegularFile(dir.resolve(log.getFileName().toString()))) {
                    artifacts.add(relative(def.id(), log.getFileName().toString()));
                }
            }
        } catch (IOException e) {
            // Bez traga scenario ne može važiti kao dokazan: PASSED postaje FAILED sa jasnom dijagnostikom.
            if ("PASSED".equals(finalStatus)) {
                finalStatus = "FAILED";
                finalPhase = "REPORTING";
                finalDiag = "could not write the operation trace: " + e.getClass().getSimpleName();
            }
        }
        return new CaseResult(def.id(), finalStatus, Seed.toText(cfg.seed()), durationMs, mode == null ? null : mode.name(),
                artifacts, finalPhase, finalDiag, tracePath, ctx.lastOracle(), replay);
    }

    static String describe(Throwable t) {
        String m = t.getMessage();
        String text = t instanceof ScenarioFailure ? String.valueOf(m) : t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
        text = text.replaceAll("[\\r\\n]+", " ");
        return text.length() > 600 ? text.substring(0, 600) + "..." : text;
    }
}
