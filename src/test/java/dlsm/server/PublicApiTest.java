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
import static dlsm.server.NodeTestSupport.valueBody;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointAction;
import dlsm.engine.FailpointRegistry;
import dlsm.engine.Failpoints;
import dlsm.server.NodeTestSupport.Resp;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Javni API (Project_Info 17, 18) preko pravog HTTP-a na slučajnim portovima. */
class PublicApiTest {

    @TempDir
    Path dir;

    private NodeHost host;

    @BeforeEach
    void start() throws Exception {
        host = startAndSettle(config(dir, true), Map.of());
        assertEquals(NodeLifecycle.READY, host.lifecycle());
    }

    @AfterEach
    void stop() {
        host.stop();
    }

    private void assertEnvelope(Resp r, int status, String code, boolean retryable) {
        assertEquals(status, r.status(), r.body());
        Map<String, Object> j = r.json();
        assertEquals("ERROR", j.get("status"));
        assertEquals(code, j.get("code"));
        assertEquals(retryable, j.get("retryable"));
        assertTrue(j.get("message") instanceof String m && !m.isEmpty());
        assertTrue(j.get("requestId") instanceof String id && id.matches("[A-Za-z0-9._:-]{1,64}"));
        assertEquals(0L, j.get("partitionId"));
        assertEquals(0L, j.get("epoch"));
        assertEquals("no-store", r.header("Cache-Control"));
        assertNoLeaks(r);
    }

    private void assertNoLeaks(Resp r) {
        assertFalse(r.body().contains(dir.toString()), "no absolute paths: " + r.body());
        assertFalse(r.body().contains("\tat ") || r.body().contains("Exception") || r.body().contains("dlsm."), r.body());
        assertFalse(r.body().matches("(?s).*(?<![\\w.])/(tmp|home|var|usr)/.*"), r.body());
    }

    // ---------- PUT / GET / DELETE ----------

    @Test
    void putGetDeleteRoundTripWithTheCommonEnvelopeAndHeaders() throws Exception {
        Resp p = pub(host, "PUT", "/v1/kv/alpha", valueBody("SGVsbG8="), "X-Request-Id", "put-001");
        assertEquals(200, p.status());
        assertEquals(Map.of("status", "OK", "requestId", "put-001", "partitionId", 0L, "epoch", 0L), p.json());
        assertEquals("put-001", p.json().get("requestId"));
        assertEquals("no-store", p.header("Cache-Control"));
        assertTrue(p.header("Content-Type").startsWith("application/json"));

        Resp g = pub(host, "GET", "/v1/kv/alpha", null, "X-Request-Id", "get-001");
        assertEquals(200, g.status());
        assertEquals(Map.of("status", "OK", "requestId", "get-001", "key", "alpha", "value", "SGVsbG8=",
                "partitionId", 0L, "epoch", 0L), g.json());
        assertEquals("no-store", g.header("Cache-Control"));

        Resp d = pub(host, "DELETE", "/v1/kv/alpha", null, "X-Request-Id", "delete-001");
        assertEquals(200, d.status());
        assertEquals(Map.of("status", "OK", "requestId", "delete-001", "partitionId", 0L, "epoch", 0L), d.json());
        assertEnvelope(pub(host, "GET", "/v1/kv/alpha", null), 404, "NOT_FOUND", false);
    }

    @Test
    void overwriteReturnsTheNewestValue() throws Exception {
        assertEquals(200, put(host, "k", "one").status());
        assertEquals(200, put(host, "k", "two").status());
        assertEquals(b64("two"), pub(host, "GET", "/v1/kv/k", null).get("value"));
    }

    @Test
    void anEmptyValueIs200WithEmptyStringAndDiffersFromNotFound() throws Exception {
        assertEquals(200, pub(host, "PUT", "/v1/kv/empty", valueBody("")).status());
        Resp g = pub(host, "GET", "/v1/kv/empty", null);
        assertEquals(200, g.status());
        assertEquals("", g.get("value"));
        assertEnvelope(pub(host, "GET", "/v1/kv/never-written", null), 404, "NOT_FOUND", false);
    }

    @Test
    void deleteOfAMissingKeyIsASuccessAndStillWritesATombstone() throws Exception {
        assertEquals(200, pub(host, "DELETE", "/v1/kv/ghost", null).status());
        assertEnvelope(pub(host, "GET", "/v1/kv/ghost", null), 404, "NOT_FOUND", false);
    }

    @Test
    void unknownFieldsInTheBodyAreIgnored() throws Exception {
        assertEquals(200, pub(host, "PUT", "/v1/kv/x", "{\"value\":\"QQ==\",\"future\":{\"a\":[1,2]},\"n\":null}").status());
        assertEquals("QQ==", pub(host, "GET", "/v1/kv/x", null).get("value"));
    }

    @Test
    void unknownFieldsAreIgnoredWhateverJsonValueTheyHold() throws Exception {
        String[] extras = {
                "1.5", "-0.25e-3", "1E10", "123456789012345678901234567890", "-0", "0.0", "true", "false", "null", "\"text\"",
                "[]", "{}", "[1,2.5,\"x\",null,[true],{\"a\":1.5}]", "{\"a\":{\"b\":{\"c\":[1.5,{}]}}}",
                "\"\\u00e9\\ud83d\\ude00\"", "[" + "[".repeat(100) + "]".repeat(100) + "]",
        };
        for (int i = 0; i < extras.length; i++) {
            String body = "{\"value\":\"QQ==\",\"extra\":" + extras[i] + "}";
            assertEquals(200, pub(host, "PUT", "/v1/kv/u" + i, body).status(), body);
            assertEquals("QQ==", pub(host, "GET", "/v1/kv/u" + i, null).get("value"));
            String before = "{\"extra\":" + extras[i] + ",\"value\":\"Qg==\"}";   // i pre "value"
            assertEquals(200, pub(host, "PUT", "/v1/kv/u" + i, before).status(), before);
            assertEquals("Qg==", pub(host, "GET", "/v1/kv/u" + i, null).get("value"));
        }
        // ponovljen NEPOZNAT ključ je dozvoljen; ponovljen "value" nije (dvosmislen); pokvaren JSON je i dalje 400
        assertEquals(200, pub(host, "PUT", "/v1/kv/dup", "{\"x\":1.5,\"x\":{},\"value\":\"QQ==\"}").status());
        for (String bad : new String[] {"{\"value\":\"QQ==\",\"x\":01}", "{\"value\":\"QQ==\",\"x\":1.}",
                "{\"value\":\"QQ==\",\"x\":.5}", "{\"value\":\"QQ==\",\"x\":+1}", "{\"value\":\"QQ==\",\"x\":NaN}",
                "{\"value\":\"QQ==\",\"x\":1e}", "{\"value\":\"QQ==\",\"x\":[1,]}",
                "{\"value\":\"QQ==\",\"value\":\"QQ==\"}", "{\"value\":\"QQ==\",\"x\":" + "[".repeat(300) + "]".repeat(300) + "}"}) {
            assertEnvelope(pub(host, "PUT", "/v1/kv/never2", bad), 400, "INVALID_REQUEST", false);
        }
        assertNothingWritten("never2");
        // nepoznata polja nikad ne menjaju značenje vrednosti: prazna vrednost, i dalje
        assertEquals(200, pub(host, "PUT", "/v1/kv/e", "{\"value\":\"\",\"value2\":1.5}").status());
        assertEquals("", pub(host, "GET", "/v1/kv/e", null).get("value"));
    }

    @Test
    void binaryValuesSurviveTheRoundTrip() throws Exception {
        byte[] all = new byte[256];
        for (int i = 0; i < 256; i++) {
            all[i] = (byte) i;
        }
        String enc = java.util.Base64.getEncoder().encodeToString(all);
        assertEquals(200, pub(host, "PUT", "/v1/kv/bin", valueBody(enc)).status());
        assertEquals(enc, pub(host, "GET", "/v1/kv/bin", null).get("value"));
    }

    // ---------- 400 bez promene stanja ----------

    private void assertNothingWritten(String key) throws Exception {
        assertEquals(404, pub(host, "GET", "/v1/kv/" + key, null).status(), "no state change for " + key);
    }

    @Test
    void invalidKeysAre400AndChangeNothing() throws Exception {
        String tooLong = "k".repeat(129);
        for (String bad : new String[] {tooLong, "a%20b", "a%2Fb", "a:b", "a*b", "%C3%A9", "a+b", "a@b"}) {
            assertEnvelope(pub(host, "PUT", "/v1/kv/" + bad, valueBody("QQ==")), 400, "INVALID_REQUEST", false);
            assertEnvelope(pub(host, "GET", "/v1/kv/" + bad, null), 400, "INVALID_REQUEST", false);
            assertEnvelope(pub(host, "DELETE", "/v1/kv/" + bad, null), 400, "INVALID_REQUEST", false);
        }
        assertEnvelope(pub(host, "PUT", "/v1/kv/", valueBody("QQ==")), 400, "INVALID_REQUEST", false);
        assertEquals(200, put(host, "k".repeat(128), "ok").status(), "128 characters is allowed");
        assertEquals(200, put(host, "Aa0._~-", "ok").status(), "the whole alphabet is allowed");
    }

    @Test
    void strictBase64AndBodyShapeAreEnforcedWithoutAnyStateChange() throws Exception {
        String[] badBodies = {
                valueBody("QQ"),            // bez dopune
                valueBody("QQ="),           // pogrešna dopuna
                valueBody("Q==="),          // previše dopune
                valueBody("QR=="),          // nekanonski neiskorišćeni bitovi
                valueBody("Q Q="),          // razmak
                valueBody("QQ==\\n"),       // novi red
                valueBody("-_-_"),          // URL-safe alfabet
                valueBody("====") ,
                "{\"value\":null}", "{}", "{\"value\":5}", "{\"value\":[\"QQ==\"]}", "{\"val\":\"QQ==\"}",
                "", "not json", "[]", "\"QQ==\"", "{\"value\":\"QQ==\"", "{\"value\":\"QQ==\"} x",
                "{\"value\":\"QQ==\",\"value\":\"QQ==\"}",
        };
        for (int i = 0; i < badBodies.length; i++) {
            Resp r = pub(host, "PUT", "/v1/kv/bad" + i, badBodies[i]);
            assertEnvelope(r, 400, "INVALID_REQUEST", false);
            assertNothingWritten("bad" + i);
        }
    }

    @Test
    void valueSizeLimitIs262144DecodedBytes() throws Exception {
        String atLimit = java.util.Base64.getEncoder().encodeToString(new byte[262_144]);
        String over = java.util.Base64.getEncoder().encodeToString(new byte[262_145]);
        assertEquals(200, pub(host, "PUT", "/v1/kv/limit", valueBody(atLimit)).status());
        assertEquals(atLimit, pub(host, "GET", "/v1/kv/limit", null).get("value"));
        assertEnvelope(pub(host, "PUT", "/v1/kv/over", valueBody(over)), 400, "VALUE_TOO_LARGE", false);
        assertNothingWritten("over");
        String huge = "{\"value\":\"" + "A".repeat(2 << 20) + "\"}";     // telo veće od 1 MiB
        assertEnvelope(pub(host, "PUT", "/v1/kv/huge", huge), 400, "VALUE_TOO_LARGE", false);
        assertNothingWritten("huge");
        assertEquals(200, put(host, "after-huge", "still alive").status());
    }

    // ---------- SCAN ----------

    @Test
    void scanIsGloballySortedHalfOpenLimitedAndReportsTheSyntheticPartition() throws Exception {
        for (String k : new String[] {"d", "b", "a", "c", "e"}) {
            put(host, k, k.toUpperCase());
        }
        pub(host, "DELETE", "/v1/kv/c", null);
        Resp r = pub(host, "GET", "/v1/scan?start=a&end=e&limit=100", null, "X-Request-Id", "scan-001");
        assertEquals(200, r.status());
        assertEquals("OK", r.get("status"));
        assertEquals("scan-001", r.get("requestId"));
        assertEquals(3L, r.get("count"));
        assertEquals(java.util.List.of(Map.of("key", "a", "value", b64("A")), Map.of("key", "b", "value", b64("B")),
                Map.of("key", "d", "value", b64("D"))), list(r.get("items")));
        assertEquals(java.util.List.of(Map.of("partitionId", 0L, "epoch", 0L)), list(r.get("observedPartitions")));
        assertEquals("no-store", r.header("Cache-Control"));
        Resp limited = pub(host, "GET", "/v1/scan?start=a&end=z&limit=2", null);
        assertEquals(2L, limited.get("count"));
        assertEquals("a", obj(list(limited.get("items")).get(0)).get("key"));
        Resp empty = pub(host, "GET", "/v1/scan?start=x&end=y&limit=5", null);
        assertEquals(0L, empty.get("count"));
        assertEquals(java.util.List.of(), list(empty.get("items")));
    }

    @Test
    void scanParametersAreValidatedStrictly() throws Exception {
        String[] bad = {
                "/v1/scan", "/v1/scan?start=a&end=b", "/v1/scan?start=a&limit=5", "/v1/scan?end=b&limit=5",
                "/v1/scan?start=b&end=a&limit=5", "/v1/scan?start=a&end=a&limit=5",
                "/v1/scan?start=a&end=b&limit=0", "/v1/scan?start=a&end=b&limit=1001", "/v1/scan?start=a&end=b&limit=-1",
                "/v1/scan?start=a&end=b&limit=x", "/v1/scan?start=a&end=b&limit=", "/v1/scan?start=a&end=b&limit=1.5",
                "/v1/scan?start=a%20b&end=c&limit=5", "/v1/scan?start=&end=c&limit=5", "/v1/scan?start=a&end=c&limit=5&limit=6",
                "/v1/scan?start=" + "k".repeat(129) + "&end=z&limit=5",
        };
        for (String path : bad) {
            assertEnvelope(pub(host, "GET", path, null), 400, "INVALID_REQUEST", false);
        }
        assertEquals(200, pub(host, "GET", "/v1/scan?start=a&end=b&limit=1", null).status());
        assertEquals(200, pub(host, "GET", "/v1/scan?start=a&end=b&limit=1000&extra=ignored", null).status());
        assertEquals(200, pub(host, "GET", "/v1/scan?start=A&end=a&limit=5", null).status(), "ASCII order: 'A' < 'a'");
    }

    // ---------- X-Request-Id ----------

    @Test
    void requestIdIsEchoedValidatedAndGeneratedWhenAbsent() throws Exception {
        for (String id : new String[] {"a", "A.b_c:d-e", "x".repeat(64)}) {
            assertEquals(id, pub(host, "GET", "/v1/kv/none", null, "X-Request-Id", id).json().get("requestId"));
        }
        Resp generated = pub(host, "PUT", "/v1/kv/gen", valueBody("QQ=="));
        assertTrue(((String) generated.get("requestId")).matches("srv-[0-9a-f-]{36}"), generated.body());
        for (String bad : new String[] {"x".repeat(65), "has space", "bad/slash", "bad!", "", "é"}) {
            Resp r = pub(host, "PUT", "/v1/kv/never", valueBody("QQ=="), "X-Request-Id", bad);
            assertEnvelope(r, 400, "INVALID_REQUEST", false);
            assertTrue(((String) r.get("requestId")).startsWith("srv-"), "a bad client id is not echoed: " + r.body());
        }
        assertEnvelope(pub(host, "GET", "/v1/kv/k", null, "X-Request-Id", "one", "X-Request-Id", "two"), 400, "INVALID_REQUEST", false);
        assertNothingWritten("never");
    }

    // ---------- X-Request-Timeout-Ms ----------

    @Test
    void requestTimeoutHeaderIsValidated() throws Exception {
        for (String ok : new String[] {"100", "5000", "10000"}) {
            assertEquals(200, pub(host, "PUT", "/v1/kv/t", valueBody("QQ=="), "X-Request-Timeout-Ms", ok).status(), ok);
        }
        for (String bad : new String[] {"99", "10001", "0", "-100", "abc", "", "1e3", "500.0", "+500",
                "99999999999999"}) {
            assertEnvelope(pub(host, "PUT", "/v1/kv/tbad", valueBody("QQ=="), "X-Request-Timeout-Ms", bad), 400,
                    "INVALID_REQUEST", false);
        }
        assertNothingWritten("tbad");
    }

    @Test
    void anExpiredRequestDeadlineIs504WhileAnotherWriterIsStuckAndAdminStaysAvailable() throws Exception {
        FailpointRegistry fp = host.failpoints();
        fp.arm("hold", FailpointRegistry.Rule.of(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, FailpointAction.PAUSE));
        CompletableFuture<Resp> stuck = CompletableFuture.supplyAsync(() -> {
            try {
                return put(host, "held", "v");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        long end = System.nanoTime() + 10_000_000_000L;
        while (fp.state("hold").status() != FailpointRegistry.Status.TRIGGERED && System.nanoTime() < end) {
            Thread.sleep(5);
        }
        assertEquals(FailpointRegistry.Status.TRIGGERED, fp.state("hold").status());

        long t0 = System.nanoTime();
        Resp w = pub(host, "PUT", "/v1/kv/other", valueBody("QQ=="), "X-Request-Timeout-Ms", "200");
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEnvelope(w, 504, "DEADLINE_EXCEEDED", true);
        assertTrue(ms >= 150 && ms < 3000, "answered at the deadline, not after the pause: " + ms + " ms");
        assertEnvelope(pub(host, "GET", "/v1/kv/held", null, "X-Request-Timeout-Ms", "200"), 504, "DEADLINE_EXCEEDED", true);
        assertEnvelope(pub(host, "GET", "/v1/scan?start=a&end=z&limit=5", null, "X-Request-Timeout-Ms", "200"), 504,
                "DEADLINE_EXCEEDED", true);

        assertEquals(200, admin(host, "GET", "/health/live").status());                // admin ne stoji iza javnih zahteva
        assertEquals(200, admin(host, "GET", "/admin/v1/status").status());
        assertEquals(200, admin(host, "GET", "/admin/v1/storage/status").status());

        assertTrue(fp.release("hold"));
        assertEquals(200, stuck.get(10, java.util.concurrent.TimeUnit.SECONDS).status());
        assertEquals(b64("v"), pub(host, "GET", "/v1/kv/held", null).get("value"));
    }

    // ---------- rute, metodi, zaglavlja ----------

    @Test
    void unknownRoutesAndMethodsHaveDefinedAnswers() throws Exception {
        assertEnvelope(pub(host, "GET", "/", null), 404, "NOT_FOUND", false);
        assertEnvelope(pub(host, "GET", "/v1/kv", null), 404, "NOT_FOUND", false);
        assertEnvelope(pub(host, "GET", "/v2/kv/a", null), 404, "NOT_FOUND", false);
        assertEnvelope(pub(host, "GET", "/admin/v1/status", null), 404, "NOT_FOUND", false);   // admin nije na javnom portu
        Resp m = pub(host, "POST", "/v1/kv/a", "{}");
        assertEnvelope(m, 405, "INVALID_REQUEST", false);
        assertEquals("PUT, GET, DELETE", m.header("Allow"));
        Resp s = pub(host, "PUT", "/v1/scan?start=a&end=b&limit=1", "{}");
        assertEnvelope(s, 405, "INVALID_REQUEST", false);
        assertEquals("GET", s.header("Allow"));
        assertEnvelope(pub(host, "PATCH", "/v1/kv/a", "{}"), 405, "INVALID_REQUEST", false);
    }

    @Test
    void getAndDeleteIgnoreAnyRequestBody() throws Exception {
        put(host, "b", "B");
        assertEquals(200, pub(host, "GET", "/v1/kv/b", "{\"junk\":true}").status());
        assertEquals(200, pub(host, "DELETE", "/v1/kv/b", "garbage").status());
        assertEquals(404, pub(host, "GET", "/v1/kv/b", null).status());
    }

    @Test
    void thePortsAreSeparate() throws Exception {
        assertEquals(404, call(host.adminPort(), "GET", "/v1/kv/a", null).status(), "KV is not served on the admin port");
        assertEquals(404, pub(host, "GET", "/health/live", null).status(), "health is not served on the public port");
        assertNotNull(admin(host, "GET", "/health/live").header("Cache-Control"));
    }

    @Test
    void aWriteThatBreaksTheEngineIs500StorageIoAndEveryLaterRequestIs503() throws Exception {
        host.failpoints().arm("boom", FailpointRegistry.Rule.of(Failpoints.WAL_AFTER_APPEND_BEFORE_SYNC, FailpointAction.IO_ERROR));
        assertEnvelope(put(host, "doomed", "x"), 500, "STORAGE_IO", false);
        assertEnvelope(put(host, "later", "x"), 503, "NODE_NOT_READY", false);
        assertEnvelope(pub(host, "GET", "/v1/kv/doomed", null), 503, "NODE_NOT_READY", false);
        assertEnvelope(pub(host, "GET", "/v1/scan?start=a&end=z&limit=5", null), 503, "NODE_NOT_READY", false);
        assertEnvelope(pub(host, "DELETE", "/v1/kv/doomed", null), 503, "NODE_NOT_READY", false);
        assertEquals(503, admin(host, "GET", "/health/ready").status());
        assertEquals("FAILED", admin(host, "GET", "/health/ready").get("lifecycle"));
        assertEquals(200, admin(host, "GET", "/health/live").status());
        Map<String, Object> status = admin(host, "GET", "/admin/v1/status").json();
        assertEquals("FAILED", status.get("lifecycle"));
        assertEquals("WAL_IO_ERROR", obj(status.get("lastFatalError")).get("code"));
    }
}
