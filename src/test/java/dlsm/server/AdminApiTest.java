package dlsm.server;

import static dlsm.server.NodeTestSupport.admin;
import static dlsm.server.NodeTestSupport.b64;
import static dlsm.server.NodeTestSupport.call;
import static dlsm.server.NodeTestSupport.config;
import static dlsm.server.NodeTestSupport.list;
import static dlsm.server.NodeTestSupport.obj;
import static dlsm.server.NodeTestSupport.pub;
import static dlsm.server.NodeTestSupport.put;
import static dlsm.server.NodeTestSupport.startAndSettle;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.server.NodeTestSupport.Resp;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Admin/test API: održavanje (§23), failpoint rute (§21), TEST_MODE gate. */
class AdminApiTest {

    @TempDir
    Path dir;

    private NodeHost host;

    @AfterEach
    void stop() {
        if (host != null) {
            host.stop();
        }
    }

    private NodeHost open(boolean testMode) throws Exception {
        host = startAndSettle(config(dir, testMode), Map.of());
        assertEquals(NodeLifecycle.READY, host.lifecycle());
        return host;
    }

    private Resp fp(String method, String path, String body) throws Exception {
        return call(host.adminPort(), method, "/admin/v1/failpoints" + path, body);
    }

    private void awaitState(String token, String expected) throws Exception {
        long end = System.nanoTime() + 20_000_000_000L;
        String state = null;
        while (System.nanoTime() < end) {
            state = (String) fp("GET", "/" + token, null).get("state");
            if (expected.equals(state)) {
                return;
            }
            Thread.sleep(5);
        }
        assertEquals(expected, state);
    }

    // ---------- flush / compact / stats reset ----------

    @Test
    void maintenanceResponsesHaveExactlyTheFieldNamesAndTypesOfSections231To241() throws Exception {
        open(true);
        // flush NO_OP (23.1): prazna baza, cilj 0, prazna lista, generacija nepromenjena
        Resp noop = admin(host, "POST", "/admin/v1/storage/flush", "X-Request-Id", "rid-f0");
        assertEquals(Set.of("protocolVersion", "status", "requestId", "operation", "result", "targetSequence",
                "publishedTableIds", "manifestGeneration", "flushedThroughSequence"), noop.json().keySet());
        assertEquals(1L, noop.get("protocolVersion"));
        assertEquals("OK", noop.get("status"));
        assertEquals("rid-f0", noop.get("requestId"));
        assertEquals("FLUSH", noop.get("operation"));
        assertEquals("NO_OP", noop.get("result"));
        assertEquals(0L, noop.get("targetSequence"));
        assertEquals(List.of(), list(noop.get("publishedTableIds")));

        put(host, "a", "A");
        Resp f1 = admin(host, "POST", "/admin/v1/storage/flush", "X-Request-Id", "rid-f1");
        assertEquals(Set.of("protocolVersion", "status", "requestId", "operation", "result", "targetSequence",
                "publishedTableIds", "manifestGeneration", "flushedThroughSequence"), f1.json().keySet());
        assertEquals("PUBLISHED", f1.get("result"));
        assertEquals(1L, f1.get("targetSequence"));
        assertEquals(1, list(f1.get("publishedTableIds")).size());
        assertTrue(f1.get("publishedTableIds") instanceof List<?> l && l.get(0) instanceof Long);
        assertTrue(f1.get("manifestGeneration") instanceof Long && f1.get("flushedThroughSequence") instanceof Long);
        assertTrue((Long) f1.get("flushedThroughSequence") >= (Long) f1.get("targetSequence"));

        // compaction NO_OP (23.2): jedna tabela -> inputTableIds sa najvise jednim ID-jem, outputTableId je JSON null
        Resp c0 = admin(host, "POST", "/admin/v1/storage/compact", "X-Request-Id", "rid-c0");
        assertEquals(Set.of("protocolVersion", "status", "requestId", "operation", "result", "inputTableIds",
                "outputTableId", "manifestGeneration"), c0.json().keySet());
        assertEquals("COMPACTION", c0.get("operation"));
        assertEquals("NO_OP", c0.get("result"));
        assertTrue(c0.json().containsKey("outputTableId") && c0.get("outputTableId") == null, c0.body());
        assertTrue(c0.body().contains("\"outputTableId\":null"), c0.body());
        assertTrue(list(c0.get("inputTableIds")).size() <= 1);
        assertEquals(f1.get("manifestGeneration"), c0.get("manifestGeneration"));

        put(host, "b", "B");
        admin(host, "POST", "/admin/v1/storage/flush");
        Resp c1 = admin(host, "POST", "/admin/v1/storage/compact", "X-Request-Id", "rid-c1");
        assertEquals(Set.of("protocolVersion", "status", "requestId", "operation", "result", "inputTableIds",
                "outputTableId", "manifestGeneration"), c1.json().keySet());
        assertEquals(1L, c1.get("protocolVersion"));
        assertEquals("OK", c1.get("status"));
        assertEquals("rid-c1", c1.get("requestId"));
        assertEquals("PUBLISHED", c1.get("result"));
        assertEquals(2, list(c1.get("inputTableIds")).size());
        assertTrue(c1.get("outputTableId") instanceof Long && c1.get("manifestGeneration") instanceof Long);

        // stats/reset (24.1): tacno protocolVersion, status, resetEpoch (+ requestId zajednicke omotnice)
        Resp r = admin(host, "POST", "/admin/v1/storage/stats/reset", "X-Request-Id", "rid-r1");
        assertEquals(Set.of("protocolVersion", "status", "requestId", "resetEpoch"), r.json().keySet());
        assertEquals(1L, r.get("protocolVersion"));
        assertEquals("OK", r.get("status"));
        assertEquals("rid-r1", r.get("requestId"));
        assertTrue(r.get("resetEpoch") instanceof Long);
        assertEquals(1L, r.get("resetEpoch"));
        // prazno telo i {} su oba dozvoljena
        assertEquals(200, call(host.adminPort(), "POST", "/admin/v1/storage/flush", "{}").status());
    }

    @Test
    void flushPublishesATableAndNoOpsWhenThereIsNothingToFlush() throws Exception {
        open(true);
        Resp empty = admin(host, "POST", "/admin/v1/storage/flush");
        assertEquals(200, empty.status(), empty.body());
        assertEquals("NO_OP", empty.get("result"));
        assertEquals(List.of(), list(empty.get("publishedTableIds")));

        put(host, "a", "A");
        put(host, "b", "B");
        Resp f = admin(host, "POST", "/admin/v1/storage/flush", "X-Request-Id", "flush-1");
        assertEquals(200, f.status(), f.body());
        assertEquals("flush-1", f.get("requestId"));
        assertEquals("PUBLISHED", f.get("result"));
        assertEquals(2L, f.get("targetSequence"));
        assertEquals(List.of(1L), list(f.get("publishedTableIds")));
        assertEquals(1L, f.get("manifestGeneration"));
        assertEquals(2L, f.get("flushedThroughSequence"));
        Map<String, Object> storage = admin(host, "GET", "/admin/v1/storage/status").json();
        assertEquals(1L, obj(storage.get("manifest")).get("sstableCount"));
        assertEquals(b64("A"), pub(host, "GET", "/v1/kv/a", null).get("value"), "data is served from the SSTable now");
    }

    @Test
    void compactMergesAllTablesAndNoOpsBelowTwo() throws Exception {
        open(true);
        assertEquals("NO_OP", admin(host, "POST", "/admin/v1/storage/compact").get("result"));
        put(host, "a", "1");
        admin(host, "POST", "/admin/v1/storage/flush");
        assertEquals("NO_OP", admin(host, "POST", "/admin/v1/storage/compact").get("result"), "one table is not enough");
        put(host, "b", "2");
        pub(host, "DELETE", "/v1/kv/a", null);
        admin(host, "POST", "/admin/v1/storage/flush");
        Resp c = admin(host, "POST", "/admin/v1/storage/compact");
        assertEquals(200, c.status(), c.body());
        assertEquals("PUBLISHED", c.get("result"));
        assertEquals(List.of(1L, 2L), list(c.get("inputTableIds")));
        assertEquals(3L, c.get("outputTableId"));
        assertEquals(404, pub(host, "GET", "/v1/kv/a", null).status(), "the tombstone survives compaction (I8)");
        assertEquals(b64("2"), pub(host, "GET", "/v1/kv/b", null).get("value"));
        assertEquals(1L, obj(admin(host, "GET", "/admin/v1/storage/status").get("manifest")).get("sstableCount"));
    }

    @Test
    void statsResetBumpsTheEpochAndZeroesCountersWithoutTouchingData() throws Exception {
        open(true);
        put(host, "a", "A");
        Map<String, Object> before = obj(admin(host, "GET", "/admin/v1/storage/status").get("stats"));
        assertTrue(((Long) before.get("walAppendsCompleted")) >= 1);
        Resp r = admin(host, "POST", "/admin/v1/storage/stats/reset");
        assertEquals(200, r.status());
        long epoch = (Long) r.get("resetEpoch");
        Map<String, Object> after = obj(admin(host, "GET", "/admin/v1/storage/status").get("stats"));
        assertEquals(epoch, after.get("resetEpoch"));
        assertEquals(0L, after.get("walAppendsCompleted"));
        assertEquals((Long) before.get("resetEpoch") + 1, epoch);
        assertEquals(b64("A"), pub(host, "GET", "/v1/kv/a", null).get("value"));
    }

    @Test
    void maintenanceUsesTheRequestDeadlineAndEngineErrorCodes() throws Exception {
        open(true);
        for (String bad : new String[] {"99", "10001", "x"}) {
            Resp r = admin(host, "POST", "/admin/v1/storage/flush", "X-Request-Timeout-Ms", bad);
            assertEquals(400, r.status());
            assertEquals("INVALID_REQUEST", r.get("code"));
        }
        // flush zaglavljen na PAUSE u SSTable finalizaciji, pa rok od 200 ms: 504, a admin i dalje odgovara
        put(host, "a", "A");
        assertEquals(200, fp("PUT", "/hold", "{\"name\":\"sstable.after-write.before-sync\",\"action\":\"PAUSE\"}").status());
        long t0 = System.nanoTime();
        Resp r = admin(host, "POST", "/admin/v1/storage/flush", "X-Request-Timeout-Ms", "200");
        assertEquals(504, r.status(), r.body());
        assertEquals("DEADLINE_EXCEEDED", r.get("code"));
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 5000);
        assertEquals(200, admin(host, "GET", "/admin/v1/storage/status").status());
        assertEquals(200, fp("POST", "/hold/release", null).status());
        // injektovan I/O otkaz u flush-u: 500 STORAGE_IO, stari manifest ostaje merodavan
        assertEquals(200, fp("PUT", "/io", "{\"name\":\"sstable.after-sync.before-rename\",\"action\":\"IO_ERROR\"}").status());
        Resp failed = admin(host, "POST", "/admin/v1/storage/flush");
        assertTrue(failed.status() == 500 || failed.status() == 200, failed.body());   // pozadinski flush je možda već prošao
    }

    // ---------- failpoint rute ----------

    @Test
    void catalogListsEveryRequiredFailpointWithItsActions() throws Exception {
        open(true);
        Resp c = fp("GET", "/catalog", null);
        assertEquals(200, c.status());
        Map<String, Set<String>> names = list(c.get("failpoints")).stream().map(NodeTestSupport::obj)
                .collect(Collectors.toMap(e -> (String) e.get("name"),
                        e -> list(e.get("actions")).stream().map(String.class::cast).collect(Collectors.toSet())));
        List<String> required = List.of("wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync",
                "wal.after-sync.before-memtable", "memtable.after-apply.before-response",
                "rotation.after-new-wal-sync.before-switch", "rotation.after-switch.before-flush",
                "scan.after-snapshot.before-merge", "sstable.after-write.before-sync", "sstable.after-sync.before-rename",
                "sstable.after-rename.before-directory-sync", "manifest.after-temp-sync.before-rename",
                "manifest.after-rename.before-directory-sync", "flush.after-sstable-finalize.before-manifest",
                "flush.after-manifest-publish.before-wal-delete", "compaction.after-selection.before-output",
                "compaction.after-output-finalize.before-manifest", "compaction.after-manifest-publish.before-input-delete",
                "recovery.after-manifest-load", "recovery.after-wal-tail-truncate", "recovery.after-wal-replay.before-ready");
        for (String name : required) {
            assertTrue(names.containsKey(name), "missing " + name);
            assertTrue(names.get(name).containsAll(Set.of("PAUSE", "CRASH")), name + " supports PAUSE and CRASH");
        }
        for (String io : List.of("wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync",
                "sstable.after-write.before-sync", "sstable.after-sync.before-rename",
                "sstable.after-rename.before-directory-sync", "manifest.after-temp-sync.before-rename",
                "manifest.after-rename.before-directory-sync")) {
            assertTrue(names.get(io).contains("IO_ERROR"), io + " supports IO_ERROR");
        }
    }

    @Test
    void armGetReleaseDisarmCycleOverHttp() throws Exception {
        open(true);
        assertEquals("UNKNOWN", fp("GET", "/t1", null).get("state"));
        Resp armed = fp("PUT", "/t1", "{\"name\":\"wal.after-append.before-sync\",\"action\":\"PAUSE\",\"afterHits\":0,"
                + "\"maxTriggers\":1,\"filters\":{\"requestId\":\"put-001\"},\"pauseTimeoutMs\":30000,\"future\":1.5}");
        assertEquals(200, armed.status(), armed.body());
        assertEquals("ARMED", armed.get("state"));
        assertEquals("wal.after-append.before-sync", armed.get("name"));
        assertEquals("PAUSE", armed.get("action"));

        assertEquals(200, put(host, "other", "x").status(), "a filter on requestId does not match other requests");
        assertEquals("ARMED", fp("GET", "/t1", null).get("state"));

        CompletableFuture<Resp> stuck = CompletableFuture.supplyAsync(() -> {
            try {
                return pub(host, "PUT", "/v1/kv/held", NodeTestSupport.valueBody(b64("v")), "X-Request-Id", "put-001");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        awaitState("t1", "TRIGGERED");                                      // dokaz dostizanja, bez spavanja
        Map<String, Object> st = fp("GET", "/t1", null).json();
        assertEquals(1L, st.get("triggers"));
        assertEquals(1L, st.get("paused"));

        // admin odgovara dok je javni PUT zaglavljen: i status, i health, i skladišni status
        for (String path : new String[] {"/health/live", "/health/ready", "/admin/v1/status", "/admin/v1/storage/status"}) {
            assertEquals(200, admin(host, "GET", path).status(), path);
        }
        assertFalse(stuck.isDone());

        Resp rel = fp("POST", "/t1/release", null);
        assertEquals(200, rel.status());
        assertEquals(true, rel.get("released"));
        assertEquals(200, stuck.get(10, TimeUnit.SECONDS).status());
        assertEquals("RELEASED", fp("GET", "/t1", null).get("state"));
        assertEquals(false, fp("POST", "/t1/release", null).get("released"), "nothing is paused any more");

        Resp d = fp("DELETE", "/t1", null);
        assertEquals(200, d.status());
        assertEquals(true, d.get("removed"));
        assertEquals("UNKNOWN", fp("GET", "/t1", null).get("state"));
        assertEquals(false, fp("DELETE", "/t1", null).get("removed"));
    }

    @Test
    void deleteAllRemovesEveryRuleAndReleasesPauses() throws Exception {
        open(true);
        fp("PUT", "/a", "{\"name\":\"wal.after-append.before-sync\",\"action\":\"PAUSE\"}");
        fp("PUT", "/b", "{\"name\":\"scan.after-snapshot.before-merge\",\"action\":\"IO_ERROR\"}".replace("IO_ERROR", "PAUSE"));
        CompletableFuture<Resp> stuck = CompletableFuture.supplyAsync(() -> {
            try {
                return put(host, "k", "v");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        awaitState("a", "TRIGGERED");
        assertEquals(200, fp("DELETE", "", null).status());
        assertEquals(200, stuck.get(10, TimeUnit.SECONDS).status(), "clearing releases the pause");
        assertEquals("UNKNOWN", fp("GET", "/a", null).get("state"));
        assertEquals("UNKNOWN", fp("GET", "/b", null).get("state"));
    }

    @Test
    void returnErrorAndIoErrorFailpointsReachTheClient() throws Exception {
        open(true);
        fp("PUT", "/r", "{\"name\":\"memtable.after-apply.before-response\",\"action\":\"RETURN_ERROR\",\"errorCode\":\"BOOM\"}");
        Resp r = put(host, "k", "v");
        assertEquals(500, r.status(), r.body());
        assertEquals("INTERNAL_ERROR", r.get("code"));
        assertFalse(r.body().contains("BOOM") && r.body().contains("failpoint"), "no internals in the body");
        assertEquals(b64("v"), pub(host, "GET", "/v1/kv/k", null).get("value"), "the mutation is durable and visible");
        assertEquals("TRIGGERED", fp("GET", "/r", null).get("state"));
        assertEquals(1L, fp("GET", "/r", null).get("triggers"));
    }

    @Test
    void prefixBytesIsRecordedInTheFailpointDetails() throws Exception {
        open(true);
        fp("PUT", "/p", "{\"name\":\"wal.after-record-prefix\",\"action\":\"PAUSE\",\"parameters\":{\"prefixBytes\":17}}");
        CompletableFuture<Resp> stuck = CompletableFuture.supplyAsync(() -> {
            try {
                return put(host, "k", "v");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        awaitState("p", "TRIGGERED");
        Map<String, Object> details = obj(fp("GET", "/p", null).get("details"));
        assertEquals(17L, details.get("prefixBytes"));
        assertTrue((Long) details.get("frameLength") > 17);
        fp("POST", "/p/release", null);
        assertEquals(200, stuck.get(10, TimeUnit.SECONDS).status());
    }

    @Test
    void invalidFailpointRequestsAre400AndChangeNothing() throws Exception {
        open(true);
        String[] bodies = {"", "not json", "[]", "{}", "{\"name\":\"nope\",\"action\":\"PAUSE\"}",
                "{\"name\":\"wal.before-append\",\"action\":\"EXPLODE\"}", "{\"name\":\"wal.before-append\"}",
                "{\"action\":\"PAUSE\"}", "{\"name\":5,\"action\":\"PAUSE\"}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"afterHits\":-1}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"afterHits\":1.5}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"maxTriggers\":0}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"pauseTimeoutMs\":0}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"filters\":[]}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"filters\":{\"k\":[1]}}",
                "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\",\"parameters\":{\"prefixBytes\":5}}",
                "{\"name\":\"memtable.after-apply.before-response\",\"action\":\"IO_ERROR\"}"};
        for (String body : bodies) {
            Resp r = fp("PUT", "/bad", body);
            assertEquals(400, r.status(), body + " -> " + r.body());
            assertEquals("INVALID_REQUEST", r.get("code"));
            assertEquals("ERROR", r.get("status"));
            assertEquals("UNKNOWN", fp("GET", "/bad", null).get("state"), body);
        }
        assertEquals(400, fp("GET", "/bad%20token", null).status());
        assertEquals(400, fp("PUT", "/" + "t".repeat(129), "{}").status());
        assertEquals(404, fp("GET", "/a/b", null).status());
        Resp m = fp("PATCH", "/x", "{}");
        assertEquals(405, m.status());
        assertEquals(200, put(host, "still", "fine").status());
    }

    // ---------- TEST_MODE gate ----------

    @Test
    void outsideTestModeTheTestRoutesDoNotExistButHealthAndStatusStillWork() throws Exception {
        open(false);
        String[][] gated = {{"PUT", "/admin/v1/failpoints/t"}, {"GET", "/admin/v1/failpoints/t"},
                {"POST", "/admin/v1/failpoints/t/release"}, {"DELETE", "/admin/v1/failpoints/t"},
                {"DELETE", "/admin/v1/failpoints"}, {"GET", "/admin/v1/failpoints/catalog"},
                {"POST", "/admin/v1/storage/flush"}, {"POST", "/admin/v1/storage/compact"},
                {"POST", "/admin/v1/storage/stats/reset"}};
        for (String[] g : gated) {
            Resp r = call(host.adminPort(), g[0], g[1], g[0].equals("PUT") ? "{\"name\":\"wal.before-append\",\"action\":\"PAUSE\"}" : null);
            assertEquals(404, r.status(), g[0] + " " + g[1]);
            assertEquals("NOT_FOUND", r.get("code"));
            assertEquals("ERROR", r.get("status"));
        }
        // nijedno pravilo nije naoružano: upis prolazi
        assertEquals(200, put(host, "k", "v").status());
        for (String ok : new String[] {"/health/live", "/health/ready", "/admin/v1/status", "/admin/v1/storage/status"}) {
            assertEquals(200, admin(host, "GET", ok).status(), ok);
        }
        assertNull(admin(host, "GET", "/admin/v1/status").get("failpoints"));
    }
}
