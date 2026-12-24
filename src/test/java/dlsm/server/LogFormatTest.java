package dlsm.server;

import dlsm.engine.Json;
import dlsm.engine.StructuredLog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dlsm.server.NodeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** E: JSON Lines logovi na stdout (Project_Info §20): oblik, korelacija po requestId, bez korisničkih podataka. */
class LogFormatTest {

    @TempDir
    Path dir;

    private final ByteArrayOutputStream captured = new ByteArrayOutputStream();

    @AfterEach
    void restore() {
        StructuredLog.setOutput(null);
    }

    private List<Map<String, Object>> lines() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String l : captured.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!l.isBlank()) {
                out.add(obj(Json.parse(l)));   // svaka linija mora biti JSON
            }
        }
        return out;
    }

    @Test
    void everyLineIsJsonWithCoreFieldsAndNoUserDataLeaks() throws Exception {
        StructuredLog.setOutput(new PrintStream(captured, true, StandardCharsets.UTF_8));
        String secretKey = "SECRETKEY-77";
        String secretValue = "SECRETVALUE-1234567890";
        NodeHost host = startAndSettle(config(dir, true), Map.of());
        try {
            assertEquals(200, put(host, secretKey, secretValue).status());
            assertEquals(200, pub(host, "GET", "/v1/kv/" + secretKey, null, "X-Request-Id", "rid-get-1").status());
            assertEquals(400, pub(host, "PUT", "/v1/kv/bad", "{\"value\":\"@@\"}", "X-Request-Id", "rid-bad-1").status());
            assertEquals(404, pub(host, "GET", "/v1/kv/absent", null, "X-Request-Id", "rid-404").status());
            assertEquals(200, admin(host, "GET", "/admin/v1/status").status());
        } finally {
            host.stop();
        }
        List<Map<String, Object>> lines = lines();
        assertFalse(lines.isEmpty());
        for (Map<String, Object> l : lines) {
            for (String f : new String[] {"timestamp", "level", "event", "nodeId"}) {
                assertNotNull(l.get(f), f + " in " + l);
            }
            assertTrue(List.of("INFO", "WARN", "ERROR").contains(l.get("level")), l.toString());
        }
        String all = captured.toString(StandardCharsets.UTF_8);
        assertFalse(all.contains(secretValue), "value must not be logged");
        assertFalse(all.contains(secretKey), "key must not be logged");
        assertFalse(all.contains(b64(secretValue)), "Base64 value must not be logged");
        assertFalse(all.contains("QQ=="), "Base64 body must not be logged");

        // klijentske operacije nose requestId; neuspesi nose errorCode
        List<Map<String, Object>> reqs = lines.stream().filter(l -> "request.completed".equals(l.get("event"))).toList();
        assertTrue(reqs.size() >= 5);
        for (Map<String, Object> r : reqs) {
            assertNotNull(r.get("requestId"), r.toString());
            assertNotNull(r.get("httpStatus"), r.toString());
        }
        Map<String, Object> bad = reqs.stream().filter(r -> "rid-bad-1".equals(r.get("requestId"))).findFirst().orElseThrow();
        assertEquals("INVALID_REQUEST", bad.get("errorCode"));
        assertEquals("WARN", bad.get("level"));
        Map<String, Object> notFound = reqs.stream().filter(r -> "rid-404".equals(r.get("requestId"))).findFirst().orElseThrow();
        assertEquals("NOT_FOUND", notFound.get("errorCode"));

        // prelazi životnog ciklusa su vidljivi u logu
        List<Object> to = lines.stream().filter(l -> "node.lifecycle".equals(l.get("event"))).map(l -> l.get("to")).toList();
        assertTrue(to.contains("RECOVERING") && to.contains("READY") && to.contains("STOPPING"), to.toString());
    }

    /**
     * Ispravka dnevnika: {@code errorCode} nosi samo zahtev čiji je {@code httpStatus >= 400}. Oporavak se drži bootstrap
     * failpoint-om na {@code recovery.after-manifest-load}; {@code health.ready} (503 NODE_NOT_READY) ide PRVI, pa
     * uspešni {@code storage.status}/{@code status}/{@code health.live} (200) iza njega ne smeju naslediti njegov kod
     * (JDK {@code HttpExchange} atributi se dele između zahteva istog konteksta, pa je zaostali kod bio vidljiv).
     */
    @Test
    void successfulRequestsDuringRecoveringCarryNoErrorCodeButTheNotReadyProbeDoes() throws Exception {
        StructuredLog.setOutput(new PrintStream(captured, true, StandardCharsets.UTF_8));
        String rules = "[{\"token\":\"hold\",\"name\":\"recovery.after-manifest-load\",\"action\":\"PAUSE\"}]";
        NodeHost host = start(config(dir, true), Map.of("DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64", bootstrap(rules)));
        try {
            long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while (!"TRIGGERED".equals(admin(host, "GET", "/admin/v1/failpoints/hold").get("state"))) {
                assertTrue(System.nanoTime() < end, "recovery did not reach the bootstrap hold within 20 s");
                Thread.sleep(20);
            }
            assertEquals("RECOVERING", admin(host, "GET", "/health/live").get("lifecycle"));
            assertEquals(503, admin(host, "GET", "/health/ready", "X-Request-Id", "rid-ready-503").status());
            assertEquals(200, admin(host, "GET", "/admin/v1/storage/status", "X-Request-Id", "rid-ss-200").status());
            assertEquals(200, admin(host, "GET", "/admin/v1/status", "X-Request-Id", "rid-st-200").status());
            assertEquals(200, admin(host, "GET", "/health/live", "X-Request-Id", "rid-live-200").status());
            assertEquals(503, pub(host, "GET", "/v1/kv/a", null, "X-Request-Id", "rid-kv-503").status());
            assertEquals(200, admin(host, "POST", "/admin/v1/failpoints/hold/release", "X-Request-Id", "rid-rel-200").status());
            host.awaitSettled(20_000);
        } finally {
            host.stop();
        }
        List<Map<String, Object>> reqs = lines().stream().filter(l -> "request.completed".equals(l.get("event"))).toList();
        for (Map<String, Object> r : reqs) {
            long status = (Long) r.get("httpStatus");
            assertEquals(status >= 400, r.containsKey("errorCode"), "errorCode iff httpStatus >= 400: " + r);
        }
        for (String ok : new String[] {"rid-ss-200", "rid-st-200", "rid-live-200", "rid-rel-200"}) {
            Map<String, Object> r = reqs.stream().filter(x -> ok.equals(x.get("requestId"))).findFirst().orElseThrow();
            assertEquals(200L, r.get("httpStatus"), r.toString());
            assertNull(r.get("errorCode"), r.toString());
        }
        Map<String, Object> ready = reqs.stream().filter(x -> "rid-ready-503".equals(x.get("requestId"))).findFirst().orElseThrow();
        assertEquals(503L, ready.get("httpStatus"));
        assertEquals("NODE_NOT_READY", ready.get("errorCode"));
        Map<String, Object> kv = reqs.stream().filter(x -> "rid-kv-503".equals(x.get("requestId"))).findFirst().orElseThrow();
        assertEquals("NODE_NOT_READY", kv.get("errorCode"));
    }
}
