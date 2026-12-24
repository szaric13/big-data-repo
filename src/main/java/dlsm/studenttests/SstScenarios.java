package dlsm.studenttests;

import dlsm.engine.Json;
import dlsm.studenttests.FlushOracles.ManifestView;
import dlsm.studenttests.SstOracles.Counters;
import dlsm.studenttests.SstOracles.Layout;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static dlsm.studenttests.ScenarioSupport.*;
import static dlsm.studenttests.WalFaultScenarios.BUDGET_MS;

/**
 * CP1-SST-001..003 (odeljak 29.4) tačno po {@code docs/spec/tests/13_SST.md} (SST-004..006: faza 2). Logika provere je u
 * {@link SstOracles}. Ključevi, vrednosti, veličine i položaji ciljnih ključeva izvode se iz seed-a; čekanja su samo
 * {@link Await#until}. Svi scenariji traže restart nad istim volumenom (CHILD_PROCESS). Vidi DESIGN.md 14.11.
 *
 * <p>Hook-ovi {@code flush.*}/{@code sstable.*}/{@code manifest.*} ne nose {@code requestId} (DESIGN.md 14.9); ovde se failpoint-i ne
 * koriste, a ID zahteva ima oblik {@code CP1-SST-00X-<uloga>.s<seed>}.
 */
final class SstScenarios {

    /** Prag MemTable dovoljno velik da ceo skup mutacija ostane u jednoj generaciji, pa jedan ručni flush daje tačno jednu tabelu. */
    private static final NodeOptions ONE_GENERATION = new NodeOptions(64L << 20, null);

    private SstScenarios() {
    }

    // ================================================================================================================
    // zajednički delovi
    // ================================================================================================================

    /** Masovni HTTP klijent bez zapisa u trag po zahtevu (desetine hiljada poziva); neuspeh uvek nosi ključ i ID zahteva. */
    private static final class Bulk {
        private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5)).build();

        private final URI base;

        Bulk(KvClient kv) {
            this.base = kv.endpoint().publicBase();
        }

        record Reply(int status, String code, Object requestId, String valueBase64) {
        }

        /**
         * Nova veza po zahtevu ({@code Connection: close}): zajednički {@code HttpClient} sa trajnom vezom zbog Nagle/odloženog ACK-a
         * troši ~45 ms po GET-u (izmereno), a ovde se šalje i do 10 000 GET-ova; sa novom vezom je ~2,5 ms.
         */
        @SuppressWarnings("unchecked")
        private Reply send(String method, String key, String body, String requestId) throws IOException {
            java.net.HttpURLConnection h = (java.net.HttpURLConnection) URI.create(base + "/v1/kv/" + key).toURL().openConnection();
            try {
                h.setRequestMethod(method);
                h.setConnectTimeout(5000);
                h.setReadTimeout(30_000);
                h.setRequestProperty("Connection", "close");
                h.setRequestProperty("X-Request-Id", requestId);
                if (body != null) {
                    h.setRequestProperty("Content-Type", "application/json");
                    h.setDoOutput(true);
                    h.getOutputStream().write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                int status = h.getResponseCode();
                java.io.InputStream in = status >= 400 ? h.getErrorStream() : h.getInputStream();
                String text = in == null ? "" : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                Map<String, Object> json = null;
                try {
                    Object o = Json.parse(text);
                    json = o instanceof Map<?, ?> ? (Map<String, Object>) o : null;
                } catch (RuntimeException notJson) {
                    // ostaje null
                }
                if (json == null) {
                    throw new ScenarioFailure(method + " " + key + " (" + requestId + ") returned a body that is not a JSON object, HTTP " + status);
                }
                return new Reply(status, json.get("code") instanceof String sc ? sc : null, json.get("requestId"),
                        json.get("value") instanceof String v ? v : null);
            } finally {
                h.disconnect();
            }
        }

        void put(String key, byte[] value, String requestId) throws IOException {
            Reply r = send("PUT", key, "{\"value\":\"" + Base64.getEncoder().encodeToString(value) + "\"}", requestId);
            if (r.status() != 200 || !requestId.equals(r.requestId())) {
                throw new ScenarioFailure("PUT " + key + " (" + requestId + ") returned HTTP " + r.status() + " " + r.code() + ", expected 200 with the request id echoed");
            }
        }

        void delete(String key, String requestId) throws IOException {
            Reply r = send("DELETE", key, null, requestId);
            if (r.status() != 200 || !requestId.equals(r.requestId())) {
                throw new ScenarioFailure("DELETE " + key + " (" + requestId + ") returned HTTP " + r.status() + " " + r.code() + ", expected 200 with the request id echoed");
            }
        }

        /** GET koji MORA vratiti 404 NOT_FOUND. */
        void expectAbsent(String key, String requestId) throws IOException {
            Reply r = send("GET", key, null, requestId);
            if (r.status() != 404 || !"NOT_FOUND".equals(r.code()) || !requestId.equals(r.requestId())) {
                throw new ScenarioFailure("GET " + key + " (" + requestId + ") returned HTTP " + r.status() + " " + r.code()
                        + ", expected 404 NOT_FOUND with the request id echoed");
            }
        }

        /** GET koji MORA vratiti tačne bajtove. */
        void expectValue(String key, byte[] expected, String requestId) throws IOException {
            Reply r = send("GET", key, null, requestId);
            if (r.status() != 200 || r.valueBase64() == null || !requestId.equals(r.requestId())) {
                throw new ScenarioFailure("GET " + key + " (" + requestId + ") returned HTTP " + r.status() + " " + r.code() + ", expected 200 with a value");
            }
            byte[] actual = Base64.getDecoder().decode(r.valueBase64());
            if (!java.util.Arrays.equals(expected, actual)) {
                throw new ScenarioFailure("GET " + key + " (" + requestId + ") returned different bytes (expected length " + expected.length
                        + " sha256 " + KvClient.sha256(expected) + ", got length " + actual.length + " sha256 " + KvClient.sha256(actual) + ")");
            }
        }
    }

    /** Čeka mirovanje održavanja ({@code operation=NONE}, faza {@code IDLE}) periodičnim čitanjem statusa uz rok. */
    private static Map<String, Object> awaitIdle(KvClient kv, String what) throws Exception {
        return Await.until(what, BUDGET_MS, () -> {
            Map<String, Object> st = kv.storageStatus();
            Map<String, Object> mt = obj(st.get("maintenance"), "maintenance");
            boolean idle = "NONE".equals(mt.get("operation")) && "IDLE".equals(mt.get("phase"));
            return idle ? Await.Polled.done(st) : Await.Polled.pending("maintenance=" + mt.get("operation") + "/" + mt.get("phase"));
        });
    }

    /** Čeka da pokriveni WAL bude obrisan i da se status slaže sa fajlovima na disku. */
    private static void awaitCoveredWalCleaned(KvClient kv, Path volume, long flushedThrough) throws Exception {
        Await.until("the covered WAL to be deleted", BUDGET_MS, () -> {
            Map<String, Object> st = kv.storageStatus();
            boolean cleaned = FlushOracles.coveredWalCleaned(st, VolumeFiles.walIds(volume), flushedThrough);
            return cleaned ? Await.Polled.done(st) : Await.Polled.pending("walSegments=" + st.get("walSegments"));
        });
    }

    /**
     * Ručni flush svih potvrđenih mutacija u TAČNO JEDNU tabelu, pa čekanje mirovanja i čišćenja pokrivenog WAL-a. Posle toga je stanje
     * samo u SSTable ({@code T} = poslednji redni broj).
     */
    private static ManifestView flushIntoOneTable(ScenarioContext c, KvClient kv, Path volume, ManifestView before) throws Exception {
        long t = num(kv.storageStatus().get("nextSequence"), "nextSequence") - 1;
        String rid = c.namedRequestId("flush");
        KvClient.Response f = kv.flush(rid);
        FlushOracles.flushPublished(f, rid, t, before);
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after the flush");
        ManifestView m = FlushOracles.publishedState(idle, f, t, VolumeFiles.names(VolumeFiles.sstDir(volume)), VolumeFiles.names(VolumeFiles.tmpDir(volume)));
        awaitCoveredWalCleaned(kv, volume, m.flushedThrough());
        c.expect(m.tableIds().size() == 1, "the flush must publish exactly one SSTable for this scenario, but the manifest references " + m.tableIds());
        c.note("manifestGeneration", m.generation());
        c.note("tableId", m.tableIds().get(0));
        return m;
    }

    /** Čvor sa jednom objavljenom tabelom: čvor koji radi nad njim, njegov volumen i manifest posle objavljivanja. */
    private record Prepared(ScenarioContext.TargetNode node, Path volume, ManifestView manifest) {
    }

    /**
     * Gradi tabelu PRAVIM putem: čist čvor (prag MemTable iznad cele generacije, pa jedna generacija), svaka mutacija je potvrđen
     * HTTP PUT/DELETE, zatim ručni flush u TAČNO JEDNU tabelu ({@link #flushIntoOneTable}). Masovni klijent ne beleži trag po zahtevu.
     */
    private static Prepared apiTable(ScenarioContext c, List<CandidateSet.Mutation> mutations) throws Exception {
        ScenarioContext.TargetNode node = c.startNode(ONE_GENERATION, null);
        KvClient kv = node.client();
        c.awaitReady(node);
        requireCleanVolume(c, kv);
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m0.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m0.tableIds());
        Bulk bulk = new Bulk(kv);
        int op = 0;
        for (CandidateSet.Mutation mu : mutations) {
            if (mu.isDelete()) {
                bulk.delete(mu.key(), c.requestId(op++));
            } else {
                bulk.put(mu.key(), mu.value(), c.requestId(op++));
            }
        }
        c.note("mutations", mutations.size());
        ManifestView m = flushIntoOneTable(c, kv, node.dataDir(), m0);
        return new Prepared(node, node.dataDir(), m);
    }

    /** Zaustavlja čvor, uzima kopiju volumena i čita raspored (i zapise) jedine tabele inspector-om (nezavisno od engine-a). */
    private record Stopped(Path copy, Layout layout, Map<String, Object> inspected) {
    }

    private static Stopped stopAndInspect(ScenarioContext c, ScenarioContext.TargetNode node, ManifestView m, boolean records, String label) throws IOException, InterruptedException {
        c.kill(node);
        Path copy = c.copyVolume(node, label);
        ManifestView inspected = FlushOracles.fromInspect(c.inspect().manifest(copy), "the stopped volume");
        FlushOracles.sameManifest(m, inspected, "the stopped volume");
        c.expect(VolumeFiles.names(VolumeFiles.sstDir(copy)).equals(m.files()), "the stopped volume holds SSTable files other than the manifest's");
        long id = m.tableIds().get(0);
        Map<String, Object> json = c.inspect().sstable(copy, id, records);
        return new Stopped(copy, SstOracles.layoutFromInspect(json, "inspect sstable " + id), json);
    }

    /** Čvor je posle restarta bez ijednog ključa u memoriji, sa istim manifestom i jednom tabelom. */
    private static Map<String, Object> restartedNode(ScenarioContext c, KvClient kv, ManifestView m, String when) throws IOException, InterruptedException {
        Map<String, Object> st = kv.storageStatus();
        SstOracles.nothingInMemory(st, when);
        FlushOracles.sameManifest(m, FlushOracles.fromStatus(st, when), when);
        return st;
    }

    /** Opis brojača za trag. */
    private static void recordCounters(ScenarioContext c, String label, Counters counters) {
        c.note("counters." + label, counters.describe().toString());
    }

    /**
     * Jedno merenje tačkastog čitanja: BRojači se resetuju neposredno pre GET-a ({@link StatsWindow}), GET ide produkcionim putem, pa se
     * razlike čitaju iz statusa. Nijedan drugi poziv ne učestvuje u intervalu.
     */
    private static Counters measuredGet(ScenarioContext c, KvClient kv, String key, String requestId, ReferenceModel model, String when)
            throws Exception {
        StatsWindow win = StatsWindow.open(kv);
        KvClient.Response r = kv.get(key, requestId);
        byte[] expected = model.get(key);
        if (expected == null) {
            expectNotFound(r, requestId, when + " GET " + key);
        } else {
            expectValue(r, requestId, expected, when + " GET " + key);
        }
        return Counters.of(win, kv.storageStatus());
    }

    private static String intKey(String prefix, int width, long i) {
        return prefix + String.format("%0" + width + "d", i);
    }

    // ================================================================================================================
    // CP1-SST-001
    // ================================================================================================================

    /**
     * Najmanje 300 uređenih ključeva {@code k0000..} sa različitim binarnim vrednostima (jedna prazna vrednost i jedan fizički
     * tombstone iz seed-a), ručni flush u jednu tabelu, čekanje čišćenja, restart (prazna aktivna MemTable). Inspector daje granice i
     * indeks blokova. Za prvi, srednji i poslednji ključ, odsutan ključ unutar opsega ({@code <srednji>x}) i ključeve van opsega
     * brojači se resetuju nezavisno pre SVAKOG GET-a. Dodaci van specifikacije (označeni): još dva odsutna ključa unutar opsega,
     * ključ sa tombstone zapisom, prazna vrednost i četiri ključa van opsega; I7 sonda (oštećenje bloka posle pokretanja daje
     * grešku skladišta, nikad {@code NOT_FOUND}).
     */
    static void cp1Sst001(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m0.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m0.tableIds());

        int n = 300 + rnd.nextInt(200);                       // najmanje 300 ključeva (varijacija: veličina tabele)
        int mid = n / 2;
        int last = n - 1;
        int emptyIdx;
        int tombIdx;
        do {
            emptyIdx = 1 + rnd.nextInt(n - 2);
        } while (emptyIdx == mid);
        do {
            tombIdx = 1 + rnd.nextInt(n - 2);
        } while (tombIdx == mid || tombIdx == emptyIdx);
        String first = intKey("k", 4, 0);
        String middle = intKey("k", 4, mid);
        String lastKey = intKey("k", 4, last);
        String emptyKey = intKey("k", 4, emptyIdx);
        String tombKey = intKey("k", 4, tombIdx);

        c.phase("MUTATIONS");
        ReferenceModel model = new ReferenceModel();
        List<byte[]> used = new ArrayList<>();
        int[] order = shuffled(rnd, n);                       // redosled upisa nije redosled ključeva
        Bulk bulk = new Bulk(kv);
        int op = 0;
        for (int i : order) {
            String key = intKey("k", 4, i);
            byte[] value = i == emptyIdx ? new byte[0] : SeedData.binaryDistinct(rnd, 16, 160, used);
            used.add(value);
            bulk.put(key, value, c.requestId(op++));
            model.put(key, value);
        }
        bulk.delete(tombKey, c.requestId(op++));              // fizički tombstone u tabeli (ključ je bio upisan)
        model.delete(tombKey);
        c.note("keys", n);
        c.note("emptyValueKey", emptyKey);
        c.note("tombstoneKey", tombKey);

        c.phase("FLUSH");
        ManifestView m = flushIntoOneTable(c, kv, volume, m0);
        c.oracle("CP1-SST-001: the manual flush published one SSTable (" + m.tableIds().get(0) + "), the covered WAL is cleaned");

        c.phase("RESTART");
        Stopped stopped = stopAndInspect(c, n1, m, true, "sst001");
        Layout layout = stopped.layout();
        SstOracles.sst001Layout(layout, first, lastKey, n, "the stopped volume");
        TreeMap<String, SstOracles.Physical> physical = SstOracles.recordsFromInspect(stopped.inspected(), "the stopped volume");
        Set<String> planned = new TreeSet<>();
        for (int i = 0; i < n; i++) {
            planned.add(intKey("k", 4, i));
        }
        SstOracles.physicalMatchesPlan(physical, planned, Set.of(tombKey), Set.of(emptyKey), 300, "the stopped volume");
        c.note("tableBounds", layout.minKey() + ".." + layout.maxKey());
        c.note("indexBlocks", layout.blockCount());
        c.note("tableBytes", layout.sizeBytes());
        c.oracle("CP1-SST-001: the inspector shows bounds [" + layout.minKey() + "," + layout.maxKey() + "], " + layout.entryCount() + " physical entries and "
                + layout.blockCount() + " indexed data blocks (a whole-file read would exceed two candidates)");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        restartedNode(c, kv2, m, "after the restart");
        c.oracle("CP1-SST-001: after the restart the active MemTable is empty, no immutable MemTable exists and the manifest is unchanged");

        c.phase("PRESENT_KEYS");
        String lookupSuffix = "";
        for (String key : List.of(first, middle, lastKey)) {
            String rid = c.namedRequestId("get-" + key);
            Counters ct = measuredGet(c, kv2, key, rid, model, "present key");
            SstOracles.storedKeyLookup(layout, key, ct, "present key " + key);
            c.note("predecessor." + key, SstOracles.predecessor(layout, key).toString());
            recordCounters(c, key, ct);
        }
        c.oracle("CP1-SST-001: " + first + ", " + middle + " and " + lastKey + " return the exact bytes; each GET consulted Bloom once and read at most two validated candidate blocks "
                + "whose framed bytes match the predecessor index entries");

        c.phase("ABSENT_IN_RANGE");
        String absentMid = middle + "x";                      // npr. k0150x (spec)
        String absentNearFirst = first + "x";
        String absentNearLast = intKey("k", 4, last - 1) + "x";
        for (String key : List.of(absentMid, absentNearFirst, absentNearLast)) {
            String rid = c.namedRequestId("get-" + key);
            Counters ct = measuredGet(c, kv2, key, rid, model, "absent key inside the range");
            SstOracles.absentInRangeLookup(layout, key, ct, "absent key " + key);
            recordCounters(c, key, ct);
        }
        c.oracle("CP1-SST-001: " + absentMid + " (and two more in-range absent keys) return 404 NOT_FOUND by a permitted path: Bloom negative with zero block reads, or a false positive with at most two");

        c.phase("OUT_OF_RANGE");
        List<String> outside = List.of("k", "a" + intKey("", 4, rnd.nextInt(10_000)), lastKey + "x", "z" + intKey("", 4, rnd.nextInt(10_000)));
        for (String key : outside) {
            String rid = c.namedRequestId("get-" + key);
            Counters ct = measuredGet(c, kv2, key, rid, model, "key outside the range");
            SstOracles.outOfRangeLookup(layout, key, ct, "key outside the range " + key);
            recordCounters(c, key, ct);
        }
        c.oracle("CP1-SST-001: keys below and above [" + layout.minKey() + "," + layout.maxKey() + "] return 404 NOT_FOUND without reading any data block");

        c.phase("TOMBSTONE_AND_EMPTY");                      // dodatak van specifikacije (varijacije nastavnog osoblja)
        for (String key : List.of(tombKey, emptyKey)) {
            String rid = c.namedRequestId("get-" + key);
            Counters ct = measuredGet(c, kv2, key, rid, model, key.equals(tombKey) ? "physical tombstone" : "empty value");
            SstOracles.storedKeyLookup(layout, key, ct, (key.equals(tombKey) ? "tombstone key " : "empty-value key ") + key);
            recordCounters(c, key, ct);
        }
        c.oracle("CP1-SST-001 (addition): the physical tombstone key is 404 yet Bloom-positive and validated through a block; the empty value is a 200 with zero bytes");

        c.phase("I7_CORRUPTED_BLOCK");                        // dodatak van specifikacije: "semantika greške iz I7"
        int f = layout.floorIndex(middle);
        SstOracles.Block block = layout.blocks().get(f);
        Path sstFile = VolumeFiles.sstDir(volume).resolve(VolumeFiles.sstName(layout.tableId()));
        long offset = block.offset() + block.length() / 2;
        int old;
        try (RandomAccessFile raf = new RandomAccessFile(sstFile.toFile(), "r")) {
            raf.seek(offset);
            old = raf.read();
        }
        FileMutator.Change change = FileMutator.setByte(sstFile, offset, old ^ 0xFF, c.trace());
        c.note("corruptedBlock", change.file() + " offset " + change.offset() + " old " + change.oldByte() + " new " + change.newByte());
        String ridBad = c.namedRequestId("get-corrupt");
        KvClient.Response bad = kv2.get(middle, ridBad);
        SstOracles.corruptedBlockRead(bad, middle, "after one byte of the data block was flipped on disk");
        KvClient.Response again = kv2.get(middle, c.namedRequestId("get-corrupt-again"));
        SstOracles.corruptedBlockRead(again, middle, "second read of the corrupted block");
        c.oracle("CP1-SST-001 (addition): a flipped byte inside the block of " + middle + " (after start-up) gives HTTP " + bad.status() + " " + bad.errorCode()
                + ", never 404 NOT_FOUND and never a value (I7)");
    }

    // ================================================================================================================
    // CP1-SST-002
    // ================================================================================================================

    /**
     * N >= 2000 fizički sačuvanih ključeva (vrednosti, prazne vrednosti, tombstone zapisi upisanih i nikad upisanih ključeva) u jednoj
     * tabeli, M >= 10000 determinističkih odsutnih ključeva strogo unutar opsega (izvedeni iz sačuvanih ključeva, bez Bloom koda).
     * Direktna proba produkcionog Bloom reader-a (refleksija, {@link SstBloomProbe}) nad kopijom zaustavljenog volumena za SVAKI sačuvan
     * ključ mora vratiti "možda prisutan". Zatim se brojači resetuju i šalje se M pojedinačnih GET-ova; {@link SstOracles#bloomStatistics}.
     * Dodaci van specifikacije: broj pozitivnih proba jednak je offline proceni istog filtera (determinizam), drugi prolaz posle
     * restarta, i tombstone ključevi su pozitivni na živom putu.
     */
    static void cp1Sst002(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        String pfx = "" + (char) ('a' + rnd.nextInt(26)) + (char) ('a' + rnd.nextInt(26));
        int n = 2000 + rnd.nextInt(501);                      // N >= 2000
        int m = 10_000 + rnd.nextInt(1001);                   // M >= 10000
        List<String> storedList = new ArrayList<>();
        long idx = 0;
        for (int i = 0; i < n; i++) {
            idx += 1 + rnd.nextInt(3);                        // razmaci iz seed-a; ključevi rastu
            storedList.add(intKey(pfx, 7, idx));
        }
        // vrsta svakog ključa: iz seed-a, a prva četiri garantuju svaku vrstu
        Set<String> tombstoneKeys = new TreeSet<>();
        Set<String> emptyKeys = new TreeSet<>();
        Set<String> writtenThenDeleted = new TreeSet<>();
        Set<String> neverWritten = new TreeSet<>();
        for (int i = 0; i < n; i++) {
            int roll = i == 1 ? 90 : i == 2 ? 95 : i == 3 ? 98 : rnd.nextInt(100);
            String key = storedList.get(i);
            if (roll >= 97) {
                tombstoneKeys.add(key);
                neverWritten.add(key);                        // DELETE ključa koji nikad nije upisan
            } else if (roll >= 88) {
                tombstoneKeys.add(key);
                writtenThenDeleted.add(key);                  // PUT pa DELETE: tombstone zamenjuje vrednost
            } else if (roll >= 80 || i == 4) {
                emptyKeys.add(key);                           // prazna vrednost (prisutna, nije tombstone)
            }
        }
        Set<String> stored = new TreeSet<>(storedList);

        c.phase("PREPARE");
        List<CandidateSet.Mutation> recs = new ArrayList<>();
        for (int i : shuffled(rnd, n)) {
            String key = storedList.get(i);
            if (neverWritten.contains(key)) {
                continue;
            }
            byte[] value = emptyKeys.contains(key) ? new byte[0] : SeedData.bytes(rnd, 1, 120);
            recs.add(CandidateSet.Mutation.put(key, value));
        }
        for (String key : writtenThenDeleted) {
            recs.add(CandidateSet.Mutation.delete(key));
        }
        for (String key : neverWritten) {
            recs.add(CandidateSet.Mutation.delete(key));
        }
        c.note("storedKeys", n);
        c.note("tombstones", tombstoneKeys.size());
        c.note("emptyValues", emptyKeys.size());
        c.note("absentKeysM", m);
        Prepared prep = apiTable(c, recs);
        ScenarioContext.TargetNode n1 = prep.node();
        ManifestView manifest = prep.manifest();
        c.oracle("CP1-SST-002: one SSTable (" + manifest.tableIds().get(0) + ") was published by the manual flush of the confirmed mutations");

        c.phase("INSPECT");
        Stopped stopped = stopAndInspect(c, n1, manifest, true, "sst002");
        Layout layout = stopped.layout();
        TreeMap<String, SstOracles.Physical> physical = SstOracles.recordsFromInspect(stopped.inspected(), "the stopped volume");
        SstOracles.physicalMatchesPlan(physical, stored, tombstoneKeys, emptyKeys, 2000, "the stopped volume");
        List<String> absent = absentKeys(storedList, m);       // izvedeni iz sačuvanih ključeva, bez Bloom koda
        SstOracles.absentSet(layout, absent, stored, 10_000, "the generated absent set");
        c.oracle("CP1-SST-002: the physical table holds exactly the planned " + physical.size() + " keys (" + tombstoneKeys.size() + " tombstones, " + emptyKeys.size()
                + " empty values); the " + absent.size() + " absent keys are distinct, unstored and strictly inside (" + layout.minKey() + "," + layout.maxKey() + ")");

        c.phase("DIRECT_BLOOM_PROBE");
        Path file = VolumeFiles.sstDir(stopped.copy()).resolve(VolumeFiles.sstName(layout.tableId()));
        Map<String, Boolean> maybeStored = new LinkedHashMap<>();
        boolean[] maybeAbsent = new boolean[absent.size()];
        long offlinePositives = 0;
        try (SstBloomProbe probe = SstBloomProbe.open(file, layout.tableId())) {
            for (String key : physical.keySet()) {
                maybeStored.put(key, probe.mightContain(key));
            }
            for (int i = 0; i < absent.size(); i++) {
                maybeAbsent[i] = probe.mightContain(absent.get(i));
                if (maybeAbsent[i]) {
                    offlinePositives++;
                }
            }
        }
        SstOracles.noFalseNegatives(maybeStored, tombstoneKeys, "the direct probe of the production Bloom reader");
        c.note("directProbeStoredKeys", maybeStored.size());
        c.note("directProbeAbsentPositives", offlinePositives);
        c.oracle("CP1-SST-002: the production Bloom reader answers 'maybe present' for all " + maybeStored.size() + " stored keys, including the " + tombstoneKeys.size() + " tombstone keys");

        c.phase("ABSENT_GETS");
        Path volume = prep.volume();
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        restartedNode(c, kv2, manifest, "after the restart");
        Bulk bulk2 = new Bulk(kv2);
        StatsWindow win = StatsWindow.open(kv2);
        for (int i = 0; i < absent.size(); i++) {
            bulk2.expectAbsent(absent.get(i), c.namedRequestId("absent-" + i));
        }
        Counters total = Counters.of(win, kv2.storageStatus());
        recordCounters(c, "absentGets", total);
        SstOracles.bloomStatistics(absent.size(), total, "after " + absent.size() + " GETs of absent keys");
        SstOracles.deterministicPositives(offlinePositives, total.bloomPositive(), "after " + absent.size() + " GETs of absent keys");
        c.oracle("CP1-SST-002: all " + absent.size() + " absent keys are 404 NOT_FOUND; bloomNegativeSkips " + total.bloomNegative() + " + bloomPositiveProbes "
                + total.bloomPositive() + " = M, false-positive ratio " + String.format("%.3f%%", 100.0 * total.bloomPositive() / absent.size())
                + " <= 5%, sstableDataBlocksRead " + total.blocks() + " <= 2 * " + total.bloomPositive());

        c.phase("TOMBSTONES_ON_THE_LIVE_PATH");               // dodatak van specifikacije
        ReferenceModel empty = new ReferenceModel();
        int sampled = 0;
        for (String key : tombstoneKeys) {
            if (sampled++ == 3) {
                break;
            }
            Counters ct = measuredGet(c, kv2, key, c.namedRequestId("tomb-" + sampled), empty, "tombstone key");
            SstOracles.storedKeyLookup(layout, key, ct, "tombstone key " + key);
        }
        c.oracle("CP1-SST-002 (addition): GET of tombstone keys is 404, yet each is Bloom-positive and validated through a data block (tombstones are in the filter)");

        c.phase("SECOND_PROCESS");                            // dodatak: determinizam između procesa
        c.kill(n2);
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv3 = n3.client();
        c.awaitReady(n3);
        Bulk bulk3 = new Bulk(kv3);
        List<String> subset = new ArrayList<>();
        long subsetPositives = 0;
        for (int i = 0; i < absent.size(); i += 5) {
            subset.add(absent.get(i));
            if (maybeAbsent[i]) {
                subsetPositives++;
            }
        }
        StatsWindow win3 = StatsWindow.open(kv3);
        for (int i = 0; i < subset.size(); i++) {
            bulk3.expectAbsent(subset.get(i), c.namedRequestId("absent2-" + i));
        }
        Counters second = Counters.of(win3, kv3.storageStatus());
        SstOracles.bloomStatistics(subset.size(), second, "second process, every fifth absent key");
        SstOracles.deterministicPositives(subsetPositives, second.bloomPositive(), "second process, every fifth absent key");
        c.oracle("CP1-SST-002 (addition): a second server process gives the same Bloom outcome for every fifth absent key (" + second.bloomPositive()
                + " positives), equal to the offline probe: the result does not depend on a per-process random seed");
    }

    /** M odsutnih ključeva: sačuvani ključ + "-" + redni broj kruga; strogo između dva susedna sačuvana ključa i nikad poslednji sačuvan. */
    static List<String> absentKeys(List<String> storedSorted, int m) {
        List<String> out = new ArrayList<>(m);
        int span = storedSorted.size() - 1;                   // poslednji sačuvan ključ se ne koristi kao osnova
        for (int j = 0; j < m; j++) {
            out.add(storedSorted.get(j % span) + "-" + String.format("%03d", j / span));
        }
        return out;
    }

    // ================================================================================================================
    // CP1-SST-003
    // ================================================================================================================

    /**
     * Jedna tabela sa >= 10000 ključeva i >= 100 blokova podataka (flush), restart, inspector (broj blokova i stavki indeksa), nijedan
     * ključ u memoriji. Za prisutne ključeve blizu početka, sredine i kraja (iz seed-a), plus ključ jednak prvom ključu bloka u
     * poslednjoj trećini i poslednji ključ prethodnog bloka, brojači se resetuju pre svakog GET-a. Čitanja pri pokretanju su ispred
     * reseta (brojač pre reseta >= broj blokova). Jedna pretraga se ponavlja posle još jednog restarta.
     */
    static void cp1Sst003(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        int n = 10_000 + rnd.nextInt(2001);                   // najmanje 10 000 ključeva
        List<String> keys = new ArrayList<>(n);
        List<byte[]> values = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            keys.add(intKey("u", 6, i));
            byte[] v = SeedData.bytes(rnd, 40, 120);          // dovoljno bajtova da nastane >= 100 blokova
            v[0] = (byte) (i >>> 24);
            v[1] = (byte) (i >>> 16);
            v[2] = (byte) (i >>> 8);
            v[3] = (byte) i;                                  // svaka vrednost je različita, pa tuđa vrednost nikad ne liči na tačnu
            values.add(v);
        }

        c.phase("PREPARE");
        List<CandidateSet.Mutation> recs = new ArrayList<>(n);
        ReferenceModel model = new ReferenceModel();
        for (int i : shuffled(rnd, n)) {
            recs.add(CandidateSet.Mutation.put(keys.get(i), values.get(i)));
            model.put(keys.get(i), values.get(i));
        }
        c.note("keys", n);
        Prepared prep = apiTable(c, recs);
        ScenarioContext.TargetNode n1 = prep.node();
        Path volume = prep.volume();
        ManifestView m = prep.manifest();

        c.phase("RESTART");
        Stopped stopped = stopAndInspect(c, n1, m, false, "sst003");
        Layout layout = stopped.layout();
        SstOracles.largeTable(layout, 10_000, 100, "the stopped volume");
        c.note("tableBlocks", layout.blockCount());
        c.note("tableBytes", layout.sizeBytes());
        c.oracle("CP1-SST-003: one SSTable holds " + layout.entryCount() + " keys in " + layout.blockCount() + " data blocks (" + layout.sizeBytes()
                + " bytes) with a sparse index of one entry per block");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        Map<String, Object> started = restartedNode(c, kv2, m, "after the restart");
        SstOracles.startupReadsPrecedeReset(layout, stat(started, "sstableDataBlocksRead"), "after the restart");
        c.oracle("CP1-SST-003: no key is in memory after the restart; start-up validation read " + stat(started, "sstableDataBlocksRead") + " blocks BEFORE the counters are reset");

        c.phase("TARGET_GETS");
        List<String> targets = new ArrayList<>();
        int window = Math.max(1, n / 50);
        targets.add(keys.get(rnd.nextInt(window)));                               // blizu početka
        targets.add(keys.get(n / 2 - window / 2 + rnd.nextInt(window)));           // blizu sredine
        String nearEnd = keys.get(n - 1 - rnd.nextInt(window));                    // blizu kraja
        targets.add(nearEnd);
        int lateBlock = layout.blockCount() * 2 / 3 + rnd.nextInt(layout.blockCount() - layout.blockCount() * 2 / 3 - 1) + 1;   // poslednja trećina
        String blockFirst = layout.blocks().get(lateBlock).firstKey();             // ključ tačno jednak prvom ključu bloka
        String blockLast = keys.get(Collections.binarySearch(keys, blockFirst) - 1);   // poslednji ključ prethodnog bloka
        targets.add(blockFirst);
        targets.add(blockLast);
        for (String key : targets) {
            Counters ct = measuredGet(c, kv2, key, c.namedRequestId("get-" + key), model, "present key in the large table");
            SstOracles.boundedPresentLookup(layout, key, ct, "present key " + key);
            c.note("predecessor." + key, SstOracles.predecessor(layout, key).toString());
            recordCounters(c, key, ct);
        }
        c.oracle("CP1-SST-003: " + targets.size() + " present keys (near start, middle, end, the first key of block " + lateBlock + " and the last key of the block before it) return the "
                + "exact bytes; each GET read " + "one candidate block (at most two), its bytes equal the predecessor index entry's framed length, far below the table size");

        c.phase("SECOND_RESTART");
        c.kill(n2);
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv3 = n3.client();
        c.awaitReady(n3);
        Map<String, Object> started3 = restartedNode(c, kv3, m, "after the second restart");
        SstOracles.startupReadsPrecedeReset(layout, stat(started3, "sstableDataBlocksRead"), "after the second restart");
        Counters again = measuredGet(c, kv3, nearEnd, c.namedRequestId("get-again"), model, "present key after the second restart");
        SstOracles.boundedPresentLookup(layout, nearEnd, again, "present key " + nearEnd + " after the second restart");
        recordCounters(c, "afterSecondRestart." + nearEnd, again);
        c.oracle("CP1-SST-003: after one more restart " + nearEnd + " is still found with " + again.blocks() + " block read(s) (" + again.bytes() + " bytes), "
                + "start-up reads (" + stat(started3, "sstableDataBlocksRead") + ") counted before the reset");
    }

    /** Nasumična permutacija {@code 0..n-1} iz seed-a. */
    private static int[] shuffled(SplittableRandom rnd, int n) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) {
            a[i] = i;
        }
        for (int i = n - 1; i > 0; i--) {
            int j = rnd.nextInt(i + 1);
            int t = a[i];
            a[i] = a[j];
            a[j] = t;
        }
        return a;
    }

    // ================================================================================================================
    // faza 2: CP1-SST-004..006 (DESIGN.md 14.12)
    // ================================================================================================================

    private static final String HOLD_HOOK = "sstable.after-write.before-sync";
    private static final long HOLD_MS = 60_000;

    /** Sledeća objava (flush) POSLE prve: isti tok kao {@link #flushIntoOneTable}, ali bez uslova o jednoj tabeli u manifestu. */
    private static ManifestView flushAnother(ScenarioContext c, KvClient kv, Path volume, ManifestView before, String label) throws Exception {
        long t = num(kv.storageStatus().get("nextSequence"), "nextSequence") - 1;
        String rid = c.namedRequestId(label);
        KvClient.Response f = kv.flush(rid);
        FlushOracles.flushPublished(f, rid, t, before);
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after " + label);
        ManifestView m = FlushOracles.publishedState(idle, f, t, VolumeFiles.names(VolumeFiles.sstDir(volume)), VolumeFiles.names(VolumeFiles.tmpDir(volume)));
        awaitCoveredWalCleaned(kv, volume, m.flushedThrough());
        c.expect(m.tableIds().size() == before.tableIds().size() + 1, label + " must publish exactly one more SSTable, but the manifest references " + m.tableIds());
        return m;
    }

    // ================================================================================================================
    // CP1-SST-004
    // ================================================================================================================

    /**
     * Jedna tabela sa >= 20000 ključeva fiksne širine (>= 200 blokova), tri tombstone zapisa unutar prozora skeniranja (dodatak: "poznati
     * tombstone zapisi"). Posle restarta inspector daje blokove i redosled zapisa; prozor, prvi/poslednji blok i očekivanih 20 živih ključeva
     * izračunavaju se PRE skeniranja. Skeniranje A počinje unutar bloka (u poslednjih 10% tabele) i prelazi tombstone zapise, skeniranje B
     * počinje tačno na granici bloka. Brojači se resetuju pre svakog skeniranja ({@link SstPhase2Oracles#rangeScanCounters}).
     */
    static void cp1Sst004(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        int n = 20_000 + rnd.nextInt(2001);
        int limit = 20;
        int startIdx = (int) (n * 0.92) + rnd.nextInt(n / 50);          // 92%..94% ključeva => prvi blok je u poslednjih 10% tabele
        Set<Integer> tombIdx = new TreeSet<>();
        while (tombIdx.size() < 3) {
            tombIdx.add(startIdx + 1 + rnd.nextInt(22));                // unutar prozora prvog skeniranja, nikad na početnom ključu
        }
        List<String> keys = new ArrayList<>(n);
        List<CandidateSet.Mutation> recs = new ArrayList<>(n + 3);
        ReferenceModel model = new ReferenceModel();
        for (int i = 0; i < n; i++) {
            keys.add(intKey("w", 6, i));
        }
        for (int i : shuffled(rnd, n)) {
            byte[] v = SeedData.bytes(rnd, 40, 120);
            v[0] = (byte) (i >>> 24);
            v[1] = (byte) (i >>> 16);
            v[2] = (byte) (i >>> 8);
            v[3] = (byte) i;
            recs.add(CandidateSet.Mutation.put(keys.get(i), v));
            model.put(keys.get(i), v);
        }
        for (int i : tombIdx) {
            recs.add(CandidateSet.Mutation.delete(keys.get(i)));       // fizički tombstone: ključ je bio upisan u istoj generaciji
            model.delete(keys.get(i));
        }
        c.note("keys", n);
        c.note("startIndex", startIdx);
        c.note("tombstoneKeys", tombIdx.stream().map(keys::get).toList().toString());
        Prepared prep = apiTable(c, recs);
        Path volume = prep.volume();
        ManifestView m = prep.manifest();

        c.phase("INSPECT");
        Stopped stopped = stopAndInspect(c, prep.node(), m, true, "sst004");
        Layout layout = stopped.layout();
        SstOracles.largeTable(layout, 20_000, 200, "the stopped volume");
        List<SstPhase2Oracles.Located> located = SstPhase2Oracles.locatedFromInspect(stopped.inspected(), layout, "the stopped volume");
        c.note("tableBlocks", layout.blockCount());
        c.note("tableBytes", layout.sizeBytes());
        int tombstonesInTable = (int) located.stream().filter(SstPhase2Oracles.Located::tombstone).count();
        c.expect(tombstonesInTable == tombIdx.size(), "the physical table must hold exactly the " + tombIdx.size() + " planned tombstones, but holds " + tombstonesInTable);

        // skeniranje A: početak UNUTAR kandidat-bloka u poslednjih 10% tabele, prelazi tombstone zapise
        int endA = endIndexAfterLive(startIdx, limit, tombIdx, rnd.nextInt(3));
        SstPhase2Oracles.ScanPlan planA = SstPhase2Oracles.planScan(layout, located, keys.get(startIdx), keys.get(endA), limit, "scan A");
        // skeniranje B: početak TAČNO na granici bloka (prvi ključ bloka), takođe u poslednjih 10% tabele
        int lo = (int) Math.ceil(layout.blockCount() * 0.92);
        int hi = layout.blockCount() - 4;
        if (lo > hi) {
            throw new ScenarioFailure("SETUP", "the table has too few blocks (" + layout.blockCount() + ") for a boundary window in the last 10%");
        }
        String boundaryKey = layout.blocks().get(lo + rnd.nextInt(hi - lo + 1)).firstKey();
        int boundaryIdx = Integer.parseInt(boundaryKey.substring(1));
        int endB = endIndexAfterLive(boundaryIdx, limit, tombIdx, rnd.nextInt(3));
        SstPhase2Oracles.ScanPlan planB = SstPhase2Oracles.planScan(layout, located, boundaryKey, keys.get(endB), limit, "scan B");
        for (SstPhase2Oracles.ScanPlan p : List.of(planA, planB)) {
            SstPhase2Oracles.windowNearTheEnd(layout, p, "the planned window");
            List<String> modelKeys = keysOf(model.scan(p.start(), p.end(), p.limit()));
            c.expect(modelKeys.equals(p.expectedKeys()), "the independent model and the physical table disagree on the expected keys of " + p.describe());
        }
        c.note("planA", planA.describe().toString());
        c.note("planB", planB.describe().toString());
        c.oracle("CP1-SST-004: before the scans the inspector gives the window: A starts inside block " + planA.firstBlock() + " of " + layout.blockCount() + " and needs blocks ["
                + planA.firstBlock() + ".." + planA.lastBlock() + "] (" + planA.tombstonesSkipped() + " tombstones skipped); B starts exactly at the first key of block " + planB.firstBlock()
                + " and needs [" + planB.firstBlock() + ".." + planB.lastBlock() + "]");

        c.phase("RESTART");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv = n2.client();
        c.awaitReady(n2);
        restartedNode(c, kv, m, "after the restart");
        c.oracle("CP1-SST-004: after the restart no key is in memory and the manifest is unchanged");

        for (Object[] step : new Object[][] {{"A", planA}, {"B", planB}}) {
            String name = (String) step[0];
            SstPhase2Oracles.ScanPlan plan = (SstPhase2Oracles.ScanPlan) step[1];
            c.phase("SCAN_" + name);
            String rid = c.namedRequestId("scan-" + name);
            StatsWindow win = StatsWindow.open(kv);
            KvClient.Response r = kv.scan(plan.start(), plan.end(), plan.limit(), rid);
            Counters ct = Counters.of(win, kv.storageStatus());
            checkScan(r, rid, model.scan(plan.start(), plan.end(), plan.limit()), "scan " + name + " [" + plan.start() + "," + plan.end() + ") limit " + plan.limit());
            c.oracle("CP1-SST-004: scan " + name + " returned exactly " + plan.limit() + " ordered live items " + plan.expectedKeys().get(0) + ".." + plan.expectedKeys().get(plan.limit() - 1)
                    + " with the right count, no duplicates and the exclusive end " + plan.end() + " (tombstones did not use up the limit)");
            SstPhase2Oracles.rangeScanCounters(layout, plan, ct, "scan " + name);
            recordCounters(c, "scan" + name, ct);
            c.oracle("CP1-SST-004: scan " + name + " read " + ct.rangeScanBlocks() + " block(s) (needed " + plan.neededBlocks() + " [" + plan.firstBlock() + ".." + plan.lastBlock() + "] + one boundary block) of "
                    + layout.blockCount() + ", all counted in sstableDataBlocksRead " + ct.blocks() + ", no Bloom probes");
        }
    }

    /** Indeks isključivog kraja: indeks {@code live}-tog živog ključa od {@code startIdx} + 1 + {@code extra}. */
    private static int endIndexAfterLive(int startIdx, int live, Set<Integer> tombstones, int extra) {
        int i = startIdx;
        int seen = 0;
        while (true) {
            if (!tombstones.contains(i) && ++seen == live) {
                return i + 1 + extra;
            }
            i++;
        }
    }

    // ================================================================================================================
    // CP1-SST-005
    // ================================================================================================================

    private static final List<String> SST005_KEYS = List.of("alpha", "beta", "gamma", "delta", "epsilon", "zeta");

    private static byte[] distinctValue(SplittableRandom rnd, List<byte[]> used) {
        byte[] v = SeedData.binaryDistinct(rnd, 8, 64, used);
        used.add(v);
        return v;
    }

    private static SstPhase2Oracles.Version confirmed(ScenarioContext c, KvClient kv, String key, byte[] value, SstPhase2Oracles.Source source, String label) throws Exception {
        String rid = c.namedRequestId(label);
        KvClient.Response r = value == null ? kv.delete(key, rid) : kv.put(key, value, rid);
        expectOk(r, rid, (value == null ? "DELETE " : "PUT ") + key);
        long sequence = num(kv.storageStatus().get("nextSequence"), "nextSequence") - 1;     // redni broj čita se iz statusa, ne računa
        return new SstPhase2Oracles.Version(key, sequence, value, source);
    }

    /** Svih šest imenovanih ključeva (GET) i SCAN [alpha,zzzz) uporedo sa modelom; {@code NOT_FOUND} za obrisane. */
    private static void sst005Point(ScenarioContext c, KvClient kv, ReferenceModel model, String point) throws Exception {
        for (String key : SST005_KEYS) {
            String rid = c.namedRequestId(point + "-get-" + key);
            KvClient.Response r = kv.get(key, rid);
            byte[] expected = model.get(key);
            if (expected == null) {
                expectNotFound(r, rid, point + " GET " + key);
            } else {
                expectValue(r, rid, expected, point + " GET " + key);
            }
        }
        String rid = c.namedRequestId(point + "-scan");
        checkScan(kv.scan("alpha", "zzzz", 100, rid), rid, model.scan("alpha", "zzzz", 100), point + " SCAN [alpha,zzzz)");
    }

    /**
     * Postavka tačno kao u specifikaciji: SSTable 1 (alpha=A1, beta=B1, epsilon=E1), SSTable 2 (alpha=A2, gamma=G2, delta=D2), pa DELETE(beta) i
     * PUT(delta,D3) u nepromenljivoj generaciji zadržanoj jednim PAUSE na {@code sstable.after-write.before-sync}, pa PUT(alpha,A4), DELETE(gamma),
     * PUT(zeta,Z4) u novoj aktivnoj generaciji. Isto živo stanje se proverava za pauze, posle objavljivanja i posle ručnog compaction-a. Dodaci van
     * specifikacije (označeni): nit čitalac proverava svih šest ključeva bez prekida dok se flush oslobađa i dok traje compaction (sonda praznine u
     * čitanju), a fizički izlaz compaction-a se proverava inspector-om (pobednik po rednom broju, tombstone zapisi zadržani).
     */
    static void cp1Sst005(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        List<byte[]> used = new ArrayList<>();
        ScenarioContext.TargetNode n1 = c.startNode(ONE_GENERATION, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m0.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m0.tableIds());

        List<SstPhase2Oracles.Version> versions = new ArrayList<>();
        byte[] a1 = distinctValue(rnd, used);
        byte[] b1 = distinctValue(rnd, used);
        byte[] e1 = distinctValue(rnd, used);
        byte[] a2 = distinctValue(rnd, used);
        byte[] g2 = distinctValue(rnd, used);
        byte[] d2 = distinctValue(rnd, used);
        byte[] d3 = distinctValue(rnd, used);
        byte[] a4 = distinctValue(rnd, used);
        byte[] z4 = distinctValue(rnd, used);
        c.phase("TABLE_1");
        versions.add(confirmed(c, kv, "alpha", a1, SstPhase2Oracles.Source.SSTABLE_1, "put-alpha-A1"));
        versions.add(confirmed(c, kv, "beta", b1, SstPhase2Oracles.Source.SSTABLE_1, "put-beta-B1"));
        versions.add(confirmed(c, kv, "epsilon", e1, SstPhase2Oracles.Source.SSTABLE_1, "put-epsilon-E1"));
        ManifestView m1 = flushAnother(c, kv, volume, m0, "flush-table-1");
        c.phase("TABLE_2");
        versions.add(confirmed(c, kv, "alpha", a2, SstPhase2Oracles.Source.SSTABLE_2, "put-alpha-A2"));
        versions.add(confirmed(c, kv, "gamma", g2, SstPhase2Oracles.Source.SSTABLE_2, "put-gamma-G2"));
        versions.add(confirmed(c, kv, "delta", d2, SstPhase2Oracles.Source.SSTABLE_2, "put-delta-D2"));
        ManifestView m2 = flushAnother(c, kv, volume, m1, "flush-table-2");
        List<Long> tableIds = m2.tableIds();
        long thirdId = m2.nextTableId();
        c.note("tables", tableIds.toString());
        c.note("pausedTableId", thirdId);

        c.phase("PAUSED_FLUSH");
        versions.add(confirmed(c, kv, "beta", null, SstPhase2Oracles.Source.IMMUTABLE, "delete-beta"));
        versions.add(confirmed(c, kv, "delta", d3, SstPhase2Oracles.Source.IMMUTABLE, "put-delta-D3"));
        long immutableMin = versions.get(versions.size() - 2).sequence();
        long immutableMax = versions.get(versions.size() - 1).sequence();
        FailpointClient fp = c.failpoints(n1);
        String hold = c.failpointToken("sst005-pause");
        fp.arm(hold, FailpointClient.Rule.pause(HOLD_HOOK).filter("tableId", Long.valueOf(thirdId)).maxTriggers(1).pauseTimeoutMs(HOLD_MS));
        String flushRid = c.namedRequestId("flush-held");
        ScenarioTask<KvClient.Attempt> flusher = c.spawn("flusher", () -> kv.tryFlush(flushRid));
        fp.awaitState(hold, "TRIGGERED", BUDGET_MS);          // dokaz: izgradnja izlaza je pauzirana, nepromenljiva generacija postoji
        versions.add(confirmed(c, kv, "alpha", a4, SstPhase2Oracles.Source.ACTIVE, "put-alpha-A4"));
        versions.add(confirmed(c, kv, "gamma", null, SstPhase2Oracles.Source.ACTIVE, "delete-gamma"));
        versions.add(confirmed(c, kv, "zeta", z4, SstPhase2Oracles.Source.ACTIVE, "put-zeta-Z4"));
        long activeMin = versions.get(versions.size() - 3).sequence();
        long activeMax = versions.get(versions.size() - 1).sequence();

        TreeMap<String, SstPhase2Oracles.Version> winners = SstPhase2Oracles.winners(versions);
        SstPhase2Oracles.winnerSourcesAsSpecified(winners, Map.of("alpha", SstPhase2Oracles.Source.ACTIVE, "beta", SstPhase2Oracles.Source.IMMUTABLE,
                "gamma", SstPhase2Oracles.Source.ACTIVE, "delta", SstPhase2Oracles.Source.IMMUTABLE, "epsilon", SstPhase2Oracles.Source.SSTABLE_1), "the planted versions");
        ReferenceModel model = SstPhase2Oracles.liveModel(winners);
        ReferenceModel spec = new ReferenceModel();                 // "tačno živo stanje" iz specifikacije, napisano nezavisno
        spec.put("alpha", a4);
        spec.put("delta", d3);
        spec.put("epsilon", e1);
        spec.put("zeta", z4);
        c.expect(keysOf(model.scan("alpha", "zzzz", 100)).equals(keysOf(spec.scan("alpha", "zzzz", 100))) && model.get("beta") == null && model.get("gamma") == null
                && java.util.Arrays.equals(model.get("alpha"), a4) && java.util.Arrays.equals(model.get("delta"), d3),
                "the winner-by-sequence model differs from the live state the specification requires: " + keysOf(model.scan("alpha", "zzzz", 100)));

        Map<String, Object> paused = kv.storageStatus();
        SstPhase2Oracles.pausedSources(paused, tableIds, new long[][] {{versions.get(0).sequence(), versions.get(2).sequence()}, {versions.get(3).sequence(), versions.get(5).sequence()}},
                new long[] {immutableMin, immutableMax}, 2, new long[] {activeMin, activeMax}, 3, "while the flush is paused");
        sst005Point(c, kv, model, "paused");
        c.oracle("CP1-SST-005: while the flush of table " + thirdId + " is held at " + HOLD_HOOK + " the status shows the active MemTable (sequences " + activeMin + ".." + activeMax
                + "), the immutable MemTable (" + immutableMin + ".." + immutableMax + ") and published tables " + tableIds + "; the winners are alpha/gamma active, beta/delta immutable, epsilon in the older table; "
                + "all six GETs and SCAN [alpha,zzzz) show [(alpha,A4),(delta,D3),(epsilon,E1),(zeta,Z4)], beta and gamma NOT_FOUND");

        c.phase("RELEASE");
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong probeSeq = new AtomicLong();
        ScenarioTask<Long> reader = c.spawn("reader", () -> probeReads(c, kv, model, stop, probeSeq));
        fp.release(hold);
        KvClient.Attempt flushed = flusher.await(BUDGET_MS);
        c.expect(flushed.response() != null && flushed.response().status() == 200 && "PUBLISHED".equals(flushed.response().field("result")),
                "the released manual flush must be PUBLISHED, got " + (flushed.response() == null ? flushed.failure() : flushed.response().status() + " " + flushed.response().field("result")));
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after the held flush");
        stop.set(true);
        long probes = reader.await(BUDGET_MS);
        c.expect(probes > 0, "the concurrent reader made no probe");
        List<Long> afterFlush = new ArrayList<>(tableIds);
        afterFlush.add(thirdId);
        SstPhase2Oracles.afterFlushSources(idle, afterFlush, new long[] {immutableMin, immutableMax}, new long[] {activeMin, activeMax}, 3, "after the flush was published");
        sst005Point(c, kv, model, "published");
        c.oracle("CP1-SST-005: after the flush is published the immutable MemTable is gone and table " + thirdId + " holds sequences " + immutableMin + ".." + immutableMax
                + "; the same live state holds ( " + probes + " concurrent whole-state reads around the swap saw no gap, no old value and no revived key: addition beyond the specification)");

        c.phase("COMPACTION");
        long generationBefore = FlushOracles.fromStatus(idle, "before the compaction").generation();
        AtomicBoolean stop2 = new AtomicBoolean();
        ScenarioTask<Long> reader2 = c.spawn("reader-compaction", () -> probeReads(c, kv, model, stop2, probeSeq));
        KvClient.Response compaction = kv.adminPost("/admin/v1/storage/compact");
        Map<String, Object> afterCompaction = awaitIdle(kv, "maintenance to become idle after the compaction");
        stop2.set(true);
        long probes2 = reader2.await(BUDGET_MS);
        List<SstPhase2Oracles.Version> flushedVersions = versions.stream().filter(v -> v.source() != SstPhase2Oracles.Source.ACTIVE).toList();
        TreeMap<String, SstPhase2Oracles.Version> compacted = SstPhase2Oracles.winners(flushedVersions);
        long outMin = compacted.values().stream().mapToLong(SstPhase2Oracles.Version::sequence).min().orElseThrow();
        long outMax = compacted.values().stream().mapToLong(SstPhase2Oracles.Version::sequence).max().orElseThrow();
        SstPhase2Oracles.compactionPublished(compaction, afterFlush, generationBefore, afterCompaction, outMin, outMax, compacted.size(), "after the manual compaction");
        long outputId = num(compaction.field("outputTableId"), "outputTableId");
        sst005Point(c, kv, model, "compacted");
        c.oracle("CP1-SST-005: the manual compaction replaced tables " + afterFlush + " by table " + outputId + " (" + compacted.size() + " keys, sequences " + outMin + ".." + outMax
                + "); the same live state holds again; " + probes2 + " concurrent reads during the compaction saw no gap");

        c.phase("PHYSICAL_OUTPUT");                           // dodatak van specifikacije: pobednik po rednom broju u fajlu
        c.kill(n1);
        Path copy = c.copyVolume(n1, "sst005");
        Map<String, Object> out = c.inspect().sstable(copy, outputId, true);
        TreeMap<String, SstOracles.Physical> physical = SstOracles.recordsFromInspect(out, "the compaction output " + outputId);
        SstPhase2Oracles.compactedRecords(physical, flushedVersions, "the compaction output " + outputId);
        c.oracle("CP1-SST-005 (addition): the compaction output stores one record per key with the HIGHEST sequence of its inputs (alpha=" + compacted.get("alpha").sequence()
                + " not by table order) and keeps the tombstone of beta (" + compacted.get("beta").sequence() + ")");
    }

    /** Nit čitalac: svih šest ključeva uzastopno sve dok se ne zaustavi; svaki odgovor mora odgovarati modelu (praznina je neuspeh). @return broj proba */
    private static long probeReads(ScenarioContext c, KvClient kv, ReferenceModel model, AtomicBoolean stop, AtomicLong seq) throws Exception {
        long count = 0;
        while (!stop.get()) {
            for (String key : SST005_KEYS) {
                String rid = c.namedRequestId("probe-" + seq.incrementAndGet());
                KvClient.Response r = kv.get(key, rid);
                byte[] expected = model.get(key);
                if (expected == null) {
                    expectNotFound(r, rid, "concurrent read GET " + key + " (a gap while the sources are replaced)");
                } else {
                    expectValue(r, rid, expected, "concurrent read GET " + key + " (a gap while the sources are replaced)");
                }
                count++;
            }
        }
        return count;
    }

    // ================================================================================================================
    // CP1-SST-006
    // ================================================================================================================

    /** Pripremljen valjan volumen: zaustavljen čvor (izvor klonova), ID-jevi tabela, raspored i oblasti svake i dva uzorka ključa. */
    private record Sst006Volume(ScenarioContext.TargetNode stopped, List<Long> ids, List<Layout> layouts, List<SstPhase2Oracles.Regions> regions, ManifestView manifest,
                                String keyA, String keyB) {
    }

    /** Šta je jedan podslučaj promenio (za Expectation). */
    private static final class Applied {
        SstPhase2Oracles.Cause cause;
        long offset = -1;
        long newLength = -1;
        String field;
        SstOracles.Block block;
        String description;
    }

    /**
     * Osam NEZAVISNIH podslučajeva (a)-(h) nad klonovima istog valjanog volumena sa dve tabele (položaj oštećene tabele iz seed-a): (a) bajt bloka
     * podataka (sadržaj ili CRC), (b) bajt retkog indeksa, (c) bajt Bloom oblasti, (d) bajt footer-a, (e) skraćivanje unutar referencirane oblasti,
     * (f) uklonjena referencirana tabela, (g) neispravan MANIFEST.json uz očuvanu putanju, (h) važeći JSON sa tačno jednim izmenjenim poljem tabele.
     * Kontrola (dodatak): neizmenjen klon se pokreće i opslužuje. Neuspesi podslučajeva se skupljaju, pa jedan neuspeh ne skriva ostale.
     */
    static void cp1Sst006(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        c.phase("SETUP");
        int n1 = 400 + rnd.nextInt(200);
        int n2 = 400 + rnd.nextInt(200);
        List<CandidateSet.Mutation> t1 = new ArrayList<>();
        List<byte[]> used = new ArrayList<>();
        for (int i : shuffled(rnd, n1)) {
            t1.add(CandidateSet.Mutation.put(intKey("a-", 5, i), SeedData.binaryDistinct(rnd, 16, 160, used)));
        }
        String keyA = t1.get(rnd.nextInt(n1)).key();
        Prepared prep = apiTable(c, t1);
        KvClient kv = prep.node().client();
        Bulk bulk = new Bulk(kv);
        String keyB = null;
        int pick = rnd.nextInt(n2);
        for (int i : shuffled(rnd, n2)) {
            String key = intKey("b-", 5, i);
            bulk.put(key, SeedData.binaryDistinct(rnd, 16, 160, used), c.namedRequestId("t2-" + i));
            if (i == pick) {
                keyB = key;
            }
        }
        ManifestView m2 = flushAnother(c, kv, prep.volume(), prep.manifest(), "flush-table-2");
        c.note("tables", m2.tableIds().toString());
        c.note("keys", n1 + "+" + n2);

        c.kill(prep.node());
        Path base = c.copyVolume(prep.node(), "sst006-base");
        FlushOracles.sameManifest(m2, FlushOracles.fromInspect(c.inspect().manifest(base), "the prepared volume"), "the prepared volume");
        List<Layout> layouts = new ArrayList<>();
        List<SstPhase2Oracles.Regions> regions = new ArrayList<>();
        for (long id : m2.tableIds()) {
            Map<String, Object> json = c.inspect().sstable(base, id, false);
            Layout layout = SstOracles.layoutFromInspect(json, "inspect sstable " + id);
            c.expect(layout.blockCount() >= 3, "table " + id + " must have several data blocks, but has " + layout.blockCount());
            layouts.add(layout);
            regions.add(SstPhase2Oracles.regionsFromInspect(json, "inspect sstable " + id));
        }
        Sst006Volume v = new Sst006Volume(prep.node(), m2.tableIds(), layouts, regions, m2, keyA, keyB);
        c.oracle("CP1-SST-006: the prepared volume is valid: manifest generation " + m2.generation() + " references tables " + m2.tableIds() + " with " + layouts.get(0).blockCount() + " and "
                + layouts.get(1).blockCount() + " data blocks");

        c.phase("CONTROL");                                   // dodatak van specifikacije: bez izmene čvor se pokreće i opslužuje
        Path control = c.copyVolume(prep.node(), "sst006-control");
        ScenarioContext.TargetNode cn = c.startNode(NodeOptions.DEFAULTS, control);
        try {
            c.awaitReady(cn);
            for (String key : List.of(keyA, keyB)) {
                String rid = c.namedRequestId("control-get-" + key);
                expectOk(cn.client().get(key, rid), rid, "control GET " + key);
            }
        } finally {
            c.kill(cn);
        }
        c.oracle("CP1-SST-006 (addition): the undamaged clone starts READY and serves " + keyA + " and " + keyB + ", so every failure below has exactly the planted cause");

        List<String> failures = new ArrayList<>();
        for (char tag : "abcdefgh".toCharArray()) {
            try {
                sst006Subcase(c, v, tag, rnd);
            } catch (ScenarioFailure f) {
                failures.add("subcase (" + tag + "): " + f.getMessage());
            }
        }
        if (!failures.isEmpty()) {
            throw new ScenarioFailure(failures.size() + " of 8 subcases failed:\n" + String.join("\n", failures));
        }
    }

    private static void sst006Subcase(ScenarioContext c, Sst006Volume v, char tag, SplittableRandom rnd) throws Exception {
        String label = "(" + tag + ")";
        c.phase("SUBCASE_" + tag);
        Path clone = c.copyVolume(v.stopped(), "sst006-" + tag);
        int t = rnd.nextInt(v.ids().size());
        long id = v.ids().get(t);
        String file = VolumeFiles.sstName(id);
        Path sst = VolumeFiles.sstDir(clone).resolve(file);
        Path manifest = VolumeFiles.manifestFile(clone);
        Layout layout = v.layouts().get(t);
        SstPhase2Oracles.Regions rg = v.regions().get(t);
        Applied a = new Applied();
        int mask = 1 << rnd.nextInt(8);
        switch (tag) {
            case 'a' -> {
                a.cause = SstPhase2Oracles.Cause.DATA_BLOCK;
                a.block = layout.blocks().get(rnd.nextInt(layout.blockCount()));
                boolean crcByte = rnd.nextBoolean();                                  // sadržaj bloka ili njegova kontrolna suma (poslednja 4 bajta)
                a.offset = crcByte ? a.block.offset() + a.block.length() - 4 + rnd.nextInt(4) : a.block.offset() + 8 + rnd.nextLong(a.block.length() - 12);
                a.description = (crcByte ? "block checksum" : "block content") + " byte";
                SstDamage.flipByte(sst, a.offset, mask, c.trace());
            }
            case 'b' -> {
                a.cause = SstPhase2Oracles.Cause.INDEX;
                a.offset = rg.indexOffset() + rnd.nextLong(rg.indexLength());
                a.description = "sparse index byte";
                SstDamage.flipByte(sst, a.offset, mask, c.trace());
            }
            case 'c' -> {
                a.cause = SstPhase2Oracles.Cause.BLOOM;
                a.offset = rg.bloomOffset() + rnd.nextLong(rg.bloomLength());
                a.description = "Bloom region byte";
                SstDamage.flipByte(sst, a.offset, mask, c.trace());
            }
            case 'd' -> {
                a.cause = SstPhase2Oracles.Cause.FOOTER;
                a.offset = rg.footerOffset() + rnd.nextLong(rg.footerLength());
                a.description = "footer byte";
                SstDamage.flipByte(sst, a.offset, mask, c.trace());
            }
            case 'e' -> {
                a.cause = SstPhase2Oracles.Cause.TRUNCATED_REGION;
                long[][] inside = {{rg.dataOffset(), rg.dataLength()}, {rg.indexOffset(), rg.indexLength()}, {rg.bloomOffset(), rg.bloomLength()}, {rg.footerOffset(), rg.footerLength()}};
                long[] region = inside[rnd.nextInt(inside.length)];
                a.newLength = region[0] + 1 + rnd.nextLong(region[1] - 1);              // strogo unutar jedne referencirane oblasti
                a.description = "truncation to " + a.newLength + " bytes";
                SstDamage.truncate(sst, a.newLength, c.trace());
            }
            case 'f' -> {
                a.cause = SstPhase2Oracles.Cause.REFERENCED_FILE_MISSING;
                a.description = "removed " + file;
                SstDamage.remove(sst, c.trace());
            }
            case 'g' -> {
                a.cause = SstPhase2Oracles.Cause.MANIFEST_INVALID;
                long length = Files.size(manifest);
                switch (rnd.nextInt(3)) {
                    case 0 -> {
                        SstDamage.overwrite(manifest, "{ not json\n".getBytes(java.nio.charset.StandardCharsets.UTF_8), c.trace());
                        a.description = "MANIFEST.json replaced by text that is not JSON";
                    }
                    case 1 -> {
                        a.newLength = length / 2;
                        SstDamage.truncate(manifest, a.newLength, c.trace());
                        a.description = "MANIFEST.json truncated to " + a.newLength + " bytes";
                    }
                    default -> {
                        a.offset = 80 + rnd.nextLong(length - 27 - 80);                // telo posle zaglavlja sa verzijom: ASCII ostaje ASCII
                        SstDamage.flipByte(manifest, a.offset, 1, c.trace());
                        a.description = "one body byte of MANIFEST.json at offset " + a.offset;
                    }
                }
            }
            default -> {
                a.cause = SstPhase2Oracles.Cause.MANIFEST_TABLE_MISMATCH;
                String[] fields = {"minKey", "maxKey", "minSequence", "maxSequence", "entryCount", "sizeBytes"};
                a.field = fields[rnd.nextInt(fields.length)];
                String field = a.field;
                String[] change = SstDamage.editTableField(manifest, id, field, old -> {
                    if (old.startsWith("\"")) {
                        return old.substring(0, old.length() - 1) + "0\"";
                    }
                    long value = Long.parseLong(old.trim());
                    return Long.toString(field.equals("maxSequence") ? value - 1 : value + 1);
                }, c.trace());
                a.description = "manifest field sstables[" + t + "]." + field + " " + change[0] + " -> " + change[1];
            }
        }
        c.note("subcase." + tag, "table " + id + ": " + a.description);
        SstPhase2Oracles.Expectation e = new SstPhase2Oracles.Expectation(a.cause, id, file, t, a.field, a.offset, a.newLength, a.block, rg);
        Map<String, String> before = SstDamage.digests(clone);

        InspectTool.Result mi = c.inspect().runAny("manifest", "--data-dir", clone.toString());
        InspectTool.Result si = tag == 'g' ? null : c.inspect().runAny("sstable", Long.toString(id), "--data-dir", clone.toString());
        SstPhase2Oracles.Inspected inspected = new SstPhase2Oracles.Inspected(mi.exitCode(), mi.json(), si == null ? -1 : si.exitCode(), si == null ? null : si.json());
        SstPhase2Oracles.Problem problem = SstPhase2Oracles.inspectorProblem(e, inspected, label);
        c.oracle("CP1-SST-006 " + label + ": " + a.description + "; inspect manifest exits " + mi.exitCode() + (si == null ? "" : ", inspect sstable " + id + " exits " + si.exitCode())
                + " and names " + problem.category() + " (" + problem.reason() + ")");

        for (int attempt = 1; attempt <= 2; attempt++) {                      // drugi pokušaj: dijagnostika je stabilna
            c.phase("SUBCASE_" + tag + "_START_" + attempt);
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, clone);
            try {
                String lifecycle = c.awaitLifecycle(n, Set.of("FAILED", "READY"), BUDGET_MS);
                KvClient kv = n.client();
                KvClient.Response ready = kv.adminGet("/health/ready");
                Map<String, Object> node = kv.nodeStatus();
                Map<String, Object> storage = kv.storageStatus();
                List<SstPhase2Oracles.Reply> traffic = new ArrayList<>();
                for (String key : List.of(v.keyA(), v.keyB(), "zz-never-written")) {
                    KvClient.Response r = kv.get(key, c.namedRequestId(tag + "-" + attempt + "-get-" + key));
                    traffic.add(new SstPhase2Oracles.Reply("GET " + key, r.status(), r.errorCode()));
                }
                KvClient.Response scan = kv.scan("a-", "c-", 100, c.namedRequestId(tag + "-" + attempt + "-scan"));
                traffic.add(new SstPhase2Oracles.Reply("SCAN [a-,c-)", scan.status(), scan.errorCode()));
                KvClient.Response put = kv.put(v.keyA(), new byte[] {1}, c.namedRequestId(tag + "-" + attempt + "-put"));
                traffic.add(new SstPhase2Oracles.Reply("PUT " + v.keyA(), put.status(), put.errorCode()));
                KvClient.Response del = kv.delete(v.keyB(), c.namedRequestId(tag + "-" + attempt + "-delete"));
                traffic.add(new SstPhase2Oracles.Reply("DELETE " + v.keyB(), del.status(), del.errorCode()));
                SstPhase2Oracles.startupRefused(new SstPhase2Oracles.Startup(lifecycle, ready.status(), node, storage, traffic), label + " start " + attempt);
                c.oracle("CP1-SST-006 " + label + ": lifecycle FAILED, /health/ready 503, engine mode FAILED, and every GET, SCAN, PUT and DELETE (including keys of the undamaged table) is 503 NODE_NOT_READY");
                SstPhase2Oracles.startupNamesTheCause(e, node, problem, label + " start " + attempt);
                SstPhase2Oracles.startupLogAgrees(Files.readString(n.child().logFile(), java.nio.charset.StandardCharsets.UTF_8), node, label + " start " + attempt);
                c.oracle("CP1-SST-006 " + label + ": the start-up diagnostics name " + ((Map<?, ?>) node.get("lastFatalError")).get("code") + " in " + ((Map<?, ?>) node.get("diagnostics")).get("file")
                        + ", agree with the inspector and with the startup.failed log record");
            } finally {
                c.kill(n);
            }
            SstPhase2Oracles.filesUntouched(before, SstDamage.digests(clone), label + " after start " + attempt);
        }
        c.oracle("CP1-SST-006 " + label + ": after both failed starts every file is byte-identical (SHA-256), nothing was deleted as an orphan, repaired, rebuilt or created");
    }
}
