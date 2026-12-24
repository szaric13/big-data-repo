package dlsm.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import dlsm.engine.Engine;
import dlsm.engine.Json;
import dlsm.engine.RequestContext;

import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * Javni klijentski API na portu 8080 (Project_Info 17 i 18): {@code PUT|GET|DELETE /v1/kv/{key}} i
 * {@code GET /v1/scan}. Redosled provera po zahtevu (DESIGN.md): X-Request-Id, ruta/metod, spremnost čvora,
 * X-Request-Timeout-Ms, pa parametri i telo; svaka 400 greška nastaje PRE poziva engine-a (bez promene stanja).
 */
final class PublicApi implements HttpHandler {

    private static final String KV_PREFIX = "/v1/kv/";
    private static final int PARTITION_ID = 0;
    private static final int EPOCH = 0;

    private final NodeHost host;
    private final ExecutorService ops;

    PublicApi(NodeHost host, ExecutorService ops) {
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
            String path = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            if (path.startsWith(KV_PREFIX)) {
                operation = "kv." + method.toLowerCase(java.util.Locale.ROOT);
                if (!(method.equals("PUT") || method.equals("GET") || method.equals("DELETE"))) {
                    throw new MethodNotAllowed("PUT, GET, DELETE");
                }
                kv(ex, method, path.substring(KV_PREFIX.length()), requestId, arrival);
            } else if (path.equals("/v1/scan")) {
                operation = "scan";
                if (!method.equals("GET")) {
                    throw new MethodNotAllowed("GET");
                }
                scan(ex, requestId, arrival);
            } else {
                throw ApiError.notFound("No such route.");
            }
        } catch (MethodNotAllowed m) {
            Http.discardBody(ex);
            Http.sendError(ex, new ApiError(405, "INVALID_REQUEST", "Method not allowed for this route.", false),
                    requestId, true, "Allow", m.allow);
        } catch (Throwable t) {
            Http.sendError(ex, ApiError.of(t), requestId, true);
        } finally {
            Http.logRequest(host.config().nodeId(), "public", operation, ex, requestId, arrival, true);
        }
    }

    private static final class MethodNotAllowed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String allow;

        MethodNotAllowed(String allow) {
            super(null, null, false, false);
            this.allow = allow;
        }
    }

    private RequestContext context(HttpExchange ex, String requestId, long arrival) {
        long ms = Http.timeoutMs(ex);
        return RequestContext.withDeadlineNanos(requestId, arrival + ms * 1_000_000L);
    }

    /** Apsolutni rok na monotonom satu (RequestContext ga čuva kao nanoTime; ovde se računa iz preostalog vremena). */
    private static long deadline(RequestContext ctx) {
        return System.nanoTime() + ctx.remainingNanos();
    }

    // ---------------- /v1/kv/{key} ----------------

    private void kv(HttpExchange ex, String method, String rawKey, String requestId, long arrival) throws Exception {
        Engine engine = host.readyEngine();
        RequestContext ctx = context(ex, requestId, arrival);
        String key = validKey(rawKey);
        switch (method) {
            case "PUT" -> {
                byte[] value = parseValue(Http.readBody(ex));
                Http.callWithin(ops, deadline(ctx), () -> {
                    engine.put(key, value, ctx);
                    return null;
                });
                Http.send(ex, 200, success(requestId));
            }
            case "DELETE" -> {
                Http.discardBody(ex);
                Http.callWithin(ops, deadline(ctx), () -> {
                    engine.delete(key, ctx);
                    return null;
                });
                Http.send(ex, 200, success(requestId));
            }
            default -> {   // GET
                Http.discardBody(ex);
                java.util.Optional<byte[]> value = Http.callWithin(ops, deadline(ctx), () -> engine.get(key));
                if (value.isEmpty()) {
                    throw ApiError.notFound("The key does not exist.");
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("status", "OK");
                body.put("requestId", requestId);
                body.put("key", key);
                body.put("value", StrictBase64.encode(value.get()));
                body.put("partitionId", (long) PARTITION_ID);
                body.put("epoch", (long) EPOCH);
                Http.send(ex, 200, body);
            }
        }
    }

    private static Map<String, Object> success(String requestId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "OK");
        body.put("requestId", requestId);
        body.put("partitionId", (long) PARTITION_ID);
        body.put("epoch", (long) EPOCH);
        return body;
    }

    /** Ključ 1-128 ASCII znakova iz [A-Za-z0-9._~-] (18.1); sirova putanja, pa svaki {@code %} ili {@code /} je nevažeći. */
    static String validKey(String key) {
        if (key == null || key.isEmpty() || key.length() > Engine.MAX_KEY_LENGTH) {
            throw ApiError.invalid("The key must be 1-128 characters from [A-Za-z0-9._~-].");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '~' || c == '-';
            if (!ok) {
                throw ApiError.invalid("The key must be 1-128 characters from [A-Za-z0-9._~-].");
            }
        }
        return key;
    }

    /** Telo {@code {"value":"<Base64>"}}: nepoznata polja se ignorišu; {@code null}, nedostajuća ili ne-string vrednost je 400. */
    private static byte[] parseValue(byte[] body) {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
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
        if (!map.containsKey("value") || !(map.get("value") instanceof String encoded)) {
            throw ApiError.invalid("The field \"value\" must be a Base64 string.");
        }
        long length;
        try {
            length = StrictBase64.decodedLength(encoded);
        } catch (IllegalArgumentException e) {
            throw ApiError.invalid("The field \"value\" is not valid standard Base64 with padding.");
        }
        if (length > Engine.MAX_VALUE_BYTES) {
            throw ApiError.valueTooLarge("The value exceeds " + Engine.MAX_VALUE_BYTES + " bytes.");
        }
        return StrictBase64.decodeValidated(encoded);
    }

    // ---------------- /v1/scan ----------------

    private void scan(HttpExchange ex, String requestId, long arrival) throws Exception {
        Engine engine = host.readyEngine();
        RequestContext ctx = context(ex, requestId, arrival);
        Http.discardBody(ex);
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        String start = validKey(required(q, "start"));
        String end = validKey(required(q, "end"));
        if (start.compareTo(end) >= 0) {
            throw ApiError.invalid("start must be strictly less than end.");
        }
        String limitText = required(q, "limit");
        if (!limitText.matches("[0-9]{1,4}") || Integer.parseInt(limitText) < 1 || Integer.parseInt(limitText) > 1000) {
            throw ApiError.invalid("limit must be an integer in 1..1000.");
        }
        int limit = Integer.parseInt(limitText);
        List<Engine.KeyValue> found = Http.callWithin(ops, deadline(ctx),
                () -> engine.scan(start, end, limit, ctx));
        List<Object> items = new ArrayList<>(found.size());
        for (Engine.KeyValue kv : found) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", kv.key());
            item.put("value", StrictBase64.encode(kv.value()));
            items.add(item);
        }
        Map<String, Object> partition = new LinkedHashMap<>();
        partition.put("partitionId", (long) PARTITION_ID);
        partition.put("epoch", (long) EPOCH);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "OK");
        body.put("requestId", requestId);
        body.put("items", items);
        body.put("count", (long) items.size());
        body.put("observedPartitions", List.of(partition));
        Http.send(ex, 200, body);
    }

    private static String required(Map<String, String> q, String name) {
        String v = q.get(name);
        if (v == null) {
            throw ApiError.invalid("The query parameter \"" + name + "\" is required.");
        }
        return v;
    }

    /** Upit {@code a=b&c=d}: duplikat ili neispravno kodiranje je 400; nepoznati parametri se ignorišu. */
    private static Map<String, String> query(String raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return out;
        }
        for (String pair : raw.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = eq < 0 ? pair : pair.substring(0, eq);
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                name = URLDecoder.decode(name, StandardCharsets.UTF_8);
                value = URLDecoder.decode(value, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                throw ApiError.invalid("The query string is not validly percent-encoded.");
            }
            if (out.put(name, value) != null) {
                throw ApiError.invalid("The query parameter \"" + name + "\" appears more than once.");
            }
        }
        return out;
    }
}
