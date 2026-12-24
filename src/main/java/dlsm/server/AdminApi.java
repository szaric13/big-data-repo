package dlsm.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dlsm.engine.Engine;
import dlsm.engine.FailpointAction;
import dlsm.engine.FailpointRegistry;
import dlsm.engine.Json;
import dlsm.engine.RequestContext;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.regex.Pattern;

/**
 * Admin/test API na portu 8082 (Project_Info 15, 17, 20, 21, 23). Status i health su uvek dostupni i ne uzimaju
 * engine brave. Failpoint rute, {@code flush}, {@code compact} i {@code stats/reset} rade SAMO uz {@code TEST_MODE=true};
 * inače su odbijene kao nepostojeće rute ({@code 404 NOT_FOUND}, isti odgovor kao za nepoznatu rutu, DESIGN.md).
 * Ovaj handler radi na SOPSTVENOM izvršavaču: ne stoji iza javnih zahteva.
 */
final class AdminApi implements HttpHandler {

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final String FAILPOINTS = "/admin/v1/failpoints";

    private final NodeHost host;
    @SuppressWarnings("unused")
    private final ExecutorService ops;

    AdminApi(NodeHost host, ExecutorService ops) {
        this.host = host;
        this.ops = ops;
    }

    @Override
    public void handle(HttpExchange ex) {
        final long arrival = System.nanoTime();
        String requestId = Http.generateRequestId();
        String operation = "unknown";
        try {
            requestId = Http.requestId(ex, requestId);
            final String rid = requestId;
            String path = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            switch (path) {
                case "/health/live" -> {
                    operation = "health.live";
                    get(ex, method, rid, () -> live(ex, rid));
                }
                case "/health/ready" -> {
                    operation = "health.ready";
                    get(ex, method, rid, () -> ready(ex, rid));
                }
                case "/admin/v1/status" -> {
                    operation = "status";
                    get(ex, method, rid, () -> json(ex, host.statusJson()));
                }
                case "/admin/v1/storage/status" -> {
                    operation = "storage.status";
                    get(ex, method, rid, () -> json(ex, host.storageStatusJson()));
                }
                case "/admin/v1/storage/flush" -> {
                    operation = "storage.flush";
                    testOnly("POST", ex, method, rid, arrival, this::flush);
                }
                case "/admin/v1/storage/compact" -> {
                    operation = "storage.compact";
                    testOnly("POST", ex, method, rid, arrival, this::compact);
                }
                case "/admin/v1/storage/stats/reset" -> {
                    operation = "storage.stats.reset";
                    testOnly("POST", ex, method, rid, arrival, this::resetStats);
                }
                default -> {
                    if (path.equals(FAILPOINTS) || path.startsWith(FAILPOINTS + "/")) {
                        operation = "failpoints";
                        failpoints(ex, method, path, rid);
                    } else {
                        throw ApiError.notFound("No such route.");
                    }
                }
            }
        } catch (MethodNotAllowed m) {
            Http.sendError(ex, notAllowed(), requestId, false, "Allow", m.getMessage());
        } catch (Throwable t) {
            Http.sendError(ex, ApiError.of(t), requestId, false);
        } finally {
            Http.logRequest(host.config().nodeId(), "admin", operation, ex, requestId, arrival, false);
        }
    }

    private interface Action {
        void run();
    }

    private interface TestAction {
        void run(HttpExchange ex, String requestId, long arrival) throws Exception;
    }

    private static void get(HttpExchange ex, String method, String requestId, Action action) {
        if (!method.equals("GET")) {
            Http.discardBody(ex);
            Http.sendError(ex, notAllowed(), requestId, false, "Allow", "GET");
            return;
        }
        Http.discardBody(ex);
        action.run();
    }

    private static ApiError notAllowed() {
        return new ApiError(405, "INVALID_REQUEST", "Method not allowed for this route.", false);
    }

    /** TEST_MODE gate: van testnog režima ruta ne postoji (404 NOT_FOUND). */
    private void requireTestMode() {
        if (!host.config().testMode()) {
            throw ApiError.notFound("No such route.");
        }
    }

    private void testOnly(String allowed, HttpExchange ex, String method, String requestId, long arrival, TestAction action)
            throws Exception {
        requireTestMode();
        if (!method.equals(allowed)) {
            Http.discardBody(ex);
            Http.sendError(ex, notAllowed(), requestId, false, "Allow", allowed);
            return;
        }
        Http.discardBody(ex);
        action.run(ex, requestId, arrival);
    }

    // ---------------- health ----------------

    /** {@code GET /health/live}: 200 dok proces i admin server rade, u svakom stanju životnog ciklusa. */
    private void live(HttpExchange ex, String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "OK");
        body.put("requestId", requestId);
        body.put("live", true);
        body.put("lifecycle", host.lifecycle().name());
        Http.send(ex, 200, body);
    }

    /** {@code GET /health/ready}: 200 samo u READY; inače 503 sa trenutnim stanjem životnog ciklusa. */
    private void ready(HttpExchange ex, String requestId) {
        NodeLifecycle lifecycle = host.lifecycle();
        if (lifecycle == NodeLifecycle.READY) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "OK");
            body.put("requestId", requestId);
            body.put("ready", true);
            body.put("lifecycle", lifecycle.name());
            Http.send(ex, 200, body);
            return;
        }
        ApiError e = ApiError.notReady(lifecycle);
        Map<String, Object> body = Http.errorBody(e, requestId, false);
        body.put("ready", false);
        body.put("lifecycle", lifecycle.name());
        Http.send(ex, 503, body);
    }

    private static void json(HttpExchange ex, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.setAttribute("dlsm.status", 200);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        try {
            ex.sendResponseHeaders(200, bytes.length);
            try (java.io.OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        } catch (java.io.IOException ignored) {
            // klijent je otišao
        } finally {
            ex.close();
        }
    }

    // ---------------- održavanje (Project_Info 23) ----------------

    private RequestContext context(HttpExchange ex, String requestId, long arrival) {
        long ms = Http.timeoutMs(ex);
        return RequestContext.after(requestId, Duration.ofNanos(arrival + ms * 1_000_000L - System.nanoTime()));
    }

    private static Map<String, Object> ok(String requestId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("protocolVersion", 1L);
        m.put("status", "OK");
        m.put("requestId", requestId);
        return m;
    }

    /** {@code POST /admin/v1/storage/flush}: ručni flush; rok zahteva i {@code EngineErrorCode} kao i javni API. */
    private void flush(HttpExchange ex, String requestId, long arrival) {
        Engine engine = host.readyEngine();
        RequestContext ctx = context(ex, requestId, arrival);
        Engine.FlushResult r = engine.flush(ctx);
        Map<String, Object> body = ok(requestId);
        body.put("operation", "FLUSH");
        body.put("result", r.published() ? "PUBLISHED" : "NO_OP");
        body.put("targetSequence", r.targetSequence());
        body.put("publishedTableIds", new ArrayList<Object>(r.publishedTableIds()));
        body.put("manifestGeneration", r.manifestGeneration());
        body.put("flushedThroughSequence", r.flushedThroughSequence());
        Http.send(ex, 200, body);
    }

    /** {@code POST /admin/v1/storage/compact}: ručni compaction svih objavljenih tabela (najmanje dve). */
    private void compact(HttpExchange ex, String requestId, long arrival) {
        Engine engine = host.readyEngine();
        RequestContext ctx = context(ex, requestId, arrival);
        Engine.CompactionResult r = engine.compact(ctx);
        Map<String, Object> body = ok(requestId);
        body.put("operation", "COMPACTION");
        body.put("result", r.published() ? "PUBLISHED" : "NO_OP");
        body.put("inputTableIds", new ArrayList<Object>(r.inputTableIds()));
        body.put("outputTableId", r.outputTableId().isPresent() ? (Object) r.outputTableId().getAsLong() : null);
        body.put("manifestGeneration", r.manifestGeneration());
        Http.send(ex, 200, body);
    }

    /** {@code POST /admin/v1/storage/stats/reset}: nulira brojače (ne dira podatke ni brojeve aktiviranja failpoint-a). */
    private void resetStats(HttpExchange ex, String requestId, long arrival) {
        Engine engine = host.readyEngine();
        Map<String, Object> body = ok(requestId);
        body.put("resetEpoch", engine.resetStats());
        Http.send(ex, 200, body);
    }

    // ---------------- failpoint-i (Project_Info 21.1) ----------------

    private void failpoints(HttpExchange ex, String method, String path, String requestId) throws Exception {
        requireTestMode();
        FailpointRegistry registry = host.failpoints();
        String rest = path.substring(FAILPOINTS.length());
        if (rest.isEmpty()) {                                             // DELETE /admin/v1/failpoints
            requireMethod(ex, method, requestId, "DELETE");
            Http.discardBody(ex);
            registry.clearAll();
            Http.send(ex, 200, ok(requestId));
            return;
        }
        if (rest.equals("/catalog")) {                                    // GET .../catalog
            requireMethod(ex, method, requestId, "GET");
            Http.discardBody(ex);
            List<Object> entries = new ArrayList<>();
            for (FailpointRegistry.CatalogEntry c : registry.catalog().stream()
                    .sorted(java.util.Comparator.comparing(FailpointRegistry.CatalogEntry::name)).toList()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("name", c.name());
                e.put("actions", c.actions().stream().sorted().map(FailpointAction::name).collect(java.util.stream.Collectors.toList()));
                entries.add(e);
            }
            Map<String, Object> body = ok(requestId);
            body.put("failpoints", entries);
            Http.send(ex, 200, body);
            return;
        }
        if (!rest.startsWith("/")) {
            throw ApiError.notFound("No such route.");
        }
        String tail = rest.substring(1);
        boolean release = tail.endsWith("/release");
        String token = release ? tail.substring(0, tail.length() - "/release".length()) : tail;
        if (token.contains("/") || token.equals("catalog")) {
            throw ApiError.notFound("No such route.");
        }
        if (!TOKEN.matcher(token).matches()) {
            Http.discardBody(ex);
            throw ApiError.invalid("The token must match [A-Za-z0-9._-]{1,128}.");
        }
        if (release) {                                                    // POST .../{token}/release
            requireMethod(ex, method, requestId, "POST");
            Http.discardBody(ex);
            boolean released = registry.release(token);
            Map<String, Object> body = stateBody(requestId, registry.state(token));
            body.put("released", released);
            Http.send(ex, 200, body);
            return;
        }
        switch (method) {
            case "PUT" -> {                                               // PUT .../{token}
                FailpointRegistry.Rule rule = parseRule(Http.readBody(ex));
                try {
                    registry.arm(token, rule);
                } catch (dlsm.engine.FailpointConfigException e) {
                    throw new ApiError(400, "INVALID_REQUEST", e.getMessage(), false);
                }
                Http.send(ex, 200, stateBody(requestId, registry.state(token)));
            }
            case "GET" -> {                                               // GET .../{token}
                Http.discardBody(ex);
                Http.send(ex, 200, stateBody(requestId, registry.state(token)));
            }
            case "DELETE" -> {                                            // DELETE .../{token}
                Http.discardBody(ex);
                boolean removed = registry.disarm(token);
                Map<String, Object> body = ok(requestId);
                body.put("token", token);
                body.put("removed", removed);
                Http.send(ex, 200, body);
            }
            default -> {
                Http.discardBody(ex);
                Http.sendError(ex, notAllowed(), requestId, false, "Allow", "PUT, GET, DELETE");
            }
        }
    }

    private static void requireMethod(HttpExchange ex, String method, String requestId, String allowed) {
        if (!method.equals(allowed)) {
            Http.discardBody(ex);
            throw new MethodNotAllowed(allowed);
        }
    }

    private static final class MethodNotAllowed extends RuntimeException {
        private static final long serialVersionUID = 1L;

        MethodNotAllowed(String allow) {
            super(allow, null, false, false);
        }
    }

    /** Stanje pravila: {@code state} je ARMED | TRIGGERED | RELEASED | EXHAUSTED | UNKNOWN (21.1). */
    private static Map<String, Object> stateBody(String requestId, FailpointRegistry.State s) {
        Map<String, Object> body = ok(requestId);
        body.put("token", s.token());
        body.put("state", s.status().name());
        body.put("name", s.name());
        body.put("action", s.action() == null ? null : s.action().name());
        body.put("hits", s.hits());
        body.put("triggers", s.triggers());
        body.put("paused", (long) s.paused());
        body.put("released", s.released());
        body.put("timedOut", s.timedOut());
        body.put("afterHits", s.afterHits());
        body.put("maxTriggers", (long) s.maxTriggers());
        body.put("details", new LinkedHashMap<>(s.details()));
        return body;
    }

    /** Telo {@code PUT /admin/v1/failpoints/{token}}: nepoznata polja se ignorišu; ostala moraju imati tačan tip. */
    @SuppressWarnings("unchecked")
    private static FailpointRegistry.Rule parseRule(byte[] bytes) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw ApiError.invalid("The request body must be valid UTF-8.");
        }
        Object root;
        try {
            root = Json.parseLenient(text);
        } catch (IllegalArgumentException e) {
            throw ApiError.invalid("The request body must be a JSON object.");
        }
        if (!(root instanceof Map<?, ?> map)) {
            throw ApiError.invalid("The request body must be a JSON object.");
        }
        String name = string(map, "name", true);
        String actionText = string(map, "action", true);
        FailpointAction action;
        try {
            action = FailpointAction.valueOf(actionText);
        } catch (IllegalArgumentException e) {
            throw ApiError.invalid("Unknown action; expected one of " + List.of(FailpointAction.values()) + ".");
        }
        FailpointRegistry.Rule rule = FailpointRegistry.Rule.of(name, action);
        if (map.containsKey("afterHits")) {
            rule = rule.afterHits(integer(map, "afterHits"));
        }
        if (map.containsKey("maxTriggers")) {
            long n = integer(map, "maxTriggers");
            if (n < 1 || n > Integer.MAX_VALUE) {
                throw ApiError.invalid("maxTriggers is out of range.");
            }
            rule = rule.maxTriggers((int) n);
        }
        if (map.containsKey("pauseTimeoutMs")) {
            rule = rule.pauseTimeoutMs(integer(map, "pauseTimeoutMs"));
        }
        if (map.containsKey("errorCode")) {
            rule = rule.errorCode(string(map, "errorCode", false));
        }
        if (map.containsKey("filters")) {
            for (Map.Entry<String, Object> f : object(map, "filters").entrySet()) {
                rule = rule.filter(f.getKey(), f.getValue());
            }
        }
        if (map.containsKey("parameters")) {
            for (Map.Entry<String, Object> p : object(map, "parameters").entrySet()) {
                rule = rule.parameter(p.getKey(), p.getValue());
            }
        }
        return rule;
    }

    private static String string(Map<?, ?> map, String field, boolean required) {
        Object v = map.get(field);
        if (v instanceof String s) {
            return s;
        }
        throw ApiError.invalid(required && v == null ? "The field \"" + field + "\" is required."
                : "The field \"" + field + "\" must be a string.");
    }

    private static long integer(Map<?, ?> map, String field) {
        if (map.get(field) instanceof Long l) {
            return l;
        }
        throw ApiError.invalid("The field \"" + field + "\" must be an integer.");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<?, ?> map, String field) {
        if (map.get(field) instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw ApiError.invalid("The field \"" + field + "\" must be a JSON object.");
    }
}
