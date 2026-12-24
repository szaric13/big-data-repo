package dlsm.server;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import dlsm.engine.Json;
import dlsm.engine.StructuredLog;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/** Zajednička pravila zahteva (Project_Info 17.2-17.4) i pisanje odgovora za javni i admin server. */
final class Http {

    static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");
    static final long DEFAULT_TIMEOUT_MS = 5000;
    static final long MIN_TIMEOUT_MS = 100;
    static final long MAX_TIMEOUT_MS = 10_000;
    /** Najveće telo koje se čita: dovoljno za 256 KiB u Base64 (349528 znakova) sa velikom rezervom za JSON. */
    static final int MAX_BODY_BYTES = 1 << 20;
    private static final long MAX_DRAIN_BYTES = 16L << 20;

    private Http() {
    }

    /** ID koji server sam dodeljuje kad ga klijent ne pošalje (ili pošalje nevažeći): {@code srv-<uuid>}, 40 znakova. */
    static String generateRequestId() {
        return "srv-" + UUID.randomUUID();
    }

    /** Vrednost zaglavlja ako je tačno jedna; {@code null} ako ga nema; više vrednosti je greška klijenta. */
    private static String single(HttpExchange ex, String name) {
        List<String> values = ex.getRequestHeaders().get(name);
        if (values == null || values.isEmpty()) {
            return null;
        }
        if (values.size() > 1) {
            throw ApiError.invalid("The " + name + " header must appear at most once.");
        }
        return values.get(0);
    }

    /** {@code fallback} ako zaglavlja nema; nevažeće zaglavlje je 400 (a odgovor nosi {@code fallback}, ne klijentov ID). */
    static String requestId(HttpExchange ex, String fallback) {
        String v = single(ex, "X-Request-Id");
        if (v == null) {
            return fallback;
        }
        if (!REQUEST_ID.matcher(v).matches()) {
            throw ApiError.invalid("X-Request-Id must be 1-64 characters from [A-Za-z0-9._:-].");
        }
        return v;
    }

    static long timeoutMs(HttpExchange ex) {
        String v = single(ex, "X-Request-Timeout-Ms");
        if (v == null) {
            return DEFAULT_TIMEOUT_MS;
        }
        if (!v.matches("[0-9]{1,9}")) {
            throw ApiError.invalid("X-Request-Timeout-Ms must be an integer in 100..10000.");
        }
        long ms = Long.parseLong(v);
        if (ms < MIN_TIMEOUT_MS || ms > MAX_TIMEOUT_MS) {
            throw ApiError.invalid("X-Request-Timeout-Ms must be an integer in 100..10000.");
        }
        return ms;
    }

    /** Telo zahteva do {@link #MAX_BODY_BYTES}; veće je 400 VALUE_TOO_LARGE (ostatak se odbacuje, do 16 MiB). */
    static byte[] readBody(HttpExchange ex) throws IOException {
        InputStream in = ex.getRequestBody();
        byte[] body = in.readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            long drained = 0;
            byte[] sink = new byte[8192];
            int n;
            while (drained < MAX_DRAIN_BYTES && (n = in.read(sink)) >= 0) {
                drained += n;
            }
            throw ApiError.valueTooLarge("The request body exceeds " + MAX_BODY_BYTES + " bytes.");
        }
        return body;
    }

    /** Odbacuje (ograničeno) telo zahteva koji ga ne koristi. */
    static void discardBody(HttpExchange ex) {
        try {
            InputStream in = ex.getRequestBody();
            byte[] sink = new byte[8192];
            long drained = 0;
            int n;
            while (drained < MAX_DRAIN_BYTES && (n = in.read(sink)) >= 0) {
                drained += n;
            }
        } catch (IOException ignored) {
            // klijent je prekinuo vezu: nema šta da se odbaci
        }
    }

    // ---------------- odgovori ----------------

    static void send(HttpExchange ex, int status, Map<String, Object> body, String... extraHeaders) {
        ex.setAttribute("dlsm.status", status);
        if ("ERROR".equals(body.get("status"))) {
            ex.setAttribute("dlsm.code", body.get("code"));
        }
        byte[] bytes = compact(body).getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        for (int i = 0; i + 1 < extraHeaders.length; i += 2) {
            h.set(extraHeaders[i], extraHeaders[i + 1]);
        }
        try {
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bytes);
            }
        } catch (IOException ignored) {
            // klijent je otišao pre odgovora; ishod mutacije je već određen u engine-u
        } finally {
            ex.close();
        }
    }

    /** Omotač greške (18.7); {@code partitionId}/{@code epoch} su poznati u standalone režimu (veštački 0/0). */
    static Map<String, Object> errorBody(ApiError e, String requestId, boolean withPartition) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "ERROR");
        m.put("code", e.code());
        m.put("message", e.getMessage());
        m.put("requestId", requestId);
        m.put("retryable", e.retryable());
        if (withPartition) {
            m.put("partitionId", 0L);
            m.put("epoch", 0L);
        }
        return m;
    }

    static void sendError(HttpExchange ex, ApiError e, String requestId, boolean withPartition, String... extraHeaders) {
        send(ex, e.status(), errorBody(e, requestId, withPartition), extraHeaders);
    }

    /**
     * Jedan zapis po završenom zahtevu (Project_Info 20.3): {@code requestId}, operacija, status, kod greške, trajanje.
     * Nikad ključ, vrednost ni Base64.
     */
    static void logRequest(String nodeId, String port, String operation, HttpExchange ex, String requestId, long startNanos,
                           boolean standalonePartition) {
        Object status = ex.getAttribute("dlsm.status");
        Object code = ex.getAttribute("dlsm.code");
        int http = status instanceof Integer i ? i : 0;
        System.Logger.Level level = http >= 500 || http == 0 ? System.Logger.Level.ERROR
                : http >= 400 ? System.Logger.Level.WARNING : System.Logger.Level.INFO;
        java.util.List<Object> kv = new java.util.ArrayList<>(java.util.List.of("nodeId", nodeId, "requestId", requestId,
                "port", port, "operation", operation, "httpStatus", http, "durationMs",
                (System.nanoTime() - startNanos) / 1_000_000));
        if (standalonePartition) {
            kv.addAll(java.util.List.of("partitionId", 0L, "epoch", 0L));
        }
        // errorCode samo uz grešku (httpStatus >= 400): uspešan odgovor (npr. storage.status 200 tokom RECOVERING, čije telo
        // nosi stanje čvora) ne sme da liči na neuspeh u dnevniku.
        if (code != null && http >= 400) {
            kv.addAll(java.util.List.of("errorCode", code));
        }
        StructuredLog.emit(level, "request.completed", kv.toArray());
    }

    // ---------------- rok zahteva ----------------

    /**
     * Izvršava poziv engine-a sa čvrstim rokom: engine ne može da prekine čekanje na svojoj bravi (npr. pisac
     * zaglavljen na PAUSE drži write lock), pa se poziv radi na zasebnoj virtuelnoj niti a zahtev čeka do roka. Istek
     * je {@code 504 DEADLINE_EXCEEDED}; poziv se NE prekida i može da se završi kasnije (ishod mutacije je tada za
     * klijenta nepoznat, što specifikacija dozvoljava, 17.3).
     */
    static <T> T callWithin(ExecutorService ops, long deadlineNanos, Callable<T> call) throws Exception {
        Future<T> f = ops.submit(call);
        long remaining = deadlineNanos - System.nanoTime();
        try {
            return f.get(Math.max(remaining, 0), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            throw ApiError.deadline();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw e;
        }
    }

    // ---------------- kompaktan JSON ----------------

    static String compact(Object value) {
        StringBuilder sb = new StringBuilder();
        compact(sb, value);
        return sb.toString();
    }

    private static void compact(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String s) {
            sb.append(Json.quote(s));
        } else if (v instanceof Boolean || v instanceof Long || v instanceof Integer) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(Json.quote((String) e.getKey())).append(':');
                compact(sb, e.getValue());
            }
            sb.append('}');
        } else if (v instanceof List<?> list) {
            sb.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                compact(sb, list.get(i));
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("unsupported JSON value: " + v.getClass());
        }
    }
}
