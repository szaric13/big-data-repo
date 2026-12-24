package dlsm.studenttests;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Proces dete: ISTI produkcioni program ({@code dlsm.server.Main}) nad izolovanim direktorijumom. Konfiguracija ide
 * isključivo kroz iste promenljive okruženja kao u kontejneru; {@code TEST_MODE=true} je potreban samo za admin test
 * rute (reset brojača, failpoint-i). SIGKILL je {@link Process#destroyForcibly()}.
 */
public final class ChildNode {

    /** Promenljive koje čvor čita; nasleđene vrednosti iz okruženja izvršavača se uklanjaju da ne promene konfiguraciju. */
    private static final Set<String> OWN_ENV = Set.of("NODE_ID", "DATA_DIR", "TEST_MODE", "PUBLIC_PORT", "ADMIN_PORT",
            "MEMTABLE_MAX_BYTES", "COMPACTION_THRESHOLD", "DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64");

    /** JVM podešavanja jednaka onima u Dockerfile-u (brz start; vidi DESIGN.md odeljak o infrastrukturi). */
    static final List<String> JVM_FLAGS = List.of("-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1", "-XX:+ExitOnOutOfMemoryError");

    private final Process process;
    private final NodeEndpoint endpoint;
    private final Path logFile;
    private final String name;
    private final Trace trace;
    private Integer exitCode;
    private boolean killedByHarness;

    private ChildNode(Process process, NodeEndpoint endpoint, Path logFile, String name, Trace trace) {
        this.process = process;
        this.endpoint = endpoint;
        this.logFile = logFile;
        this.name = name;
        this.trace = trace;
    }

    public static ChildNode launch(String classpath, Path dataDir, Path logFile, NodeOptions options, Trace trace,
                                   String name) throws IOException {
        int publicPort;
        int adminPort;
        try (ServerSocket a = new ServerSocket(0); ServerSocket b = new ServerSocket(0)) {
            publicPort = a.getLocalPort();
            adminPort = b.getLocalPort();
        }
        Files.createDirectories(dataDir);
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(JVM_FLAGS);
        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add("dlsm.server.Main");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().keySet().removeAll(OWN_ENV);
        pb.environment().put("NODE_ID", "standalone");
        pb.environment().put("DATA_DIR", dataDir.toString());
        pb.environment().put("TEST_MODE", "true");
        pb.environment().put("PUBLIC_PORT", String.valueOf(publicPort));
        pb.environment().put("ADMIN_PORT", String.valueOf(adminPort));
        if (options.memtableMaxBytes() != null) {
            pb.environment().put("MEMTABLE_MAX_BYTES", String.valueOf(options.memtableMaxBytes()));
        }
        if (options.compactionThreshold() != null) {
            pb.environment().put("COMPACTION_THRESHOLD", String.valueOf(options.compactionThreshold()));
        }
        if (options.bootstrapFailpointsB64() != null) {
            pb.environment().put("DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64", options.bootstrapFailpointsB64());
        }
        pb.redirectErrorStream(true).redirectOutput(logFile.toFile());
        Process p = pb.start();
        trace.event("PROCESS", "action", "START", "name", name, "pid", p.pid(), "publicPort", (long) publicPort,
                "adminPort", (long) adminPort);
        return new ChildNode(p, NodeEndpoint.localhost(publicPort, adminPort), logFile, name, trace);
    }

    public NodeEndpoint endpoint() {
        return endpoint;
    }

    public Path logFile() {
        return logFile;
    }

    public String name() {
        return name;
    }

    public boolean alive() {
        return process.isAlive();
    }

    /** Izlazni kod ako je proces završen, inače {@code null}. */
    public Integer exitCodeIfDead() {
        return process.isAlive() ? null : process.exitValue();
    }

    /** SIGKILL (nikad uredno gašenje); čeka završetak do 10 s. Idempotentno. @return izlazni kod procesa */
    public synchronized int sigkill() throws InterruptedException {
        if (exitCode == null) {
            boolean wasAlive = process.isAlive();
            killedByHarness = wasAlive;
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new ScenarioFailure("process " + name + " did not die within 10 s after SIGKILL");
            }
            exitCode = process.exitValue();
            trace.event("PROCESS", "action", "SIGKILL", "name", name, "pid", process.pid(), "wasAlive", wasAlive,
                    "exitCode", (long) exitCode);
        }
        return exitCode;
    }

    /** Da li je izvršavač (a ne sam proces) prekinuo proces koji je radio: tada kraj nije posmatran CRASH. */
    public synchronized boolean killedByHarness() {
        return killedByHarness;
    }

    public long pid() {
        return process.pid();
    }

    /**
     * Beleži kraj procesa koji se ZAVRŠIO SAM (CRASH akcija failpoint-a ili neočekivan pad): pamti izlazni kod i ostavlja
     * događaj {@code PROCESS/EXITED} u tragu, pa kasniji {@link #sigkill()} (restart, čišćenje) ne beleži lažan SIGKILL.
     * Baca {@link IllegalStateException} ako proces još radi.
     */
    public synchronized int recordExit() {
        if (process.isAlive()) {
            throw new IllegalStateException("process " + name + " is still running");
        }
        if (exitCode == null) {
            exitCode = process.exitValue();
            trace.event("PROCESS", "action", "EXITED", "name", name, "pid", process.pid(), "exitCode", (long) exitCode);
        }
        return exitCode;
    }

    /** Čišćenje: ubija proces ako još radi; nikad ne baca izuzetak. */
    void closeQuietly() {
        try {
            sigkill();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // proces ostaje u najgorem slučaju do kraja izvršavača; nijedan drugi resurs se zbog toga ne dira
        }
    }

    /** Poslednjih nekoliko linija izlaza deteta, za dijagnostiku. */
    String logTail(int lines) {
        try {
            List<String> all = Files.readAllLines(logFile, StandardCharsets.UTF_8);
            return String.join(" | ", all.subList(Math.max(0, all.size() - lines), all.size()));
        } catch (IOException | RuntimeException e) {
            return "(log unreadable)";
        }
    }
}
