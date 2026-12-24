package dlsm.studenttests;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Kontekst jednog scenarija: seed, izolovani privremeni direktorijumi, način izvršavanja, snimač traga i evidencija
 * resursa za čišćenje. Čišćenje je idempotentno i dira SAMO resurse koje je ovaj kontekst napravio, u direktorijumima sa
 * generisanim identifikatorom ovog pokretanja ({@code dlsm-st-<runId>-}).
 */
public final class ScenarioContext {

    /** Čvor koji scenario koristi: klijent i (samo u CHILD_PROCESS) proces dete. */
    public record TargetNode(KvClient client, ChildNode child, Path dataDir) {
    }

    public static final long READY_BUDGET_MS = 20_000;

    private final String caseId;
    private final long seed;
    private final ExecutionMode mode;
    private final Path workRoot;
    private final String runId;
    private final String serverClasspath;
    private final NodeEndpoint remote;
    private final Trace trace;

    private final List<Path> dirs = new ArrayList<>();
    private final List<ChildNode> children = new ArrayList<>();
    private final List<FailpointClient> failpointClients = new ArrayList<>();
    private final List<ScenarioTask<?>> tasks = new ArrayList<>();
    private final List<Map<String, Object>> nodeConfigs = new ArrayList<>();
    private final Map<String, Object> references = new LinkedHashMap<>();
    private final AtomicInteger opCounter = new AtomicInteger();
    private volatile String lastOracle;
    private volatile String phase = "SETUP";
    private boolean cleaned;

    ScenarioContext(String caseId, long seed, ExecutionMode mode, Path workRoot, String runId, String serverClasspath,
                    NodeEndpoint remote, Trace trace) {
        this.caseId = caseId;
        this.seed = seed;
        this.mode = mode;
        this.workRoot = workRoot;
        this.runId = runId;
        this.serverClasspath = serverClasspath;
        this.remote = remote;
        this.trace = trace;
    }

    public String caseId() {
        return caseId;
    }

    public long seed() {
        return seed;
    }

    public String seedText() {
        return Seed.toText(seed);
    }

    public ExecutionMode mode() {
        return mode;
    }

    public Trace trace() {
        return trace;
    }

    public String phase() {
        return phase;
    }

    /** Zapisuje fazu (ulazi u izveštaj o neuspehu) i događaj u trag. */
    public void phase(String name) {
        phase = name;
        trace.event("PHASE", "name", name);
    }

    /** Deterministički tok slučajnosti: isti seed i ID daju isti niz, različiti ID-jevi različite tokove. */
    public SplittableRandom random() {
        return new SplittableRandom(seed ^ Seed.fnv1a(caseId));
    }

    /** ID zahteva izveden iz ID-ja scenarija, seed-a i indeksa operacije; dužina ≤ 64 i skup {@code [A-Za-z0-9._:-]}. */
    public String requestId(int opIndex) {
        return caseId + ".s" + seedText() + ".op" + opIndex;
    }

    /** Sledeći ID zahteva iz niza (ID scenarija, seed, redni broj operacije): isti scenario i seed daju iste ID-jeve. */
    public String nextRequestId() {
        return requestId(opCounter.getAndIncrement());
    }

    /** ID zahteva sa oznakom uloge, npr. {@code CP1-API-004-A.s12345} (isti obrazac za svaki seed; filteri failpoint-a gađaju tačan ID). */
    public String namedRequestId(String suffix) {
        return caseId + "-" + suffix + ".s" + seedText();
    }

    /** Token failpoint-a izveden iz ID-ja scenarija, seed-a i oznake ({@code [A-Za-z0-9._-]}, najviše 128 znakova). */
    public String failpointToken(String label) {
        return safe(caseId) + ".s" + seedText() + "." + safe(label);
    }

    /** Beleži da je jedan obavezni oracle zadovoljen; poslednji uspešni oracle ulazi u izveštaj o neuspehu. */
    public void oracle(String name) {
        lastOracle = name;
        trace.event("ORACLE_OK", "name", name);
    }

    public String lastOracle() {
        return lastOracle;
    }

    /** Beleži relevantan ID/generaciju (npr. manifestGeneration, tableId) za izveštaj o neuspehu. */
    public synchronized void note(String key, Object value) {
        references.put(key, value);
        trace.event("NOTE", "key", key, "value", value);
    }

    synchronized Map<String, Object> references() {
        return new LinkedHashMap<>(references);
    }

    /** Konfiguracija pokrenutih čvorova (za izveštaj o neuspehu i ponavljanje). */
    synchronized List<Map<String, Object>> nodeConfigs() {
        List<Map<String, Object>> copy = new ArrayList<>();
        for (Map<String, Object> m : nodeConfigs) {
            copy.add(new LinkedHashMap<>(m));
        }
        return copy;
    }

    public void expect(boolean condition, String message) {
        if (!condition) {
            throw new ScenarioFailure(message);
        }
    }

    // ---------------- resursi ----------------

    /** Novi prazan direktorijum sa generisanim identifikatorom ovog pokretanja; evidentira se za čišćenje. */
    public synchronized Path isolatedDir(String label) throws IOException {
        Files.createDirectories(workRoot);
        Path dir = Files.createTempDirectory(workRoot, dirPrefix() + safe(caseId) + "-" + safe(label) + "-");
        dirs.add(dir);
        return dir;
    }

    String dirPrefix() {
        return "dlsm-st-" + runId + "-";
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * Pokreće čvor zavisno od načina izvršavanja: CHILD_PROCESS pravi proces dete nad {@code dataDir} (ili novim praznim
     * direktorijumom); COMPOSE_URL vraća klijenta prema zadatim adresama (bez procesa).
     */
    public synchronized TargetNode startNode(NodeOptions options, Path dataDir) throws IOException {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("mode", mode.name());
        cfg.put("memtableMaxBytes", options.memtableMaxBytes());
        cfg.put("compactionThreshold", options.compactionThreshold() == null ? null : Long.valueOf(options.compactionThreshold()));
        cfg.put("bootstrapFailpoints", options.bootstrapFailpointsJson());
        cfg.put("reusedVolume", dataDir != null);
        nodeConfigs.add(cfg);
        if (mode == ExecutionMode.COMPOSE_URL) {
            return new TargetNode(new KvClient(remote, trace), null, null);
        }
        Path dir = dataDir != null ? dataDir : isolatedDir("data").resolve("data");
        Path logDir = dataDir != null ? dataDir.getParent() : dir.getParent();
        ChildNode child = ChildNode.launch(serverClasspath, dir, logDir.resolve("node-" + (children.size() + 1) + ".log"),
                options, trace, "node-" + (children.size() + 1));
        children.add(child);
        return new TargetNode(new KvClient(child.endpoint(), trace), child, dir);
    }

    /** Čeka {@code GET /health/ready == 200} periodičnim ispitivanjem; neuspeh ako dete padne ili istekne rok. */
    public void awaitReady(TargetNode node) throws InterruptedException {
        long start = System.nanoTime();
        long deadline = start + TimeUnit.MILLISECONDS.toNanos(READY_BUDGET_MS);
        while (System.nanoTime() < deadline) {
            if (node.child() != null && !node.child().alive()) {
                throw new ScenarioFailure("node process exited with code " + node.child().exitCodeIfDead()
                        + " before readiness; log tail: " + node.child().logTail(5));
            }
            if (node.client().ready()) {
                trace.event("READY", "afterMs", (System.nanoTime() - start) / 1_000_000L);
                return;
            }
            Thread.sleep(50);
        }
        throw new ScenarioFailure("node was not ready within " + READY_BUDGET_MS / 1000 + " s"
                + (node.child() != null ? "; log tail: " + node.child().logTail(5) : ""));
    }

    /**
     * Čeka da životni ciklus čvora bude jedno od traženih stanja (npr. {@code READY} ili {@code FAILED}); periodično
     * ispituje {@code /health/live} uz ograničen rok. Ako proces dete umre pre toga, neuspeh sa krajem dnevnika.
     */
    public String awaitLifecycle(TargetNode node, Set<String> accepted, long budgetMs) throws Exception {
        return Await.until("lifecycle in " + accepted, budgetMs, () -> {
            if (node.child() != null && !node.child().alive()) {
                throw new ScenarioFailure("node process exited with code " + node.child().exitCodeIfDead()
                        + " while waiting for lifecycle " + accepted + "; log tail: " + node.child().logTail(5));
            }
            String lc = node.client().lifecycle();
            return lc != null && accepted.contains(lc) ? Await.Polled.done(lc) : Await.Polled.pending("lifecycle=" + lc);
        });
    }

    /** SIGKILL procesa deteta (nikad uredno gašenje); samo u CHILD_PROCESS. @return izlazni kod procesa */
    public int kill(TargetNode node) throws InterruptedException {
        if (node.child() == null) {
            throw new ScenarioFailure("this scenario step needs a child process; the URL mode cannot kill the target");
        }
        return node.child().sigkill();
    }

    /**
     * Čeka da se proces zaustavi SAM (CRASH akcija failpoint-a: {@code Runtime.halt}) uz ograničen rok i periodično
     * ispitivanje. Oracle ({@link CrashOracle}) proverava da je proces stao sam, da u dnevniku nema poruke o urednom gašenju
     * ({@code node.stopped}) i da klijent nije dobio odgovor; izlazni kod se samo BELEŽI (specifikacija ga ne propisuje).
     * To je OČEKIVAN kraj procesa ({@code PROCESS/EXITED}), za razliku od {@link #awaitReady} koji pad pre spremnosti
     * prijavljuje kao grešku. Posle ovoga {@link #restart} i {@link #copyVolume} rade bez dodatnog ubijanja.
     *
     * @param attempt pokušaj klijenta čiji zahtev je trebalo da obori proces, ili {@code null} kada nijedan zahtev nije u letu
     *                (npr. pad pri oporavku)
     * @return izlazni kod procesa (samo za izveštaj)
     */
    public int awaitCrash(TargetNode node, long budgetMs, KvClient.Attempt attempt) throws Exception {
        if (node.child() == null) {
            throw new ScenarioFailure("this scenario step needs a child process; the URL mode cannot observe the crash");
        }
        if (node.child().killedByHarness()) {
            throw new ScenarioFailure("the process did not stop on its own: the harness already killed it (SIGKILL); this is not a CRASH");
        }
        Await.until("the node process to stop by itself (CRASH failpoint)", budgetMs,
                () -> node.child().alive() ? Await.Polled.pending("the process is still running") : Await.Polled.done(Boolean.TRUE));
        int code = node.child().recordExit();
        String log;
        try {
            log = Files.readString(node.child().logFile(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ScenarioFailure("the process log is unreadable, so an orderly shutdown cannot be excluded: " + e.getMessage());
        }
        boolean responded = attempt != null && attempt.response() != null;
        try {
            CrashOracle.verify(new CrashOracle.Observation(!node.child().killedByHarness(), code, log, responded));
        } catch (ScenarioFailure f) {
            throw new ScenarioFailure(f.getMessage() + "; log tail: " + node.child().logTail(5));
        }
        trace.event("CRASH_OBSERVED", "exitCode", (long) code, "noClientResponse", !responded);
        return code;
    }

    public int awaitCrash(TargetNode node, long budgetMs) throws Exception {
        return awaitCrash(node, budgetMs, null);
    }

    /**
     * Restart: UVEK nov proces nad ISTIM volumenom. Ako stari proces još radi, prvo se ubija (SIGKILL). Pre ovoga
     * pozivalac može da zatraži kopiju volumena dok je proces zaustavljen ({@link #copyVolume}).
     */
    public TargetNode restart(TargetNode old, NodeOptions options) throws Exception {
        kill(old);
        trace.event("RESTART", "dataDir", "<volume>");
        return startNode(options, old.dataDir());
    }

    /**
     * Kopija volumena ZAUSTAVLJENOG procesa u novi izolovani direktorijum (za Inspect i podslučajeve koji menjaju fajlove).
     * Odbija ako proces još radi (CP1 29: kloniranje volumena samo dok ga nijedan proces ne drži).
     * @return koren kopiranog volumena (sadrži {@code lsm/})
     */
    public Path copyVolume(TargetNode stopped, String label) throws IOException {
        if (stopped.child() == null || stopped.dataDir() == null) {
            throw new ScenarioFailure("volumes can only be copied in the child-process mode");
        }
        if (stopped.child().alive()) {
            throw new ScenarioFailure("the node process still runs; stop it before copying its volume");
        }
        Path target = isolatedDir(label).resolve("data");
        copyTree(stopped.dataDir(), target);
        trace.event("VOLUME_COPY", "label", label);
        return target;
    }

    /** Menja tačno jedan bajt fajla ZAUSTAVLJENOG čvora i beleži dokaz (fajl, offset, stari/novi bajt, dužina). */
    public FileMutator.Change mutateFile(TargetNode stopped, Path file, long offset, int newByte) throws IOException {
        if (stopped.child() == null) {
            throw new ScenarioFailure("file changes need a child process that this scenario stopped (the URL mode has none)");
        }
        if (stopped.child().alive()) {
            throw new ScenarioFailure("the node process still runs; stop it before changing its files");
        }
        return FileMutator.setByte(file, offset, newByte, trace);
    }

    /** Pomoćnik za failpoint-e ovog čvora; čišćenje konteksta uklanja sva njegova pravila. */
    public synchronized FailpointClient failpoints(TargetNode node) {
        FailpointClient fc = new FailpointClient(node.client(), trace);
        failpointClients.add(fc);
        return fc;
    }

    public InspectTool inspect() {
        return new InspectTool(trace);
    }

    /** Pokreće nit sa ulogom (konkurentni klijenti); ograničeno čekanje preko {@link ScenarioTask#await}. */
    public synchronized <T> ScenarioTask<T> spawn(String role, Callable<T> body) {
        ScenarioTask<T> t = new ScenarioTask<>(role, trace, body).start();
        tasks.add(t);
        return t;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        Files.walkFileTree(from, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(dir).toString()));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, to.resolve(from.relativize(file).toString()));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** Putanje dnevnika procesa dece (za artefakte izveštaja). */
    synchronized List<Path> childLogs() {
        List<Path> logs = new ArrayList<>();
        for (ChildNode c : children) {
            if (Files.isRegularFile(c.logFile())) {
                logs.add(c.logFile());
            }
        }
        return logs;
    }

    /**
     * Idempotentno čišćenje: ubija procese-decu pa briše samo direktorijume koje je ovaj kontekst napravio i čije ime
     * počinje identifikatorom pokretanja. Poziva se posle uspeha i posle neuspeha.
     */
    public synchronized void cleanup() {
        for (FailpointClient f : failpointClients) {
            f.cleanupQuietly();         // oslobađa pauze i uklanja pravila (ograničeno; greške se gutaju)
        }
        for (ScenarioTask<?> t : tasks) {
            t.interrupt();
        }
        for (ChildNode c : children) {
            c.closeQuietly();
        }
        for (Path d : dirs) {
            if (d.getFileName().toString().startsWith(dirPrefix()) && Files.exists(d, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                deleteTree(d);
            }
        }
        dirs.clear();
        children.clear();
        failpointClients.clear();
        tasks.clear();
        cleaned = true;
    }

    boolean cleaned() {
        return cleaned;
    }

    private static void deleteTree(Path root) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);   // simbolička veza se briše sama, nikad cilj
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // čišćenje je najbolji pokušaj; ostatak je ograničen na direktorijum sa identifikatorom ovog pokretanja
        }
    }
}
