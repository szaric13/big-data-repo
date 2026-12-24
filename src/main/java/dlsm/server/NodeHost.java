package dlsm.server;

import com.sun.net.httpserver.HttpServer;
import dlsm.engine.Engine;
import dlsm.engine.EngineState;
import dlsm.engine.FailpointRegistry;
import dlsm.engine.JsonWriter;
import dlsm.engine.NodeStatus;
import dlsm.engine.StartupResult;
import dlsm.engine.StorageStatus;
import dlsm.engine.StructuredLog;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Omotač čvora (Project_Info 20, 23; CP1 3): redosled pokretanja i VIDLJIV životni ciklus.
 *
 * <ol>
 *   <li>konfiguracija je već učitana ({@link NodeConfig});</li>
 *   <li>admin (8082) i javni (8080) server se pokreću ODMAH, svaki na sopstvenom izvršavaču virtuelnih niti;</li>
 *   <li>tek tada oporavak na pozadinskoj niti ({@link Engine#openOrFailed}); bootstrap failpoint-i se naoružavaju u
 *       registar koji omotač pravi PRE oporavka, pa admin API dosegne registar dok oporavak još traje.</li>
 * </ol>
 *
 * Neuspeh oporavka (oštećenje, pogrešan identitet volumena, neispravna test konfiguracija) NE obara proces: čvor
 * ostaje živ u {@code FAILED} sa dijagnostikom, a javni KV saobraćaj dobija 503.
 */
public final class NodeHost implements AutoCloseable {

    /** Opis neuspelog pokretanja za {@code /admin/v1/status}; poruke su očišćene od apsolutnih putanja. */
    private record Failure(String code, String message, String category, String file, Long offset, String cause,
                           Map<String, Object> nodeStatus) {
    }

    private static final Pattern ABSOLUTE_PATH = Pattern.compile("(?<![\\w.~/-])(?:/[\\w.~@+-]+)+/?|[A-Za-z]:\\\\[^\\s'\"]*");

    private final NodeConfig config;
    private final Function<String, String> env;
    private final FailpointRegistry failpoints;
    private final Object stateLock = new Object();
    private final CountDownLatch stopped = new CountDownLatch(1);

    private volatile NodeLifecycle lifecycle = NodeLifecycle.STARTING;
    private volatile Engine engine;
    private volatile Failure failure;
    private volatile HttpServer publicServer;
    private volatile HttpServer adminServer;
    private ExecutorService publicExecutor;
    private ExecutorService adminExecutor;
    private Thread recoveryThread;

    public NodeHost(NodeConfig config, Function<String, String> env) {
        this.config = config;
        this.env = env;
        this.failpoints = config.testMode() ? FailpointRegistry.enabled() : FailpointRegistry.DISABLED;
        StructuredLog.defaultNodeId(config.nodeId());
    }

    private void log(System.Logger.Level level, String event, Object... kv) {
        Object[] all = new Object[kv.length + 2];
        all[0] = "nodeId";
        all[1] = config.nodeId();
        System.arraycopy(kv, 0, all, 2, kv.length);
        StructuredLog.emit(level, event, all);
    }

    // ---------------- životni ciklus ----------------

    /** Pokreće oba servera pa oporavak; vraća se čim su portovi vezani (oporavak teče u pozadini). */
    public synchronized void start() throws IOException {
        if (lifecycle != NodeLifecycle.STARTING || publicServer != null) {
            throw new IllegalStateException("the node was already started");
        }
        publicExecutor = Executors.newVirtualThreadPerTaskExecutor();
        adminExecutor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            adminServer = HttpServer.create(new InetSocketAddress(config.adminPort()), 256);
            adminServer.createContext("/", new AdminApi(this, adminExecutor));
            adminServer.setExecutor(adminExecutor);
            publicServer = HttpServer.create(new InetSocketAddress(config.publicPort()), 256);
            publicServer.createContext("/", new PublicApi(this, publicExecutor));
            publicServer.setExecutor(publicExecutor);
            adminServer.start();
            publicServer.start();
        } catch (IOException | RuntimeException e) {
            shutdownServers(0);
            throw e;
        }
        log(System.Logger.Level.INFO, "node.started", "lifecycle", lifecycle.name(), "publicPort", (long) publicPort(),
                "adminPort", (long) adminPort(), "testMode", config.testMode());
        transition(NodeLifecycle.RECOVERING);
        recoveryThread = new Thread(this::recover, "dlsm-recovery");
        recoveryThread.start();
    }

    private void recover() {
        StartupResult result = null;
        Failure unexpected = null;
        try {
            result = Engine.openOrFailed(config.toEngineConfig(), env, failpoints);
        } catch (Throwable t) {   // Error van openOrFailed-ovog hvatanja: proces ostaje živ u FAILED
            unexpected = new Failure("STARTUP_INTERNAL_ERROR", clean(t.getClass().getSimpleName() + ": " + t.getMessage()),
                    null, null, null, t.getClass().getSimpleName(), unknownStatus(NodeLifecycle.FAILED));
        }
        synchronized (stateLock) {
            if (lifecycle == NodeLifecycle.STOPPING) {
                if (result != null && result.ready()) {
                    closeQuietly(result.engine());
                }
                return;
            }
            if (result != null && result.ready()) {
                engine = result.engine();
                transition(NodeLifecycle.READY);
            } else {
                failure = unexpected != null ? unexpected : failureOf(result);
                log(System.Logger.Level.ERROR, "node.failed", "errorCode", failure.code(), "corruptionCategory",
                        failure.category(), "file", failure.file(), "offset", failure.offset());
                transition(NodeLifecycle.FAILED);
            }
        }
    }

    private Failure failureOf(StartupResult r) {
        StartupResult.Diagnostics d = r.diagnostics();
        return new Failure(r.lastFatalError().code(), clean(r.lastFatalError().message()), d.category(),
                d.file() == null ? null : clean(d.file()), d.offset() < 0 ? null : d.offset(), d.cause(),
                new LinkedHashMap<>(r.nodeStatus().toMap()));
    }

    private void transition(NodeLifecycle next) {
        synchronized (stateLock) {
            if (lifecycle != NodeLifecycle.STOPPING) {
                NodeLifecycle from = lifecycle;
                lifecycle = next;
                log(System.Logger.Level.INFO, "node.lifecycle", "from", from.name(), "to", next.name(), "lifecycle", next.name());
            }
        }
    }

    /** Uredno gašenje (SIGTERM): STOPPING, pauze se oslobađaju, serveri i engine se zatvaraju. Idempotentno. */
    public void stop() {
        synchronized (stateLock) {
            if (lifecycle == NodeLifecycle.STOPPING) {
                stopped.countDown();
                return;
            }
            NodeLifecycle from = lifecycle;
            lifecycle = NodeLifecycle.STOPPING;
            log(System.Logger.Level.INFO, "node.lifecycle", "from", from.name(), "to", "STOPPING", "lifecycle", "STOPPING");
        }
        if (failpoints.isEnabled()) {
            failpoints.clearAll();   // pisac zaglavljen na PAUSE ne sme da blokira zatvaranje
        }
        HttpServer pub = publicServer;
        if (pub != null) {
            pub.stop(1);
        }
        if (publicExecutor != null) {
            publicExecutor.shutdownNow();
        }
        Thread t = recoveryThread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        Engine e;
        synchronized (stateLock) {
            e = engine;
            engine = null;
        }
        closeQuietly(e);
        HttpServer admin = adminServer;
        if (admin != null) {
            admin.stop(0);
        }
        if (adminExecutor != null) {
            adminExecutor.shutdownNow();
        }
        log(System.Logger.Level.INFO, "node.stopped", "lifecycle", "STOPPING");
        stopped.countDown();
    }

    @Override
    public void close() {
        stop();
    }

    private void shutdownServers(int delaySeconds) {
        if (publicServer != null) {
            publicServer.stop(delaySeconds);
        }
        if (adminServer != null) {
            adminServer.stop(delaySeconds);
        }
        publicExecutor.shutdownNow();
        adminExecutor.shutdownNow();
    }

    private static void closeQuietly(Engine e) {
        if (e != null) {
            try {
                e.close();
            } catch (RuntimeException ignored) {
                // gašenje ne sme da padne: trajnost se ne oslanja na uredno zatvaranje
            }
        }
    }

    /** Blokira dok se čvor ne ugasi (za {@link Main}). */
    public void awaitStopped() throws InterruptedException {
        stopped.await();
    }

    // ---------------- stanje za handler-e ----------------

    public NodeLifecycle lifecycle() {
        NodeLifecycle l = lifecycle;
        Engine e = engine;
        if (l == NodeLifecycle.READY && e != null && e.nodeStatus().lifecycle() == EngineState.Lifecycle.FAILED) {
            return NodeLifecycle.FAILED;   // engine je posle spremnosti postao FAILED (npr. neizvestan WAL završetak)
        }
        return l;
    }

    /** Engine ako je čvor READY; inače {@code 503 NODE_NOT_READY} (STARTING, RECOVERING, FAILED, STOPPING). */
    Engine readyEngine() {
        NodeLifecycle l = lifecycle();
        Engine e = engine;
        if (l != NodeLifecycle.READY || e == null) {
            throw ApiError.notReady(l);
        }
        return e;
    }

    public int publicPort() {
        return publicServer.getAddress().getPort();
    }

    public int adminPort() {
        return adminServer.getAddress().getPort();
    }

    public FailpointRegistry failpoints() {
        return failpoints;
    }

    public NodeConfig config() {
        return config;
    }

    /** Blokira do {@code READY} ili {@code FAILED} (ili isteka); vraća stanje koje je zatečeno. */
    public NodeLifecycle awaitSettled(long timeoutMs) throws InterruptedException {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() - end < 0) {
            NodeLifecycle l = lifecycle();
            if (l == NodeLifecycle.READY || l == NodeLifecycle.FAILED || l == NodeLifecycle.STOPPING) {
                return l;
            }
            Thread.sleep(5);
        }
        return lifecycle();
    }

    // ---------------- status (bez engine brava) ----------------

    /** {@code GET /admin/v1/status}: zajednički status; nepoznata polja su {@code null} dok traje oporavak/neuspeh. */
    String statusJson() {
        NodeLifecycle l = lifecycle();
        Engine e = engine;
        Map<String, Object> root;
        if (e != null && l != NodeLifecycle.STARTING && l != NodeLifecycle.RECOVERING) {
            NodeStatus ns = e.nodeStatus();
            root = new LinkedHashMap<>(ns.toMap());
            root.put("lifecycle", l.name());
            StorageStatus.FatalError fatal = e.storageStatus().lastFatalError();
            if (fatal != null) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("code", fatal.code());
                f.put("message", clean(fatal.message()));
                root.put("lastFatalError", f);
            }
            return JsonWriter.write(root);
        }
        Failure f = failure;
        if (f != null) {
            root = new LinkedHashMap<>(f.nodeStatus());
            root.put("lifecycle", l.name());
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", f.code());
            err.put("message", f.message());
            root.put("lastFatalError", err);
            Map<String, Object> diag = new LinkedHashMap<>();
            diag.put("category", f.category());
            diag.put("file", f.file());
            diag.put("offset", f.offset());
            diag.put("cause", f.cause());
            root.put("diagnostics", diag);
            return JsonWriter.write(root);
        }
        return JsonWriter.write(unknownStatus(l));
    }

    /** {@code GET /admin/v1/storage/status}: snimak skladišta; pre spremnosti ono što je poznato, ostalo {@code null}. */
    String storageStatusJson() {
        NodeLifecycle l = lifecycle();
        Engine e = engine;
        if (e != null && l != NodeLifecycle.STARTING && l != NodeLifecycle.RECOVERING) {
            return e.storageStatus().toJson();
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocolVersion", (long) StorageStatus.PROTOCOL_VERSION);
        root.put("nodeId", config.nodeId());
        root.put("lifecycle", l.name());
        root.put("engineMode", l == NodeLifecycle.FAILED ? EngineState.FAILED.name() : l == NodeLifecycle.STOPPING
                ? null : EngineState.RECOVERING.name());
        root.put("writeBackpressure", null);
        root.put("backpressuredWriters", null);
        Failure f = failure;
        if (f == null) {
            root.put("lastFatalError", null);
        } else {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("code", f.code());
            err.put("message", f.message());
            root.put("lastFatalError", err);
        }
        for (String unknown : new String[] {"nextSequence", "activeMemtable", "immutableMemtable", "walSegments",
                "manifest", "sstables", "maintenance", "stats"}) {
            root.put(unknown, null);
        }
        return JsonWriter.write(root);
    }

    private Map<String, Object> unknownStatus(NodeLifecycle l) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("protocolVersion", (long) StorageStatus.PROTOCOL_VERSION);
        root.put("nodeId", config.nodeId());
        root.put("nodeRole", "STORAGE");
        root.put("lifecycle", l.name());
        root.put("metadataRevision", 0L);
        root.put("metadataLeaderId", null);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("partitionId", 0L);
        p.put("role", "PRIMARY");
        p.put("epoch", 0L);
        p.put("ready", false);
        p.put("lastAcceptedSequence", null);
        p.put("lastDurableSequence", null);
        root.put("partitions", new ArrayList<Object>(List.of(p)));
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("engineMode", l == NodeLifecycle.FAILED ? "FAILED" : "RECOVERING");
        for (String unknown : new String[] {"manifestGeneration", "flushedThroughSequence", "activeWalSegmentId",
                "sstableCount", "writeBackpressure"}) {
            s.put(unknown, null);
        }
        root.put("standaloneStorage", s);
        return root;
    }

    /** Uklanja apsolutne putanje domaćina iz poruke (17.4); sâm DATA_DIR postaje {@code <DATA_DIR>}. */
    String clean(String message) {
        if (message == null) {
            return null;
        }
        String out = message;
        String dir = config.dataDir().toAbsolutePath().normalize().toString();
        if (!dir.isEmpty()) {
            out = out.replace(dir, "<DATA_DIR>");
        }
        String given = config.dataDir().toString();
        if (!given.isEmpty() && !given.equals(dir)) {
            out = out.replace(given, "<DATA_DIR>");
        }
        return ABSOLUTE_PATH.matcher(out).replaceAll("<path>");
    }
}
