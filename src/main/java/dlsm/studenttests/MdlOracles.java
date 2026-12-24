package dlsm.studenttests;

import dlsm.studenttests.FlushOracles.ManifestView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static dlsm.studenttests.ScenarioSupport.*;

/**
 * Oracle za CP1-MDL-001 (odeljak 29.6): ČISTE funkcije nad opažanjima (odgovori, snimci statusa, izlazi inspector-a), bez mreže i procesa, pa ih
 * {@code MdlOraclesSelfCheckTest} hrani FABRIKOVANIM pogrešnim opažanjima. Referentni model je {@link ReferenceModel} (TreeMap): ne koristi nijednu
 * klasu engine-a, pa deljenje produkcionog spajanja/WAL-a/SSTable-a ne može proizvesti istu grešku sa obe strane poređenja.
 *
 * <p>Svaka greška nosi redni broj operacije (od nule), seed, digest modela, generaciju manifesta i poslednjih 100 operacija ({@link MdlFailure}),
 * pa se razilaženje ponovo pronalazi bez smanjivanja slučaja.
 */
final class MdlOracles {

    private MdlOracles() {
    }

    // ================================================================================================================
    // neuspeh sa dijagnostikom za ponavljanje
    // ================================================================================================================

    /** {@link ScenarioFailure} koji nosi detalje iz zahteva ponovljivosti (seed, indeks, poslednjih 100 operacija, digest modela, generacija). */
    static final class MdlFailure extends ScenarioFailure {
        private static final long serialVersionUID = 1L;
        private final transient Map<String, Object> details;

        MdlFailure(String message, Map<String, Object> details) {
            super(message);
            this.details = details;
        }

        Map<String, Object> details() {
            return details;
        }
    }

    /** Čitač za provere celog prostora ključeva (mreža u scenariju, fabrikovan u samoproveri). */
    interface Reader {
        KvClient.Response get(String key, String requestId) throws Exception;

        KvClient.Response scan(String start, String end, int limit, String requestId) throws Exception;
    }

    // ================================================================================================================
    // sesija: referentni model + provera svakog opažanja
    // ================================================================================================================

    /**
     * Stanje jednog izvršavanja: nezavisan model, broj potvrđenih mutacija i prsten od poslednjih 100 operacija. Model se menja TEK posle uspešnog
     * odgovora; svako čitanje se poredi ODMAH (neslaganje je neuspeh na tom indeksu, bez obzira na to da li se konačno stanje kasnije poklapa).
     */
    static final class Session {
        static final int RECENT = 100;

        private final long seed;
        private final ReferenceModel model = new ReferenceModel();
        private final Deque<String> recent = new ArrayDeque<>();
        private long accepted;
        private int position = -1;
        private long manifestGeneration = -1;

        Session(long seed) {
            this.seed = seed;
        }

        ReferenceModel model() {
            return model;
        }

        long acceptedMutations() {
            return accepted;
        }

        /** Indeks operacije u toku (od nule); kontrolni koraci (održavanje, provera posle restarta) dobijaju indeks operacije koja im sledi. */
        void at(int index) {
            this.position = index;
        }

        int position() {
            return position;
        }

        void manifestGeneration(long generation) {
            this.manifestGeneration = generation;
        }

        long manifestGeneration() {
            return manifestGeneration;
        }

        void record(String line) {
            if (recent.size() == RECENT) {
                recent.removeFirst();
            }
            recent.addLast(line);
        }

        List<String> recent() {
            return new ArrayList<>(recent);
        }

        String digest() {
            return modelDigest(model);
        }

        MdlFailure failure(String what, String message) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("seed", Seed.toText(seed));
            d.put("operationIndex", (long) position);
            d.put("operation", what);
            d.put("message", message);
            d.put("modelDigest", digest());
            d.put("modelKeys", (long) model.size());
            d.put("acceptedMutations", accepted);
            d.put("manifestGeneration", manifestGeneration < 0 ? null : manifestGeneration);
            d.put("lastOperations", new ArrayList<Object>(recent));
            return new MdlFailure("op #" + position + " " + what + ": " + message + " [seed " + Seed.toText(seed) + ", model sha256 "
                    + digest().substring(0, 16) + ", manifest generation " + (manifestGeneration < 0 ? "?" : manifestGeneration) + ", "
                    + accepted + " accepted mutations; last " + Math.min(RECENT, recent.size()) + " operations are in the trace]", d);
        }

        private void guard(String what, Runnable check) {
            try {
                check.run();
            } catch (MdlFailure f) {
                throw f;
            } catch (ScenarioFailure f) {
                throw failure(what, f.getMessage());
            }
        }

        /** PUT: uspešan odgovor, pa (i tek tada) model. */
        void put(String key, byte[] value, KvClient.Response r, String rid) {
            String what = "PUT " + key + " len=" + value.length;
            record("op " + position + " " + what + " -> HTTP " + r.status());
            guard(what, () -> expectOk(r, rid, what));
            model.put(key, value);
            accepted++;
        }

        void delete(String key, KvClient.Response r, String rid) {
            String what = "DELETE " + key;
            record("op " + position + " " + what + " -> HTTP " + r.status());
            guard(what, () -> expectOk(r, rid, what));
            model.delete(key);
            accepted++;
        }

        /** Svaka potvrđena mutacija troši TAČNO jedan redni broj, a čitanja i odbijeni zahtevi nijedan: nextSequence == 1 + broj potvrđenih. */
        void sequence(long nextSequence) {
            guard("sequence after op " + position, () -> sequenceCheck(accepted, nextSequence));
        }

        void get(String key, KvClient.Response r, String rid) {
            String what = "GET " + key;
            record("op " + position + " " + what + " -> HTTP " + r.status());
            guard(what, () -> {
                byte[] expected = model.get(key);
                if (expected == null) {
                    expectNotFound(r, rid, what);
                } else {
                    expectValue(r, rid, expected, what);
                }
            });
        }

        void scan(String start, String end, int limit, KvClient.Response r, String rid) {
            String what = "SCAN [" + start + "," + end + ") limit " + limit;
            record("op " + position + " " + what + " -> HTTP " + r.status());
            guard(what, () -> checkScan(r, rid, model.scan(start, end, limit), what));
        }

        /**
         * Završni oracle posle svakog restarta i na kraju: tačan GET za CEO prostor ključeva i skeniranja po delovima (poluotvoreni intervali
         * koji se nadovezuju, sa limitom 1000 i sa limitom jednakim veličini dela) i celim opsegom.
         *
         * @return broj poslatih zahteva
         */
        int verifyAll(String when, List<String> keys, int chunk, Reader reader, java.util.function.Supplier<String> requestIds) throws Exception {
            int requests = 0;
            for (String key : keys) {
                String rid = requestIds.get();
                KvClient.Response r = reader.get(key, rid);
                String what = when + " GET " + key;
                record(what + " -> HTTP " + r.status());
                guard(what, () -> {
                    byte[] expected = model.get(key);
                    if (expected == null) {
                        expectNotFound(r, rid, what);
                    } else {
                        expectValue(r, rid, expected, what);
                    }
                });
                requests++;
            }
            for (int i = 0; i < keys.size(); i += chunk) {
                String start = keys.get(i);
                String end = i + chunk < keys.size() ? keys.get(i + chunk) : MdlPlan.TOP;
                for (int limit : new int[] {1000, chunk}) {
                    String rid = requestIds.get();
                    KvClient.Response r = reader.scan(start, end, limit, rid);
                    String what = when + " SCAN [" + start + "," + end + ") limit " + limit;
                    record(what + " -> HTTP " + r.status());
                    guard(what, () -> checkScan(r, rid, model.scan(start, end, limit), what));
                    requests++;
                }
            }
            String rid = requestIds.get();
            KvClient.Response whole = reader.scan(MdlPlan.BOTTOM, MdlPlan.TOP, 1000, rid);
            String what = when + " SCAN whole range";
            record(what + " -> HTTP " + whole.status());
            guard(what, () -> checkScan(whole, rid, model.scan(MdlPlan.BOTTOM, MdlPlan.TOP, 1000), what));
            return requests + 1;
        }
    }

    static void sequenceCheck(long accepted, long nextSequence) {
        if (nextSequence != accepted + 1) {
            throw new ScenarioFailure("nextSequence is " + nextSequence + " after " + accepted + " accepted mutations, expected exactly "
                    + (accepted + 1) + " (one sequence number per accepted mutation, none for reads or rejected requests; a collision or a gap "
                    + "breaks the total order of I3)");
        }
    }

    /** SHA-256 modela: za svaki ključ po redu ključ, dužina i SHA-256 vrednosti (vrednosti korisnika se ne ispisuju). */
    static String modelDigest(ReferenceModel model) {
        StringBuilder sb = new StringBuilder();
        for (ReferenceModel.Entry e : model.scan(MdlPlan.BOTTOM, MdlPlan.TOP, Integer.MAX_VALUE)) {
            sb.append(e.key()).append(':').append(e.value().length).append(':').append(KvClient.sha256(e.value())).append('\n');
        }
        return MdlPlan.utf8Sha(sb.toString());
    }

    // ================================================================================================================
    // fizički snimak (pre i posle odbijenog zahteva)
    // ================================================================================================================

    private static final List<String> SNAPSHOT_COUNTERS = List.of("walAppendAttempts", "walAppendsCompleted", "walForceAttempts",
            "walForcesSucceeded", "walBytesWritten", "flushAttempts", "flushPublications", "compactionAttempts", "compactionPublications");

    /**
     * Redni broj, WAL (status i stvarne veličine fajlova na disku), MemTable stanje i manifest u jednom trenutku. {@code walFileSizes} su
     * stvarne veličine {@code wal-*.log} fajlova (nezavisne od onoga što status tvrdi); {@code null} u samoproverama koje diskom ne raspolažu.
     */
    record Snapshot(Map<String, Object> fields) {

        static Snapshot of(Map<String, Object> storage, Map<String, Object> node, Map<String, Long> walFileSizes) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("lifecycle", storage.get("lifecycle"));
            f.put("engineMode", storage.get("engineMode"));
            f.put("nextSequence", storage.get("nextSequence"));
            Map<String, Object> p0 = partition0(node);
            f.put("lastAcceptedSequence", p0.get("lastAcceptedSequence"));
            f.put("lastDurableSequence", p0.get("lastDurableSequence"));
            f.put("activeMemtable", storage.get("activeMemtable"));
            f.put("immutableMemtable", storage.get("immutableMemtable"));
            f.put("walSegments", storage.get("walSegments"));
            f.put("manifest", storage.get("manifest"));
            f.put("sstables", storage.get("sstables"));
            Map<String, Object> stats = stats(storage);
            for (String c : SNAPSHOT_COUNTERS) {
                f.put("stats." + c, stats.get(c));
            }
            if (walFileSizes != null) {
                f.put("walFilesOnDisk", new LinkedHashMap<String, Object>(walFileSizes));
            }
            return new Snapshot(f);
        }

        /** Prvo polje u kome se snimci razlikuju (opis), ili {@code null} ako su jednaki. */
        String firstDifference(Snapshot other) {
            for (Map.Entry<String, Object> e : fields.entrySet()) {
                Object o = other.fields.get(e.getKey());
                if (!java.util.Objects.equals(e.getValue(), o)) {
                    return e.getKey() + " was " + e.getValue() + ", now " + o;
                }
            }
            return null;
        }
    }

    /** Odbijen zahtev ne sme da promeni NIŠTA od fizičkog stanja: redni broj, WAL (bajtove), MemTable i manifest. */
    static void unchanged(Snapshot before, Snapshot after, String label) {
        String d = before.firstDifference(after);
        if (d != null) {
            throw new ScenarioFailure(label + ": the rejected request changed the physical state: " + d
                    + " (a 400 must append no WAL byte and change no sequence number, MemTable or manifest)");
        }
    }

    // ================================================================================================================
    // odbijeni zahtevi (faza validacije)
    // ================================================================================================================

    /** Jedan neispravan zahtev. {@code requestId} je poslat ID ({@code null} ako se ne šalje); {@code validRequestId} kaže da ga server mora vratiti. */
    record Reject(String label, String method, String pathAndQuery, List<String[]> headers, byte[] body, String code,
                  String requestId, boolean validRequestId) {
    }

    private static final String VALUE_OK = "{\"value\":\"QQ==\"}";
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private static byte[] utf8(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static List<String[]> idHeader(String id) {
        return new ArrayList<>(List.<String[]>of(new String[] {"X-Request-Id", id}));
    }

    private static List<String[]> withHeader(String id, String name, String value) {
        List<String[]> h = idHeader(id);
        h.add(new String[] {name, value});
        return h;
    }

    /**
     * Faza validacije (29.6): neispravan Base64, nevažeći/preveliki ključevi, vrednost jedan bajt iznad maksimuma (262 145 bajtova), nevažeće
     * granice i limiti skeniranja, nevažeći timeout i zaglavlje. Duži ključevi i znaci su izvedeni iz seed-a; sve ostalo je fiksna tablica.
     */
    static List<Reject> rejections(long seed, java.util.function.Function<String, String> requestIdFor) {
        java.util.SplittableRandom rnd = new java.util.SplittableRandom(seed ^ Seed.fnv1a("CP1-MDL-001.validation"));
        String longKey = MdlPlan.ALPHABET.charAt(rnd.nextInt(MdlPlan.ALPHABET.length())) + "k".repeat(128 + rnd.nextInt(10));   // 129..138 znakova
        String shortOk = "v" + Long.toUnsignedString(seed % 1000);
        String badChar = new String[] {"%20", "%2F", "%2B", "%2A", "%25", "%C3%A9", "%00", "%3F"}[rnd.nextInt(8)];
        List<Reject> out = new ArrayList<>();
        int[] n = {0};
        java.util.function.Function<String, String> rid = label -> requestIdFor.apply("v" + (n[0]++));

        // --- PUT: Base64 i telo ---
        String[][] bodies = {
                {"put-base64-illegal-characters", "{\"value\":\"@@@@\"}"},
                {"put-base64-missing-padding", "{\"value\":\"QQ\"}"},
                {"put-base64-trailing-newline", "{\"value\":\"QQ==\\n\"}"},
                {"put-base64-urlsafe-alphabet", "{\"value\":\"-_-_\"}"},
                {"put-base64-inner-padding", "{\"value\":\"QQ==QQ==\"}"},
                {"put-value-null", "{\"value\":null}"},
                {"put-value-number", "{\"value\":5}"},
                {"put-value-missing", "{\"other\":\"QQ==\"}"},
                {"put-body-empty", ""},
                {"put-body-not-json", "not json"},
                {"put-body-array", "[\"QQ==\"]"},
        };
        for (String[] b : bodies) {
            String id = rid.apply(b[0]);
            out.add(new Reject(b[0], "PUT", "/v1/kv/" + shortOk, idHeader(id), utf8(b[1]), "INVALID_REQUEST", id, true));
        }
        String idUtf = rid.apply("put-body-invalid-utf8");
        out.add(new Reject("put-body-invalid-utf8", "PUT", "/v1/kv/" + shortOk, idHeader(idUtf), new byte[] {'{', '"', 'v', '"', ':', '"', (byte) 0xFF,
                (byte) 0xFE, '"', '}'}, "INVALID_REQUEST", idUtf, true));
        // vrednost jedan bajt iznad maksimuma: 262 145 bajtova => VALUE_TOO_LARGE
        String idBig = rid.apply("put-value-one-byte-over-maximum");
        byte[] big = new byte[262_145];
        out.add(new Reject("put-value-one-byte-over-maximum", "PUT", "/v1/kv/" + shortOk, idHeader(idBig),
                utf8("{\"value\":\"" + java.util.Base64.getEncoder().encodeToString(big) + "\"}"), "VALUE_TOO_LARGE", idBig, true));

        // --- ključevi (PUT, DELETE, GET) ---
        String[][] keys = {
                {"key-seeded-illegal-character", "a" + badChar + "b"},
                {"key-space", "a%20b"},
                {"key-slash", "a/b"},
                {"key-plus", "a+b"},
                {"key-star", "a*b"},
                {"key-non-ascii", "%C3%A9"},
                {"key-percent-escape-of-valid-character", "%41"},
                {"key-129-or-more-characters", longKey},
                {"key-empty", ""},
        };
        for (String[] k : keys) {
            for (String method : new String[] {"PUT", "DELETE", "GET"}) {
                String label = method.toLowerCase(java.util.Locale.ROOT) + "-" + k[0];
                String id = rid.apply(label);
                out.add(new Reject(label, method, "/v1/kv/" + k[1], idHeader(id), "PUT".equals(method) ? utf8(VALUE_OK) : null,
                        "INVALID_REQUEST", id, true));
            }
        }

        // --- SCAN: granice i limiti ---
        String[][] scans = {
                {"scan-missing-start", "end=b&limit=5"},
                {"scan-missing-end", "start=a&limit=5"},
                {"scan-missing-limit", "start=a&end=b"},
                {"scan-limit-zero", "start=a&end=b&limit=0"},
                {"scan-limit-1001", "start=a&end=b&limit=1001"},
                {"scan-limit-not-a-number", "start=a&end=b&limit=abc"},
                {"scan-limit-negative", "start=a&end=b&limit=-1"},
                {"scan-limit-empty", "start=a&end=b&limit="},
                {"scan-limit-decimal", "start=a&end=b&limit=1.5"},
                {"scan-limit-too-many-digits", "start=a&end=b&limit=99999999999"},
                {"scan-start-equals-end", "start=m&end=m&limit=5"},
                {"scan-start-above-end", "start=z&end=a&limit=5"},
                {"scan-start-illegal-character", "start=a%20b&end=z&limit=5"},
                {"scan-end-too-long", "start=a&end=" + longKey + "&limit=5"},
                {"scan-start-empty", "start=&end=b&limit=5"},
                {"scan-duplicate-parameter", "start=a&start=b&end=c&limit=5"},
        };
        for (String[] s : scans) {
            String id = rid.apply(s[0]);
            out.add(new Reject(s[0], "GET", "/v1/scan?" + s[1], idHeader(id), null, "INVALID_REQUEST", id, true));
        }

        // --- X-Request-Timeout-Ms (važeći ostalo): vrednosti van 100..10000 ili nebrojevi ---
        String[][] timeouts = {{"99"}, {"10001"}, {"abc"}, {""}, {"-100"}, {"1e3"}, {"0"}};
        int t = 0;
        for (String[] tv : timeouts) {
            String method = new String[] {"PUT", "DELETE", "GET", "SCAN"}[t++ % 4];
            String id = rid.apply("timeout-" + tv[0]);
            String path = method.equals("SCAN") ? "/v1/scan?start=a&end=z&limit=5" : "/v1/kv/" + shortOk;
            out.add(new Reject(method.toLowerCase(java.util.Locale.ROOT) + "-timeout-" + (tv[0].isEmpty() ? "empty" : tv[0]),
                    method.equals("SCAN") ? "GET" : method, path, withHeader(id, "X-Request-Timeout-Ms", tv[0]),
                    method.equals("PUT") ? utf8(VALUE_OK) : null, "INVALID_REQUEST", id, true));
        }
        String idDupTimeout = rid.apply("duplicate-timeout");
        List<String[]> dup = withHeader(idDupTimeout, "X-Request-Timeout-Ms", "500");
        dup.add(new String[] {"X-Request-Timeout-Ms", "600"});
        out.add(new Reject("put-duplicate-timeout-header", "PUT", "/v1/kv/" + shortOk, dup, utf8(VALUE_OK), "INVALID_REQUEST", idDupTimeout, true));

        // --- X-Request-Id: nevažeći identifikator (server vraća SVOJ, nikad poslati) ---
        String[] badIds = {"bad id!", "x".repeat(65), "with/slash", "a,b"};
        int b = 0;
        for (String bad : badIds) {
            String method = new String[] {"PUT", "DELETE", "GET", "SCAN"}[b++ % 4];
            String path = method.equals("SCAN") ? "/v1/scan?start=a&end=z&limit=5" : "/v1/kv/" + shortOk;
            out.add(new Reject(method.toLowerCase(java.util.Locale.ROOT) + "-invalid-request-id-" + b, method.equals("SCAN") ? "GET" : method, path,
                    idHeader(bad), method.equals("PUT") ? utf8(VALUE_OK) : null, "INVALID_REQUEST", bad, false));
        }
        return out;
    }

    /** Odgovor na odbijen zahtev: {@code 400} sa propisanim kodom i omotačem; ne otkriva trag steka ni apsolutnu putanju. */
    static void rejection(Reject c, KvClient.Response r) {
        String what = "rejected request " + c.label();
        int expectedStatus = 400;
        if (r.status() != expectedStatus || r.json() == null || !c.code().equals(r.errorCode())) {
            throw new ScenarioFailure(what + ": expected HTTP 400 " + c.code() + " but got " + r.status() + " " + r.errorCode());
        }
        if (!"ERROR".equals(r.field("status"))) {
            throw new ScenarioFailure(what + ": the error envelope status is " + r.field("status") + ", expected ERROR");
        }
        if (!(r.field("message") instanceof String m) || m.isBlank()) {
            throw new ScenarioFailure(what + ": the error envelope has no message");
        }
        if (m.contains("Exception") || m.contains("\tat ") || m.contains("java.") || m.contains("/home") || m.contains("/tmp") || m.contains("/var/")
                || m.matches("(?s).*[A-Za-z]:\\\\.*")) {
            throw new ScenarioFailure(what + ": the error message exposes a stack trace or a host path: " + m);
        }
        if (!Boolean.FALSE.equals(r.field("retryable"))) {
            throw new ScenarioFailure(what + ": a 400 must be retryable=false, got " + r.field("retryable"));
        }
        if (!Long.valueOf(0).equals(r.field("partitionId")) || !Long.valueOf(0).equals(r.field("epoch"))) {
            throw new ScenarioFailure(what + ": the standalone envelope must carry partitionId=0 and epoch=0, got " + r.field("partitionId") + "/"
                    + r.field("epoch"));
        }
        String cc = r.header("Cache-Control");
        if (cc == null || !cc.contains("no-store")) {
            throw new ScenarioFailure(what + ": Cache-Control: no-store is missing");
        }
        Object echoed = r.field("requestId");
        if (c.validRequestId()) {
            if (!c.requestId().equals(echoed)) {
                throw new ScenarioFailure(what + ": requestId not echoed (sent " + c.requestId() + ", got " + echoed + ")");
            }
        } else if (!(echoed instanceof String s) || !VALID_ID.matcher(s).matches() || s.equals(c.requestId())) {
            throw new ScenarioFailure(what + ": an invalid X-Request-Id must be answered with a server-generated valid identifier, got " + echoed);
        }
    }

    // ================================================================================================================
    // odgovori ručnog održavanja
    // ================================================================================================================

    /** Ishod ručnog flush-a. */
    record FlushResult(boolean published, long generation, long flushedThrough, long target) {
    }

    static FlushResult flushResponse(KvClient.Response r, String rid, String when) {
        if (r.status() != 200 || r.json() == null || !"OK".equals(r.field("status")) || !"FLUSH".equals(r.field("operation"))) {
            throw new ScenarioFailure(when + ": the manual flush returned HTTP " + r.status() + " " + r.errorCode() + ", expected 200 OK FLUSH");
        }
        if (!rid.equals(r.field("requestId"))) {
            throw new ScenarioFailure(when + ": requestId not echoed (sent " + rid + ", got " + r.field("requestId") + ")");
        }
        Object result = r.field("result");
        if (!"PUBLISHED".equals(result) && !"NO_OP".equals(result)) {
            throw new ScenarioFailure(when + ": the flush result is " + result + ", expected PUBLISHED or NO_OP");
        }
        boolean published = "PUBLISHED".equals(result);
        List<?> ids = list(r.field("publishedTableIds"), "publishedTableIds");
        if (published == ids.isEmpty()) {
            throw new ScenarioFailure(when + ": result " + result + " with publishedTableIds " + ids);
        }
        return new FlushResult(published, num(r.field("manifestGeneration"), "manifestGeneration"),
                num(r.field("flushedThroughSequence"), "flushedThroughSequence"), num(r.field("targetSequence"), "targetSequence"));
    }

    /** Ishod ručnog compaction-a. */
    record CompactResult(boolean published, Set<Long> inputs, long output, long generation) {
    }

    static CompactResult compactResponse(KvClient.Response r, String rid, ManifestView before, String when) {
        if (r.status() != 200 || r.json() == null || !"OK".equals(r.field("status")) || !"COMPACTION".equals(r.field("operation"))) {
            throw new ScenarioFailure(when + ": the manual compaction returned HTTP " + r.status() + " " + r.errorCode() + ", expected 200 OK COMPACTION");
        }
        if (!rid.equals(r.field("requestId"))) {
            throw new ScenarioFailure(when + ": requestId not echoed (sent " + rid + ", got " + r.field("requestId") + ")");
        }
        Object result = r.field("result");
        List<Long> in = new ArrayList<>();
        for (Object o : list(r.field("inputTableIds"), "inputTableIds")) {
            in.add(num(o, "inputTableIds[]"));
        }
        if ("NO_OP".equals(result)) {
            if (!in.isEmpty() || r.field("outputTableId") != null) {
                throw new ScenarioFailure(when + ": NO_OP names tables " + in + " / " + r.field("outputTableId"));
            }
            return new CompactResult(false, Set.of(), -1, before.generation());
        }
        if (!"PUBLISHED".equals(result)) {
            throw new ScenarioFailure(when + ": the compaction result is " + result + ", expected PUBLISHED or NO_OP");
        }
        Set<Long> inputs = new TreeSet<>(in);
        if (inputs.size() != in.size() || inputs.size() < 2) {
            throw new ScenarioFailure(when + ": a PUBLISHED compaction must name at least two distinct inputs, got " + in);
        }
        if (!(r.field("outputTableId") instanceof Long out) || inputs.contains(out)) {
            throw new ScenarioFailure(when + ": the compaction output " + r.field("outputTableId") + " is not a new table (inputs " + inputs + ")");
        }
        long generation = num(r.field("manifestGeneration"), "manifestGeneration");
        if (generation <= before.generation()) {
            throw new ScenarioFailure(when + ": the manifest generation " + generation + " did not grow above " + before.generation());
        }
        return new CompactResult(true, inputs, out, generation);
    }

    // ================================================================================================================
    // mirovanje, fizički oracle posle restarta, automatski compaction
    // ================================================================================================================

    /** {@code null} ako održavanje miruje (nijedan posao, nema nepromenljive MemTable, nema pokrivenih WAL segmenata na čekanju), inače opis. */
    static String notIdle(Map<String, Object> st) {
        Map<String, Object> mt = obj(st.get("maintenance"), "maintenance");
        if (!"NONE".equals(mt.get("operation")) || !"IDLE".equals(mt.get("phase"))) {
            return "maintenance=" + mt.get("operation") + "/" + mt.get("phase");
        }
        if (st.get("immutableMemtable") != null) {
            return "an immutable MemTable is still present";
        }
        for (Object o : list(st.get("walSegments"), "walSegments")) {
            Object role = obj(o, "walSegments[]").get("role");
            if (!"ACTIVE".equals(role)) {
                return "WAL segment with role " + role;
            }
        }
        if (Boolean.TRUE.equals(st.get("writeBackpressure"))) {
            return "write backpressure is on";
        }
        return null;
    }

    /** Offline WAL posle SIGKILL-a van mutacije u toku: oporavak bi uspeo, a nepotpun okvir ne postoji (nijedna mutacija nije bila u toku). */
    static void walAfterKill(Map<String, Object> wal, String when) {
        if (wal == null || !"VALID".equals(wal.get("status"))) {
            throw new ScenarioFailure(when + ": the offline WAL inspector reports " + (wal == null ? "no document" : wal.get("status"))
                    + ", expected VALID (no mutation was in flight, so there is no torn tail to explain)");
        }
        Map<String, Object> rec = obj(wal.get("recovery"), "recovery");
        if (!"STARTS".equals(rec.get("outcome"))) {
            throw new ScenarioFailure(when + ": recovery would not start over the WAL: " + rec.get("error"));
        }
    }

    /** Sve {@code .sst} datoteke: nijedan ID se ne ponavlja i svaka referencirana tabela postoji; vraća ID-jeve koje manifest NE navodi (orphan). */
    static Set<Long> orphans(ManifestView manifest, Set<String> sstFiles, String when) {
        List<Long> ids = new ArrayList<>(VolumeFiles.finalTableIds(sstFiles));
        if (new LinkedHashSet<>(ids).size() != ids.size()) {
            throw new ScenarioFailure(when + ": two SSTable files carry the same table ID: " + sstFiles);
        }
        Set<Long> present = new TreeSet<>(ids);
        for (long id : manifest.tableIds()) {
            if (!present.contains(id)) {
                throw new ScenarioFailure(when + ": the manifest references table " + id + " but its file is not on the volume (" + sstFiles + ")");
            }
        }
        Set<Long> orphan = new TreeSet<>(present);
        orphan.removeAll(manifest.tableIds());
        return orphan;
    }

    /**
     * Stanje posle restarta u odnosu na merodavan manifest zaustavljenog volumena: generacija i granica pokrivenosti ne opadaju; svaka tabela
     * iz novog manifesta je ili ranija tabela ili NOVA sa ID-jem iznad svih fajlova koji su postojali (orphan nikad ne postaje merodavan i njegov
     * ID se ne koristi ponovo: STRICTER THAN SPEC, kao CMP-003); ranija tabela koja je nestala morala je biti zamenjena objavljenim compaction-om.
     */
    static void restarted(ManifestView pre, Set<Long> preFileIds, ManifestView post, long compactionPublicationsSinceStart, String when) {
        if (post.generation() < pre.generation()) {
            throw new ScenarioFailure(when + ": the manifest generation went back " + pre.generation() + " -> " + post.generation());
        }
        if (post.flushedThrough() < pre.flushedThrough()) {
            throw new ScenarioFailure(when + ": the high-water mark went back " + pre.flushedThrough() + " -> " + post.flushedThrough());
        }
        long highest = Math.max(pre.nextTableId() - 1, 0);
        for (long id : preFileIds) {
            highest = Math.max(highest, id);
        }
        for (long id : pre.tableIds()) {
            highest = Math.max(highest, id);
        }
        for (long id : post.tableIds()) {
            if (!pre.tableIds().contains(id) && id <= highest) {
                throw new ScenarioFailure(when + ": the manifest references table " + id + " which was not published before the restart although files up to ID "
                        + highest + " existed: an orphan file became authoritative or its ID was reused");
            }
        }
        List<Long> vanished = new ArrayList<>(pre.tableIds());
        vanished.removeAll(post.tableIds());
        if (!vanished.isEmpty() && compactionPublicationsSinceStart < 1) {
            throw new ScenarioFailure(when + ": the published tables " + vanished + " disappeared from the manifest without any published compaction");
        }
        if (post.generation() == pre.generation() && !pre.tableIds().equals(post.tableIds())) {
            throw new ScenarioFailure(when + ": the table set changed " + pre.tableIds() + " -> " + post.tableIds() + " without a new manifest generation");
        }
    }

    /** Fajlovi na disku živog volumena posle mirovanja: tačno oni iz manifesta, nijedan privremeni (orphan nikad ne ostaje živ). */
    static void filesMatchManifest(ManifestView m, Set<String> sstOnDisk, Set<String> tmpOnDisk, String when) {
        if (!sstOnDisk.equals(m.files())) {
            throw new ScenarioFailure(when + ": the SSTable files on disk " + sstOnDisk + " differ from the manifest " + m.files());
        }
        if (!tmpOnDisk.isEmpty()) {
            throw new ScenarioFailure(when + ": temporary files remain on the volume: " + tmpOnDisk);
        }
    }

    /**
     * Opažen AUTOMATSKI compaction (prag od četiri tabele): bez ijednog ručnog poziva compaction-a u prozoru, brojači od reseta pokazuju tačno
     * jedan pokušaj i jedno objavljivanje, četiri izabrane tabele (prag) zamenjene JEDNOM izlaznom tabelom sa novim ID-jem, manifest je tačno
     * jednu generaciju iznad flush-a koji je prag prekoračio, a granica pokrivenosti je ostala ona iz tog flush-a.
     */
    static void autoCompaction(ManifestView beforeTrigger, long triggerFlushGeneration, long triggerFlushedThrough, ManifestView after,
                               long manualCompactionCalls, long attempts, long publications, int threshold, String when) {
        if (manualCompactionCalls != 0) {
            throw new ScenarioFailure(when + ": " + manualCompactionCalls + " manual compaction call(s) were made in the probe window; the compaction is not automatic");
        }
        if (attempts != 1 || publications != 1) {
            throw new ScenarioFailure(when + ": compactionAttempts +" + attempts + " and compactionPublications +" + publications
                    + " in the probe window, expected exactly one automatic compaction (+1 / +1)");
        }
        if (beforeTrigger.tableIds().size() + 1 != threshold) {
            throw new ScenarioFailure(when + ": the probe was built wrongly: " + beforeTrigger.tableIds().size() + " tables before the triggering flush, the threshold is "
                    + threshold);
        }
        if (after.tableIds().size() != 1) {
            throw new ScenarioFailure(when + ": the automatic compaction left " + after.tableIds() + ", expected the " + threshold + " tables merged into one");
        }
        long output = after.tableIds().get(0);
        long highestBefore = beforeTrigger.tableIds().stream().mapToLong(Long::longValue).max().orElse(0);
        if (output <= highestBefore) {
            throw new ScenarioFailure(when + ": the automatic compaction output " + output + " is not a new table above " + highestBefore);
        }
        if (after.generation() != triggerFlushGeneration + 1) {
            throw new ScenarioFailure(when + ": the manifest generation is " + after.generation() + ", expected exactly " + (triggerFlushGeneration + 1)
                    + " (the flush that crossed the threshold plus one atomic compaction publication)");
        }
        if (after.flushedThrough() != triggerFlushedThrough) {
            throw new ScenarioFailure(when + ": the high-water mark moved " + triggerFlushedThrough + " -> " + after.flushedThrough()
                    + " during the compaction, which reorganizes published data only");
        }
    }

    // ================================================================================================================
    // pokrivenost
    // ================================================================================================================

    /** Ostvarena pokrivenost; {@code manual*} broje samo ISHODE koji su zaista nešto uradili (PUBLISHED). */
    record Coverage(long clientOperations, long puts, long deletes, long gets, long scans, int keySpace, long manualFlushesPublished,
                    long manualCompactionsPublished, long restarts, long autoCompactionsObserved, long rejectedRequests, long rotations,
                    boolean idleAtEnd) {

        Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("clientOperations", clientOperations);
            m.put("puts", puts);
            m.put("deletes", deletes);
            m.put("gets", gets);
            m.put("scans", scans);
            m.put("keySpace", (long) keySpace);
            m.put("manualFlushesPublished", manualFlushesPublished);
            m.put("manualCompactionsPublished", manualCompactionsPublished);
            m.put("restarts", restarts);
            m.put("autoCompactionsObserved", autoCompactionsObserved);
            m.put("rejectedRequests", rejectedRequests);
            m.put("memtableRotations", rotations);
            m.put("idleAtEnd", idleAtEnd);
            return m;
        }
    }

    /** Preskočena pokrivenost je neuspeh testa, ne tiha prolaznost (29.6 zabranjeni ishodi). */
    static void coverage(Coverage c) {
        List<String> missing = new ArrayList<>();
        if (c.clientOperations() < MdlPlan.MIN_OPERATIONS) {
            missing.add("only " + c.clientOperations() + " client operations, at least " + MdlPlan.MIN_OPERATIONS + " are required");
        }
        long total = c.puts() + c.deletes() + c.gets() + c.scans();
        if (total < MdlPlan.MIN_OPERATIONS || c.puts() == 0 || c.deletes() == 0 || c.gets() == 0 || c.scans() == 0) {
            missing.add("the operation mix is incomplete (" + c.puts() + " PUT, " + c.deletes() + " DELETE, " + c.gets() + " GET, " + c.scans() + " SCAN)");
        } else {
            double put = 100.0 * c.puts() / total;
            double del = 100.0 * c.deletes() / total;
            double get = 100.0 * c.gets() / total;
            double scn = 100.0 * c.scans() / total;
            if (Math.abs(put - 45) > 4 || Math.abs(del - 20) > 3 || Math.abs(get - 20) > 3 || Math.abs(scn - 15) > 3) {
                missing.add(String.format(java.util.Locale.ROOT, "the mix %.1f/%.1f/%.1f/%.1f%% departs from the documented 45/20/20/15", put, del, get, scn));
            }
        }
        if (c.keySpace() < MdlPlan.MIN_KEYS) {
            missing.add("the key space has " + c.keySpace() + " keys, at least " + MdlPlan.MIN_KEYS + " are required");
        }
        if (c.manualFlushesPublished() < MdlPlan.MIN_FLUSHES) {
            missing.add("only " + c.manualFlushesPublished() + " manual flushes published, at least " + MdlPlan.MIN_FLUSHES + " are required");
        }
        if (c.manualCompactionsPublished() < MdlPlan.MIN_COMPACTIONS) {
            missing.add("only " + c.manualCompactionsPublished() + " manual compactions that met the conditions (PUBLISHED, >= 2 inputs), at least "
                    + MdlPlan.MIN_COMPACTIONS + " are required");
        }
        if (c.restarts() < MdlPlan.MIN_RESTARTS) {
            missing.add("only " + c.restarts() + " abrupt restarts, at least " + MdlPlan.MIN_RESTARTS + " are required");
        }
        if (c.autoCompactionsObserved() < 1) {
            missing.add("no automatic compaction caused by the " + MdlPlan.COMPACTION_THRESHOLD + "-table threshold was observed");
        }
        if (c.rejectedRequests() < 1) {
            missing.add("the validation phase rejected no request");
        }
        if (c.rotations() < 1) {
            missing.add("the MemTable never rotated: the smaller threshold produced no generations");
        }
        if (!c.idleAtEnd()) {
            missing.add("maintenance did not return to idle at the end");
        }
        if (!missing.isEmpty()) {
            throw new ScenarioFailure("coverage requirements not met: " + String.join("; ", missing));
        }
    }

    /** Opšte pravilo kolizije: nijedan ID tabele ne sme biti viđen u dva različita sadržaja; ovde samo provera jedinstvenosti u skupu. */
    static void distinctIds(List<Long> ids, String when) {
        if (new LinkedHashSet<>(ids).size() != ids.size()) {
            throw new ScenarioFailure(when + ": duplicate table IDs " + ids);
        }
    }
}
