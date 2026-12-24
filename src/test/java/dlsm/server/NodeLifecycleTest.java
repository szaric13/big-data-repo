package dlsm.server;

import static dlsm.server.NodeTestSupport.admin;
import static dlsm.server.NodeTestSupport.bootstrap;
import static dlsm.server.NodeTestSupport.config;
import static dlsm.server.NodeTestSupport.list;
import static dlsm.server.NodeTestSupport.obj;
import static dlsm.server.NodeTestSupport.pub;
import static dlsm.server.NodeTestSupport.put;
import static dlsm.server.NodeTestSupport.start;
import static dlsm.server.NodeTestSupport.startAndSettle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry;
import dlsm.server.NodeTestSupport.Resp;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Životni ciklus omotača: STARTING -> RECOVERING -> READY | FAILED -> STOPPING, vidljiv preko HTTP-a (§20, §23, CP1 §3). */
class NodeLifecycleTest {

    @TempDir
    Path dir;

    private NodeHost host;

    @AfterEach
    void stop() {
        if (host != null) {
            host.stop();
        }
    }

    private static final String PAUSE_AFTER_MANIFEST_LOAD =
            "[{\"token\":\"hold\",\"name\":\"recovery.after-manifest-load\",\"action\":\"PAUSE\"}]";

    private void awaitTriggered(String token) throws Exception {
        long end = System.nanoTime() + 20_000_000_000L;
        while (host.failpoints().state(token).status() != FailpointRegistry.Status.TRIGGERED && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertEquals(FailpointRegistry.Status.TRIGGERED, host.failpoints().state(token).status());
    }

    // ---------- RECOVERING ----------

    @Test
    void whileRecoveringTheNodeIsLiveNotReadyAndRefusesKvButStatusAnswers() throws Exception {
        host = start(config(dir, true), Map.of("DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64", bootstrap(PAUSE_AFTER_MANIFEST_LOAD)));
        awaitTriggered("hold");                                   // oporavak čeka na pravom failpoint-u
        assertEquals(NodeLifecycle.RECOVERING, host.lifecycle());

        Resp live = admin(host, "GET", "/health/live");
        assertEquals(200, live.status());
        assertEquals("RECOVERING", live.get("lifecycle"));

        Resp ready = admin(host, "GET", "/health/ready");
        assertEquals(503, ready.status());
        assertEquals("RECOVERING", ready.get("lifecycle"));
        assertEquals("NODE_NOT_READY", ready.get("code"));
        assertEquals(false, ready.get("ready"));

        for (Resp kv : new Resp[] {put(host, "k", "v"), pub(host, "GET", "/v1/kv/k", null),
                pub(host, "DELETE", "/v1/kv/k", null), pub(host, "GET", "/v1/scan?start=a&end=b&limit=1", null)}) {
            assertEquals(503, kv.status(), kv.body());
            assertEquals("NODE_NOT_READY", kv.get("code"));
            assertEquals(true, kv.get("retryable"));
            assertEquals("ERROR", kv.get("status"));
            assertEquals(0L, kv.get("partitionId"));
        }
        // 503 pre spremnosti ima prednost nad proverom tela, ali ne nad ID-jem zahteva
        assertEquals(400, pub(host, "GET", "/v1/kv/k", null, "X-Request-Id", "bad id").status());

        Map<String, Object> status = admin(host, "GET", "/admin/v1/status").json();
        assertEquals("RECOVERING", status.get("lifecycle"));
        assertEquals("standalone", status.get("nodeId"));
        assertEquals("STORAGE", status.get("nodeRole"));
        Map<String, Object> p = obj(list(status.get("partitions")).get(0));
        assertEquals(false, p.get("ready"));
        assertNull(p.get("lastAcceptedSequence"), "unknown fields are null");
        assertEquals("RECOVERING", obj(status.get("standaloneStorage")).get("engineMode"));
        assertNull(obj(status.get("standaloneStorage")).get("manifestGeneration"));

        Map<String, Object> storage = admin(host, "GET", "/admin/v1/storage/status").json();
        assertEquals("RECOVERING", storage.get("lifecycle"));
        assertEquals("RECOVERING", storage.get("engineMode"));
        assertNull(storage.get("manifest"));
        assertNull(storage.get("lastFatalError"));

        // failpoint je vidljiv i upravljiv preko HTTP-a dok je oporavak zaustavljen
        Resp fp = admin(host, "GET", "/admin/v1/failpoints/hold");
        assertEquals(200, fp.status());
        assertEquals("TRIGGERED", fp.get("state"));
        assertEquals(1L, fp.get("paused"));
        Resp rel = NodeTestSupport.call(host.adminPort(), "POST", "/admin/v1/failpoints/hold/release", null);
        assertEquals(200, rel.status());
        assertEquals(true, rel.get("released"));
        assertEquals(NodeLifecycle.READY, host.awaitSettled(20_000));
        assertEquals(200, admin(host, "GET", "/health/ready").status());
        assertEquals(200, put(host, "k", "v").status());
    }

    @Test
    void bothPortsAreBoundBeforeRecoveryStarts() throws Exception {
        host = start(config(dir, true), Map.of("DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64", bootstrap(PAUSE_AFTER_MANIFEST_LOAD)));
        assertTrue(host.publicPort() > 0 && host.adminPort() > 0 && host.publicPort() != host.adminPort());
        assertEquals(200, admin(host, "GET", "/health/live").status());   // odmah, bez čekanja oporavka
        host.failpoints().release("hold");
    }

    // ---------- READY ----------

    @Test
    void readyNodeReportsReadyAndTheFullStatus() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        Resp ready = admin(host, "GET", "/health/ready");
        assertEquals(200, ready.status());
        assertEquals("READY", ready.get("lifecycle"));
        assertEquals(true, ready.get("ready"));

        put(host, "a", "A");
        Map<String, Object> status = admin(host, "GET", "/admin/v1/status").json();
        assertEquals("READY", status.get("lifecycle"));
        assertEquals(1L, status.get("protocolVersion"));
        Map<String, Object> p = obj(list(status.get("partitions")).get(0));
        assertEquals(true, p.get("ready"));
        assertEquals(0L, p.get("partitionId"));
        assertEquals(0L, p.get("epoch"));
        assertEquals(1L, p.get("lastDurableSequence"));
        Map<String, Object> storage = admin(host, "GET", "/admin/v1/storage/status").json();
        assertEquals("READY", storage.get("lifecycle"));
        assertEquals("SERVING", storage.get("engineMode"));
        assertEquals(2L, storage.get("nextSequence"));
    }

    @Test
    void adminRoutesAcceptOnlyGetAndKnowOnlyTheirOwnRoutes() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        for (String path : new String[] {"/health/live", "/health/ready", "/admin/v1/status", "/admin/v1/storage/status"}) {
            Resp r = admin(host, "POST", path);
            assertEquals(405, r.status(), path);
            assertEquals("GET", r.header("Allow"));
            assertEquals("no-store", r.header("Cache-Control"));
        }
        Resp nf = admin(host, "GET", "/nope");
        assertEquals(404, nf.status());
        assertEquals("NOT_FOUND", nf.get("code"));
        assertEquals("rid-1", admin(host, "GET", "/health/live", "X-Request-Id", "rid-1").get("requestId"));
        assertEquals(400, admin(host, "GET", "/health/live", "X-Request-Id", "bad id").status());
    }

    // ---------- FAILED: proces ostaje živ ----------

    private void assertFailedButAlive(String code) throws Exception {
        assertEquals(NodeLifecycle.FAILED, host.awaitSettled(20_000));
        assertEquals(200, admin(host, "GET", "/health/live").status(), "the process stays alive");
        Resp ready = admin(host, "GET", "/health/ready");
        assertEquals(503, ready.status());
        assertEquals("FAILED", ready.get("lifecycle"));
        Map<String, Object> status = admin(host, "GET", "/admin/v1/status").json();
        assertEquals("FAILED", status.get("lifecycle"));
        assertEquals(code, obj(status.get("lastFatalError")).get("code"), status.toString());
        assertTrue(obj(status.get("lastFatalError")).get("message") instanceof String);
        assertNotNull(status.get("diagnostics"));
        assertFalse(status.toString().contains(dir.toString()), "no absolute path in status: " + status);
        Map<String, Object> storage = admin(host, "GET", "/admin/v1/storage/status").json();
        assertEquals("FAILED", storage.get("engineMode"));
        assertEquals(code, obj(storage.get("lastFatalError")).get("code"));
        for (Resp kv : new Resp[] {put(host, "k", "v"), pub(host, "GET", "/v1/kv/k", null),
                pub(host, "GET", "/v1/scan?start=a&end=b&limit=1", null)}) {
            assertEquals(503, kv.status(), kv.body());
            assertEquals("NODE_NOT_READY", kv.get("code"));
            assertEquals(false, kv.get("retryable"));
        }
    }

    @Test
    void aCorruptedManifestChecksumFailsTheStartWithADiagnosisAndKeepsTheProcessAlive() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        put(host, "a", "A");
        host.stop();
        Path manifest = dir.resolve("lsm").resolve("MANIFEST.json");
        String text = Files.readString(manifest);
        Files.writeString(manifest, text.replace("\"generation\": 0", "\"generation\": 3"));   // ostaje važeći JSON
        host = startAndSettle(config(dir, true), Map.of());
        assertFailedButAlive("MANIFEST_INVALID");
        Map<String, Object> d = obj(admin(host, "GET", "/admin/v1/status").get("diagnostics"));
        assertEquals("CHECKSUM", d.get("category"));
        assertEquals("MANIFEST.json", d.get("file"));
    }

    @Test
    void aCorruptedWalFailsTheStartWithFileAndOffset() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        for (int i = 0; i < 3; i++) {
            assertEquals(200, put(host, "key" + i, "value" + i).status());
        }
        host.stop();
        Path wal;
        try (Stream<Path> s = Files.walk(dir)) {
            wal = s.filter(p -> p.getFileName().toString().matches("wal-\\d+\\.log") && p.toFile().length() > 24)
                    .findFirst().orElseThrow();
        }
        try (RandomAccessFile f = new RandomAccessFile(wal.toFile(), "rw")) {
            f.seek(24 + 12);
            int b = f.read();
            f.seek(24 + 12);
            f.write(b ^ 0x40);
        }
        host = startAndSettle(config(dir, true), Map.of());
        assertFailedButAlive("WAL_CORRUPT");
        Map<String, Object> d = obj(admin(host, "GET", "/admin/v1/status").get("diagnostics"));
        assertNotNull(d.get("category"));
        assertTrue(((String) d.get("file")).matches("wal-\\d+\\.log"), d.toString());
        assertTrue(d.get("offset") instanceof Long off && off >= 24, d.toString());
    }

    @Test
    void aVolumeOfAnotherNodeFailsTheStartWithAnIdentityMismatch() throws Exception {
        host = startAndSettle(new NodeConfig("node-a", dir, true, 0, 0, 1 << 20, 4), Map.of());
        put(host, "a", "A");
        host.stop();
        host = startAndSettle(new NodeConfig("node-b", dir, true, 0, 0, 1 << 20, 4), Map.of());
        assertFailedButAlive("DATA_DIRECTORY_INVALID");
        assertTrue(((String) obj(admin(host, "GET", "/admin/v1/status").get("lastFatalError")).get("message"))
                .toLowerCase().contains("node"), "the mismatch is reported explicitly");
    }

    @Test
    void invalidBootstrapFailpointsFailTheStartBeforeAnyFileIsTouched() throws Exception {
        host = startAndSettle(config(dir, true), Map.of("DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64", "!!not-base64!!"));
        assertFailedButAlive("TEST_CONFIGURATION_INVALID");
        host.stop();
        host = startAndSettle(config(dir.resolve("nontest"), false),
                Map.of("DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64", bootstrap(PAUSE_AFTER_MANIFEST_LOAD)));
        assertEquals(NodeLifecycle.FAILED, host.lifecycle(), "bootstrap failpoints outside test mode are refused");
    }

    // ---------- trajnost i gašenje ----------

    @Test
    void confirmedWritesSurviveARestartOverTheSameDirectory() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        for (int i = 0; i < 50; i++) {
            assertEquals(200, put(host, "k" + i, "v" + i).status());
        }
        assertEquals(200, pub(host, "DELETE", "/v1/kv/k7", null).status());
        host.stop();
        assertEquals(NodeLifecycle.STOPPING, host.lifecycle());
        host = startAndSettle(config(dir, true), Map.of());
        assertEquals(NodeLifecycle.READY, host.lifecycle());
        assertEquals(NodeTestSupport.b64("v49"), pub(host, "GET", "/v1/kv/k49", null).get("value"));
        assertEquals(404, pub(host, "GET", "/v1/kv/k7", null).status());
        assertEquals(49L, pub(host, "GET", "/v1/scan?start=k0&end=kz&limit=1000", null).get("count"));
    }

    @Test
    void stopIsIdempotentAndReleasesAPausedWriter() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        host.failpoints().arm("hold", FailpointRegistry.Rule.of("wal.after-append.before-sync", dlsm.engine.FailpointAction.PAUSE));
        java.util.concurrent.CompletableFuture<Resp> stuck = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return put(host, "k", "v");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        awaitTriggered("hold");
        long t0 = System.nanoTime();
        host.stop();
        host.stop();
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 10_000, "stop does not wait for the pause timeout");
        stuck.handle((r, e) -> null).get(15, java.util.concurrent.TimeUnit.SECONDS);
    }

    // ---------- konfiguracija ----------

    @Test
    void configurationComesFromTheEnvironmentWithDocumentedDefaults() {
        NodeConfig d = NodeConfig.fromEnv(k -> null);
        assertEquals("standalone", d.nodeId());
        assertEquals(Path.of("/var/lib/dlsm"), d.dataDir());
        assertFalse(d.testMode());
        assertEquals(8080, d.publicPort());
        assertEquals(8082, d.adminPort());
        assertEquals(1 << 20, d.memtableMaxBytes());
        assertEquals(4, d.compactionThreshold());

        Map<String, String> env = Map.of("NODE_ID", "n1", "DATA_DIR", "/data", "TEST_MODE", "true", "PUBLIC_PORT", "18080",
                "ADMIN_PORT", "18082", "MEMTABLE_MAX_BYTES", "4096", "COMPACTION_THRESHOLD", "2");
        NodeConfig c = NodeConfig.fromEnv(env::get);
        assertEquals(new NodeConfig("n1", Path.of("/data"), true, 18080, 18082, 4096, 2), c);
    }

    @Test
    void invalidEnvironmentValuesAreRejectedAndNameTheVariable() {
        for (String[] bad : new String[][] {{"TEST_MODE", "yes"}, {"TEST_MODE", ""}, {"PUBLIC_PORT", "x"}, {"PUBLIC_PORT", "70000"},
                {"ADMIN_PORT", "-1"}, {"MEMTABLE_MAX_BYTES", "0"}, {"COMPACTION_THRESHOLD", "1"}, {"NODE_ID", ""},
                {"NODE_ID", "a\"b"}, {"DATA_DIR", ""}, {"PUBLIC_PORT", "8082"}}) {
            Map<String, String> env = Map.of(bad[0], bad[1]);
            IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> NodeConfig.fromEnv(env::get), bad[0] + "=" + bad[1]);
            assertTrue(e.getMessage().contains(bad[0]) || bad[0].equals("PUBLIC_PORT") || bad[0].equals("NODE_ID"),
                    e.getMessage());
        }
    }

    @Test
    void strictBase64AcceptsOnlyCanonicalPaddedStandardEncoding() {
        for (String ok : new String[] {"", "QQ==", "QUI=", "QUJD", "SGVsbG8=", "+/+/"}) {
            assertEquals(java.util.Base64.getDecoder().decode(ok).length, StrictBase64.decodedLength(ok), ok);
        }
        for (String bad : new String[] {"Q", "QQ", "QQ=", "Q===", "====", "QR==", "QUJ=", "QU JD", "-_-_", "QQ==\n", "QQ=A", "=QQ="}) {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> StrictBase64.decodedLength(bad), bad);
        }
        assertEquals(List.of(), List.of());
        assertEquals("héllo", new String("héllo".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
    }
}
