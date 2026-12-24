package dlsm.server;

import dlsm.engine.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Pokretanje {@link NodeHost} na slučajnim portovima i pravi HTTP preko JDK HttpClient-a. */
final class NodeTestSupport {

    private NodeTestSupport() {
    }

    static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    record Resp(int status, String body, HttpHeaders headers) {
        @SuppressWarnings("unchecked")
        Map<String, Object> json() {
            return (Map<String, Object>) Json.parse(body);
        }

        String header(String name) {
            return headers.firstValue(name).orElse(null);
        }

        Object get(String field) {
            return json().get(field);
        }
    }

    static NodeConfig config(Path dir, boolean testMode) {
        return new NodeConfig("standalone", dir, testMode, 0, 0, 1 << 20, 4);
    }

    static NodeHost start(NodeConfig config, Map<String, String> env) throws IOException {
        Function<String, String> f = env::get;
        NodeHost host = new NodeHost(config, f);
        host.start();
        return host;
    }

    /** Pokreće čvor i čeka READY (ili FAILED) najviše 20 s, što je i referentni budžet za standalone spremnost. */
    static NodeHost startAndSettle(NodeConfig config, Map<String, String> env) throws Exception {
        NodeHost host = start(config, env);
        host.awaitSettled(20_000);
        return host;
    }

    static String bootstrap(String rulesJson) {
        return Base64.getEncoder().encodeToString(rulesJson.getBytes(StandardCharsets.UTF_8));
    }

    static Resp call(int port, String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(30));
        for (int i = 0; i + 1 < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> r = CLIENT.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(), r.body(), r.headers());
    }

    static Resp pub(NodeHost h, String method, String path, String body, String... headers) throws Exception {
        return call(h.publicPort(), method, path, body, headers);
    }

    static Resp admin(NodeHost h, String method, String path, String... headers) throws Exception {
        return call(h.adminPort(), method, path, null, headers);
    }

    static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    static String valueBody(String base64) {
        return "{\"value\":\"" + base64 + "\"}";
    }

    static Resp put(NodeHost h, String key, String text) throws Exception {
        return pub(h, "PUT", "/v1/kv/" + key, valueBody(b64(text)));
    }

    static List<Object> list(Object o) {
        @SuppressWarnings("unchecked")
        List<Object> l = (List<Object>) o;
        return l;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o) {
        return (Map<String, Object>) o;
    }
}
