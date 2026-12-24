package dlsm.studenttests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import static dlsm.studenttests.ScenarioSupport.*;

/** CP1-API-001..005 (odeljak 29.1). Implementirani su 001, 002 i 003; 004 i 005 su registrovani (NOT_IMPLEMENTED). */
final class ApiScenarios {

    private ApiScenarios() {
    }

    /**
     * CP1-API-001: PUT(alpha,A) → GET → PUT(alpha,B) → GET → PUT(alpha,E=prazno) → GET → SCAN[alpha,alphb).
     * Invarijante I1-I3 bez pada. Fizički oracle: tri redna broja, tri WAL dopisivanja i tri uspešna force poziva,
     * jedan zapis za {@code alpha} u aktivnoj MemTable. Ne dokazuje preživljavanje naglog restarta (WAL scenariji).
     */
    static void cp1Api001(ScenarioContext c) throws Exception {
        c.phase("SETUP");
        ScenarioContext.TargetNode node = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = node.client();
        c.awaitReady(node);
        Map<String, Object> before = kv.storageStatus();
        long next = num(before.get("nextSequence"), "nextSequence");
        c.expect(next == 1, "the volume is not clean (nextSequence=" + next + ", expected 1); use an empty volume (./dbctl reset)");
        KvClient.Response reset = kv.resetStats();
        c.expect(reset.status() == 200, "stats reset returned HTTP " + reset.status() + " (the target needs TEST_MODE=true)");

        SplittableRandom rnd = c.random();
        byte[] a = new byte[12 + rnd.nextInt(13)];
        byte[] b = new byte[5 + rnd.nextInt(20)];
        fill(rnd, a);
        fill(rnd, b);
        a[0] = 0x00;                 // netekstualni bajtovi: 00 FF 80 i neispravan UTF-8 niz C3 28
        a[1] = (byte) 0xFF;
        a[2] = (byte) 0x80;
        a[3] = (byte) 0xC3;
        a[4] = 0x28;
        b[0] = (byte) 0xFE;          // B se razlikuje od A već u prvom bajtu
        byte[] e = new byte[0];

        c.phase("WRITE_READ");
        String[] ids = new String[7];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = c.requestId(i);
        }
        expectOk(kv.put("alpha", a, ids[0]), ids[0], "PUT alpha=A");
        expectValue(kv.get("alpha", c.requestId(100)), c.requestId(100), a, "GET alpha after A");
        expectOk(kv.put("alpha", b, ids[1]), ids[1], "PUT alpha=B");
        expectValue(kv.get("alpha", c.requestId(101)), c.requestId(101), b, "GET alpha after B");
        expectOk(kv.put("alpha", e, ids[2]), ids[2], "PUT alpha=E (empty)");
        KvClient.Response empty = kv.get("alpha", c.requestId(102));
        c.expect(empty.status() != 404, "GET of the empty value returned 404 (empty must not be NOT_FOUND)");
        expectValue(empty, c.requestId(102), e, "GET alpha after E");

        c.phase("SCAN");
        String scanId = c.requestId(103);
        KvClient.Response scan = kv.scan("alpha", "alphb", 10, scanId);
        expectOk(scan, scanId, "SCAN [alpha,alphb)", false);
        List<?> observed = list(scan.field("observedPartitions"), "observedPartitions");
        c.expect(observed.size() == 1 && Long.valueOf(0).equals(obj(observed.get(0), "observedPartitions[0]").get("partitionId"))
                && Long.valueOf(0).equals(obj(observed.get(0), "observedPartitions[0]").get("epoch")),
                "standalone SCAN must observe exactly one synthetic partition (0,0)");
        List<?> items = list(scan.field("items"), "items");
        c.expect(items.size() == 1, "SCAN must contain exactly one item for alpha, got " + items.size());
        Map<String, Object> item = obj(items.get(0), "items[0]");
        c.expect("alpha".equals(item.get("key")), "SCAN item key is " + item.get("key"));
        c.expect("".equals(item.get("value")), "SCAN item value must be the empty Base64 string, got " + item.get("value"));
        c.expect(Long.valueOf(1).equals(scan.field("count")), "SCAN count is " + scan.field("count"));

        c.phase("PHYSICAL_ORACLE");
        Map<String, Object> st = kv.storageStatus();
        c.expect(num(st.get("nextSequence"), "nextSequence") == 4, "nextSequence is " + st.get("nextSequence") + ", expected 4");
        c.expect(stat(st, "walAppendAttempts") == 3 && stat(st, "walAppendsCompleted") == 3,
                "expected 3 completed WAL appends, got attempts=" + stat(st, "walAppendAttempts") + " completed=" + stat(st, "walAppendsCompleted"));
        c.expect(stat(st, "walForceAttempts") == 3 && stat(st, "walForcesSucceeded") == 3,
                "expected 3 successful WAL forces (one per PUT), got attempts=" + stat(st, "walForceAttempts") + " succeeded=" + stat(st, "walForcesSucceeded"));
        Map<String, Object> active = obj(st.get("activeMemtable"), "activeMemtable");
        c.expect(num(active.get("entryCount"), "activeMemtable.entryCount") == 1,
                "the active MemTable must hold one record for alpha, has " + active.get("entryCount"));
        c.expect(st.get("immutableMemtable") == null, "no immutable MemTable is expected");
        Map<String, Object> p0 = partition0(kv.nodeStatus());
        c.expect(Long.valueOf(3).equals(p0.get("lastAcceptedSequence")) && Long.valueOf(3).equals(p0.get("lastDurableSequence")),
                "lastAcceptedSequence/lastDurableSequence must both be 3, got " + p0.get("lastAcceptedSequence") + "/" + p0.get("lastDurableSequence"));
    }

    private static void fill(SplittableRandom rnd, byte[] bytes) {
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) rnd.nextInt(256);
        }
    }

    /**
     * CP1-API-002: {@code PUT(alpha,A)}, pa DELETE postojećeg {@code alpha} i nikad stvorenog {@code ghost} (svaki sa GET-om
     * koji mora biti 404 NOT_FOUND), ručni flush, zaustavljanje (SIGKILL), pregled objavljene SSTable inspector-om nad
     * KOPIJOM volumena, restart nad istim volumenom i ponovljeni GET/SCAN. Broj prethodnih prepisivanja i ponovljenih
     * brisanja izvodi se iz seed-a. Invarijante: I3 i I8 (tombstone je pravi uređeni zapis), I6 (restart ne oživljava
     * {@code A}). Ne konstruiše starije vrednosti raspoređene u više SSTable fajlova (scenariji spajanja i compaction).
     */
    static void cp1Api002(ScenarioContext c) throws Exception {
        final String alive = "alpha";
        final String ghost = "ghost";
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        StatsWindow stats = StatsWindow.open(kv);

        SplittableRandom rnd = c.random();
        int overwrites = rnd.nextInt(3);
        int aliveDeletes = 1 + rnd.nextInt(3);
        int ghostDeletes = 1 + rnd.nextInt(3);
        List<byte[]> used = new ArrayList<>();
        List<byte[]> earlier = new ArrayList<>();
        for (int i = 0; i < overwrites; i++) {
            byte[] v = SeedData.distinct(rnd, 0, 40, used);
            used.add(v);
            earlier.add(v);
        }
        byte[] a = SeedData.binaryDistinct(rnd, 3, 40, used);
        c.note("overwritesBeforeDelete", (long) overwrites);
        c.note("repeatedDeletes", (long) (aliveDeletes + ghostDeletes));

        ModelClient m = new ModelClient(c, kv);
        c.phase("PUT");
        c.expect(m.model().get(ghost) == null, "ghost must never have been created");
        for (byte[] v : earlier) {
            m.put(alive, v);
        }
        long putSeq = m.put(alive, a);
        m.expectGet(alive, "after PUT(alpha,A)");
        m.expectGet(ghost, "before any DELETE (never created)");
        c.oracle("setup: GET(alpha)=A and GET(ghost)=404");

        c.phase("DELETE_EXISTING");
        long aliveDeleteSeq = -1;
        for (int i = 0; i < aliveDeletes; i++) {
            aliveDeleteSeq = m.delete(alive);
            m.expectGet(alive, "after DELETE #" + (i + 1));
        }
        c.oracle("DELETE(alpha) is 200 and GET(alpha) is 404 NOT_FOUND");

        c.phase("DELETE_MISSING");
        long ghostDeleteSeq = -1;
        for (int i = 0; i < ghostDeletes; i++) {
            ghostDeleteSeq = m.delete(ghost);
            m.expectGet(ghost, "after DELETE #" + (i + 1));
        }
        c.oracle("DELETE(ghost) of a never created key is 200 and GET(ghost) is 404 NOT_FOUND");

        c.phase("SCAN_BEFORE_FLUSH");
        int limit = 100 + rnd.nextInt(901);
        m.expectScan("a", "z", limit, "both deleted keys covered");
        c.oracle("SCAN over alpha and ghost emits neither");

        c.phase("PHYSICAL_PRE_FLUSH");
        int mutations = overwrites + 1 + aliveDeletes + ghostDeletes;
        c.expect(m.sequences().size() == mutations, "internal: expected " + mutations + " tracked mutations");
        c.expect(aliveDeleteSeq > putSeq && ghostDeleteSeq > putSeq, "both DELETE sequences must be above the old PUT's " + putSeq
                + " (alpha " + aliveDeleteSeq + ", ghost " + ghostDeleteSeq + ")");
        Map<String, Object> pre = kv.storageStatus();
        c.expect(num(pre.get("nextSequence"), "nextSequence") == mutations + 1L,
                "every mutation, including DELETE of a missing key, consumes one sequence: nextSequence is " + pre.get("nextSequence")
                        + ", expected " + (mutations + 1));
        c.expect(stats.delta(pre, "walAppendsCompleted") == mutations && stats.delta(pre, "walForcesSucceeded") == mutations,
                "expected one completed append and one successful force per mutation (" + mutations + "), got appends="
                        + stats.delta(pre, "walAppendsCompleted") + " forces=" + stats.delta(pre, "walForcesSucceeded"));
        c.oracle("DELETE consumed sequences above the old PUT; one append and one force each");

        c.phase("FLUSH");
        long lastSeq = m.lastSequence();
        KvClient.Response flush = kv.flush();
        c.expect(flush.status() == 200 && "PUBLISHED".equals(flush.field("result")),
                "manual flush must publish a table, got HTTP " + flush.status() + " result " + flush.field("result"));
        c.expect(!list(flush.field("publishedTableIds"), "publishedTableIds").isEmpty(), "flush reported no published table");
        Map<String, Object> published = Await.until("the flushed manifest to cover sequence " + lastSeq, 15_000, () -> {
            Map<String, Object> st = kv.storageStatus();
            Map<String, Object> mf = obj(st.get("manifest"), "manifest");
            boolean covered = num(mf.get("flushedThroughSequence"), "manifest.flushedThroughSequence") >= lastSeq
                    && num(mf.get("sstableCount"), "manifest.sstableCount") >= 1;
            return covered ? Await.Polled.done(st) : Await.Polled.pending("manifest " + mf);
        });
        long generation = num(obj(published.get("manifest"), "manifest").get("generation"), "manifest.generation");
        c.note("manifestGeneration", generation);
        c.note("publishedTableIds", flush.field("publishedTableIds"));
        c.oracle("flush published a table whose manifest covers the DELETE sequences");

        c.phase("STOP");
        c.expect(c.kill(n1) != 0, "a killed process must not exit with code 0");

        c.phase("INSPECT");
        java.nio.file.Path copy = c.copyVolume(n1, "inspect");
        InspectTool inspect = c.inspect();
        Map<String, Object> manifest = inspect.manifest(copy);
        List<Map<String, Object>> tables = new ArrayList<>();
        for (Object t : list(manifest.get("tables"), "manifest.tables")) {
            long id = num(obj(t, "tables[]").get("tableId"), "tables[].tableId");
            tables.add(inspect.sstable(copy, id, true));
        }
        Map<String, Long> tombstones = new LinkedHashMap<>();
        tombstones.put(alive, aliveDeleteSeq);
        tombstones.put(ghost, ghostDeleteSeq);
        ApiOracles.checkDeleteRecords(manifest, tables, tombstones, putSeq);
        c.oracle("inspector shows a tombstone for alpha and for ghost, covered by the manifest high-water mark");

        c.phase("RESTART");
        ScenarioContext.TargetNode n2 = c.restart(n1, NodeOptions.DEFAULTS);
        c.awaitReady(n2);
        KvClient kv2 = n2.client();
        ModelClient after = new ModelClient(c, kv2, m.model());

        c.phase("AFTER_RESTART");
        after.expectGet(alive, "after restart (alpha must not be resurrected)");
        after.expectGet(ghost, "after restart");
        after.expectScan("a", "z", limit, "after restart");
        Map<String, Object> post = kv2.storageStatus();
        Map<String, Object> mf = obj(post.get("manifest"), "manifest");
        c.expect(num(mf.get("flushedThroughSequence"), "manifest.flushedThroughSequence") >= lastSeq,
                "after restart the manifest high-water mark must still cover " + lastSeq);
        c.expect(num(post.get("nextSequence"), "nextSequence") > lastSeq,
                "after restart nextSequence (" + post.get("nextSequence") + ") must be above the last DELETE sequence " + lastSeq);
        c.oracle("after restart both GET are 404 NOT_FOUND and the SCAN is empty");
    }

    // ------------------------------------------------------------------ CP1-API-003

    /**
     * CP1-API-003: {@code a=A, alpha=A1, beta=B, delta=D1, epsilon=prazno, omega=O, zulu=Z}, pa {@code delta=D2} i
     * brisanje {@code beta}; skeniranja (a) [alpha,omega) limit 100, (b) isti opseg limit 2, (c) [a,alpha), (d) [omega,zulu)
     * imaju tačno propisane liste. Vrednosti su izvedene iz seed-a. Dodatno (iz varijacija osoblja): limiti 1, 3 i seed-limit
     * iz 1..1000 prema modelu, i dokaz da se susedni opsezi [a,omega) i [omega,zulu) dodiruju bez dupliranja omega.
     * Invarijante: I3, I8 (bez pada). Ne dokazuje efikasno pozicioniranje u velikoj tabeli ni snapshot (API-005, SST-003/004).
     */
    static void cp1Api003(ScenarioContext c) throws Exception {
        c.phase("SETUP");
        ScenarioContext.TargetNode node = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = node.client();
        c.awaitReady(node);
        requireCleanVolume(c, kv);

        SplittableRandom rnd = c.random();
        List<byte[]> used = new ArrayList<>();
        byte[] vA = next003Value(rnd, used);
        byte[] vA1 = next003Value(rnd, used);
        byte[] vB = next003Value(rnd, used);
        byte[] vD1 = next003Value(rnd, used);
        byte[] vD2 = next003Value(rnd, used);
        byte[] vO = next003Value(rnd, used);
        byte[] vZ = next003Value(rnd, used);
        byte[] empty = new byte[0];

        ModelClient m = new ModelClient(c, kv);
        c.phase("BUILD_STATE");
        m.put("a", vA);
        m.put("alpha", vA1);
        m.put("beta", vB);
        m.put("delta", vD1);
        m.put("epsilon", empty);
        m.put("omega", vO);
        m.put("zulu", vZ);
        m.put("delta", vD2);
        m.delete("beta");
        c.oracle("state built: 7 keys, delta overwritten, beta deleted");

        // Propisane liste iz specifikacije, izgrađene iz seed vrednosti (ne iz modela), pa upoređene i sa modelom.
        List<ReferenceModel.Entry> listA = List.of(entry("alpha", vA1), entry("delta", vD2), entry("epsilon", empty));
        List<ReferenceModel.Entry> listB = listA.subList(0, 2);
        List<ReferenceModel.Entry> listC = List.of(entry("a", vA));
        List<ReferenceModel.Entry> listD = List.of(entry("omega", vO));
        ApiOracles.Scan003Facts facts = new ApiOracles.Scan003Facts("omega", "beta", "epsilon", "delta", vD1);

        c.phase("SCAN_A");
        scan003(c, kv, m, "alpha", "omega", 100, listA, facts, "(a)");
        c.oracle("(a) SCAN[alpha,omega) limit 100 is exactly [(alpha,A1),(delta,D2),(epsilon,empty)]");
        c.phase("SCAN_B");
        scan003(c, kv, m, "alpha", "omega", 2, listB, facts, "(b)");
        c.oracle("(b) limit 2 is exactly the first two items of (a)");
        c.phase("SCAN_C");
        scan003(c, kv, m, "a", "alpha", 100, listC, facts, "(c)");
        c.oracle("(c) SCAN[a,alpha) is exactly [(a,A)]");
        c.phase("SCAN_D");
        scan003(c, kv, m, "omega", "zulu", 100, listD, facts, "(d)");
        c.oracle("(d) SCAN[omega,zulu) is exactly [(omega,O)]");

        c.phase("LIMIT_VARIATIONS");
        int seededLimit = 1 + rnd.nextInt(1000);
        for (int limit : new int[] {1, 3, seededLimit}) {
            String rid = c.nextRequestId();
            checkScan(kv.scan("alpha", "omega", limit, rid), rid, m.model().scan("alpha", "omega", limit),
                    "limit variation SCAN [alpha,omega) limit " + limit);
        }
        c.oracle("limits 1, 3 and a seed-derived limit in 1..1000 agree with the independent model");

        c.phase("ADJACENT_RANGES");
        String r1 = c.nextRequestId();
        String r2 = c.nextRequestId();
        String r3 = c.nextRequestId();
        KvClient.Response low = kv.scan("a", "omega", 100, r1);
        KvClient.Response high = kv.scan("omega", "zulu", 100, r2);
        KvClient.Response whole = kv.scan("a", "zulu", 100, r3);
        checkScan(low, r1, m.model().scan("a", "omega", 100), "adjacent SCAN [a,omega)");
        checkScan(high, r2, m.model().scan("omega", "zulu", 100), "adjacent SCAN [omega,zulu)");
        checkScan(whole, r3, m.model().scan("a", "zulu", 100), "SCAN [a,zulu)");
        List<ReferenceModel.Entry> joined = new ArrayList<>(decodeItems(list(low.field("items"), "items"), "low"));
        joined.addAll(decodeItems(list(high.field("items"), "items"), "high"));
        List<ReferenceModel.Entry> all = decodeItems(list(whole.field("items"), "items"), "whole");
        c.expect(keysOf(joined).equals(keysOf(all)), "adjacent ranges must not duplicate or lose the shared boundary: " + keysOf(joined) + " vs " + keysOf(all));
        c.oracle("adjacent half-open ranges touch at omega without double inclusion");
    }

    private static byte[] next003Value(SplittableRandom rnd, List<byte[]> used) {
        byte[] v = SeedData.distinct(rnd, 1, 40, used);   // neprazne i međusobno različite (zastarela vrednost ne liči na tačnu)
        used.add(v);
        return v;
    }

    private static ReferenceModel.Entry entry(String key, byte[] value) {
        return new ReferenceModel.Entry(key, value);
    }

    /** Jedno skeniranje: propisana lista mora biti jednaka listi modela, pa se poredi sa odgovorom čvora. */
    private static void scan003(ScenarioContext c, KvClient kv, ModelClient m, String start, String end, int limit,
                                List<ReferenceModel.Entry> literal, ApiOracles.Scan003Facts facts, String label) throws Exception {
        List<ReferenceModel.Entry> fromModel = m.model().scan(start, end, limit);
        c.expect(sameEntries(fromModel, literal), "internal: the reference model disagrees with the specified list for " + label);
        String rid = c.nextRequestId();
        KvClient.Response r = kv.scan(start, end, limit, rid);
        ApiOracles.checkScan003(r, rid, literal, label + " SCAN [" + start + "," + end + ") limit " + limit, facts);
    }

    private static boolean sameEntries(List<ReferenceModel.Entry> x, List<ReferenceModel.Entry> y) {
        if (x.size() != y.size()) {
            return false;
        }
        for (int i = 0; i < x.size(); i++) {
            if (!x.get(i).key().equals(y.get(i).key()) || !java.util.Arrays.equals(x.get(i).value(), y.get(i).value())) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ CP1-API-004

    /**
     * CP1-API-004: {@code wal.after-sync.before-memtable} sa PAUSE filtrirano na {@code CP1-API-004-A.s<seed>}; PUT(alpha,A)
     * se pauzira posle WAL force-a (TRIGGERED = A je linearizovan), tek tada se iz drugog klijenta zove PUT(alpha,B); A se
     * oslobađa, oba odgovora se čekaju uz ograničen rok. Završna vrednost i vrednost posle SIGKILL-a i restarta moraju biti
     * B; WAL ima dva kompletna okvira sa rastućim rednim brojevima (A pre B), dva uspešna force-a, a u SSTable pobeđuje B.
     * Iz seed-a se izvode vrednosti (različitih dužina), redosled dužina i da li postoji treći pisac posle oslobađanja.
     * Invarijante: I1, I2, I3, I6. Ne dokazuje svaku konkurentnu istoriju niti da B završava dok je A pauziran.
     */
    static void cp1Api004(ScenarioContext c) throws Exception {
        final String key = "alpha";
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        StatsWindow stats = StatsWindow.open(kv);

        SplittableRandom rnd = c.random();
        boolean third = rnd.nextBoolean();
        int writes = third ? 3 : 2;
        List<Integer> lengths = new ArrayList<>(List.of(3 + rnd.nextInt(10), 14 + rnd.nextInt(10), 25 + rnd.nextInt(10)));
        java.util.Collections.shuffle(lengths, new java.util.Random(rnd.nextLong()));   // različite dužine, seed bira poredak
        List<byte[]> used = new ArrayList<>();
        byte[] a = SeedData.bytes(rnd, lengths.get(0), lengths.get(0));
        byte[] b = SeedData.bytes(rnd, lengths.get(1), lengths.get(1));
        byte[] cc = SeedData.bytes(rnd, lengths.get(2), lengths.get(2));
        c.note("thirdWriter", third);
        String ridA = c.namedRequestId("A");
        String ridB = c.namedRequestId("B");
        String ridC = c.namedRequestId("C");
        OpLog log = new OpLog(c.trace());
        FailpointClient fp = c.failpoints(n1);
        String token = c.failpointToken("pause-A");

        c.phase("ARM");
        fp.arm(token, FailpointClient.Rule.pause("wal.after-sync.before-memtable").forRequest(ridA));

        c.phase("START_A");
        ScenarioTask<KvClient.Attempt> taskA = c.spawn("client-A", () -> write(log, kv, "client-A", ridA, key, a));

        c.phase("AWAIT_TRIGGERED");
        fp.awaitState(token, "TRIGGERED", FailpointClient.DEFAULT_AWAIT_MS);
        c.expect(!taskA.isDone(), "A must not have answered while it is paused at the hook");
        c.oracle("A reached wal.after-sync.before-memtable (its WAL force is done) and has not answered");

        c.phase("START_B");
        ScenarioTask<KvClient.Attempt> taskB = c.spawn("client-B", () -> write(log, kv, "client-B", ridB, key, b));
        Await.until("B to be invoked", 5_000, () -> log.invoked(ridB) ? Await.Polled.done(Boolean.TRUE) : Await.Polled.pending("B not invoked yet"));
        c.expect(kv.storageStatus() != null, "the admin API must answer while A is paused");   // nema deadlock-a administracije

        c.phase("RELEASE");
        fp.release(token);

        c.phase("AWAIT_RESPONSES");
        KvClient.Attempt ra = taskA.await(15_000);
        KvClient.Attempt rb = taskB.await(15_000);
        expectWriteAnswered(ra, ridA, "PUT alpha=A");
        expectWriteAnswered(rb, ridB, "PUT alpha=B");
        c.oracle("both PUT calls returned 200");

        byte[] expectedFinal = b;
        List<byte[]> order = new ArrayList<>(List.of(a, b));
        if (third) {
            ScenarioTask<KvClient.Attempt> taskC = c.spawn("client-C", () -> write(log, kv, "client-C", ridC, key, cc));
            expectWriteAnswered(taskC.await(15_000), ridC, "PUT alpha=C");
            expectedFinal = cc;
            order.add(cc);
        }

        c.phase("LOGICAL_ORACLE");
        String getId = c.nextRequestId();
        KvClient.Response got = kv.get(key, getId);
        expectOk(got, getId, "GET alpha after the writes");
        byte[] observed = got.valueBytes();
        Map<String, byte[]> valueById = new LinkedHashMap<>();
        valueById.put(ridA, a);
        valueById.put(ridB, b);
        valueById.put(ridC, cc);
        List<String[]> proven = new ArrayList<>();
        proven.add(new String[] {ridA, ridB});
        ApiOracles.checkWriteOrder(log.snapshot(), valueById, proven, observed, "concurrent writes of alpha");
        c.expect(java.util.Arrays.equals(observed, expectedFinal), "GET alpha must return the value of the last write ("
                + (third ? "C" : "B") + "), got length " + observed.length + " sha256 " + KvClient.sha256(observed));
        c.oracle("GET alpha is the later write; A was linearized before B was invoked");

        c.phase("PHYSICAL_PRE_KILL");
        Map<String, Object> st = kv.storageStatus();
        c.expect(num(st.get("nextSequence"), "nextSequence") == writes + 1L, "nextSequence is " + st.get("nextSequence") + ", expected " + (writes + 1));
        c.expect(stats.delta(st, "walAppendsCompleted") == writes && stats.delta(st, "walForcesSucceeded") == writes,
                "expected " + writes + " completed appends and successful forces, got appends=" + stats.delta(st, "walAppendsCompleted")
                        + " forces=" + stats.delta(st, "walForcesSucceeded"));
        c.oracle("two (or three) successful WAL forces, one per write");

        c.phase("KILL");
        c.expect(c.kill(n1) != 0, "a killed process must not exit with code 0");
        java.nio.file.Path copy = c.copyVolume(n1, "wal");
        Map<String, Object> wal = c.inspect().wal(copy, true);
        List<Integer> lens = new ArrayList<>();
        for (byte[] v : order) {
            lens.add(v.length);
        }
        ApiOracles.checkWalFrames(wal, key, lens);
        long lastSeq = lastFrameSequence(wal);
        c.oracle("the WAL holds complete frames in strictly increasing sequence order, earlier write first");

        c.phase("RESTART");
        ScenarioContext.TargetNode n2 = c.restart(n1, NodeOptions.DEFAULTS);
        c.awaitReady(n2);
        KvClient kv2 = n2.client();
        String g2 = c.nextRequestId();
        KvClient.Response after = kv2.get(key, g2);
        expectValue(after, g2, expectedFinal, "GET alpha after restart");
        String s2 = c.nextRequestId();
        List<ReferenceModel.Entry> only = List.of(new ReferenceModel.Entry(key, expectedFinal));
        checkScan(kv2.scan("alpha", "alphb", 10, s2), s2, only, "SCAN after restart");
        Map<String, Object> post = kv2.storageStatus();
        c.expect(stat(post, "walRecordsReplayed") == writes, "recovery must replay " + writes + " records, replayed " + stat(post, "walRecordsReplayed"));
        c.oracle("after restart GET alpha is the later write");

        c.phase("FLUSH_WINNER");
        // Oporavak sam objavljuje ponovo primenjen WAL kao SSTable (DESIGN.md 6a), pa je ručni flush ovde PUBLISHED ili NO_OP;
        // bitno je da manifest posle toga pokriva poslednji redni broj.
        KvClient.Response flush = kv2.flush();
        c.expect(flush.status() == 200 && ("PUBLISHED".equals(flush.field("result")) || "NO_OP".equals(flush.field("result"))),
                "flush after restart returned HTTP " + flush.status() + " result " + flush.field("result"));
        final long covered = lastSeq;
        Await.until("the manifest to cover sequence " + covered, 15_000, () -> {
            Map<String, Object> mf = obj(kv2.storageStatus().get("manifest"), "manifest");
            return num(mf.get("flushedThroughSequence"), "flushedThroughSequence") >= covered && num(mf.get("sstableCount"), "sstableCount") >= 1
                    ? Await.Polled.done(mf) : Await.Polled.pending(String.valueOf(mf));
        });
        c.expect(c.kill(n2) != 0, "a killed process must not exit with code 0");
        java.nio.file.Path copy2 = c.copyVolume(n2, "winner");
        Map<String, Object> manifest = c.inspect().manifest(copy2);
        List<?> tables = list(manifest.get("tables"), "manifest.tables");
        c.expect(tables.size() == 1, "expected exactly one published table, got " + tables.size());
        long id = num(obj(tables.get(0), "tables[]").get("tableId"), "tableId");
        c.note("publishedTableId", id);
        ApiOracles.checkWinnerRecord(c.inspect().sstable(copy2, id, true), key, lastSeq, expectedFinal.length);
        c.oracle("the SSTable winner for alpha is the write with the highest sequence");
    }

    private static KvClient.Attempt write(OpLog log, KvClient kv, String role, String id, String key, byte[] value) throws InterruptedException {
        OpLog.Handle h = log.invoke(role, id, "PUT", key, value.length);
        KvClient.Attempt at = kv.tryPut(key, value, id);
        h.complete(at.outcome());
        return at;
    }

    private static void expectWriteAnswered(KvClient.Attempt at, String rid, String what) {
        if (at.response() == null) {
            throw new ScenarioFailure(what + ": no response (" + at.outcome() + "): a successful mutation must not be lost");
        }
        expectOk(at.response(), rid, what);
    }

    private static long lastFrameSequence(Map<String, Object> wal) {
        long last = -1;
        for (Object so : list(wal.get("segments"), "segments")) {
            for (Object fo : list(obj(so, "segments[]").get("frames"), "frames")) {
                last = Math.max(last, num(obj(fo, "frames[]").get("sequence"), "frames[].sequence"));
            }
        }
        return last;
    }

    // ------------------------------------------------------------------ CP1-API-005

    /**
     * CP1-API-005: {@code alpha=A, gamma=G}; {@code scan.after-snapshot.before-merge} sa PAUSE filtrirano na
     * {@code CP1-API-005-scan.s<seed>}; SCAN[alpha,omega) se pauzira (TRIGGERED = pogled je preuzet), iz drugih klijenata
     * se zovu PUT(beta,B) i DELETE(gamma) (mogu čekati iza read lock-a; test ne čeka njihov završetak pre oslobađanja),
     * pa se skeniranje oslobađa. Pauzirano skeniranje je tačno [(alpha,A),(gamma,G)], kasnije i posle restarta
     * [(alpha,A),(beta,B)]. Vrednosti dolaze iz seed-a. Invarijante: I2, I3, I8 (tombstone za gamma), I6 (restart).
     * Ne dokazuje transakciju preko više zahteva niti da compaction ne briše fajlove pogleda (CMP/SST scenariji).
     */
    static void cp1Api005(ScenarioContext c) throws Exception {
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        SplittableRandom rnd = c.random();
        List<byte[]> used = new ArrayList<>();
        byte[] vA = next003Value(rnd, used);
        byte[] vG = next003Value(rnd, used);
        byte[] vB = next003Value(rnd, used);
        ModelClient m = new ModelClient(c, kv);
        m.put("alpha", vA);
        m.put("gamma", vG);
        m.expectScan("alpha", "omega", 100, "before the pause");
        List<ReferenceModel.Entry> snapshot = List.of(entry("alpha", vA), entry("gamma", vG));
        List<ReferenceModel.Entry> later = List.of(entry("alpha", vA), entry("beta", vB));

        String ridScan = c.namedRequestId("scan");
        String ridPut = c.namedRequestId("put-beta");
        String ridDel = c.namedRequestId("delete-gamma");
        OpLog log = new OpLog(c.trace());
        FailpointClient fp = c.failpoints(n1);
        String token = c.failpointToken("pause-scan");

        c.phase("ARM");
        fp.arm(token, FailpointClient.Rule.pause("scan.after-snapshot.before-merge").forRequest(ridScan));

        c.phase("START_SCAN");
        ScenarioTask<KvClient.Response> scan = c.spawn("scan", () -> kv.scan("alpha", "omega", 100, ridScan));
        fp.awaitState(token, "TRIGGERED", FailpointClient.DEFAULT_AWAIT_MS);
        c.expect(!scan.isDone(), "the SCAN must not have answered while it is paused after taking its snapshot");
        c.oracle("the SCAN took its snapshot and is paused (TRIGGERED)");

        c.phase("START_MUTATIONS");
        ScenarioTask<KvClient.Attempt> putBeta = c.spawn("writer-beta", () -> {
            OpLog.Handle h = log.invoke("writer-beta", ridPut, "PUT", "beta", vB.length);
            KvClient.Attempt at = kv.tryPut("beta", vB, ridPut);
            h.complete(at.outcome());
            return at;
        });
        ScenarioTask<KvClient.Attempt> delGamma = c.spawn("writer-gamma", () -> {
            OpLog.Handle h = log.invoke("writer-gamma", ridDel, "DELETE", "gamma", 0);
            KvClient.Attempt at = kv.tryDelete("gamma", ridDel);
            h.complete(at.outcome());
            return at;
        });
        Await.until("both mutations to be invoked", 5_000,
                () -> log.invoked(ridPut) && log.invoked(ridDel) ? Await.Polled.done(Boolean.TRUE) : Await.Polled.pending("not both invoked yet"));
        c.expect(kv.storageStatus() != null, "the admin API must answer while the SCAN is paused");

        c.phase("RELEASE");
        fp.release(token);

        c.phase("AWAIT_RESPONSES");
        KvClient.Response paused = scan.await(15_000);
        expectWriteAnswered(putBeta.await(15_000), ridPut, "PUT beta=B");
        expectWriteAnswered(delGamma.await(15_000), ridDel, "DELETE gamma");

        c.phase("SNAPSHOT_ORACLE");
        ApiOracles.checkSnapshotScan(paused, ridScan, snapshot, later, "paused SCAN [alpha,omega)");
        c.oracle("the paused SCAN is exactly [(alpha,A),(gamma,G)]");

        c.phase("LATER_STATE");
        m.model().put("beta", vB);
        m.model().delete("gamma");
        String s2 = c.nextRequestId();
        checkScan(kv.scan("alpha", "omega", 100, s2), s2, later, "later SCAN [alpha,omega)");
        m.expectGet("beta", "after both mutations");
        m.expectGet("gamma", "after both mutations (deleted)");
        c.oracle("the later SCAN is exactly [(alpha,A),(beta,B)]");

        c.phase("RESTART");
        c.expect(c.kill(n1) != 0, "a killed process must not exit with code 0");
        ScenarioContext.TargetNode n2 = c.restart(n1, NodeOptions.DEFAULTS);
        c.awaitReady(n2);
        ModelClient after = new ModelClient(c, n2.client(), m.model());
        String s3 = c.nextRequestId();
        checkScan(n2.client().scan("alpha", "omega", 100, s3), s3, later, "SCAN after restart");
        after.expectGet("beta", "after restart");
        after.expectGet("gamma", "after restart (deleted)");
        c.oracle("the SCAN after restart is exactly [(alpha,A),(beta,B)]");
    }

}
