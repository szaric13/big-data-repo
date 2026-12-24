package dlsm.studenttests;

import dlsm.engine.JsonWriter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Upravljanje failpoint-ima preko admin API-ja (CP1 21.1, 26): {@code arm}, {@code awaitState} (ograničen rok i periodično
 * čitanje stanja, nikad fiksno spavanje), {@code release}, {@code disarm}, {@code clearAll}. Svaki korak i dokaz
 * (stanje pravila) ulazi u trag. {@link #cleanupQuietly()} je vremenski ograničeno i ne baca izuzetak.
 */
public final class FailpointClient {

    /** Zadati rok pauze na čvoru: pauza koja procuri ne može da blokira proces duže od ovoga (ni čišćenje). */
    public static final long DEFAULT_PAUSE_TIMEOUT_MS = 45_000;
    public static final long DEFAULT_AWAIT_MS = 15_000;

    /** Pravilo za {@code PUT /admin/v1/failpoints/{token}}. */
    public record Rule(String name, String action, long afterHits, int maxTriggers, Map<String, Object> filters,
                       Map<String, Object> parameters, long pauseTimeoutMs) {

        public static Rule of(String name, String action) {
            return new Rule(name, action, 0, 1, Map.of(), Map.of(), DEFAULT_PAUSE_TIMEOUT_MS);
        }

        public static Rule pause(String name) {
            return of(name, "PAUSE");
        }

        public static Rule crash(String name) {
            return of(name, "CRASH");
        }

        public Rule forRequest(String requestId) {
            Map<String, Object> f = new LinkedHashMap<>(filters);
            f.put("requestId", requestId);
            return new Rule(name, action, afterHits, maxTriggers, f, parameters, pauseTimeoutMs);
        }

        /** Dodaje filter po imenovanom ključu konteksta hook-a (npr. {@code tableId}); vrednost mora biti {@code Long}. */
        public Rule filter(String key, Object value) {
            Map<String, Object> f = new LinkedHashMap<>(filters);
            f.put(key, value);
            return new Rule(name, action, afterHits, maxTriggers, f, parameters, pauseTimeoutMs);
        }

        public Rule afterHits(long hits) {
            return new Rule(name, action, hits, maxTriggers, filters, parameters, pauseTimeoutMs);
        }

        public Rule maxTriggers(int n) {
            return new Rule(name, action, afterHits, n, filters, parameters, pauseTimeoutMs);
        }

        public Rule parameter(String key, Object value) {
            Map<String, Object> p = new LinkedHashMap<>(parameters);
            p.put(key, value);
            return new Rule(name, action, afterHits, maxTriggers, filters, p, pauseTimeoutMs);
        }

        public Rule pauseTimeoutMs(long ms) {
            return new Rule(name, action, afterHits, maxTriggers, filters, parameters, ms);
        }

        String toJson() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", name);
            m.put("action", action);
            m.put("afterHits", afterHits);
            m.put("maxTriggers", (long) maxTriggers);
            m.put("filters", new LinkedHashMap<>(filters));
            if (!parameters.isEmpty()) {
                m.put("parameters", new LinkedHashMap<>(parameters));
            }
            if ("PAUSE".equals(action)) {
                m.put("pauseTimeoutMs", pauseTimeoutMs);
            }
            return JsonWriter.write(m);
        }
    }

    private final KvClient kv;
    private final Trace trace;

    public FailpointClient(KvClient kv, Trace trace) {
        this.kv = kv;
        this.trace = trace;
    }

    /** Aktivira pravilo; neuspeh ako admin API ne vrati 200 (npr. nije {@code TEST_MODE}). @return stanje pravila */
    public Map<String, Object> arm(String token, Rule rule) throws IOException, InterruptedException {
        KvClient.Response r = kv.adminPut("/admin/v1/failpoints/" + token, rule.toJson());
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure("could not arm failpoint " + rule.name() + " (token " + token + "): HTTP " + r.status()
                    + (r.errorCode() != null ? " " + r.errorCode() : "") + " (the target needs TEST_MODE=true)");
        }
        trace.event("FAILPOINT", "action", "ARM", "token", token, "name", rule.name(), "failpointAction", rule.action(),
                "filters", new LinkedHashMap<>(rule.filters()), "state", String.valueOf(r.field("state")));
        return r.json();
    }

    public Map<String, Object> state(String token) throws IOException, InterruptedException {
        KvClient.Response r = kv.adminGet("/admin/v1/failpoints/" + token);
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure("failpoint state of " + token + " returned HTTP " + r.status());
        }
        return r.json();
    }

    /**
     * Čeka da pravilo dostigne traženo stanje ({@code TRIGGERED} dokazuje da je operacija stigla na hook). Periodično čita
     * stanje; {@code UNKNOWN} je odmah neuspeh (token nikad nije aktiviran), a istek roka javlja poslednje viđeno stanje.
     * Dokaz (poslednje stanje) ulazi u trag.
     */
    public Map<String, Object> awaitState(String token, String wanted, long budgetMs) throws Exception {
        long start = System.nanoTime();
        Map<String, Object> reached = Await.until("failpoint " + token + " to be " + wanted, budgetMs, () -> {
            KvClient.Response r = kv.adminGet("/admin/v1/failpoints/" + token);
            if (r.status() != 200 || r.json() == null) {
                return Await.Polled.pending("HTTP " + r.status());
            }
            Object st = r.field("state");
            if (wanted.equals(st)) {
                return Await.Polled.done(r.json());
            }
            if ("UNKNOWN".equals(st)) {
                throw new ScenarioFailure("failpoint token " + token + " is UNKNOWN (never armed or already removed)");
            }
            return Await.Polled.pending("state=" + st + " hits=" + r.field("hits") + " triggers=" + r.field("triggers"));
        });
        trace.event("FAILPOINT", "action", "AWAIT", "token", token, "wanted", wanted, "waitedMs", (System.nanoTime() - start) / 1_000_000L,
                "hits", reached.get("hits"), "triggers", reached.get("triggers"), "paused", reached.get("paused"));
        return reached;
    }

    /** Oslobađa jednu pauziranu operaciju. */
    public Map<String, Object> release(String token) throws IOException, InterruptedException {
        KvClient.Response r = kv.adminPost("/admin/v1/failpoints/" + token + "/release");
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure("release of failpoint " + token + " returned HTTP " + r.status());
        }
        trace.event("FAILPOINT", "action", "RELEASE", "token", token, "released", r.field("released"), "state", String.valueOf(r.field("state")));
        return r.json();
    }

    public boolean disarm(String token) throws IOException, InterruptedException {
        KvClient.Response r = kv.adminDelete("/admin/v1/failpoints/" + token);
        trace.event("FAILPOINT", "action", "DISARM", "token", token, "status", (long) r.status());
        return r.status() == 200 && Boolean.TRUE.equals(r.field("removed"));
    }

    /** {@code DELETE /admin/v1/failpoints}: uklanja sva pravila i oslobađa pauze. */
    public void clearAll() throws IOException, InterruptedException {
        KvClient.Response r = kv.adminDelete("/admin/v1/failpoints");
        trace.event("FAILPOINT", "action", "CLEAR_ALL", "status", (long) r.status());
        if (r.status() != 200) {
            throw new ScenarioFailure("clearing the failpoints returned HTTP " + r.status());
        }
    }

    /** Čišćenje posle uspeha i posle neuspeha: jedan ograničen pokušaj, greške se gutaju (čvor je možda već mrtav). */
    void cleanupQuietly() {
        try {
            new FailpointClient(kv.withTimeout(java.time.Duration.ofSeconds(3)), trace).clearAll();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException ignored) {
            // proces je možda već ubijen; sledeći korak čišćenja ga ubija
        }
    }
}
