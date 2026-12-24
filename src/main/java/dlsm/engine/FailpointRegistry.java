package dlsm.engine;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Registar failpoint-a (Project_Info odeljak 21, CP1 odeljak 26). Java API koji će HTTP sloj kasnije pozivati.
 *
 * <p><b>Brave.</b> Registar ima JEDNU sopstvenu bravu ({@code lock}) i NIKAD ne dodiruje {@code engineLock} ni
 * {@code maintenanceLock}: mutacija koja stoji na PAUSE drži engine write lock, a {@code arm/state/release/clearAll}
 * i tada moraju da odgovore. Registarska brava je list: drži se samo za kratko ažuriranje brojača, nikad tokom
 * čekanja pauze, poziva crasher-a ili bilo kog poziva u engine.
 *
 * <p><b>Brza putanja.</b> Onemogućen registar (van testnog režima) vraća iz {@code hit} na prvoj liniji; omogućen
 * registar bez pravila za dato ime radi jedno čitanje volatile mape. Obe putanje bez alokacija.
 */
public final class FailpointRegistry {

    /** Izlazni kod procesa pri CRASH (kao posle SIGKILL). */
    public static final int CRASH_EXIT_CODE = 137;
    public static final String DEFAULT_IO_ERROR_CODE = "INJECTED_IO_ERROR";
    public static final String DEFAULT_RETURN_ERROR_CODE = "INJECTED_ERROR";

    /** Zamenjiv "crasher": produkcija {@link #HALT}; testovi simuliraju pad (snimak diska + prekid operacije). */
    @FunctionalInterface
    public interface Crasher {
        /** Ne sme da se vrati normalno: posle povratka registar baca {@link IllegalStateException}. */
        void crash(String failpointName, String token);
    }

    /** Odmah zaustavlja proces, bez shutdown hook-ova i bez urednog čišćenja. */
    public static final Crasher HALT = (name, token) -> Runtime.getRuntime().halt(CRASH_EXIT_CODE);

    /** Onemogućen registar: {@code arm} je odbijen, {@code hit} nema nikakav uticaj. */
    public static final FailpointRegistry DISABLED = new FailpointRegistry(false, HALT);

    public enum Status { ARMED, TRIGGERED, RELEASED, EXHAUSTED, UNKNOWN }

    /**
     * Pravilo. {@code afterHits}: broj poklapajućih dolazaka koji se preskaču (0: prvi poklapajući aktivira).
     * {@code maxTriggers}: najviše aktiviranja (podrazumevano 1). {@code filters}: ključ konteksta -> vrednost
     * (poklapanje: sva navedena polja jednaka; izostavljen filter prihvata sve). {@code errorCode}: {@code null}
     * znači podrazumevanu šifru akcije. {@code parameters}: npr. {@code prefixBytes}.
     */
    public record Rule(String name, FailpointAction action, long afterHits, int maxTriggers,
                       Map<String, Object> filters, String errorCode, long pauseTimeoutMs,
                       Map<String, Object> parameters) {
        public static final int DEFAULT_MAX_TRIGGERS = 1;
        public static final long DEFAULT_PAUSE_TIMEOUT_MS = 30_000;

        public Rule {
            filters = filters == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(filters));
            parameters = parameters == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
        }

        public static Rule of(String name, FailpointAction action) {
            return new Rule(name, action, 0, DEFAULT_MAX_TRIGGERS, Map.of(), null, DEFAULT_PAUSE_TIMEOUT_MS, Map.of());
        }

        public Rule afterHits(long n) {
            return new Rule(name, action, n, maxTriggers, filters, errorCode, pauseTimeoutMs, parameters);
        }

        public Rule maxTriggers(int n) {
            return new Rule(name, action, afterHits, n, filters, errorCode, pauseTimeoutMs, parameters);
        }

        public Rule filter(String key, Object value) {
            Map<String, Object> m = new LinkedHashMap<>(filters);
            m.put(key, value);
            return new Rule(name, action, afterHits, maxTriggers, m, errorCode, pauseTimeoutMs, parameters);
        }

        public Rule errorCode(String code) {
            return new Rule(name, action, afterHits, maxTriggers, filters, code, pauseTimeoutMs, parameters);
        }

        public Rule pauseTimeoutMs(long ms) {
            return new Rule(name, action, afterHits, maxTriggers, filters, errorCode, ms, parameters);
        }

        public Rule parameter(String key, Object value) {
            Map<String, Object> m = new LinkedHashMap<>(parameters);
            m.put(key, value);
            return new Rule(name, action, afterHits, maxTriggers, filters, errorCode, pauseTimeoutMs, m);
        }
    }

    /**
     * Stanje pravila. {@code hits}: poklapajući dolasci; {@code triggers}: aktiviranja; {@code paused}: operacije
     * koje trenutno stoje; {@code released}/{@code timedOut}: kako su pauze završile. {@code details}: npr. za
     * {@code wal.after-record-prefix} stvarni {@code frameLength} i izabrani {@code prefixBytes}.
     */
    public record State(String token, Status status, String name, FailpointAction action, long hits, long triggers,
                        int paused, long released, long timedOut, long afterHits, int maxTriggers,
                        Map<String, Object> details) {
    }

    public record CatalogEntry(String name, java.util.Set<FailpointAction> actions) {
    }

    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private static final class Pause {
        final CountDownLatch latch = new CountDownLatch(1);
        boolean released;
    }

    private enum PauseEnd { RELEASED, TIMED_OUT }

    private static final class Entry {
        final String token;
        final Rule rule;
        final String errorCode;
        final Map<String, Object> filters;   // normalizovane vrednosti (String, Boolean, Long)
        long hits;
        long triggers;
        long released;
        long timedOut;
        PauseEnd lastEnd;
        /** Pravilo je potrošeno ({@code triggers == maxTriggers}) a stigao je poklapajući pogodak koji se ignoriše. */
        boolean ignoredHit;
        boolean removed;
        /** PAUSE aktiviranja koja su stigla ali još nisu ušla u pauzu (npr. prefiks okvira se tek upisuje). */
        int arriving;
        final ArrayDeque<Pause> paused = new ArrayDeque<>();
        final Map<String, Object> details = new LinkedHashMap<>();

        Entry(String token, Rule rule, String errorCode, Map<String, Object> filters) {
            this.token = token;
            this.rule = rule;
            this.errorCode = errorCode;
            this.filters = filters;
        }
    }

    /** Aktiviranje jednog dolaska: ostaje samo da se akcija izvrši ({@link #run()}). */
    static final class Activation {
        private final FailpointRegistry registry;
        private final Entry entry;
        private final Pause pause;

        private Activation(FailpointRegistry registry, Entry entry, Pause pause) {
            this.registry = registry;
            this.entry = entry;
            this.pause = pause;
        }

        /**
         * Samo za {@code wal.after-record-prefix}: dužina prefiksa okvira. Uzima se iz parametra {@code prefixBytes};
         * ako ga nema, deterministički {@code max(1, frameLength / 2)}. Mora biti u {@code 1..frameLength-1}, inače
         * se aktiviranje otkazuje PRE ikakvog upisa. Izabrana vrednost i dužina okvira ulaze u stanje pravila.
         */
        int prefixBytes(int frameLength) {
            Object configured = entry.rule.parameters().get("prefixBytes");
            long n = configured == null ? Math.max(1, frameLength / 2) : ((Number) configured).longValue();
            synchronized (registry.lock) {
                entry.details.put("frameLength", frameLength);
                entry.details.put("prefixBytes", n);
            }
            if (n < 1 || n > frameLength - 1) {
                abandon();
                throw new FailpointException("INVALID_PREFIX_BYTES", entry.rule.name(), "prefixBytes " + n
                        + " is outside 1.." + (frameLength - 1) + " for a frame of " + frameLength + " bytes");
            }
            return (int) n;
        }

        /** Otkazuje aktiviranje koje nikad neće biti izvršeno (ne ostavlja pauzu koja niko ne čeka). */
        /** Upis prefiksa nije uspeo pre pauze: aktiviranje se otkazuje. */
        void cancel() {
            abandon();
        }

        private void abandon() {
            if (pause != null) {
                synchronized (registry.lock) {
                    entry.arriving--;
                }
            }
        }

        /**
         * Pauza postaje vidljiva (TRIGGERED, {@code paused}) tek ovde, kada operacija stvarno staje: za
         * {@code wal.after-record-prefix} to je POSLE upisa prefiksa, pa posmatrač koji vidi TRIGGERED sigurno vidi
         * i prefiks u fajlu. Pravilo uklonjeno u međuvremenu ne pauzira nikoga.
         */
        private void engage() {
            synchronized (registry.lock) {
                entry.arriving--;
                if (entry.removed) {
                    pause.released = true;
                    pause.latch.countDown();
                }
                entry.paused.add(pause);
            }
        }

        void run() throws IOException {
            switch (entry.rule.action()) {
                case PAUSE -> runPause();
                case CRASH -> {
                    registry.crasher.crash(entry.rule.name(), entry.token);
                    throw new IllegalStateException("the crasher returned after CRASH at " + entry.rule.name());
                }
                case IO_ERROR -> throw new InjectedIoException(entry.errorCode, entry.rule.name());
                case RETURN_ERROR -> throw new FailpointException(entry.errorCode, entry.rule.name(),
                        "failpoint " + entry.rule.name() + " returned error " + entry.errorCode);
            }
        }

        private void runPause() {
            engage();
            boolean signalled;
            try {
                signalled = pause.latch.await(entry.rule.pauseTimeoutMs(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                synchronized (registry.lock) {
                    entry.paused.remove(pause);
                }
                throw new FailpointException("FAILPOINT_INTERRUPTED", entry.rule.name(),
                        "interrupted while paused at " + entry.rule.name());
            }
            synchronized (registry.lock) {
                entry.paused.remove(pause);
                if (pause.released) {              // release() i istek roka se odlučuju pod istom bravom
                    entry.released++;
                    entry.lastEnd = PauseEnd.RELEASED;
                    return;
                }
                entry.timedOut++;
                entry.lastEnd = PauseEnd.TIMED_OUT;
            }
            throw new FailpointTimeoutException(entry.rule.name(), entry.rule.pauseTimeoutMs());
        }
    }

    private final boolean enabled;
    private final Crasher crasher;
    private final Object lock = new Object();
    private final Map<String, Entry> byToken = new LinkedHashMap<>();   // čuva lock
    private volatile Map<String, Entry[]> byName = Map.of();            // kopija pri promeni: čitanje bez brave

    private FailpointRegistry(boolean enabled, Crasher crasher) {
        this.enabled = enabled;
        this.crasher = Objects.requireNonNull(crasher, "crasher");
    }

    /** Omogućen registar (testni režim) sa pravim crasher-om ({@link #HALT}). */
    public static FailpointRegistry enabled() {
        return new FailpointRegistry(true, HALT);
    }

    /** Omogućen registar sa zamenjivim crasher-om (testovi). */
    public static FailpointRegistry enabled(Crasher crasher) {
        return new FailpointRegistry(true, crasher);
    }

    public boolean isEnabled() {
        return enabled;
    }

    // ---------------- upravljanje ----------------

    /**
     * Aktivira pravilo pod tokenom. Isti token zamenjuje prethodno pravilo (PUT je idempotentan; pauze zamenjenog
     * pravila se oslobađaju).
     *
     * @throws FailpointsDisabledException van testnog režima
     * @throws FailpointConfigException    nevažeći token, ime, akcija, parametar ili filter
     */
    public void arm(String token, Rule rule) {
        if (!enabled) {
            throw new FailpointsDisabledException();
        }
        Entry entry = validate(token, rule);
        synchronized (lock) {
            Entry previous = byToken.put(token, entry);
            if (previous != null) {
                retire(previous);
            }
            rebuildIndex();
        }
    }

    /** Stanje pravila; nepoznat (ili uklonjen) token daje {@link Status#UNKNOWN}. */
    public State state(String token) {
        synchronized (lock) {
            Entry e = byToken.get(token);
            if (e == null) {
                return new State(token, Status.UNKNOWN, null, null, 0, 0, 0, 0, 0, 0, 0, Map.of());
            }
            Status status;
            if (!e.paused.isEmpty()) {
                status = Status.TRIGGERED;              // PAUSE: do release-a (ili isteka pauze)
            } else if (e.triggers - e.arriving == 0) {
                status = Status.ARMED;           // nijedno aktiviranje još nije stvarno počelo
            } else if (e.rule.action() == FailpointAction.PAUSE) {
                // pauza je završena: istekla = EXHAUSTED, oslobođena = RELEASED
                status = e.lastEnd == PauseEnd.TIMED_OUT ? Status.EXHAUSTED : Status.RELEASED;
            } else {
                // IO_ERROR / RETURN_ERROR / CRASH ostaju TRIGGERED dok se pravilo ne ukloni ili ne stigne naredni
                // pogodak; EXHAUSTED tek kad je pravilo potrošeno i taj naredni pogodak se ignoriše
                status = e.ignoredHit ? Status.EXHAUSTED : Status.TRIGGERED;
            }
            return new State(token, status, e.rule.name(), e.rule.action(), e.hits, e.triggers, e.paused.size(),
                    e.released, e.timedOut, e.rule.afterHits(), e.rule.maxTriggers(),
                    Collections.unmodifiableMap(new LinkedHashMap<>(e.details)));
        }
    }

    /** Nastavlja JEDNU pauziranu operaciju pravila (najstariju). {@code true} ako je neka bila pauzirana. */
    public boolean release(String token) {
        synchronized (lock) {
            Entry e = byToken.get(token);
            if (e == null) {
                return false;
            }
            for (Pause p : e.paused) {
                if (!p.released) {
                    p.released = true;
                    p.latch.countDown();
                    return true;
                }
            }
            return false;
        }
    }

    /** Deaktivira jedno pravilo (njegove pauze se oslobađaju). {@code true} ako je postojalo. */
    public boolean disarm(String token) {
        synchronized (lock) {
            Entry e = byToken.remove(token);
            if (e == null) {
                return false;
            }
            retire(e);
            rebuildIndex();
            return true;
        }
    }

    /** Uklanja sva pravila i oslobađa sve pauze (čišćenje posle testa). */
    public void clearAll() {
        synchronized (lock) {
            for (Entry e : byToken.values()) {
                retire(e);
            }
            byToken.clear();
            rebuildIndex();
        }
    }

    /** Katalog: ime + podržane akcije za SVA implementirana imena (merodavan izvor za testove). */
    public List<CatalogEntry> catalog() {
        List<CatalogEntry> out = new ArrayList<>();
        for (Failpoints.Spec s : Failpoints.all()) {
            out.add(new CatalogEntry(s.name(), s.actions()));
        }
        return out;
    }

    /** Identitet čvora za log zapise; postavlja ga Engine pri otvaranju (registar sam nema pojam čvora). */
    private volatile String nodeId;

    void nodeId(String id) {
        this.nodeId = id;
    }

    // ---------------- hook-ovi (zovu ih Engine i pomoćne klase) ----------------

    /** Hook bez I/O: sme da baci samo neproveren izuzetak. */
    void hit(String name, String requestId) {
        if (!enabled) {
            return;
        }
        Activation a = arrive(name, requestId, null, 0);
        if (a != null) {
            runUnchecked(a, name);
        }
    }

    void hit(String name, String requestId, String key, long value) {
        if (!enabled) {
            return;
        }
        Activation a = arrive(name, requestId, key, value);
        if (a != null) {
            runUnchecked(a, name);
        }
    }

    /** Hook na pozivu skladišta: {@code IO_ERROR} baca {@link InjectedIoException} na mestu poziva B. */
    void hitIo(String name, String requestId, String key, long value) throws IOException {
        if (!enabled) {
            return;
        }
        Activation a = arrive(name, requestId, key, value);
        if (a != null) {
            a.run();
        }
    }

    /** Dolazak bez izvršenja akcije; {@code null} ako nijedno pravilo ne aktivira. Za {@code wal.after-record-prefix}. */
    Activation arrive(String name, String requestId, String key, long value) {
        if (!enabled) {
            return null;
        }
        Entry[] entries = byName.get(name);
        if (entries == null) {
            return null;
        }
        Activation result = null;
        Entry fired = null;
        synchronized (lock) {
            for (Entry e : entries) {
                if (e.removed || !matches(e, requestId, key, value)) {
                    continue;
                }
                e.hits++;
                if (e.hits > e.rule.afterHits() && e.triggers >= e.rule.maxTriggers()) {
                    e.ignoredHit = true;               // potrošeno pravilo: novi pogodak se ignoriše
                }
                if (result == null && e.hits > e.rule.afterHits() && e.triggers < e.rule.maxTriggers()) {
                    e.triggers++;
                    Pause pause = null;
                    if (e.rule.action() == FailpointAction.PAUSE) {
                        pause = new Pause();
                        e.arriving++;            // u e.paused ulazi tek u engage()
                    }
                    result = new Activation(this, e, pause);
                    fired = e;
                }
            }
        }
        if (fired != null) {
            if (key == null) {
                StructuredLog.emit(System.Logger.Level.INFO, "failpoint.triggered", "nodeId", nodeId,
                        "failpoint", name, "failpointAction", fired.rule.action().name(), "requestId", requestId,
                        "partitionId", 0L, "epoch", 0L);
            } else {
                StructuredLog.emit(System.Logger.Level.INFO, "failpoint.triggered", "nodeId", nodeId,
                        "failpoint", name, "failpointAction", fired.rule.action().name(), "requestId", requestId,
                        "partitionId", 0L, "epoch", 0L, key, value);
            }
        }
        return result;
    }

    private static void runUnchecked(Activation a, String name) {
        try {
            a.run();
        } catch (IOException e) {
            throw new IllegalStateException("IO_ERROR is not supported at " + name, e);
        }
    }

    private static boolean matches(Entry e, String requestId, String key, long value) {
        for (Map.Entry<String, Object> f : e.filters.entrySet()) {
            String k = f.getKey();
            Object want = f.getValue();
            if (k.equals(Failpoints.KEY_REQUEST_ID)) {
                if (!want.equals(requestId)) {
                    return false;
                }
            } else if (k.equals(Failpoints.KEY_PARTITION_ID) || k.equals(Failpoints.KEY_EPOCH)) {
                if (!(want instanceof Long l) || l != 0) {      // jedna sintetička particija i epoha, obe 0
                    return false;
                }
            } else if (k.equals(key)) {
                if (!(want instanceof Long l) || l != value) {
                    return false;
                }
            } else {
                return false;
            }
        }
        return true;
    }

    // ---------------- unutrašnje ----------------

    /** Poziva se pod {@code lock}. */
    private void retire(Entry e) {
        e.removed = true;
        for (Pause p : e.paused) {
            if (!p.released) {
                p.released = true;
                p.latch.countDown();
            }
        }
    }

    /** Poziva se pod {@code lock}. */
    private void rebuildIndex() {
        Map<String, List<Entry>> tmp = new HashMap<>();
        for (Entry e : byToken.values()) {
            tmp.computeIfAbsent(e.rule.name(), k -> new ArrayList<>()).add(e);
        }
        Map<String, Entry[]> next = new HashMap<>();
        tmp.forEach((k, v) -> next.put(k, v.toArray(new Entry[0])));
        byName = next;
    }

    private static Entry validate(String token, Rule rule) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            throw new FailpointConfigException("token must match [A-Za-z0-9._-]{1,128}");
        }
        Objects.requireNonNull(rule, "rule");
        if (rule.name() == null || rule.action() == null) {
            throw new FailpointConfigException("name and action are required");
        }
        Failpoints.Spec spec = Failpoints.spec(rule.name());
        if (spec == null) {
            throw new FailpointConfigException("unknown failpoint name: " + rule.name());
        }
        if (!spec.actions().contains(rule.action())) {
            throw new FailpointConfigException("failpoint " + rule.name() + " does not support " + rule.action()
                    + "; supported: " + spec.actions());
        }
        if (rule.afterHits() < 0) {
            throw new FailpointConfigException("afterHits must be >= 0");
        }
        if (rule.maxTriggers() < 1) {
            throw new FailpointConfigException("maxTriggers must be >= 1");
        }
        if (rule.pauseTimeoutMs() < 1) {
            throw new FailpointConfigException("pauseTimeoutMs must be >= 1");
        }
        String code = rule.errorCode();
        if (code != null && code.isEmpty()) {
            throw new FailpointConfigException("errorCode must not be empty");
        }
        if (code == null) {
            code = rule.action() == FailpointAction.IO_ERROR ? DEFAULT_IO_ERROR_CODE : DEFAULT_RETURN_ERROR_CODE;
        }
        // Filter sme da imenuje bilo koji ključ (zajednički API deli primere sa drugim servisima, npr. partitionId).
        // Ako kontekst hook-a nema taj ključ, pravilo se jednostavno nikad ne poklapa.
        Map<String, Object> filters = new LinkedHashMap<>();
        for (Map.Entry<String, Object> f : rule.filters().entrySet()) {
            if (f.getKey() == null || f.getKey().isEmpty()) {
                throw new FailpointConfigException("filter keys must be non-empty");
            }
            filters.put(f.getKey(), normalizeFilterValue(f.getKey(), f.getValue()));
        }
        for (Map.Entry<String, Object> p : rule.parameters().entrySet()) {
            if (!p.getKey().equals("prefixBytes") || !rule.name().equals(Failpoints.WAL_AFTER_RECORD_PREFIX)) {
                throw new FailpointConfigException("unsupported parameter '" + p.getKey() + "' for " + rule.name());
            }
            Object v = p.getValue();
            if (!(v instanceof Number n) || n.longValue() != n.doubleValue() || n.longValue() < 1
                    || n.longValue() > Integer.MAX_VALUE) {
                throw new FailpointConfigException("prefixBytes must be an integer >= 1");
            }
        }
        // parametri se čuvaju kao celi brojevi
        Map<String, Object> params = new LinkedHashMap<>();
        rule.parameters().forEach((k, v) -> params.put(k, ((Number) v).longValue()));
        Rule normalized = new Rule(rule.name(), rule.action(), rule.afterHits(), rule.maxTriggers(),
                rule.filters(), rule.errorCode(), rule.pauseTimeoutMs(), params);
        return new Entry(token, normalized, code, filters);
    }

    private static Object normalizeFilterValue(String key, Object v) {
        if (v instanceof String || v instanceof Boolean) {
            return v;
        }
        if (v instanceof Number n) {
            if (n.longValue() != n.doubleValue()) {
                throw new FailpointConfigException("filter '" + key + "' must be an integer when numeric");
            }
            return n.longValue();
        }
        throw new FailpointConfigException("filter '" + key + "' must be a string, a number or a boolean");
    }
}
