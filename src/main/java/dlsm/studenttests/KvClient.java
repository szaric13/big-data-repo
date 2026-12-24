package dlsm.studenttests;

import dlsm.engine.Json;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * HTTP klijent prema produkcionom javnom i admin API-ju (nikakav poseban testni put). Svaki poziv ostavlja događaj u
 * tragu; vrednosti korisnika se u trag ne upisuju (samo dužina i SHA-256).
 */
public final class KvClient {

    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    /** Odgovor; {@code json} je {@code null} ako telo nije važeći JSON objekat. */
    public record Response(int status, String body, HttpHeaders headers, Map<String, Object> json) {

        public String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        public Object field(String name) {
            return json == null ? null : json.get(name);
        }

        public String errorCode() {
            return field("code") instanceof String s ? s : null;
        }

        /** Dekodirane bajtove polja {@code value} (strogi Base64). */
        public byte[] valueBytes() {
            if (!(field("value") instanceof String s)) {
                throw new ScenarioFailure("response has no string field 'value'");
            }
            return Base64.getDecoder().decode(s);
        }
    }

    private final NodeEndpoint endpoint;
    private final Trace trace;
    private final Duration requestTimeout;

    public KvClient(NodeEndpoint endpoint, Trace trace) {
        this(endpoint, trace, Duration.ofSeconds(30));
    }

    private KvClient(NodeEndpoint endpoint, Trace trace, Duration requestTimeout) {
        this.endpoint = endpoint;
        this.trace = trace;
        this.requestTimeout = requestTimeout;
    }

    /** Isti klijent sa kraćim rokom po zahtevu (čišćenje mora biti vremenski ograničeno). */
    public KvClient withTimeout(Duration timeout) {
        return new KvClient(endpoint, trace, timeout);
    }

    public NodeEndpoint endpoint() {
        return endpoint;
    }

    /**
     * Pokušaj mutacije sa klasifikovanim ishodom (CP1 28.3): odgovor ako je stigao, inače greška veze. Ne baca zbog
     * prekida veze ili isteka roka, jer su to NEIZVESNI ishodi koje referentni model mora da razume.
     */
    public record Attempt(Response response, IOException failure, ClientOutcome outcome) {
    }

    @FunctionalInterface
    private interface Call {
        Response run() throws IOException, InterruptedException;
    }

    private Attempt attempt(String requestId, Call call) throws InterruptedException {
        try {
            Response r = call.run();
            ClientOutcome outcome = ClientOutcome.of(r);
            trace.event("CLIENT_OUTCOME", "requestId", requestId, "outcome", outcome.name(), "status", (long) r.status());
            return new Attempt(r, null, outcome);
        } catch (IOException e) {
            ClientOutcome outcome = ClientOutcome.of(e);
            trace.event("CLIENT_OUTCOME", "requestId", requestId, "outcome", outcome.name(), "failure", e.getClass().getSimpleName());
            return new Attempt(null, e, outcome);
        }
    }

    public Attempt tryPut(String key, byte[] value, String requestId) throws InterruptedException {
        return attempt(requestId, () -> put(key, value, requestId));
    }

    public Attempt tryDelete(String key, String requestId) throws InterruptedException {
        return attempt(requestId, () -> delete(key, requestId));
    }

    // ---------------- javni API ----------------

    public Response put(String key, byte[] value, String requestId) throws IOException, InterruptedException {
        String body = "{\"value\":\"" + Base64.getEncoder().encodeToString(value) + "\"}";
        Response r = send(endpoint.publicBase(), "public", "PUT", "/v1/kv/" + key, body, requestId, value);
        return r;
    }

    /**
     * PUT sa rokom zahteva ({@code X-Request-Timeout-Ms}, dozvoljeno 100..10000): rok počinje da teče pri prijemu na serveru, pa je
     * to gornja granica čekanja pisca na backpressure (dodato za CP1-FLS-007; ostali pozivi ne šalju zaglavlje).
     */
    public Response putWithDeadline(String key, byte[] value, String requestId, long timeoutMs) throws IOException, InterruptedException {
        String body = "{\"value\":\"" + Base64.getEncoder().encodeToString(value) + "\"}";
        return send(endpoint.publicBase(), "public", "PUT", "/v1/kv/" + key, body, requestId, value, true, timeoutMs);
    }

    public Attempt tryPutWithDeadline(String key, byte[] value, String requestId, long timeoutMs) throws InterruptedException {
        return attempt(requestId, () -> putWithDeadline(key, value, requestId, timeoutMs));
    }

    public Response get(String key, String requestId) throws IOException, InterruptedException {
        return send(endpoint.publicBase(), "public", "GET", "/v1/kv/" + key, null, requestId, null);
    }

    public Response delete(String key, String requestId) throws IOException, InterruptedException {
        return send(endpoint.publicBase(), "public", "DELETE", "/v1/kv/" + key, null, requestId, null);
    }

    public Response scan(String start, String end, int limit, String requestId) throws IOException, InterruptedException {
        String path = "/v1/scan?start=" + URLEncoder.encode(start, StandardCharsets.UTF_8) + "&end="
                + URLEncoder.encode(end, StandardCharsets.UTF_8) + "&limit=" + limit;
        return send(endpoint.publicBase(), "public", "GET", path, null, requestId, null);
    }

    // ---------------- admin API ----------------

    public Response adminGet(String path) throws IOException, InterruptedException {
        return send(endpoint.adminBase(), "admin", "GET", path, null, null, null);
    }

    public Response adminPost(String path) throws IOException, InterruptedException {
        return send(endpoint.adminBase(), "admin", "POST", path, "", null, null);
    }

    public Response adminPut(String path, String jsonBody) throws IOException, InterruptedException {
        return send(endpoint.adminBase(), "admin", "PUT", path, jsonBody, null, null);
    }

    public Response adminDelete(String path) throws IOException, InterruptedException {
        return send(endpoint.adminBase(), "admin", "DELETE", path, null, null, null);
    }

    /** Ručni flush ({@code POST /admin/v1/storage/flush}); zahteva {@code TEST_MODE=true}. */
    public Response flush() throws IOException, InterruptedException {
        return adminPost("/admin/v1/storage/flush");
    }

    /**
     * Ručni flush sa ID-jem zahteva; admin odgovor ga vraća u polju {@code requestId}. Napomena: hook-ovi {@code flush.*},
     * {@code sstable.*} i {@code manifest.*} ne nose {@code requestId} (nose {@code tableId}), pa se failpoint za njih ne
     * filtrira ID-jem zahteva (vidi DESIGN.md 14.9).
     */
    public Response flush(String requestId) throws IOException, InterruptedException {
        return send(endpoint.adminBase(), "admin", "POST", "/admin/v1/storage/flush", "", requestId, null);
    }

    /** Ručni flush sa klasifikovanim ishodom: pad procesa (CRASH) daje grešku veze umesto izuzetka. */
    public Attempt tryFlush(String requestId) throws InterruptedException {
        return attempt(requestId, () -> flush(requestId));
    }

    /**
     * Ručni compaction ({@code POST /admin/v1/storage/compact}) sa ID-jem zahteva; zahteva {@code TEST_MODE=true}. Hook-ovi
     * {@code compaction.*} nose samo {@code outputTableId} (ne {@code requestId}): failpoint se filtrira po njemu (DESIGN.md 14.13).
     */
    public Response compact(String requestId) throws IOException, InterruptedException {
        return send(endpoint.adminBase(), "admin", "POST", "/admin/v1/storage/compact", "", requestId, null);
    }

    /** Ručni compaction sa klasifikovanim ishodom: pad procesa (CRASH) daje grešku veze umesto izuzetka. */
    public Attempt tryCompact(String requestId) throws InterruptedException {
        return attempt(requestId, () -> compact(requestId));
    }

    /**
     * Stanje životnog ciklusa iz {@code GET /health/live} ({@code STARTING}, {@code RECOVERING}, {@code READY},
     * {@code FAILED}, ...), ili {@code null} dok admin server još ne odgovara.
     */
    public String lifecycle() throws InterruptedException {
        try {
            Response r = send(endpoint.adminBase(), "admin", "GET", "/health/live", null, null, null, false);
            return r.field("lifecycle") instanceof String s ? s : null;
        } catch (IOException notUpYet) {
            return null;
        }
    }

    /** {@code GET /admin/v1/storage/status}; neuspeh ako nije 200 sa JSON objektom. */
    public Map<String, Object> storageStatus() throws IOException, InterruptedException {
        return requireJson(adminGet("/admin/v1/storage/status"), "storage status");
    }

    /** {@code GET /admin/v1/status} (zajednički status). */
    public Map<String, Object> nodeStatus() throws IOException, InterruptedException {
        return requireJson(adminGet("/admin/v1/status"), "node status");
    }

    /** {@code POST /admin/v1/storage/stats/reset}; zahteva {@code TEST_MODE=true} na čvoru. */
    public Response resetStats() throws IOException, InterruptedException {
        return adminPost("/admin/v1/storage/stats/reset");
    }

    /** {@code true} ako {@code GET /health/ready} vrati 200; greška veze znači {@code false} (čvor se još podiže). */
    public boolean ready() throws InterruptedException {
        try {
            // ispitivanje spremnosti se ne beleži u trag (stotine događaja); ishod beleži ScenarioContext#awaitReady
            return send(endpoint.adminBase(), "admin", "GET", "/health/ready", null, null, null, false).status() == 200;
        } catch (IOException notUpYet) {
            return false;
        }
    }

    private static Map<String, Object> requireJson(Response r, String what) {
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure(what + " request returned HTTP " + r.status());
        }
        return r.json();
    }

    // ---------------- transport ----------------

    private Response send(URI base, String plane, String method, String path, String body, String requestId,
                          byte[] sentValue) throws IOException, InterruptedException {
        return send(base, plane, method, path, body, requestId, sentValue, true);
    }

    private Response send(URI base, String plane, String method, String path, String body, String requestId,
                          byte[] sentValue, boolean traced) throws IOException, InterruptedException {
        return send(base, plane, method, path, body, requestId, sentValue, traced, null);
    }

    private Response send(URI base, String plane, String method, String path, String body, String requestId,
                          byte[] sentValue, boolean traced, Long requestTimeoutMs) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base.toString() + path)).timeout(requestTimeout);
        if (requestId != null) {
            b.header("X-Request-Id", requestId);
        }
        if (requestTimeoutMs != null) {
            b.header("X-Request-Timeout-Ms", String.valueOf(requestTimeoutMs));
        }
        if (body != null && !body.isEmpty()) {
            b.header("Content-Type", "application/json");
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (traced) {
            // Događaj pozivanja pre slanja: u konkurentnim testovima je to dokaz redosleda pozivanja (CP1 28.1 deo 2).
            trace.event("INVOKE", "plane", plane, "method", method, "path", path, "requestId", requestId);
        }
        HttpResponse<String> raw;
        try {
            raw = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            if (traced) {
                trace.event("HTTP", "plane", plane, "method", method, "path", path, "requestId", requestId, "outcome",
                        "IO_ERROR: " + e.getClass().getSimpleName());
            }
            throw e;
        }
        Map<String, Object> json = parseObject(raw.body());
        Response r = new Response(raw.statusCode(), raw.body(), raw.headers(), json);
        if (traced) {
            record(plane, method, path, requestId, sentValue, r);
        }
        return r;
    }

    private static Map<String, Object> parseObject(String text) {
        try {
            Object o = Json.parse(text);
            @SuppressWarnings("unchecked")
            Map<String, Object> m = o instanceof Map<?, ?> ? (Map<String, Object>) o : null;
            return m;
        } catch (RuntimeException notJson) {
            return null;
        }
    }

    private void record(String plane, String method, String path, String requestId, byte[] sentValue, Response r) {
        List<Object> kv = new ArrayList<>(List.of("plane", plane, "method", method, "path", path));
        kv.add("requestId");
        kv.add(requestId);
        kv.add("status");
        kv.add((long) r.status());
        if (r.errorCode() != null) {
            kv.add("code");
            kv.add(r.errorCode());
        }
        if (sentValue != null) {
            kv.add("sentValueLength");
            kv.add((long) sentValue.length);
            kv.add("sentValueSha256");
            kv.add(sha256(sentValue));
        }
        if (r.json() != null && r.field("value") instanceof String s) {
            try {
                byte[] v = Base64.getDecoder().decode(s);
                kv.add("valueLength");
                kv.add((long) v.length);
                kv.add("valueSha256");
                kv.add(sha256(v));
            } catch (IllegalArgumentException bad) {
                kv.add("valueLength");
                kv.add(null);
            }
        }
        if (r.json() != null && r.field("items") instanceof List<?> items) {
            List<Object> summary = new ArrayList<>();
            for (Object it : items) {
                if (it instanceof Map<?, ?> m && m.get("value") instanceof String s) {
                    byte[] v;
                    try {
                        v = Base64.getDecoder().decode(s);
                    } catch (IllegalArgumentException bad) {
                        v = new byte[0];
                    }
                    Map<String, Object> item = new java.util.LinkedHashMap<>();
                    item.put("key", String.valueOf(m.get("key")));
                    item.put("valueLength", (long) v.length);
                    item.put("valueSha256", sha256(v));
                    summary.add(item);
                }
            }
            kv.add("items");
            kv.add(summary);
        }
        trace.event("HTTP", kv.toArray());
    }

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
