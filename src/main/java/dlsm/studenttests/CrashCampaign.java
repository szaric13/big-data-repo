package dlsm.studenttests;

import dlsm.studenttests.CrashOracles.Disk;
import dlsm.studenttests.CrashOracles.Post;
import dlsm.studenttests.CrashOracles.Pre;
import dlsm.studenttests.CrashOracles.Presence;
import dlsm.studenttests.CrashOracles.Shape;
import dlsm.studenttests.CrashOracles.Stopped;
import dlsm.studenttests.CrashOracles.Target;
import dlsm.studenttests.CrashOracles.WalView;
import dlsm.studenttests.CrashPlan.Damage;
import dlsm.studenttests.CrashPlan.Guard;
import dlsm.studenttests.CrashPlan.IoIteration;
import dlsm.studenttests.CrashPlan.Unit;
import dlsm.studenttests.CrashPlan.Variant;
import dlsm.studenttests.CrashPlan.Via;
import dlsm.studenttests.FlushOracles.ManifestView;
import dlsm.studenttests.ScenarioContext.TargetNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

import static dlsm.studenttests.ScenarioSupport.activeWalSegmentId;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;
import static dlsm.studenttests.WalFaultScenarios.BUDGET_MS;

/**
 * CP1-MDL-002 (odeljak 29.6, {@code docs/spec/tests/15_MDL.md}): kampanja padova i failpoint-a sa zadatim seed-om. Izvršava {@link CrashPlan}: najmanje 50
 * CRASH ciklusa (svaki obavezni hook u stanju u kom je granica dostižna; recovery hook-ovi preko bootstrap pravila, sa PONOVLJENIM padom), osam
 * {@code IO_ERROR} mapiranja, oštećenja kloniranog volumena i podslučajeve zaštite pokretanja. Oracle je SKUP KANDIDATA ({@link CandidateSet}, nikad "sve je
 * dozvoljeno"), izveden iz imena hook-a PRE oporavka ({@link CrashOracles#derive}); fizički oracle su čiste funkcije u {@link CrashOracles}. Najviše jedna mutacija ili
 * operacija održavanja je u prvom planu pri padu (sekvencijalni klijent). CHILD_PROCESS. Vidi DESIGN.md 14.15.
 */
final class CrashCampaign {

    private final ScenarioContext c;
    private final CrashPlan plan;
    private final NodeOptions options;
    private final SplittableRandom rnd;
    private final CandidateSet cands = new CandidateSet();
    private final CrashOracles.Coverage cov = new CrashOracles.Coverage();
    private final Set<Long> tableIdsSeen = new TreeSet<>();
    private long maxWalIdSeen;
    private long durable;
    private int ridCounter;
    private int confirmedMutations;
    private int restarts;
    private long startedNanos;

    private TargetNode node;
    private FastHttp fast;
    private Path volume;
    private Path damageSource;
    private String sourceModelDigest;

    private CrashCampaign(ScenarioContext c, CrashPlan plan) {
        this.c = c;
        this.plan = plan;
        this.options = new NodeOptions(plan.memtableMaxBytes(), CrashPlan.COMPACTION_THRESHOLD);
        this.rnd = new SplittableRandom(c.seed() ^ Seed.fnv1a("CP1-MDL-002.run"));
    }

    static void run(ScenarioContext c) throws Exception {
        CrashPlan plan = CrashPlan.generate(c.seed());
        c.phase("SETUP");
        c.trace().event("MDL2_PLAN", "seed", c.seedText(), "planDigest", plan.digest(), "coverageDigest", plan.coverageDigest(), "units", (long) plan.units().size(),
                "plannedCrashCycles", (long) plan.crashCycles(), "ioIterations", (long) plan.io().size(), "damageIterations", (long) plan.damage().size(),
                "guards", (long) plan.guards().size(), "keys", (long) plan.keys().size(), "memtableMaxBytes", plan.memtableMaxBytes(),
                "compactionThreshold", (long) CrashPlan.COMPACTION_THRESHOLD, "plannedCoverage", new LinkedHashMap<String, Object>(plan.expectedCoverage()));
        c.note("planDigest", plan.digest());
        c.note("coverageDigest", plan.coverageDigest());
        new CrashCampaign(c, plan).execute();
    }

    // ================================================================================================================
    // tok
    // ================================================================================================================

    private void execute() throws Exception {
        startedNanos = System.nanoTime();
        boot(options);
        ScenarioSupport.requireCleanVolume(c, node.client());
        catalog();
        c.phase("CRASH_CYCLES");
        for (Unit u : plan.units()) {
            c.phase("UNIT_" + u.index() + "_" + u.hook());
            runUnit(u);
        }
        c.oracle("CP1-MDL-002: " + cov.crashCycles + " crash/restart cycles; every required failpoint was triggered with CRASH where its boundary is reachable");
        c.phase("IO_ERROR");
        for (IoIteration it : plan.io()) {
            c.phase("IO_" + it.index() + "_" + it.hook());
            runIo(it);
        }
        c.oracle("CP1-MDL-002: all eight required IO_ERROR mappings were exercised through the production error path (" + cov.ioIterations + " iterations)");
        c.phase("DAMAGE");
        buildDamageSource();
        for (CrashPlan.DamageIteration d : plan.damage()) {
            c.phase("DAMAGE_" + d.index() + "_" + d.kind());
            runDamage(d);
        }
        c.oracle("CP1-MDL-002: every damaged or missing authoritative source on a cloned volume gave an explicit FAILED, never a reduced model (" + cov.damageIterations + " iterations)");
        c.phase("GUARDS");
        for (Guard g : plan.guards()) {
            c.phase("GUARD_" + g);
            runGuard(g);
        }
        c.oracle("CP1-MDL-002: start-up protection refused the second process and the identity/manifest-less volumes");
        c.phase("COVERAGE");
        CrashOracles.coverage(cov);
        CrashOracles.sameCoverageAsPlan(plan.expectedCoverage(), cov.crashByHook);
        coverageTrace();
        c.oracle("CP1-MDL-002: the coverage map is complete and identical to the plan for this seed (digest " + plan.coverageDigest() + ")");
    }

    private void coverageTrace() {
        long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L;
        c.trace().event("MDL2_COVERAGE", "seed", c.seedText(), "planDigest", plan.digest(), "coverageDigest", CrashPlan.coverageDigest(cov.crashByHook),
                "crashCycles", (long) cov.crashCycles, "crashByHook", new LinkedHashMap<String, Object>(cov.crashByHook),
                "recoveryRepeats", new LinkedHashMap<String, Object>(cov.recoveryRepeats), "ioByHook", new LinkedHashMap<String, Object>(cov.ioByHook),
                "damageByKind", new LinkedHashMap<String, Object>(cov.damageByKind), "guards", new LinkedHashMap<String, Object>(cov.guards),
                "candidateRows", new LinkedHashMap<String, Object>(cov.candidateRows), "confirmedMutations", (long) confirmedMutations, "restarts", (long) restarts,
                "elapsedMs", elapsedMs);
        c.note("crashCycles", cov.crashCycles);
        c.note("elapsedMs", elapsedMs);
    }

    // ================================================================================================================
    // čvor, status, čitanja
    // ================================================================================================================

    private void boot(NodeOptions o) throws Exception {
        node = c.startNode(o, volume);
        if (volume == null) {
            volume = node.dataDir();
        }
        c.awaitReady(node);
        fast = new FastHttp(node.client().endpoint());
        restarts++;
    }

    private void catalog() throws Exception {
        KvClient.Response r = node.client().adminGet("/admin/v1/failpoints/catalog");
        if (r.status() != 200 || r.json() == null) {
            throw new ScenarioFailure("the failpoint catalog returned HTTP " + r.status() + " (the node needs TEST_MODE=true)");
        }
        Map<String, Set<String>> byName = new TreeMap<>();
        for (Object o : ScenarioSupport.list(r.field("failpoints"), "failpoints")) {
            Map<String, Object> m = obj(o, "failpoints[]");
            Set<String> actions = new TreeSet<>();
            for (Object a : ScenarioSupport.list(m.get("actions"), "actions")) {
                actions.add(String.valueOf(a));
            }
            byName.put(String.valueOf(m.get("name")), actions);
        }
        CrashOracles.catalog(byName);
        c.oracle("CP1-MDL-002: the catalog lists all 21 required names with PAUSE and CRASH and all 8 IO_ERROR mappings");
    }

    private String rid() {
        return "CP1-MDL-002.s" + c.seedText() + ".n" + (ridCounter++);
    }

    private String named(String label) {
        return "CP1-MDL-002-" + label + ".s" + c.seedText();
    }

    private Map<String, Object> status() throws IOException {
        return fast.storageStatus();
    }

    private int tables() throws IOException {
        return (int) num(obj(status().get("manifest"), "manifest").get("sstableCount"), "sstableCount");
    }

    private void awaitIdle() throws Exception {
        Await.until("the node to be idle (no maintenance, no immutable MemTable, only the active WAL)", BUDGET_MS, () -> {
            Map<String, Object> st = status();
            String busy = "SERVING".equals(st.get("engineMode")) ? MdlOracles.notIdle(st) : "engineMode=" + st.get("engineMode");
            return busy == null ? Await.Polled.done(Boolean.TRUE) : Await.Polled.pending(busy);
        });
    }

    private ManifestView manifestView() throws IOException {
        return FlushOracles.fromStatus(status(), "status");
    }

    // ---------------- potvrđene mutacije i čitanja ----------------

    private record Mut(String key, byte[] value) {
        boolean delete() {
            return value == null;
        }

        CandidateSet.Mutation asMutation() {
            return delete() ? CandidateSet.Mutation.delete(key) : CandidateSet.Mutation.put(key, value);
        }
    }

    /** Ciljna mutacija koja MENJA stanje (vrednost različita od postojeće, DELETE samo prisutnog ključa), pa je grananje kandidata stvarno. */
    private Mut pick(boolean wantDelete) {
        ReferenceModel m = cands.only();
        List<String> keys = plan.keys();
        if (wantDelete) {
            int start = rnd.nextInt(keys.size());
            for (int i = 0; i < keys.size(); i++) {
                String k = keys.get((start + i) % keys.size());
                if (m.get(k) != null) {
                    return new Mut(k, null);
                }
            }
        }
        String key = keys.get(rnd.nextInt(keys.size()));
        byte[] current = m.get(key);
        while (true) {
            byte[] v = SeedData.bytes(rnd, rnd.nextInt(8) == 0 ? 0 : 1, 90);
            if (current == null || !java.util.Arrays.equals(current, v)) {
                return new Mut(key, v);
            }
        }
    }

    private void confirm(Mut m) throws IOException {
        String id = rid();
        KvClient.Response r = m.delete() ? fast.delete(m.key(), id) : fast.put(m.key(), m.value(), id);
        ScenarioSupport.expectOk(r, id, (m.delete() ? "DELETE " : "PUT ") + m.key());
        cands.apply(m.asMutation(), ClientOutcome.SUCCESS, false);
        durable++;
        confirmedMutations++;
    }

    private void confirmRandom() throws IOException {
        confirm(pick(rnd.nextInt(100) < 25));
    }

    private void checkGet(String key) throws IOException {
        String id = rid();
        KvClient.Response r = fast.get(key, id);
        byte[] expected = cands.only().get(key);
        if (expected == null) {
            ScenarioSupport.expectNotFound(r, id, "GET " + key);
        } else {
            ScenarioSupport.expectValue(r, id, expected, "GET " + key);
        }
    }

    private void checkScan(String start, String end, int limit, String what) throws IOException {
        String id = rid();
        ScenarioSupport.checkScan(fast.scan(start, end, limit, id), id, cands.only().scan(start, end, limit), what + " SCAN [" + start + "," + end + ") limit " + limit);
    }

    /**
     * Ceo prostor ključeva i skeniranja prema SKUPU kandidata: svaki GET eliminiše nekonzistentne kandidate; posle čitanja svih ključeva preostaje tačno
     * jedan KOMPLETAN kandidat (nikad delimična vrednost ni mešavina), pa se skeniranja (po delovima i ceo opseg, limit 1000) porede sa njim.
     */
    private ReferenceModel observeAll(String when) throws IOException {
        for (String key : plan.keys()) {
            String id = rid();
            KvClient.Response r = fast.get(key, id);
            byte[] observed;
            if (r.status() == 404) {
                ScenarioSupport.expectNotFound(r, id, when + " GET " + key);
                observed = null;
            } else {
                ScenarioSupport.expectOk(r, id, when + " GET " + key);
                observed = r.valueBytes();
            }
            cands.observeGet(key, observed);
        }
        List<ReferenceModel> remaining = cands.candidates();
        if (remaining.size() != 1) {
            throw new ScenarioFailure(when + ": " + remaining.size() + " candidates remain after the whole key space was read (unexplained branching is forbidden)");
        }
        checkScan(MdlPlan.BOTTOM, MdlPlan.TOP, 1000, when);
        List<String> keys = plan.keys();
        int at = rnd.nextInt(keys.size());
        checkScan(keys.get(at), MdlPlan.TOP, 1 + rnd.nextInt(9), when);
        checkScan(MdlPlan.BOTTOM, keys.get(at), 1000, when);
        return remaining.get(0);
    }

    // ---------------- ručno održavanje ----------------

    private MdlOracles.FlushResult flushManual() throws IOException {
        String id = rid();
        return MdlOracles.flushResponse(fast.flush(id), id, "manual flush");
    }

    private MdlOracles.CompactResult compactManual() throws IOException {
        ManifestView before = manifestView();
        String id = rid();
        return MdlOracles.compactResponse(fast.compact(id), id, before, "manual compaction");
    }

    /** Mirovanje bez rotacije na čekanju i sa najviše četiri tabele (da se volumen ne napuni; compaction je ručni, prag čvora je visok). */
    private void quiet() throws Exception {
        awaitIdle();
        Map<String, Object> st = status();
        if (Boolean.TRUE.equals(obj(st.get("activeMemtable"), "activeMemtable").get("rotationRequired"))) {
            flushManual();
            awaitIdle();
        }
        if (tables() >= 5) {
            compactManual();
            awaitIdle();
        }
    }

    private void interlude(CrashPlan.Interlude in) throws Exception {
        quiet();
        for (int i = 0; i < in.mutations(); i++) {
            confirmRandom();
        }
        List<String> keys = plan.keys();
        for (int i = 0; i < in.reads(); i++) {
            if (i % 3 == 2) {
                int a = rnd.nextInt(keys.size());
                int b = rnd.nextInt(keys.size());
                checkScan(keys.get(Math.min(a, b)), keys.get(Math.max(a, b)).equals(keys.get(Math.min(a, b))) ? MdlPlan.TOP : keys.get(Math.max(a, b)), 1 + rnd.nextInt(30), "interlude");
            } else {
                checkGet(keys.get(rnd.nextInt(keys.size())));
            }
        }
        if (in.maintenance() == 1) {
            flushManual();
        } else if (in.maintenance() == 2 && tables() >= 2) {
            compactManual();
        }
        awaitIdle();
    }

    // ================================================================================================================
    // snimci
    // ================================================================================================================

    private Path copyTo(Path from, String label) throws IOException {
        Path to = c.isolatedDir(label).resolve("data");
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(p, target);
                }
            }
        }
        return to;
    }

    private WalView walOf(Path vol, String when) {
        InspectTool.Result r = c.inspect().runAny("wal", "--frames", "--data-dir", vol.toString());
        return WalView.parse(r.json(), when);
    }

    private Post readPost(Path vol, String when) throws IOException {
        InspectTool.Result m = c.inspect().runAny("manifest", "--data-dir", vol.toString());
        ManifestView view = null;
        if (m.json() != null && "VALID".equals(m.json().get("status"))) {
            view = FlushOracles.fromInspect(m.json(), when);
        }
        Post p = new Post(view, WalFiles.sha256(VolumeFiles.manifestBytes(vol)), Disk.read(vol), walOf(vol, when));
        trackIds(p);
        return p;
    }

    private void trackIds(Post p) {
        maxWalIdSeen = Math.max(maxWalIdSeen, p.wal().maxId());
        // samo ID-jevi ikad objavljeni u manifestu: osirotela (neobjavljena) izlazna tabela se pri oporavku briše, pa se njen ID sme dodeliti ponovo (DESIGN.md 14.15)
        if (p.manifest() != null) {
            tableIdsSeen.addAll(p.manifest().tableIds());
        }
    }

    /** Snimak ŽIVOG mirnog čvora (kopija fajlova + status): stanje neposredno pre okidanja. */
    private Pre snapshotLive(String label) throws Exception {
        awaitIdle();
        Map<String, Object> st = status();
        ManifestView mv = FlushOracles.fromStatus(st, "status");
        Path snap = copyTo(volume, "pre-" + label);
        Post p = readPost(snap, "pre " + label);
        long next = num(st.get("nextSequence"), "nextSequence");
        long walId = activeWalSegmentId(st);
        maxWalIdSeen = Math.max(maxWalIdSeen, walId);
        return new Pre(mv, p.manifestSha(), p.disk(), p.wal(), next, walId);
    }

    // ================================================================================================================
    // CRASH ciklus
    // ================================================================================================================

    /** Ishod jednog pada: stanje zaustavljenog volumena i ono što treba za oporavak i proveru. */
    private record Crashed(Post stopped, Presence presence, ReferenceModel withoutTarget, Boolean frameComplete, Pre pre) {
    }

    private void runUnit(Unit u) throws Exception {
        interlude(u.interlude());
        if (u.via() == Via.RECOVERY) {
            runRecovery(u);
            return;
        }
        Crashed k = crash(u.hook(), u.via(), u.start(), u.prefixSelector(), u.index());
        recoverAndVerify(k, "cycle " + u.index() + " (" + u.hook() + " via " + u.via() + ")", "c" + u.index());
    }

    private void setup(Via via, CrashPlan.Start start) throws Exception {
        quiet();
        switch (via) {
            case PUT, DELETE -> {
                if (start == CrashPlan.Start.MIXED) {
                    if (tables() == 0) {
                        confirmRandom();
                        flushManual();
                    }
                    confirmRandom();
                }
            }
            case ROTATE_PUT -> {
                String key = plan.keys().get(rnd.nextInt(plan.keys().size()));
                byte[] big = SeedData.bytes(rnd, (int) plan.memtableMaxBytes(), (int) plan.memtableMaxBytes());
                confirm(new Mut(key, big));
                if (!Boolean.TRUE.equals(obj(status().get("activeMemtable"), "activeMemtable").get("rotationRequired"))) {
                    throw new ScenarioFailure("SETUP", "the MemTable did not reach the rotation threshold after a value of " + plan.memtableMaxBytes() + " bytes");
                }
            }
            case FLUSH -> {
                if (start == CrashPlan.Start.MIXED && tables() == 0) {
                    confirmRandom();
                    flushManual();
                }
                confirmRandom();
            }
            case COMPACT -> {
                while (tables() < 2) {
                    confirmRandom();
                    flushManual();
                    awaitIdle();
                }
            }
            case SCAN -> {
                if (cands.only().size() == 0) {
                    confirmRandom();
                }
            }
            default -> throw new ScenarioFailure("SETUP", "unexpected via " + via);
        }
    }

    private long prefixFor(long frameLength, int selector) {
        long max = frameLength - 1;
        long p = switch (selector) {
            case 0 -> 1;
            case 1 -> 2 + rnd.nextInt(6);                                         // unutar zaštićenog zaglavlja dužine (ili tačno posle)
            case 2 -> 8 + rnd.nextInt((int) Math.max(1, frameLength - 8));        // posle zaštite dužine, unutar tela
            default -> max;                                                       // bajt pre kraja okvira
        };
        return Math.max(1, Math.min(max, p));
    }

    /** Jedan pad: stanje → pravilo → okidanje → dokaz da je hook stigao → izvođenje kandidata → kopija volumena → fizički oracle. Ne pokreće oporavak. */
    private Crashed crash(String hook, Via via, CrashPlan.Start start, int prefixSelector, int index) throws Exception {
        String label = "c" + index + "-" + hook;
        setup(via, start);
        Pre pre = snapshotLive(label);
        ReferenceModel without = cands.only().copy();
        boolean mutationHook = via == Via.PUT || via == Via.DELETE || via == Via.ROTATE_PUT;
        Mut mut = mutationHook ? pick(via == Via.DELETE) : null;
        String requestId = named("c" + index);
        FailpointClient fp = c.failpoints(node);
        FailpointClient.Rule rule = FailpointClient.Rule.crash(hook);
        Long contextValue = null;
        String contextKey = null;
        Target target = null;
        if (mutationHook || via == Via.SCAN) {
            rule = rule.forRequest(requestId);
        }
        if (mutationHook) {
            long prefix = hook.equals("wal.after-record-prefix")
                    ? prefixFor(WalFiles.frameLength(mut.key().length(), mut.delete() ? 0 : mut.value().length), prefixSelector) : 0;
            target = new Target(mut.key(), mut.delete(), mut.delete() ? 0 : mut.value().length, prefix, pre.nextSequence());
            if (prefix > 0) {
                rule = rule.parameter("prefixBytes", prefix);
            }
        }
        if (hook.startsWith("manifest.")) {
            contextKey = "manifestGeneration";
            contextValue = pre.manifest().generation() + 1;
            rule = rule.filter(contextKey, contextValue);
        }
        String token = c.failpointToken("c" + index);
        fp.arm(token, rule);
        Presence presence = CrashOracles.derive(hook, "CRASH");
        KvClient kv = node.client();
        KvClient.Attempt attempt;
        c.phase("TRIGGER_" + index);
        switch (via) {
            case PUT, ROTATE_PUT -> attempt = kv.tryPut(mut.key(), mut.value(), requestId);
            case DELETE -> attempt = kv.tryDelete(mut.key(), requestId);
            case FLUSH -> attempt = kv.tryFlush(requestId);
            case COMPACT -> attempt = kv.tryCompact(requestId);
            case SCAN -> {
                KvClient.Response r = null;
                IOException failure = null;
                try {
                    r = kv.scan(MdlPlan.BOTTOM, MdlPlan.TOP, 1000, requestId);
                } catch (IOException e) {
                    failure = e;
                }
                attempt = new KvClient.Attempt(r, failure, r != null ? ClientOutcome.of(r) : ClientOutcome.of(failure));
            }
            default -> throw new ScenarioFailure("SETUP", "unexpected via " + via);
        }
        c.awaitCrash(node, BUDGET_MS, attempt);
        String log = Files.readString(node.child().logFile(), StandardCharsets.UTF_8);
        CrashOracles.hookTriggered(log, hook, "CRASH", mutationHook || via == Via.SCAN ? requestId : null, contextKey, contextValue, label);
        cov.crash(hook, via.name());
        cov.row(hook);

        // skup kandidata se izvodi PRE nego što se vidi odgovor oporavka
        if (mut != null) {
            ClientOutcome outcome = attempt.outcome();
            switch (presence) {
                case ABSENT -> { /* dokazano pre kompletnog dopisivanja: svaki kandidat ostaje nepromenjen */ }
                case EITHER -> cands.apply(mut.asMutation(), outcome, false);
                case PRESENT -> cands.apply(mut.asMutation(), outcome, true);
                default -> throw new ScenarioFailure("SETUP", "no target presence for " + hook);
            }
            CrashOracles.candidatesBounded(without, cands.candidates(), mut.key(), label);
        }
        c.trace().event("MDL2_CYCLE", "cycle", (long) index, "hook", hook, "action", "CRASH", "via", via.name(), "requestId", requestId, "presence", presence.name(),
                "clientOutcome", attempt.outcome().name(), "candidates", cands.describeForTrace(), "preGeneration", pre.manifest().generation(),
                "preTables", new ArrayList<Object>(pre.manifest().tableIds()), "preWalSegment", pre.activeWalId(), "preNextSequence", pre.nextSequence(),
                "prefixBytes", target == null ? null : target.prefixBytes(), "matrixRow", hook);

        Path clone = c.copyVolume(node, label);
        Post post = readPost(clone, label);
        Boolean frameComplete = null;
        switch (hook) {
            case "wal.before-append", "wal.after-record-prefix", "wal.after-append.before-sync", "wal.after-sync.before-memtable",
                 "memtable.after-apply.before-response" -> {
                boolean complete = CrashOracles.walCrash(hook, pre, post, target);
                frameComplete = presence == Presence.EITHER ? complete : null;
            }
            case "rotation.after-new-wal-sync.before-switch", "rotation.after-switch.before-flush" -> CrashOracles.rotationCrash(hook, pre, post);
            case "scan.after-snapshot.before-merge" -> CrashOracles.scanCrash(hook, pre, post);
            default -> {
                Shape shape = new Shape(via == Via.COMPACT, new TreeSet<>(pre.manifest().tableIds()));
                long out = CrashOracles.maintenanceCrash(hook, pre, post, shape, null);
                if (out >= 0 && (hook.startsWith("flush.after-sstable") || hook.startsWith("compaction.after-output") || hook.startsWith("manifest.after-temp"))) {
                    InspectTool.Result r = c.inspect().runAny("sstable", Long.toString(out), "--data-dir", clone.toString());
                    CrashOracles.maintenanceCrash(hook, pre, post, shape, r.exitCode() == 0 && r.json() != null && "VALID".equals(String.valueOf(r.json().get("status"))));
                }
            }
        }
        c.oracle("CP1-MDL-002 " + label + ": hook proven reached, candidate set derived before recovery (" + presence + "), physical row of the matrix holds");
        return new Crashed(post, presence, without, frameComplete, pre);
    }

    // ================================================================================================================
    // oporavak i provera
    // ================================================================================================================

    private CrashOracles.Recovered recovered() throws Exception {
        Map<String, Object> st = status();
        Map<String, Object> stats = ScenarioSupport.stats(st);
        return new CrashOracles.Recovered(num(stats.get("walRecordsReplayed"), "walRecordsReplayed"), num(stats.get("walAppendAttempts"), "walAppendAttempts"),
                num(stats.get("walAppendsCompleted"), "walAppendsCompleted"), num(stats.get("walTornTailsTruncated"), "walTornTailsTruncated"),
                num(stats.get("orphanFilesRemoved"), "orphanFilesRemoved"), num(stats.get("temporaryFilesRemoved"), "temporaryFilesRemoved"),
                st.get("nextSequence") instanceof Long n ? n : -1, activeWalSegmentId(st), FlushOracles.fromStatus(st, "status"), String.valueOf(st.get("engineMode")));
    }

    /**
     * Posle pada: pokretanje BEZ pravila, brojači i fizički ishod, ceo prostor ključeva prema skupu kandidata (razrešenje), mirovanje, ponovljeni oporavak
     * (idempotentnost: isti model, bez kopija u WAL-u, bez rasta). Posle poziva čvor radi nad istim volumenom spreman za sledeći ciklus.
     */
    private void recoverAndVerify(Crashed k, String label, String dir) throws Exception {
        c.phase("RESTART_" + dir);
        Post stopped = k.stopped();
        boot(options);
        CrashOracles.Recovered facts = recovered();
        ReferenceModel resolvedModel = observeAll(label + " after recovery");
        boolean present = CrashOracles.resolved(cands.candidates(), k.withoutTarget(), k.frameComplete(), label);
        long durableNow = durable + (present && k.presence() != Presence.NO_TARGET ? 1 : 0);
        durable = durableNow;
        CrashOracles.Expected exp = CrashOracles.Expected.from(stopped, durableNow, maxWalIdSeen);
        CrashOracles.afterRestart(exp, facts, label + " (first recovery)");
        CrashOracles.newTablesAboveEverySeen(tableIdsSeen, stopped.manifest(), facts.manifest(), label);
        maxWalIdSeen = Math.max(maxWalIdSeen, facts.activeWalId());
        tableIdsSeen.addAll(facts.manifest().tableIds());
        c.oracle("CP1-MDL-002 " + label + ": recovery is healthy; GET/SCAN equal exactly one complete candidate (" + (present ? "mutation present" : "mutation absent")
                + "), counters match the stopped volume, no WAL copies, new WAL ID never reused");
        awaitIdle();

        // idempotentnost: nagli prekid mirnog čvora, kopija, ponovljeni oporavak
        c.kill(node);
        Path clone = c.copyVolume(node, dir + "-again");
        Post again = readPost(clone, label + " idle");
        if (again.manifest() == null) {
            throw new ScenarioFailure(label + ": no complete valid manifest on the volume after a healthy recovery (I9)");
        }
        CrashOracles.walNotGrown(stopped.wal().totalRecords(), again.wal().totalRecords(), label);
        Set<Long> orphan = new TreeSet<>(again.disk().sstIds());
        orphan.removeAll(again.manifest().tableIds());
        if (!orphan.isEmpty() || !again.disk().tmp().isEmpty()) {
            throw new ScenarioFailure(label + ": after a completed recovery and idle maintenance the volume still holds unreferenced or temporary files " + orphan + " " + again.disk().tmp());
        }
        boot(options);
        CrashOracles.Recovered facts2 = recovered();
        ReferenceModel second = observeAll(label + " after the repeated recovery");
        if (!second.sameState(resolvedModel)) {
            throw new ScenarioFailure(label + ": the repeated recovery changed the logical state");
        }
        CrashOracles.afterRestart(CrashOracles.Expected.from(again, durableNow, maxWalIdSeen), facts2, label + " (repeated recovery)");
        maxWalIdSeen = Math.max(maxWalIdSeen, facts2.activeWalId());
        c.oracle("CP1-MDL-002 " + label + ": the repeated recovery is idempotent (same model, no copies, no growth, no orphan or temporary file stays)");
    }

    // ================================================================================================================
    // recovery.* hook-ovi (bootstrap pravila)
    // ================================================================================================================

    private void runRecovery(Unit u) throws Exception {
        boolean tail = u.hook().equals("recovery.after-wal-tail-truncate");
        int outer = tail ? u.rounds() : 1;
        int inner = tail ? 1 : u.rounds();
        int hits = 0;
        for (int round = 0; round < outer; round++) {
            Crashed k = crash(u.setupHook(), Via.PUT, u.start(), tail ? (u.prefixSelector() + round) % 4 : u.prefixSelector(), u.index() * 100 + round);
            Post stopped = k.stopped();
            for (int i = 0; i < inner; i++) {
                c.phase("RECOVERY_CRASH_" + u.index() + "_" + round + "_" + i);
                String json = "[{\"token\":\"rec-" + u.index() + "-" + round + "-" + i + "\",\"name\":\"" + u.hook()
                        + "\",\"action\":\"CRASH\",\"afterHits\":0,\"maxTriggers\":1,\"filters\":{}}]";
                node = c.startNode(options.withBootstrapFailpoints(json), volume);
                restarts++;
                c.awaitCrash(node, BUDGET_MS);
                String log = Files.readString(node.child().logFile(), StandardCharsets.UTF_8);
                CrashOracles.hookTriggered(log, u.hook(), "CRASH", null, null, null, u.hook());
                Path clone = c.copyVolume(node, "rec" + u.index() + "-" + round + "-" + i);
                Post after = readPost(clone, u.hook());
                CrashOracles.recoveryCrash(u.hook(), new Stopped(stopped.disk(), stopped.wal()), new Stopped(after.disk(), after.wal()), log);
                cov.crash(u.hook(), "RECOVERY");
                cov.row(u.hook());
                hits++;
                cov.repeatedRecovery(u.hook(), hits);
                c.trace().event("MDL2_CYCLE", "cycle", (long) u.index(), "hook", u.hook(), "action", "CRASH", "via", "RECOVERY", "round", (long) round, "repeat", (long) i,
                        "bootstrapToken", "rec-" + u.index() + "-" + round + "-" + i, "neverReady", true, "matrixRow", u.hook());
                stopped = after;
                c.oracle("CP1-MDL-002 " + u.hook() + " crash " + hits + ": proven reached, the node never reported readiness, the physical row of the matrix holds");
            }
            recoverAndVerify(new Crashed(stopped, k.presence(), k.withoutTarget(), k.frameComplete(), k.pre()), "recovery unit " + u.index() + " round " + round, "r" + u.index() + "-" + round);
        }
    }

    // ================================================================================================================
    // IO_ERROR
    // ================================================================================================================

    private void runIo(IoIteration it) throws Exception {
        String hook = it.hook();
        String label = "io" + it.index() + "-" + hook + (it.via() == Via.PUT || it.via() == Via.DELETE ? "" : "-" + it.via());
        cov.row("IO:" + hook);
        if (hook.startsWith("wal.")) {
            ioWal(it, label);
        } else {
            ioMaintenance(it, label);
        }
        cov.io(hook);
    }

    private void ioWal(IoIteration it, String label) throws Exception {
        String hook = it.hook();
        setup(it.via(), CrashPlan.Start.MIXED);
        Pre pre = snapshotLive(label);
        ReferenceModel without = cands.only().copy();
        Mut mut = pick(it.via() == Via.DELETE);
        String requestId = named("io" + it.index());
        long prefix = hook.equals("wal.after-record-prefix") ? prefixFor(WalFiles.frameLength(mut.key().length(), mut.delete() ? 0 : mut.value().length), it.prefixSelector()) : 0;
        Target target = new Target(mut.key(), mut.delete(), mut.delete() ? 0 : mut.value().length, prefix, pre.nextSequence());
        FailpointClient.Rule rule = FailpointClient.Rule.of(hook, "IO_ERROR").forRequest(requestId);
        if (prefix > 0) {
            rule = rule.parameter("prefixBytes", prefix);
        }
        FailpointClient fp = c.failpoints(node);
        String token = c.failpointToken("io" + it.index());
        fp.arm(token, rule);
        Presence presence = CrashOracles.derive(hook, "IO_ERROR");
        KvClient.Attempt a = mut.delete() ? node.client().tryDelete(mut.key(), requestId) : node.client().tryPut(mut.key(), mut.value(), requestId);
        CrashOracles.ioMutationRefused(a, hook);
        fp.awaitState(token, "TRIGGERED", BUDGET_MS);
        String lifecycle = node.client().lifecycle();
        CrashOracles.ioEngineMode(hook, lifecycle, String.valueOf(status().get("engineMode")));
        long onDisk = Files.size(VolumeFiles.walDir(volume).resolve(WalFiles.fileName(pre.activeWalId())));
        CrashOracles.ioWalBytes(hook, pre.activeSize(), onDisk, target);
        if (presence == Presence.EITHER) {
            cands.apply(mut.asMutation(), a.outcome(), false);
        }
        CrashOracles.candidatesBounded(without, cands.candidates(), mut.key(), label);
        c.trace().event("MDL2_CYCLE", "cycle", (long) it.index(), "hook", hook, "action", "IO_ERROR", "via", it.via().name(), "requestId", requestId, "presence", presence.name(),
                "httpStatus", (long) a.response().status(), "lifecycle", lifecycle, "candidates", cands.describeForTrace(), "walBytesAdded", onDisk - pre.activeSize());
        c.oracle("CP1-MDL-002 " + label + ": 500 STORAGE_IO, no success, write path FAILED, exact physical effect (" + (onDisk - pre.activeSize()) + " bytes added)");
        c.kill(node);
        Path clone = c.copyVolume(node, label);
        Post post = readPost(clone, label);
        Boolean frameComplete = presence == Presence.EITHER ? Boolean.valueOf(onDisk - pre.activeSize() == target.frameLength()) : null;
        recoverAndVerify(new Crashed(post, presence, without, frameComplete, pre), label, "io" + it.index());
    }

    private void ioMaintenance(IoIteration it, String label) throws Exception {
        String hook = it.hook();
        boolean compaction = it.via() == Via.COMPACT;
        setup(it.via(), CrashPlan.Start.MIXED);
        Pre pre = snapshotLive(label);
        Shape shape = new Shape(compaction, new TreeSet<>(pre.manifest().tableIds()));
        FailpointClient.Rule rule = FailpointClient.Rule.of(hook, "IO_ERROR");
        if (hook.startsWith("manifest.")) {
            rule = rule.filter("manifestGeneration", pre.manifest().generation() + 1);
        }
        FailpointClient fp = c.failpoints(node);
        String token = c.failpointToken("io" + it.index());
        fp.arm(token, rule);
        String requestId = named("io" + it.index());
        KvClient.Response r = compaction ? node.client().compact(requestId) : node.client().flush(requestId);
        CrashOracles.ioMaintenanceFailed(r, hook);
        fp.awaitState(token, "TRIGGERED", BUDGET_MS);
        String lifecycle = node.client().lifecycle();
        String mode = String.valueOf(status().get("engineMode"));
        CrashOracles.ioEngineMode(hook, lifecycle, mode);
        boolean failed = "FAILED".equals(mode);
        Set<String> sstNow = VolumeFiles.names(VolumeFiles.sstDir(volume));
        String shaNow = WalFiles.sha256(VolumeFiles.manifestBytes(volume));
        if (!hook.equals("manifest.after-rename.before-directory-sync")) {
            CrashOracles.ioKeepsOldAuthority(hook, pre, shaNow, sstNow);
        } else {
            for (String f : pre.disk().sst()) {
                if (!sstNow.contains(f)) {
                    throw new ScenarioFailure(hook + ": the input " + f + " was deleted after the ambiguous manifest publication");
                }
            }
        }
        c.trace().event("MDL2_CYCLE", "cycle", (long) it.index(), "hook", hook, "action", "IO_ERROR", "via", it.via().name(), "variant", it.variant().name(), "requestId", requestId,
                "httpStatus", (long) r.status(), "lifecycle", lifecycle, "engineMode", mode, "candidates", cands.describeForTrace());
        c.oracle("CP1-MDL-002 " + label + ": maintenance answered 500 STORAGE_IO, " + (failed ? "the write path is FAILED" : "the node stayed ready") + ", the old authority and every input are intact");
        boolean retryFirst = it.variant() == Variant.RETRY_THEN_RESTART && !failed;
        if (!failed) {
            observeAll(label + " right after the failed attempt");
        }
        if (retryFirst) {
            retryMaintenance(compaction, label, true);
            observeAll(label + " after the retry");
            awaitIdle();
        }
        c.kill(node);
        Path clone = c.copyVolume(node, label);
        Post post = readPost(clone, label);
        if (!retryFirst && failed) {
            long out = CrashOracles.maintenanceCrash(hook, pre, post, shape, null);
            c.note("io" + it.index() + ".output", out);
        }
        recoverAndVerify(new Crashed(post, Presence.NO_TARGET, cands.only().copy(), null, pre), label, "io" + it.index());
        if (!retryFirst) {
            retryMaintenance(compaction, label, false);
            observeAll(label + " after the retry following the restart");
            awaitIdle();
        }
    }

    private void retryMaintenance(boolean compaction, String label, boolean mustPublish) throws Exception {
        if (compaction) {
            if (tables() < 2) {
                if (mustPublish) {
                    throw new ScenarioFailure(label + ": the retry of the compaction has fewer than two tables to compact");
                }
                return;
            }
            MdlOracles.CompactResult r = compactManual();
            if (mustPublish && !r.published()) {
                throw new ScenarioFailure(label + ": the retry of the failed compaction did not publish (NO_OP): a later retry must be able to succeed");
            }
        } else {
            MdlOracles.FlushResult r = flushManual();
            if (mustPublish && !r.published()) {
                throw new ScenarioFailure(label + ": the retry of the failed flush did not publish (NO_OP): a later retry must be able to succeed");
            }
        }
    }

    // ================================================================================================================
    // oštećenje kloniranog volumena
    // ================================================================================================================

    private void buildDamageSource() throws Exception {
        quiet();
        while (tables() < 2) {
            confirmRandom();
            flushManual();
            awaitIdle();
        }
        for (int i = 0; i < 4; i++) {
            confirm(new Mut(plan.keys().get(rnd.nextInt(plan.keys().size())), SeedData.bytes(rnd, 6, 40)));    // neprazne vrednosti: bajt vrednosti postoji
        }
        awaitIdle();
        sourceModelDigest = MdlOracles.modelDigest(cands.only());
        c.kill(node);
        damageSource = copyTo(volume, "damage-source");
        c.note("damageSourceModelDigest", sourceModelDigest);
    }

    private void runDamage(CrashPlan.DamageIteration d) throws Exception {
        String label = "damage" + d.index() + "-" + d.kind() + "-" + d.variant();
        SplittableRandom r = new SplittableRandom(d.seed());
        Path clone = copyTo(damageSource, label);
        Post healthy = readPost(clone, label + " source");
        Path wal = VolumeFiles.walDir(clone);
        String what;
        switch (d.kind()) {
            case WAL_FRAME -> {
                CrashOracles.Seg seg = null;
                for (CrashOracles.Seg s : healthy.wal().segments()) {
                    if (s.frames().size() >= 2) {
                        seg = s;
                    }
                }
                if (seg == null) {
                    throw new ScenarioFailure("SETUP", label + ": no WAL segment with two complete frames to damage");
                }
                CrashOracles.Frame f = seg.frames().get(r.nextInt(seg.frames().size() - 1));          // iza njega postoji kompletan okvir
                long off = switch (d.variant()) {
                    case 0 -> f.offset() + WalFiles.OFF_KEY + r.nextInt((int) f.keyLength());
                    case 1 -> f.valueLength() > 0 ? f.offset() + WalFiles.OFF_KEY + f.keyLength() + r.nextInt((int) f.valueLength())
                            : f.offset() + WalFiles.OFF_KEY + r.nextInt((int) f.keyLength());
                    case 2 -> f.offset() + WalFiles.OFF_KEY + f.keyLength() + f.valueLength() + r.nextInt(4);
                    case 3 -> f.offset() + WalFiles.OFF_SEQUENCE + r.nextInt(8);
                    default -> f.offset() + WalFiles.OFF_COMPLEMENT + r.nextInt(4);
                };
                SstDamage.flipByte(wal.resolve(seg.file()), off, 1 << r.nextInt(8), c.trace());
                what = "complete WAL frame #" + f.sequence() + " byte at offset " + off + " (class " + d.variant() + ")";
            }
            case WAL_HEADER -> {
                CrashOracles.Seg seg = healthy.wal().segments().get(r.nextInt(healthy.wal().segments().size()));
                long off = switch (d.variant()) {
                    case 0 -> r.nextInt(8);
                    case 1 -> 8 + r.nextInt(2);
                    case 2 -> 12 + r.nextInt(8);
                    default -> 20 + r.nextInt(4);
                };
                SstDamage.flipByte(wal.resolve(seg.file()), off, 1 << r.nextInt(8), c.trace());
                what = "WAL segment header byte at offset " + off + " of " + seg.file();
            }
            case MANIFEST -> {
                Path m = VolumeFiles.manifestFile(clone);
                long length = Files.size(m);
                switch (d.variant()) {
                    case 0 -> SstDamage.overwrite(m, "{ not json\n".getBytes(StandardCharsets.UTF_8), c.trace());
                    case 1 -> SstDamage.truncate(m, length / 2, c.trace());
                    default -> SstDamage.flipByte(m, 80 + r.nextLong(length - 27 - 80), 1, c.trace());
                }
                what = "MANIFEST.json damaged (class " + d.variant() + ")";
            }
            case MISSING_SST -> {
                long id = healthy.manifest().tableIds().get(r.nextInt(healthy.manifest().tableIds().size()));
                SstDamage.remove(VolumeFiles.sstDir(clone).resolve(VolumeFiles.sstName(id)), c.trace());
                what = "referenced SSTable " + id + " removed";
            }
            default -> {
                long id = healthy.manifest().tableIds().get(r.nextInt(healthy.manifest().tableIds().size()));
                Path sst = VolumeFiles.sstDir(clone).resolve(VolumeFiles.sstName(id));
                InspectTool.Result ins = c.inspect().runAny("sstable", Long.toString(id), "--data-dir", clone.toString());
                SstPhase2Oracles.Regions rg = SstPhase2Oracles.regionsFromInspect(ins.json(), label);
                long[][] regions = {{rg.dataOffset(), rg.dataLength()}, {rg.indexOffset(), rg.indexLength()}, {rg.bloomOffset(), rg.bloomLength()}, {rg.footerOffset(), rg.footerLength()}};
                if (d.variant() == 4) {
                    long[] region = regions[r.nextInt(regions.length)];
                    SstDamage.truncate(sst, region[0] + 1 + r.nextLong(Math.max(1, region[1] - 1)), c.trace());
                } else {
                    long[] region = regions[d.variant()];
                    SstDamage.flipByte(sst, region[0] + r.nextLong(region[1]), 1 << r.nextInt(8), c.trace());
                }
                what = "referenced SSTable " + id + " region class " + d.variant();
            }
        }
        c.note("damage" + d.index(), what);
        Map<String, String> before = SstDamage.digests(clone);
        InspectTool.Result wi = c.inspect().runAny("wal", "--data-dir", clone.toString());
        InspectTool.Result mi = c.inspect().runAny("manifest", "--data-dir", clone.toString());
        c.trace().event("MDL2_CYCLE", "cycle", (long) d.index(), "action", "DAMAGE", "kind", d.kind().name(), "description", what, "inspectWalExit", (long) wi.exitCode(),
                "inspectManifestExit", (long) mi.exitCode());
        for (int attempt = 1; attempt <= 2; attempt++) {
            refusedStart(clone, before, label + " start " + attempt);
        }
        c.oracle("CP1-MDL-002 " + label + ": " + what + " -> explicit FAILED twice, 503 NODE_NOT_READY for every request, no file touched (SHA-256)");
        // zdrav izvorni snapshot se obnavlja tek posle opaženog FAILED
        Path restored = copyTo(damageSource, label + "-restored");
        TargetNode n = c.startNode(options, restored);
        try {
            c.awaitReady(n);
            FastHttp saved = fast;
            fast = new FastHttp(n.client().endpoint());
            ReferenceModel served = observeAll(label + " restored healthy snapshot");
            fast = saved;
            CrashOracles.notDiminished(sourceModelDigest, MdlOracles.modelDigest(served), label);
        } finally {
            c.kill(n);
        }
        cov.damage(d.kind().name());
    }

    /** Pokreće čvor nad (oštećenim) klonom i beleži izričit FAILED: ready 503, svaki javni zahtev 503 NODE_NOT_READY, fajlovi bajt-identični. */
    private void refusedStart(Path clone, Map<String, String> before, String when) throws Exception {
        TargetNode n = c.startNode(options, clone);
        try {
            String lifecycle = c.awaitLifecycle(n, Set.of("FAILED", "READY"), BUDGET_MS);
            SstPhase2Oracles.Startup s = startupObservation(n, lifecycle);
            CrashOracles.refusedStart(s, before, before, when);
        } finally {
            c.kill(n);
        }
        SstPhase2Oracles.filesUntouched(before, SstDamage.digests(clone), when + " (files after the stopped process)");
    }

    private SstPhase2Oracles.Startup startupObservation(TargetNode n, String lifecycle) throws Exception {
        KvClient kv = n.client();
        KvClient.Response ready = kv.adminGet("/health/ready");
        Map<String, Object> node = kv.nodeStatus();
        Map<String, Object> storage = kv.storageStatus();
        List<SstPhase2Oracles.Reply> traffic = new ArrayList<>();
        String key = plan.keys().get(0);
        KvClient.Response g = kv.get(key, rid());
        traffic.add(new SstPhase2Oracles.Reply("GET " + key, g.status(), g.errorCode()));
        KvClient.Response sc = kv.scan(MdlPlan.BOTTOM, MdlPlan.TOP, 10, rid());
        traffic.add(new SstPhase2Oracles.Reply("SCAN", sc.status(), sc.errorCode()));
        KvClient.Response p = kv.put(key, new byte[] {1}, rid());
        traffic.add(new SstPhase2Oracles.Reply("PUT " + key, p.status(), p.errorCode()));
        KvClient.Response d = kv.delete(key, rid());
        traffic.add(new SstPhase2Oracles.Reply("DELETE " + key, d.status(), d.errorCode()));
        return new SstPhase2Oracles.Startup(lifecycle, ready.status(), node, storage, traffic);
    }

    // ================================================================================================================
    // zaštita pokretanja
    // ================================================================================================================

    private void runGuard(Guard g) throws Exception {
        String label = "guard-" + g;
        if (g == Guard.SECOND_PROCESS) {
            secondProcess(label);
        } else {
            Path clone = copyTo(damageSource, label);
            switch (g) {
                case NODE_JSON_MISSING -> SstDamage.remove(clone.resolve("node.json"), c.trace());
                case NODE_JSON_MISMATCH -> SstDamage.overwrite(clone.resolve("node.json"),
                        "{\n  \"formatVersion\": 1,\n  \"nodeId\": \"another-node\"\n}\n".getBytes(StandardCharsets.UTF_8), c.trace());
                default -> SstDamage.remove(VolumeFiles.manifestFile(clone), c.trace());
            }
            Map<String, String> before = SstDamage.digests(clone);
            refusedStart(clone, before, label);
            c.oracle("CP1-MDL-002 " + label + ": a non-empty volume without a matching identity or without its manifest is refused (FAILED) and never initialized as empty");
        }
        cov.guard(g.name());
    }

    private void secondProcess(String label) throws Exception {
        volume = copyTo(damageSource, "owner");
        boot(options);
        observeAll(label + " owner before");
        awaitIdle();
        Map<String, String> ownerBefore = SstDamage.digestsOfOwnedVolume(volume);
        TargetNode second = c.startNode(options, volume);
        boolean exited = false;
        String lifecycle = null;
        int readyHttp = -1;
        boolean served = false;
        try {
            Await.until("the second process to refuse the owned volume", BUDGET_MS, () -> {
                if (!second.child().alive()) {
                    return Await.Polled.done("EXITED");
                }
                String lc = second.client().lifecycle();
                return lc != null && !lc.equals("STARTING") && !lc.equals("RECOVERING") ? Await.Polled.done(lc) : Await.Polled.pending("lifecycle=" + lc);
            });
            exited = !second.child().alive();
            if (!exited) {
                lifecycle = second.client().lifecycle();
                readyHttp = second.client().adminGet("/health/ready").status();
                KvClient.Response probe = second.client().get(plan.keys().get(0), rid());
                served = probe.status() / 100 == 2 || probe.status() == 404;
            }
            String log = Files.readString(second.child().logFile(), StandardCharsets.UTF_8);
            if (!log.contains("owned by another instance")) {
                throw new ScenarioFailure(label + ": the second process log does not name the ownership conflict: " + second.child().logTail(3));
            }
        } finally {
            c.kill(second);
        }
        int ownerReady = node.client().adminGet("/health/ready").status();
        String ownerLifecycle = node.client().lifecycle();
        CrashOracles.ownershipExclusive(new CrashOracles.Ownership(lifecycle, exited, readyHttp, served, ownerReady, ownerLifecycle), ownerBefore, SstDamage.digestsOfOwnedVolume(volume), label);
        observeAll(label + " owner after");
        c.oracle("CP1-MDL-002 " + label + ": the second process was refused without disturbing the owner (still READY, files unchanged, model intact)");
    }
}
