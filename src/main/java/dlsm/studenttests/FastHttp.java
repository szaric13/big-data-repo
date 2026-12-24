package dlsm.studenttests;

import dlsm.engine.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Brz HTTP klijent za duge sekvencijalne scenarije (CP1-MDL-001). Isti produkcioni javni i admin API kao {@link KvClient}, ali preko
 * {@link HttpURLConnection} sa {@code Connection: close}: {@link KvClient} (java.net.http, produžena veza) je u izmerenom okruženju trošio
 * ~45 ms po zahtevu, a ovaj ~1,2 ms; za 10 000+ operacija to je razlika između ~1 minuta i preko 8 minuta (DESIGN.md 14.14). {@link KvClient}
 * ostaje netaknut (ostali scenariji ga koriste). Odgovor je isti tip ({@link KvClient.Response}), pa se dele provere iz {@link ScenarioSupport}.
 *
 * <p>Ne upisuje događaj u trag po zahtevu (to radi pozivalac sažeto: 10 000 punih HTTP događaja bi napravilo ogroman trag). Nikad ne
 * ispisuje vrednosti korisnika.
 */
final class FastHttp {

    private final NodeEndpoint endpoint;

    FastHttp(NodeEndpoint endpoint) {
        this.endpoint = endpoint;
    }

    /** Jedan zahtev; {@code headers} su dodata zaglavlja (višestruka vrednost = ponovljeno zaglavlje); {@code body} može biti {@code null}. */
    KvClient.Response send(boolean admin, String method, String pathAndQuery, List<String[]> headers, byte[] body) throws IOException {
        URI base = admin ? endpoint.adminBase() : endpoint.publicBase();
        HttpURLConnection h = (HttpURLConnection) URI.create(base + pathAndQuery).toURL().openConnection();
        try {
            h.setRequestMethod(method);
            h.setConnectTimeout(5000);
            h.setReadTimeout(30_000);
            h.setUseCaches(false);
            h.setRequestProperty("Connection", "close");
            for (String[] kv : headers) {
                h.addRequestProperty(kv[0], kv[1]);
            }
            if (body != null) {
                h.setRequestProperty("Content-Type", "application/json");
                h.setDoOutput(true);
                h.setFixedLengthStreamingMode(body.length);
                h.getOutputStream().write(body);
            }
            int status = h.getResponseCode();
            InputStream in = status >= 400 ? h.getErrorStream() : h.getInputStream();
            String text = in == null ? "" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, List<String>> fields = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : h.getHeaderFields().entrySet()) {
                if (e.getKey() != null) {
                    fields.put(e.getKey(), e.getValue());
                }
            }
            return new KvClient.Response(status, text, HttpHeaders.of(fields, (k, v) -> true), parseObject(text));
        } finally {
            h.disconnect();
        }
    }

    private static List<String[]> requestId(String requestId) {
        List<String[]> h = new ArrayList<>();
        if (requestId != null) {
            h.add(new String[] {"X-Request-Id", requestId});
        }
        return h;
    }

    KvClient.Response put(String key, byte[] value, String requestId) throws IOException {
        String body = "{\"value\":\"" + Base64.getEncoder().encodeToString(value) + "\"}";
        return send(false, "PUT", "/v1/kv/" + key, requestId(requestId), body.getBytes(StandardCharsets.UTF_8));
    }

    KvClient.Response delete(String key, String requestId) throws IOException {
        return send(false, "DELETE", "/v1/kv/" + key, requestId(requestId), null);
    }

    KvClient.Response get(String key, String requestId) throws IOException {
        return send(false, "GET", "/v1/kv/" + key, requestId(requestId), null);
    }

    KvClient.Response scan(String start, String end, int limit, String requestId) throws IOException {
        String path = "/v1/scan?start=" + URLEncoder.encode(start, StandardCharsets.UTF_8) + "&end="
                + URLEncoder.encode(end, StandardCharsets.UTF_8) + "&limit=" + limit;
        return send(false, "GET", path, requestId(requestId), null);
    }

    KvClient.Response flush(String requestId) throws IOException {
        return send(true, "POST", "/admin/v1/storage/flush", requestId(requestId), new byte[0]);
    }

    KvClient.Response compact(String requestId) throws IOException {
        return send(true, "POST", "/admin/v1/storage/compact", requestId(requestId), new byte[0]);
    }

    KvClient.Response resetStats() throws IOException {
        return send(true, "POST", "/admin/v1/storage/stats/reset", List.of(), new byte[0]);
    }

    Map<String, Object> storageStatus() throws IOException {
        return requireJson(send(true, "GET", "/admin/v1/storage/status", List.of(), null), "storage status");
    }

    Map<String, Object> nodeStatus() throws IOException {
        return requireJson(send(true, "GET", "/admin/v1/status", List.of(), null), "node status");
    }

    private static Map<String, Object> requireJson(KvClient.Response r, String what) {
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure(what + " request returned HTTP " + r.status());
        }
        return r.json();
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
}
