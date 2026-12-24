package dlsm.studenttests;

import dlsm.studenttests.FlushOracles.ManifestView;
import dlsm.studenttests.FlushOracles.Version;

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
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static dlsm.studenttests.ScenarioSupport.*;
import static dlsm.studenttests.WalFaultScenarios.BUDGET_MS;
import static dlsm.studenttests.WalFaultScenarios.confirm;
import static dlsm.studenttests.WalFaultScenarios.key;

/**
 * CP1-FLS-001..007 (odeljak 29.3) tačno po {@code docs/spec/tests/12_FLS.md} (FLS-004..007: faza 2, DESIGN.md 14.10). Logika provere je u {@link FlushOracles} (čiste funkcije nad opažanjima). Sve vrednosti, ključevi, brojevi
 * operacija i broj prethodnih tabela potiču iz seed-a; čekanja su samo {@link Await#until}. Svi scenariji traže SIGKILL/CRASH i
 * restart nad istim volumenom, pa su uvek CHILD_PROCESS.
 *
 * <p>Failpoint-i {@code sstable.*} i {@code flush.*} nose u kontekstu {@code tableId}, a ne {@code requestId} (engine šalje
 * {@code requestId=null}; potvrđuje dnevnik {@code failpoint.triggered}). Zato se filtrira po {@code tableId} = sledeći ID tabele
 * iz statusa, a ID zahteva ({@code CP1-FLS-00X-<uloga>.s<seed>}) ide u trag i u odgovor. Vidi DESIGN.md 14.9.
 */
final class FlushScenarios {

    private static final String SCAN_FROM = "a";
    private static final String SCAN_TO = "z";
    /** Hook na koji se zadržava flush oporavljene generacije (posle upisa izlaza, pre force-a: izlaz još nije ni konačan ni objavljen). */
    private static final String HOLD_HOOK = "sstable.after-write.before-sync";
    private static final long HOLD_MS = 60_000;

    private FlushScenarios() {
    }

    // ================================================================================================================
    // zajednički delovi
    // ================================================================================================================

    /** Mutacije jednog scenarija na čistom volumenu: model, ključevi i poslednja verzija po ključu u tekućoj generaciji. */
    private static final class Work {
        final ScenarioContext c;
        KvClient kv;
        final AtomicInteger ops;
        final ReferenceModel model = new ReferenceModel();
        final List<String> keys = new ArrayList<>();
        final Map<String, Version> batch = new LinkedHashMap<>();
        long next;
        long batchFirst;

        Work(ScenarioContext c, KvClient kv, AtomicInteger ops, long nextSequence) {
            this.c = c;
            this.kv = kv;
            this.ops = ops;
            this.next = nextSequence;
            this.batchFirst = nextSequence;
        }

        void put(String key, byte[] value) throws Exception {
            confirm(c, kv, CandidateSet.Mutation.put(key, value), ops);
            model.put(key, value);
            touch(key, new Version(next, false, value.length));
        }

        void delete(String key) throws Exception {
            confirm(c, kv, CandidateSet.Mutation.delete(key), ops);
            model.delete(key);
            touch(key, new Version(next, true, 0));
        }

        private void touch(String key, Version v) {
            if (!keys.contains(key)) {
                keys.add(key);
            }
            batch.put(key, v);
            next++;
        }

        /** Počinje nova generacija: sve što je do sada potvrđeno smatra se pokrivenim (posle uspešnog flush-a). */
        void beginBatch() {
            batch.clear();
            batchFirst = next;
        }

        long lastSequence() {
            return next - 1;
        }

        long unflushedCount() {
            return next - batchFirst;
        }

        Set<Long> unflushedSequences() {
            Set<Long> s = new TreeSet<>();
            for (long q = batchFirst; q < next; q++) {
                s.add(q);
            }
            return s;
        }
    }

    private static List<String> pool(SplittableRandom rnd, int size) {
        List<String> pool = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            pool.add(key(rnd, "p" + i));
        }
        return pool;
    }

    /**
     * Mešavina za referentni model: PUT, prepisivanje, prazna vrednost (prisutna, nije obrisana), DELETE postojećeg ključa i DELETE
     * ključa koji nikad nije upisan (samo tombstone), pa 0..3 nasumične dopune iz seed-a.
     */
    private static void mix(Work w, SplittableRandom rnd, List<String> pool, String ghost, int maxValue) throws Exception {
        String k0 = pool.get(0);
        String k1 = pool.get(1);
        String k2 = pool.get(2);
        w.put(k0, SeedData.bytes(rnd, 1, maxValue));
        w.put(k1, SeedData.bytes(rnd, 1, maxValue));
        w.put(k2, SeedData.bytes(rnd, 1, maxValue));
        for (int i = 3; i < pool.size(); i++) {
            w.put(pool.get(i), SeedData.bytes(rnd, 0, maxValue));
        }
        byte[] first = w.model.get(k0);
        w.put(k0, SeedData.distinct(rnd, 1, maxValue, List.of(first)));     // prepisivanje
        w.put(k1, new byte[0]);                                              // prazna vrednost: prisutna, nije DELETE
        w.delete(k2);                                                        // DELETE postojećeg ključa
        w.delete(ghost);                                                     // DELETE ključa koji nikad nije upisan
        int extra = rnd.nextInt(4);
        for (int i = 0; i < extra; i++) {
            String k = pool.get(rnd.nextInt(pool.size()));
            if (rnd.nextInt(4) == 0) {
                w.delete(k);
            } else {
                w.put(k, SeedData.bytes(rnd, 0, maxValue));
            }
        }
    }

    private static void verifyModel(ScenarioContext c, KvClient kv, Work w, String when) throws IOException, InterruptedException {
        for (String key : w.keys) {
            verifyKey(c, kv, w.model, key, w.ops.getAndIncrement(), when);
        }
        verifyScan(c, kv, w.model, SCAN_FROM, SCAN_TO, 1000, w.ops.getAndIncrement(), when);
    }

    /** Čeka mirovanje održavanja ({@code maintenance.operation=NONE}, faza {@code IDLE}) periodičnim čitanjem statusa uz rok. */
    private static Map<String, Object> awaitIdle(KvClient kv, String what) throws Exception {
        return Await.until(what, BUDGET_MS, () -> {
            Map<String, Object> st = kv.storageStatus();
            Map<String, Object> mt = obj(st.get("maintenance"), "maintenance");
            boolean idle = "NONE".equals(mt.get("operation")) && "IDLE".equals(mt.get("phase"));
            return idle ? Await.Polled.done(st) : Await.Polled.pending("maintenance=" + mt.get("operation") + "/" + mt.get("phase"));
        });
    }

    /** Čeka da pokriveni WAL bude obrisan (ili da prestane da čeka brisanje) i da se status slaže sa fajlovima: vremenski ograničeno čišćenje. */
    private static Map<String, Object> awaitCoveredWalCleaned(KvClient kv, Path volume, long flushedThrough) throws Exception {
        return Await.until("the covered WAL to be deleted", BUDGET_MS, () -> {
            Map<String, Object> st = kv.storageStatus();
            boolean cleaned = FlushOracles.coveredWalCleaned(st, VolumeFiles.walIds(volume), flushedThrough);
            return cleaned ? Await.Polled.done(st) : Await.Polled.pending("walSegments=" + st.get("walSegments"));
        });
    }

    private static long blocksRead(StatsWindow win, Map<String, Object> st) {
        return win.delta(st, "sstableDataBlocksRead");
    }

    /** Resetuje brojače pa čita svaki flush-ovani ključ i skenira; svako čitanje mora zahtevati bar jedan blok podataka tabele. */
    private static void readsFromSstable(ScenarioContext c, KvClient kv, Work w, String when) throws Exception {
        StatsWindow win = StatsWindow.open(kv);
        long last = 0;
        for (String key : w.batch.keySet()) {
            verifyKey(c, kv, w.model, key, w.ops.getAndIncrement(), when);
            long cumulative = blocksRead(win, kv.storageStatus());
            FlushOracles.keyReadBlocks(key, cumulative - last, when);
            last = cumulative;
        }
        verifyScan(c, kv, w.model, SCAN_FROM, SCAN_TO, 1000, w.ops.getAndIncrement(), when);
        Map<String, Object> st = kv.storageStatus();
        FlushOracles.scanReadBlocks(win.delta(st, "rangeScanBlocksRead"), blocksRead(win, st) - last, when);
        c.note("sstableBlocksReadBy" + (when.startsWith("after") ? "ReadsAfterRestart" : "ReadsBeforeRestart"), blocksRead(win, st));
    }

    private static Map<String, Version> finalVersions(Work w) {
        return new LinkedHashMap<>(w.batch);
    }

    private static Map<String, Object> inspectManifest(ScenarioContext c, Path copy) {
        return c.inspect().manifest(copy);
    }

    private static List<WalRecoveryOracles.FrameInfo> walFrames(ScenarioContext c, Path copy, String when) {
        return WalRecoveryOracles.frames(c.inspect().runAny("wal", "--frames", "--data-dir", copy.toString()), when);
    }

    // ================================================================================================================
    // CP1-FLS-001
    // ================================================================================================================

    /**
     * Čist čvor, mešavina PUT/prepisivanje/prazna vrednost/DELETE, {@code T} = najveći redni broj. Prvi {@code POST .../flush} je
     * {@code PUBLISHED} sa {@code targetSequence=T}, nepraznom listom tabela i {@code flushedThroughSequence >= T}; ponovljeni
     * pozivi su {@code NO_OP} sa praznom listom, istom generacijom i bez novog posla (brojači, fajlovi). Posle mirovanja:
     * manifest referencira važeće tabele, nema nepromenljive MemTable, pokriveni WAL nestaje. Čitanja posle reseta brojača čitaju
     * blokove tabele (po ključu i skeniranje); isto posle SIGKILL-a i restarta. Dodatak: jedna mutacija posle flush-a ostaje u
     * WAL-u i preživljava još jedan restart (dokaz da se nepokriveni WAL ne briše).
     */
    static void cp1Fls001(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), "the clean node");
        c.expect(m0.tableIds().isEmpty(), "the clean node must start without any SSTable, but the manifest references " + m0.tableIds());
        c.note("manifestGenerationBefore", m0.generation());

        c.phase("MUTATIONS");
        Work w = new Work(c, kv, ops, 1);
        List<String> pool = pool(rnd, 5 + rnd.nextInt(4));
        String ghost = key(rnd, "ghost");
        mix(w, rnd, pool, ghost, 200);
        long t = w.lastSequence();
        c.expect(num(kv.storageStatus().get("nextSequence"), "nextSequence") == t + 1,
                "the node must have consumed exactly one sequence per mutation (T=" + t + ")");
        c.note("targetSequenceT", t);
        verifyModel(c, kv, w, "before the flush");

        c.phase("FIRST_FLUSH");
        String rid1 = c.namedRequestId("flush1");
        KvClient.Response f1 = kv.flush(rid1);
        FlushOracles.flushPublished(f1, rid1, t, m0);
        c.oracle("CP1-FLS-001: the first flush is PUBLISHED with targetSequence T=" + t + ", tables " + f1.field("publishedTableIds")
                + " and flushedThroughSequence " + f1.field("flushedThroughSequence") + " >= T");
        Map<String, Object> idle1 = awaitIdle(kv, "maintenance to become idle after the first flush");
        ManifestView m1 = FlushOracles.publishedState(idle1, f1, t, VolumeFiles.names(VolumeFiles.sstDir(volume)),
                VolumeFiles.names(VolumeFiles.tmpDir(volume)));
        awaitCoveredWalCleaned(kv, volume, m1.flushedThrough());
        c.note("manifestGenerationAfterFlush", m1.generation());
        c.note("tableIds", m1.tableIds().toString());
        c.oracle("CP1-FLS-001: the manifest references the new valid SSTable(s) " + m1.tableIds() + " and no file outside it; no immutable MemTable; "
                + "the covered WAL is deleted");
        verifyModel(c, kv, w, "after the flush (state served by the tables)");

        c.phase("NO_OP_FLUSH");
        int noOps = 1 + rnd.nextInt(3);
        for (int i = 0; i < noOps; i++) {
            Map<String, Object> before = kv.storageStatus();
            Set<String> sstBefore = VolumeFiles.names(VolumeFiles.sstDir(volume));
            String rid = c.namedRequestId("flush" + (2 + i));
            FlushOracles.flushNoOp(kv.flush(rid), rid, m1);
            FlushOracles.noOpDidNoWork(before, kv.storageStatus(), sstBefore, VolumeFiles.names(VolumeFiles.sstDir(volume)));
        }
        c.note("noOpFlushCalls", noOps);
        c.oracle("CP1-FLS-001: " + noOps + " repeated flush call(s) are NO_OP with an empty table list, the unchanged generation " + m1.generation()
                + " and no new attempt, publication or file");

        c.phase("READ_FROM_SSTABLE");
        readsFromSstable(c, kv, w, "before the restart");
        c.oracle("CP1-FLS-001: GET/SCAN equal the model before the restart and every read of a flushed key used SSTable data blocks");

        c.phase("RESTART");
        long activeBefore = activeWalSegmentId(kv.storageStatus());
        c.kill(n1);
        Path copy = c.copyVolume(n1, "after-flush");
        ManifestView inspected = FlushOracles.fromInspect(inspectManifest(c, copy), "the stopped volume");
        FlushOracles.sameManifest(m1, inspected, "the stopped volume");
        c.expect(VolumeFiles.names(VolumeFiles.sstDir(copy)).equals(m1.files()), "the stopped volume holds SSTable files other than the manifest's");
        for (long id : m1.tableIds()) {
            FlushOracles.sstableHoldsFinalVersions(c.inspect().sstable(copy, id, true), id, finalVersions(w), "the published table");
        }
        c.oracle("CP1-FLS-001: the inspector confirms a valid manifest and tables holding the last version of every key (tombstones included)");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, volume);
        KvClient kv2 = n2.client();
        c.awaitReady(n2);
        Map<String, Object> st2 = kv2.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st2, WalRecoveryOracles.RecoveryExpectation.of(0, 0, t, activeBefore), "recovery after the flush");
        FlushOracles.sameManifest(m1, FlushOracles.fromStatus(st2, "after the restart"), "after the restart");
        c.expect(st2.get("immutableMemtable") == null, "an immutable MemTable exists right after the restart of a fully flushed volume");
        c.expect(ScenarioSupport.stat(st2, "flushPublications") == 0, "the restart published a flush although nothing was unflushed");

        c.phase("READ_AFTER_RESTART");
        readsFromSstable(c, kv2, w, "after the restart");
        c.oracle("CP1-FLS-001: after the restart nothing is replayed (everything is covered), the manifest is unchanged, GET/SCAN equal the model and "
                + "read SSTable blocks");

        c.phase("UNCOVERED_TAIL");
        w.kv = kv2;                                          // posle restarta mutacije idu novom procesu
        w.beginBatch();
        String tailKey = key(rnd, "tail");
        w.put(tailKey, SeedData.bytes(rnd, 1, 64));
        FlushOracles.uncoveredWalProtected(kv2.storageStatus(), VolumeFiles.walIds(volume), w.lastSequence(), m1.flushedThrough());
        long activeAfter = activeWalSegmentId(kv2.storageStatus());
        c.kill(n2);
        Path copy2 = c.copyVolume(n2, "with-tail");
        FlushOracles.walHoldsUnflushed(walFrames(c, copy2, "the WAL with the tail mutation"), w.unflushedSequences(), "the WAL with the tail mutation");
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, volume);
        c.awaitReady(n3);
        KvClient kv3 = n3.client();
        Map<String, Object> st3 = kv3.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st3, WalRecoveryOracles.RecoveryExpectation.of(1, 0, w.lastSequence(), activeAfter), "recovery with the uncovered tail");
        FlushOracles.manifestRetains(m1, FlushOracles.fromStatus(st3, "after the second restart"), "after the second restart");
        verifyModel(c, kv3, w, "after the second restart");
        c.oracle("CP1-FLS-001: a mutation after the flush stays in the WAL (not covered), is replayed once after the next restart, and the flushed "
                + "tables remain referenced");
    }

    // ================================================================================================================
    // FLS-002 i FLS-003: zajednički tok pada pre objavljivanja
    // ================================================================================================================

    private record Prepared(Work work, ManifestView m, ScenarioContext.TargetNode node, Path volume, long attemptId, long activeWal, int priorFlushes) {
    }

    /**
     * Čist čvor; 0..2 prethodne objavljene tabele (iz seed-a), pa potvrđena mešavina koja nije prošla flush. Beleži merodavni manifest
     * {@code M} i ID tabele koju će sledeći flush rezervisati ({@code manifest.nextTableId}).
     */
    private static Prepared prepareUnflushed(ScenarioContext c, SplittableRandom rnd, AtomicInteger ops, String label) throws Exception {
        ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n.client();
        c.awaitReady(n);
        requireCleanVolume(c, kv);
        Path volume = n.dataDir();
        Work w = new Work(c, kv, ops, 1);
        List<String> pool = pool(rnd, 5 + rnd.nextInt(3));
        String ghost = key(rnd, "ghost");
        int prior = rnd.nextInt(3);
        for (int i = 0; i < prior; i++) {
            w.beginBatch();
            int count = 2 + rnd.nextInt(3);
            for (int j = 0; j < count; j++) {
                String k = pool.get(rnd.nextInt(pool.size()));
                if (rnd.nextInt(5) == 0 && w.model.get(k) != null) {
                    w.delete(k);
                } else {
                    w.put(k, SeedData.bytes(rnd, 0, 300));
                }
            }
            String rid = c.namedRequestId(label + "-prior" + i);
            KvClient.Response r = kv.flush(rid);
            c.expect(r.status() == 200 && "PUBLISHED".equals(r.field("result")), "the preparatory flush " + i + " must publish a table, got HTTP "
                    + r.status() + " " + r.field("result"));
            awaitIdle(kv, "maintenance to become idle after the preparatory flush " + i);
        }
        w.beginBatch();
        mix(w, rnd, pool, ghost, 900);                      // veličina izlaza varira (jedan ili više blokova)
        Map<String, Object> st = kv.storageStatus();
        ManifestView m = FlushOracles.fromStatus(st, label + ": before the flush");
        c.expect(num(st.get("nextSequence"), "nextSequence") == w.next, label + ": the node consumed an unexpected number of sequences");
        c.expect(m.tableIds().size() == prior, label + ": the manifest M must reference the " + prior + " preparatory table(s), not " + m.tableIds());
        c.expect(m.flushedThrough() < w.batchFirst, label + ": the confirmed batch must be above M's high-water mark");
        c.note(label + ".priorTables", prior);
        c.note(label + ".manifestMGeneration", m.generation());
        c.note(label + ".manifestMTables", m.tableIds().toString());
        c.note(label + ".unflushedMutations", w.unflushedCount());
        c.note(label + ".attemptTableId", m.nextTableId());
        verifyModel(c, kv, w, label + ": before the flush");
        return new Prepared(w, m, n, volume, m.nextTableId(), activeWalSegmentId(st), prior);
    }

    /** CRASH na hook-u za tabelu ovog pokušaja; flush zahtev ne dobija odgovor; dnevnik dokazuje da je pad na tom hook-u. */
    private static void crashDuringFlush(ScenarioContext c, Prepared p, String hook, String label) throws Exception {
        FailpointClient fp = c.failpoints(p.node());
        fp.arm(c.failpointToken(label + "-crash"), FailpointClient.Rule.crash(hook).filter("tableId", Long.valueOf(p.attemptId())));
        String rid = c.namedRequestId(label + "-flush");
        KvClient.Attempt attempt = p.node().client().tryFlush(rid);
        FlushOracles.noResponse(attempt, label + ": the manual flush at " + hook);
        c.awaitCrash(p.node(), BUDGET_MS, attempt);
        String log = Files.readString(p.node().child().logFile(), StandardCharsets.UTF_8);
        FlushOracles.hookReached(log, hook, p.attemptId());
        c.oracle(label + ": the process stopped on its own at " + hook + " (tableId " + p.attemptId() + "); the flush request got no success");
    }

    private record Held(ScenarioContext.TargetNode node, FailpointClient fp, String token) {
    }

    /**
     * Restart nad istim volumenom sa bootstrap PAUSE-om na {@code sstable.after-write.before-sync}: flush oporavljene generacije
     * se zadržava pre force-a, pa je merodavno stanje oporavka (manifest, brojači, fajlovi) opazivo bez trke.
     */
    private static Held startHeldRecovery(ScenarioContext c, Path volume, String label) throws Exception {
        String token = c.failpointToken(label + "-hold");
        String json = "[{\"token\":\"" + token + "\",\"name\":\"" + HOLD_HOOK + "\",\"action\":\"PAUSE\",\"afterHits\":0,\"maxTriggers\":1,"
                + "\"filters\":{},\"pauseTimeoutMs\":" + HOLD_MS + "}]";
        ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS.withBootstrapFailpoints(json), volume);
        c.awaitReady(n);
        FailpointClient fp = c.failpoints(n);
        fp.awaitState(token, "TRIGGERED", BUDGET_MS);      // dokaz: flush oporavljene generacije stigao je do hook-a i čeka
        return new Held(n, fp, token);
    }

    /**
     * Oporavak posle pada pre objavljivanja: merodavan ostaje {@code M}; WAL vraća sve nepokrivene mutacije; napušteni izlaz je
     * uklonjen i nikad referenciran; flush oporavljene generacije (oslobođen) dodeljuje ID iznad napuštenog; drugi restart daje isto.
     */
    private static void recoverAndVerify(ScenarioContext c, Prepared p, String label, long tempBefore, long orphansBefore) throws Exception {
        Work w = p.work();
        c.phase(label + ":RECOVERY");
        Held held = startHeldRecovery(c, p.volume(), label);
        KvClient kv2 = held.node().client();
        Map<String, Object> st = kv2.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st, WalRecoveryOracles.RecoveryExpectation.of(w.unflushedCount(), 0, w.lastSequence(), p.activeWal()),
                label + ": recovery");
        FlushOracles.heldRecoveryState(st, p.m(), new FlushOracles.HeldRecovery(w.unflushedCount(), w.batch.size(), w.lastSequence(), tempBefore,
                orphansBefore), VolumeFiles.walIds(p.volume()), label + ": recovery");
        FlushOracles.heldRecoveryFiles(p.m(), VolumeFiles.names(VolumeFiles.sstDir(p.volume())), VolumeFiles.names(VolumeFiles.tmpDir(p.volume())),
                p.attemptId(), label + ": recovery");
        verifyModel(c, kv2, w, label + ": after recovery (served from the WAL-recovered generation)");
        c.oracle(label + ": recovery chose the unchanged manifest M (generation " + p.m().generation() + ", high-water " + p.m().flushedThrough()
                + "), replayed all " + w.unflushedCount() + " unflushed records from the old WAL and removed the abandoned output");

        c.phase(label + ":RELEASE");
        held.fp().release(held.token());
        Map<String, Object> done = Await.until("the recovery flush to publish", BUDGET_MS, () -> {
            Map<String, Object> s = awaitIdle(kv2, "maintenance to become idle");
            ManifestView v = FlushOracles.fromStatus(s, label);
            return v.generation() > p.m().generation() && s.get("immutableMemtable") == null ? Await.Polled.done(s)
                    : Await.Polled.pending("generation=" + v.generation() + " immutable=" + s.get("immutableMemtable"));
        });
        ManifestView fin = FlushOracles.fromStatus(done, label + ": after the recovery flush");
        FlushOracles.recoveryFlushPublished(p.m(), fin, p.attemptId(), w.lastSequence(), label + ": after the recovery flush");
        awaitCoveredWalCleaned(kv2, p.volume(), fin.flushedThrough());
        c.expect(VolumeFiles.names(VolumeFiles.sstDir(p.volume())).equals(fin.files()), label + ": SSTable files on disk differ from the manifest");
        c.expect(VolumeFiles.names(VolumeFiles.tmpDir(p.volume())).isEmpty(), label + ": temporary files remain after the recovery flush");
        verifyModel(c, kv2, w, label + ": after the recovery flush");
        c.note(label + ".manifestAfterRecoveryFlush", fin.describe().toString());
        c.oracle(label + ": the recovery flush published table(s) " + fin.tableIds() + " with an ID above the abandoned " + p.attemptId()
                + "; the abandoned ID is never referenced");

        c.phase(label + ":SECOND_RESTART");
        long active = activeWalSegmentId(done);
        c.kill(held.node());
        Path copy = c.copyVolume(held.node(), label + "-second");
        FlushOracles.sameManifest(fin, FlushOracles.fromInspect(inspectManifest(c, copy), label + ": second restart volume"),
                label + ": second restart volume");
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, p.volume());
        c.awaitReady(n3);
        Map<String, Object> st3 = n3.client().storageStatus();
        WalRecoveryOracles.recoveryAccounting(st3, WalRecoveryOracles.RecoveryExpectation.of(0, 0, w.lastSequence(), active), label + ": second recovery");
        FlushOracles.sameManifest(fin, FlushOracles.fromStatus(st3, label + ": second recovery"), label + ": second recovery");
        verifyModel(c, n3.client(), w, label + ": after the second restart");
        c.oracle(label + ": the second restart gives the same manifest and the same logical state (nothing replayed twice, nothing lost)");
    }

    // ================================================================================================================
    // CP1-FLS-002
    // ================================================================================================================

    private record Hook(String label, String name) {
    }

    /**
     * Dva nezavisna volumena: CRASH na {@code sstable.after-write.before-sync} i na {@code sstable.after-sync.before-rename}. Zahtev
     * održavanja ne dobija uspeh; na kopiji zaustavljenog volumena merodavan je manifest {@code M} (tačno), nema konačnog fajla van
     * {@code M}, privremeni izlaz (bilo kakav: njegov sadržaj se NE tumači) nije referenciran, a stari WAL drži sve nepokrivene
     * mutacije. Oporavak vraća model iz WAL-a, uklanja privremeni izlaz (brojač) i nikad ga ne objavljuje.
     */
    static void cp1Fls002(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        for (Hook h : List.of(new Hook("a", "sstable.after-write.before-sync"), new Hook("b", "sstable.after-sync.before-rename"))) {
            String label = "CP1-FLS-002-" + h.label();
            c.phase("SETUP(" + h.label() + ")");
            Prepared p = prepareUnflushed(c, rnd, ops, label);
            c.phase("CRASH(" + h.label() + ")");
            crashDuringFlush(c, p, h.name(), label);

            c.phase("PRE_RECOVERY_INSPECT(" + h.label() + ")");
            Path copy = c.copyVolume(p.node(), "pre-recovery-" + h.label());
            Set<String> tmp = VolumeFiles.names(VolumeFiles.tmpDir(copy));
            FlushOracles.abandonedBeforeFinalName(p.m(), FlushOracles.fromInspect(inspectManifest(c, copy), label + ": pre-recovery"),
                    VolumeFiles.names(VolumeFiles.sstDir(copy)), tmp, p.attemptId(), label + ": pre-recovery");
            FlushOracles.walHoldsUnflushed(walFrames(c, copy, label + ": pre-recovery WAL"), p.work().unflushedSequences(), label + ": pre-recovery WAL");
            c.note(label + ".temporaryFilesBeforeRecovery", tmp.size());
            c.oracle(label + ": before recovery the authoritative manifest is exactly M, no final .sst exists outside M, " + tmp.size()
                    + " temporary file(s) are not referenced, and the old WAL holds all " + p.work().unflushedCount() + " unflushed mutations");
            recoverAndVerify(c, p, label, tmp.size(), 0);
        }
    }

    // ================================================================================================================
    // CP1-FLS-003
    // ================================================================================================================

    /**
     * CRASH na {@code flush.after-sstable-finalize.before-manifest}. Na kopiji zaustavljenog volumena postoji važeći konačni {@code .sst}
     * (inspector ga potvrđuje i sadrži tačno poslednje verzije), a manifest {@code M} ga ne referencira. Oporavak bira {@code M},
     * klasifikuje tabelu kao orphan i uklanja je (brojač), ne pomera high-water zbog njenog postojanja, ne briše WAL, a sledeća
     * dodela ID-ja prelazi iznad orphan ID-ja.
     */
    static void cp1Fls003(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        String label = "CP1-FLS-003";
        c.phase("SETUP");
        Prepared p = prepareUnflushed(c, rnd, ops, label);
        c.phase("CRASH");
        crashDuringFlush(c, p, "flush.after-sstable-finalize.before-manifest", label);

        c.phase("PRE_RECOVERY_INSPECT");
        Path copy = c.copyVolume(p.node(), "pre-recovery");
        Set<String> sst = VolumeFiles.names(VolumeFiles.sstDir(copy));
        FlushOracles.orphanBeforeManifest(p.m(), FlushOracles.fromInspect(inspectManifest(c, copy), label + ": pre-recovery"), sst,
                VolumeFiles.names(VolumeFiles.tmpDir(copy)), p.attemptId(), label + ": pre-recovery");
        FlushOracles.sstableHoldsFinalVersions(c.inspect().sstable(copy, p.attemptId(), true), p.attemptId(), finalVersions(p.work()),
                label + ": the orphan table");
        FlushOracles.walHoldsUnflushed(walFrames(c, copy, label + ": pre-recovery WAL"), p.work().unflushedSequences(), label + ": pre-recovery WAL");
        c.note(label + ".orphanFile", VolumeFiles.sstName(p.attemptId()));
        c.oracle(label + ": the finalized table " + VolumeFiles.sstName(p.attemptId()) + " is a complete valid file holding the last version of every key, "
                + "yet the manifest M does not reference it; the old WAL still holds all unflushed mutations");
        recoverAndVerify(c, p, label, 0, 1);
    }

    // ================================================================================================================
    // FLS-004..007: faza 2 (DESIGN.md 14.10)
    // ================================================================================================================

    private static final String PUBLISH_HOOK = "flush.after-manifest-publish.before-wal-delete";
    private static final String MANIFEST_BEFORE_RENAME = "manifest.after-temp-sync.before-rename";
    private static final String MANIFEST_BEFORE_DIR_SYNC = "manifest.after-rename.before-directory-sync";

    /** Oporavak bez zadržanog flush-a (sve je pokriveno, pa engine nema šta da flush-uje): običan restart nad istim volumenom. */
    private static ScenarioContext.TargetNode startPlain(ScenarioContext c, Path volume) throws Exception {
        ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, volume);
        c.awaitReady(n);
        return n;
    }

    // ================================================================================================================
    // CP1-FLS-004
    // ================================================================================================================

    /**
     * Pad na {@code flush.after-manifest-publish.before-wal-delete} (CRASH, filter {@code tableId}). Dva nezavisna podslučaja: (a) sve
     * potvrđene mutacije su pokrivene flush-om; (b) "mešavina pokrivenih/nepokrivenih segmenata": flush je zadržan na
     * {@code sstable.after-write.before-sync} dok se upisuje nepokriveni rep u novi aktivni WAL (dodatak van specifikacije, iz varijacija
     * nastavnog osoblja). Na kopiji zaustavljenog volumena manifest je {@code G+1} sa novom tabelom i granicom koja pokriva generaciju, a
     * pokriveni WAL još postoji. Prvi restart: pokriveni zapisi se ne primenjuju ponovo (brojač replay-a = samo rep), GET/SCAN su tačni,
     * pokriveni WAL nestaje u ograničenom čišćenju, nepokriveni ostaje. Drugi restart daje isti manifest i isto logičko stanje.
     */
    static void cp1Fls004(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        for (boolean mixed : new boolean[] {false, true}) {
            publishedThenCrash(c, rnd, ops, mixed);
        }
    }

    private static void publishedThenCrash(ScenarioContext c, SplittableRandom rnd, AtomicInteger ops, boolean mixed) throws Exception {
        String tag = mixed ? "b" : "a";
        String label = "CP1-FLS-004-" + tag;
        c.phase("SETUP(" + tag + ")");
        Prepared p = prepareUnflushed(c, rnd, ops, label);
        Work w = p.work();
        KvClient kv = p.node().client();
        long lastCovered = w.lastSequence();
        Set<Long> covered = w.unflushedSequences();
        Map<String, Version> finals = finalVersions(w);
        Set<Long> tailSequences = new TreeSet<>();
        FlushBoundaryOracles.Tail tail = FlushBoundaryOracles.Tail.NONE;

        c.phase("CRASH(" + tag + ")");
        if (!mixed) {
            crashDuringFlush(c, p, PUBLISH_HOOK, label);
        } else {
            FailpointClient fp = c.failpoints(p.node());
            String hold = c.failpointToken(label + "-pause");
            fp.arm(hold, FailpointClient.Rule.pause(HOLD_HOOK).filter("tableId", Long.valueOf(p.attemptId())).pauseTimeoutMs(HOLD_MS));
            fp.arm(c.failpointToken(label + "-crash"), FailpointClient.Rule.crash(PUBLISH_HOOK).filter("tableId", Long.valueOf(p.attemptId())));
            String rid = c.namedRequestId(label + "-flush");
            ScenarioTask<KvClient.Attempt> flusher = c.spawn("flusher", () -> kv.tryFlush(rid));
            fp.awaitState(hold, "TRIGGERED", BUDGET_MS);      // flush je rotirao i čeka: svaki novi upis je iznad njegove generacije
            w.beginBatch();                                    // dodatak van specifikacije: nepokriveni rep (rewrite, DELETE, nov ključ)
            String reused = w.keys.get(rnd.nextInt(w.keys.size()));
            w.put(reused, SeedData.bytes(rnd, 0, 200));
            w.delete(w.keys.get(rnd.nextInt(w.keys.size())));
            w.put(key(rnd, "tail"), SeedData.bytes(rnd, 1, 200));
            tailSequences = w.unflushedSequences();
            tail = new FlushBoundaryOracles.Tail(w.unflushedCount(), w.batch.size(), w.lastSequence());
            fp.release(hold);
            KvClient.Attempt a = flusher.await(BUDGET_MS);
            FlushOracles.noResponse(a, label + ": the manual flush at " + PUBLISH_HOOK);
            c.awaitCrash(p.node(), BUDGET_MS, a);
            FlushOracles.hookReached(Files.readString(p.node().child().logFile(), StandardCharsets.UTF_8), PUBLISH_HOOK, p.attemptId());
            c.oracle(label + ": the process stopped on its own at " + PUBLISH_HOOK + " (tableId " + p.attemptId() + ") after the manifest was published; "
                    + tail.count() + " uncovered mutation(s) were written meanwhile (dodatak van specifikacije)");
            c.note(label + ".uncoveredTail", tail.count());
        }

        c.phase("PRE_RECOVERY_INSPECT(" + tag + ")");
        Path copy = c.copyVolume(p.node(), "pre-recovery-" + tag);
        ManifestView published = FlushOracles.fromInspect(inspectManifest(c, copy), label + ": pre-recovery");
        FlushBoundaryOracles.publishedBeforeWalDelete(p.m(), published, p.attemptId(), lastCovered, VolumeFiles.names(VolumeFiles.sstDir(copy)),
                VolumeFiles.names(VolumeFiles.tmpDir(copy)), label + ": pre-recovery");
        FlushOracles.sstableHoldsFinalVersions(c.inspect().sstable(copy, p.attemptId(), true), p.attemptId(), finals, label + ": the published table");
        Set<Long> inWal = new TreeSet<>(covered);
        inWal.addAll(tailSequences);
        FlushOracles.walHoldsUnflushed(walFrames(c, copy, label + ": pre-recovery WAL"), inWal, label + ": pre-recovery WAL");
        c.note(label + ".publishedGeneration", published.generation());
        c.oracle(label + ": before recovery the authoritative manifest is generation " + published.generation() + " (M was " + p.m().generation()
                + "), references table " + p.attemptId() + " and its high-water mark " + published.flushedThrough() + " covers the flushed generation up to "
                + lastCovered + "; the redundant covered WAL still exists");

        c.phase("FIRST_RESTART(" + tag + ")");
        KvClient kv2;
        ScenarioContext.TargetNode n2;
        Held held = null;
        if (mixed) {
            held = startHeldRecovery(c, p.volume(), label);        // flush oporavljenog repa zadržan: stanje oporavka je opazivo
            n2 = held.node();
        } else {
            n2 = startPlain(c, p.volume());
        }
        kv2 = n2.client();
        Map<String, Object> st = kv2.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st, WalRecoveryOracles.RecoveryExpectation.of(tail.count(), 0, w.lastSequence(), p.activeWal()), label + ": recovery");
        FlushBoundaryOracles.recoveryAppliedOnlyTheTail(st, published, tail, label + ": recovery");
        for (long q : tailSequences) {
            FlushOracles.uncoveredWalProtected(st, VolumeFiles.walIds(p.volume()), q, published.flushedThrough());
        }
        Map<String, Object> cleaned = Await.until("the redundant covered WAL to be removed", BUDGET_MS, () -> {
            Map<String, Object> s = kv2.storageStatus();
            return FlushBoundaryOracles.coveredWalGone(s, VolumeFiles.walIds(p.volume()), published.flushedThrough()) ? Await.Polled.done(s)
                    : Await.Polled.pending("walSegments=" + s.get("walSegments"));
        });
        for (long q : tailSequences) {
            FlushOracles.uncoveredWalProtected(cleaned, VolumeFiles.walIds(p.volume()), q, published.flushedThrough());
        }
        verifyModel(c, kv2, w, label + ": after the first restart");
        c.oracle(label + ": recovery chose generation " + published.generation() + ", applied only the " + tail.count() + " uncovered record(s) (walRecordsReplayed), "
                + "removed the redundant covered WAL and kept every WAL above the high-water mark; GET/SCAN equal the model");

        ManifestView fin = published;
        if (mixed) {
            held.fp().release(held.token());
            Map<String, Object> done = Await.until("the recovered tail to be flushed", BUDGET_MS, () -> {
                Map<String, Object> s = awaitIdle(kv2, "maintenance to become idle");
                ManifestView v = FlushOracles.fromStatus(s, label);
                return v.generation() > published.generation() && s.get("immutableMemtable") == null ? Await.Polled.done(s)
                        : Await.Polled.pending("generation=" + v.generation() + " immutable=" + s.get("immutableMemtable"));
            });
            fin = FlushOracles.fromStatus(done, label + ": after the tail flush");
            FlushOracles.manifestRetains(published, fin, label + ": after the tail flush");
            c.expect(fin.flushedThrough() == w.lastSequence(), label + ": the tail flush must cover sequence " + w.lastSequence() + ", not " + fin.flushedThrough());
            awaitCoveredWalCleaned(kv2, p.volume(), fin.flushedThrough());
            verifyModel(c, kv2, w, label + ": after the tail flush");
        }

        c.phase("SECOND_RESTART(" + tag + ")");
        long active = activeWalSegmentId(kv2.storageStatus());
        c.kill(n2);
        Path copy2 = c.copyVolume(n2, "second-" + tag);
        FlushOracles.sameManifest(fin, FlushOracles.fromInspect(inspectManifest(c, copy2), label + ": second restart volume"), label + ": second restart volume");
        ScenarioContext.TargetNode n3 = startPlain(c, p.volume());
        Map<String, Object> st3 = n3.client().storageStatus();
        WalRecoveryOracles.recoveryAccounting(st3, WalRecoveryOracles.RecoveryExpectation.of(0, 0, w.lastSequence(), active), label + ": second recovery");
        FlushBoundaryOracles.recoveryAppliedOnlyTheTail(st3, fin, FlushBoundaryOracles.Tail.NONE, label + ": second recovery");
        verifyModel(c, n3.client(), w, label + ": after the second restart");
        c.oracle(label + ": the second restart gives the same manifest (generation " + fin.generation() + ") and the same logical state, nothing applied twice, nothing lost");
    }

    // ================================================================================================================
    // CP1-FLS-005
    // ================================================================================================================

    /**
     * {@code IO_ERROR} (jedno aktiviranje) na {@code manifest.after-temp-sync.before-rename}, filter {@code manifestGeneration = G+1}.
     * Prvi ručni flush: HTTP 500 STORAGE_IO. Dok je ponovni pokušaj pozadinskog radnika zadržan na {@code sstable.after-write.before-sync}
     * (dodatak van specifikacije: bez njega je međustanje trka sa radnikom koji flush ponavlja odmah), merodavni manifest su ISTI bajtovi
     * fajla, status prikazuje isti manifest i iste tabele, nijedan ulaz i nijedan nepokriveni WAL nisu obrisani, čitanja su tačna. Zatim se
     * ručni flush ponavlja: obavezno {@code PUBLISHED}; potom mirovanje, čišćenje, restart i tačno stanje.
     */
    static void cp1Fls005(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        String label = "CP1-FLS-005";
        c.phase("SETUP");
        Prepared p = prepareUnflushed(c, rnd, ops, label);
        Work w = p.work();
        KvClient kv = p.node().client();
        FailpointClient fp = c.failpoints(p.node());
        byte[] manifestBefore = VolumeFiles.manifestBytes(p.volume());
        long publicationsBefore = ScenarioSupport.stat(kv.storageStatus(), "flushPublications");   // prethodne tabele su već objavljene
        long target = w.lastSequence();
        String ioToken = c.failpointToken(label + "-io");
        String holdToken = c.failpointToken(label + "-hold-retry");
        fp.arm(ioToken, FailpointClient.Rule.of(MANIFEST_BEFORE_RENAME, "IO_ERROR").filter("manifestGeneration", Long.valueOf(p.m().generation() + 1)));
        fp.arm(holdToken, FailpointClient.Rule.pause(HOLD_HOOK).afterHits(1).pauseTimeoutMs(HOLD_MS));   // 1. pogodak (neuspeli pokušaj) prolazi

        c.phase("FIRST_FLUSH");
        String rid1 = c.namedRequestId("flush1");
        KvClient.Response f1 = kv.flush(rid1);
        FlushBoundaryOracles.flushStorageIo(f1, label + ": the first flush");
        Await.until("the I/O error rule to be triggered", BUDGET_MS, () -> {
            Object s = fp.state(ioToken).get("state");
            return "TRIGGERED".equals(s) || "EXHAUSTED".equals(s) ? Await.Polled.done(s) : Await.Polled.pending(String.valueOf(s));
        });
        c.oracle(label + ": the first flush returned HTTP 500 STORAGE_IO and the rule at " + MANIFEST_BEFORE_RENAME + " (manifestGeneration "
                + (p.m().generation() + 1) + ") fired once");
        boolean retryHeld;
        try {
            fp.awaitState(holdToken, "TRIGGERED", BUDGET_MS / 4);   // ograničen prozor posmatranja, ne dokaz ispravnosti
            retryHeld = true;
        } catch (ScenarioFailure noAutomaticRetry) {
            retryHeld = false;                                   // engine koji ne ponavlja sam: stanje je ionako stabilno
        }
        c.note(label + ".backgroundRetryHeld", retryHeld);

        c.phase("STATE_AFTER_FAILURE");
        Map<String, Object> st = kv.storageStatus();
        FlushBoundaryOracles.unchangedAfterFailedPublish(p.m(), st, publicationsBefore, manifestBefore, VolumeFiles.manifestBytes(p.volume()),
                VolumeFiles.names(VolumeFiles.sstDir(p.volume())), VolumeFiles.walIds(p.volume()), w.unflushedSequences(), label + ": after the failed flush");
        verifyModel(c, kv, w, label + ": after the failed flush (reads are enabled)");
        c.oracle(label + ": after the injected error MANIFEST.json is byte-identical (authoritative manifest M, generation " + p.m().generation() + "), the status shows "
                + "the same tables, no publication was counted, no entry or uncovered WAL was deleted, and reads equal the model");
        fp.disarm(ioToken);

        c.phase("RETRY");
        if (retryHeld) {
            fp.release(holdToken);
        } else {
            fp.disarm(holdToken);                                // inače bi ručni ponovni pokušaj sam stao na zadržavanju
        }
        String rid2 = c.namedRequestId("flush2");
        KvClient.Response f2 = kv.flush(rid2);
        FlushBoundaryOracles.retryPublished(f2, rid2, target, p.m());
        Map<String, Object> idle = awaitIdle(kv, "maintenance to become idle after the retried flush");
        ManifestView after = FlushOracles.publishedState(idle, f2, target, VolumeFiles.names(VolumeFiles.sstDir(p.volume())),
                VolumeFiles.names(VolumeFiles.tmpDir(p.volume())));
        c.expect(after.generation() > p.m().generation(), label + ": the retry must publish a later generation than " + p.m().generation());
        FlushOracles.manifestRetains(p.m(), after, label + ": after the retry");
        awaitCoveredWalCleaned(kv, p.volume(), after.flushedThrough());
        verifyModel(c, kv, w, label + ": after the retry");
        c.oracle(label + ": the retried flush is PUBLISHED, generation " + after.generation() + " covers sequence " + target + ", the covered WAL was cleaned and reads equal the model");

        c.phase("RESTART");
        long active = activeWalSegmentId(idle);
        c.kill(p.node());
        Path copy = c.copyVolume(p.node(), "after-retry");
        FlushOracles.sameManifest(after, FlushOracles.fromInspect(inspectManifest(c, copy), label + ": stopped volume"), label + ": stopped volume");
        ScenarioContext.TargetNode n2 = startPlain(c, p.volume());
        Map<String, Object> st2 = n2.client().storageStatus();
        WalRecoveryOracles.recoveryAccounting(st2, WalRecoveryOracles.RecoveryExpectation.of(0, 0, target, active), label + ": recovery");
        FlushOracles.sameManifest(after, FlushOracles.fromStatus(st2, label + ": after the restart"), label + ": after the restart");
        verifyModel(c, n2.client(), w, label + ": after the restart");
        c.oracle(label + ": after the restart the published manifest is unchanged and the logical state equals the model");
    }

    // ================================================================================================================
    // CP1-FLS-006
    // ================================================================================================================

    /**
     * Nezavisni podslučajevi {@code CRASH} i {@code IO_ERROR} na {@code manifest.after-rename.before-directory-sync} (filter
     * {@code manifestGeneration = G+1}). Na kopiji zaustavljenog volumena zatečeni kompletan manifest mora biti TAČNO {@code M_old} ILI
     * {@code M_new} (skup od dva modela); nijedan ulaz nije obrisan, WAL drži sve nepokriveno. Oporavak za zatečeni manifest, a za drugu
     * dozvoljenu raspodelu simulira se zadržavanje na sistemu fajlova vraćanjem sačuvanih bajtova {@code M_old} na kopiju (dodatak van
     * specifikacije; pad procesa bez ispada napajanja uvek ostavlja {@code M_new}). Oba ishoda daju isti logički model; drugi restart isto.
     */
    static void cp1Fls006(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        for (String action : new String[] {"CRASH", "IO_ERROR"}) {
            renameBoundary(c, rnd, ops, action);
        }
    }

    private static void renameBoundary(ScenarioContext c, SplittableRandom rnd, AtomicInteger ops, String action) throws Exception {
        String label = "CP1-FLS-006-" + (action.equals("CRASH") ? "crash" : "ioerror");
        c.phase("SETUP(" + action + ")");
        Prepared p = prepareUnflushed(c, rnd, ops, label);
        Work w = p.work();
        KvClient kv = p.node().client();
        long lastSeq = w.lastSequence();
        long newGeneration = p.m().generation() + 1;
        byte[] oldBytes = VolumeFiles.manifestBytes(p.volume());
        ManifestView mOld = p.m();
        ManifestView mNew = FlushBoundaryOracles.expectedNew(mOld, p.attemptId(), lastSeq);
        FailpointClient fp = c.failpoints(p.node());
        String token = c.failpointToken(label + "-rule");
        fp.arm(token, FailpointClient.Rule.of(MANIFEST_BEFORE_DIR_SYNC, action).filter("manifestGeneration", Long.valueOf(newGeneration)));

        c.phase("BOUNDARY(" + action + ")");
        String rid = c.namedRequestId(label + "-flush");
        if (action.equals("CRASH")) {
            KvClient.Attempt a = kv.tryFlush(rid);
            FlushOracles.noResponse(a, label + ": the manual flush at " + MANIFEST_BEFORE_DIR_SYNC);
            c.awaitCrash(p.node(), BUDGET_MS, a);
            FlushBoundaryOracles.manifestHookReached(Files.readString(p.node().child().logFile(), StandardCharsets.UTF_8), MANIFEST_BEFORE_DIR_SYNC, newGeneration);
            c.oracle(label + ": the process stopped by itself at " + MANIFEST_BEFORE_DIR_SYNC + " (manifestGeneration " + newGeneration + "); the flush got no response");
        } else {
            KvClient.Response r = kv.flush(rid);
            Map<String, Object> st = Await.until("the engine to become FAILED", BUDGET_MS, () -> {
                Map<String, Object> s = kv.storageStatus();
                return "FAILED".equals(s.get("lifecycle")) ? Await.Polled.done(s) : Await.Polled.pending(String.valueOf(s.get("lifecycle")));
            });
            FlushBoundaryOracles.ambiguousPublishFailed(r, st, label + ": after the directory sync failure");
            c.note(label + ".fatalError", String.valueOf(st.get("lastFatalError")));
            c.oracle(label + ": the flush failed (HTTP " + r.status() + " " + r.errorCode() + ") and the engine is FAILED until restart");
            c.kill(p.node());
        }

        c.phase("INSPECT(" + action + ")");
        Path copy = c.copyVolume(p.node(), "boundary-" + action.toLowerCase());
        ManifestView found = FlushOracles.fromInspect(inspectManifest(c, copy), label + ": the manifest found");
        FlushBoundaryOracles.Choice choice = FlushBoundaryOracles.classify(mOld, mNew, found, label + ": the manifest found");
        FlushBoundaryOracles.nothingDeletedBeforeDirectorySync(mOld, p.attemptId(), VolumeFiles.names(VolumeFiles.sstDir(copy)),
                walFrames(c, copy, label + ": WAL"), w.unflushedSequences(), label);
        c.note(label + ".manifestFound", choice.name());
        c.oracle(label + ": the complete manifest found is " + choice + " (one of the two allowed: M_old generation " + mOld.generation() + " / M_new generation "
                + mNew.generation() + "); no entry was deleted and the WAL holds all " + w.unflushedCount() + " unflushed mutations");

        Set<FlushBoundaryOracles.Choice> exercised = new java.util.HashSet<>();
        if (choice == FlushBoundaryOracles.Choice.NEW) {
            Path keptOld = c.copyVolume(p.node(), "fs-kept-old-" + action.toLowerCase());
            Files.write(VolumeFiles.manifestFile(keptOld), oldBytes);       // zadržavanje na sistemu fajlova: preimenovanje nije trajno
            recoverNew(c, p, label + "-new", found);
            exercised.add(FlushBoundaryOracles.Choice.NEW);
            recoverOld(c, p, keptOld, label + "-old");
            exercised.add(FlushBoundaryOracles.Choice.OLD);
            FlushBoundaryOracles.bothOutcomesExercised(exercised, label);
        } else {
            recoverOld(c, p, p.volume(), label + "-old");
            c.note(label + ".newNotConstructible", "the node left M_old on disk; M_new cannot be derived from it");
        }
    }

    /** Oporavak kada je trajan {@code M_new}: nova tabela je merodavna, pokriveni zapisi se ne primenjuju, pokriveni WAL se čisti. */
    private static void recoverNew(ScenarioContext c, Prepared p, String label, ManifestView mNew) throws Exception {
        Work w = p.work();
        c.phase(label + ":RECOVERY");
        ScenarioContext.TargetNode n = startPlain(c, p.volume());
        KvClient kv = n.client();
        Map<String, Object> st = kv.storageStatus();
        WalRecoveryOracles.recoveryAccounting(st, WalRecoveryOracles.RecoveryExpectation.of(0, 0, w.lastSequence(), p.activeWal()), label + ": recovery");
        FlushBoundaryOracles.recoveryAppliedOnlyTheTail(st, mNew, FlushBoundaryOracles.Tail.NONE, label + ": recovery");
        Await.until("the covered WAL to be removed after the directory sync", BUDGET_MS, () -> {
            Map<String, Object> s = kv.storageStatus();
            return FlushBoundaryOracles.coveredWalGone(s, VolumeFiles.walIds(p.volume()), mNew.flushedThrough()) ? Await.Polled.done(s)
                    : Await.Polled.pending("walSegments=" + s.get("walSegments"));
        });
        verifyModel(c, kv, w, label + ": after recovery with M_new");
        c.oracle(label + ": recovery with the complete M_new: the new table is authoritative, no covered record was applied again, GET/SCAN equal the model");
        c.phase(label + ":SECOND_RESTART");
        long active = activeWalSegmentId(kv.storageStatus());
        c.kill(n);
        ScenarioContext.TargetNode n2 = startPlain(c, p.volume());
        Map<String, Object> st2 = n2.client().storageStatus();
        WalRecoveryOracles.recoveryAccounting(st2, WalRecoveryOracles.RecoveryExpectation.of(0, 0, w.lastSequence(), active), label + ": second recovery");
        FlushOracles.sameManifest(mNew, FlushOracles.fromStatus(st2, label + ": second recovery"), label + ": second recovery");
        verifyModel(c, n2.client(), w, label + ": after the second restart");
        c.oracle(label + ": the second restart with M_new gives the identical manifest and logical state");
    }

    /** Oporavak kada je trajan {@code M_old}: nova tabela je orphan, WAL i stari ulazi su merodavni, model je isti. */
    private static void recoverOld(ScenarioContext c, Prepared p, Path volume, String label) throws Exception {
        Prepared old = new Prepared(p.work(), p.m(), p.node(), volume, p.attemptId(), p.activeWal(), p.priorFlushes());
        FlushOracles.sameManifest(p.m(), FlushOracles.fromInspect(inspectManifest(c, volume), label + ": volume with M_old"), label + ": volume with M_old");
        long orphans = VolumeFiles.orphanCount(VolumeFiles.names(VolumeFiles.sstDir(volume)), p.m().files());
        c.expect(orphans == 1, label + ": expected the new table as the only orphan, found " + orphans);
        recoverAndVerify(c, old, label, VolumeFiles.names(VolumeFiles.tmpDir(volume)).size(), orphans);
    }

    // ================================================================================================================
    // CP1-FLS-007
    // ================================================================================================================

    private static final long FLS007_REQUEST_DEADLINE_MS = 10_000;
    /** Podrazumevani istek backpressure-a (NodeConfig: 5 s, nije podesiv): treći PUT čeka najviše ovoliko pa daje 503 NODE_NOT_READY. */
    private static final long BACKPRESSURE_TIMEOUT_MS = 5_000;

    /**
     * {@code MEMTABLE_MAX_BYTES = S} iz seed-a, tri vrednosti čiji je zapis >= S. PAUSE (jedno aktiviranje, rok pauze duži od testa) na
     * {@code sstable.after-write.before-sync}. PUT old=A dostiže prag; PUT current=B rotira, flush stiže na PAUSE, nova aktivna dostiže prag;
     * PUT waiting=C (rok zahteva 10 s) čeka. Dok traje pauza svaki uzorak statusa ima tačno jednu aktivnu i jednu nepromenljivu generaciju,
     * a {@code writeBackpressure} i najmanje jedan pisac na čekanju postaju vidljivi; čitanja rade; C se ne završava. Posle oslobađanja C
     * uspeva u roku, backpressure prestaje, flush objavljuje, a posle restarta su prisutne sve tri tačne vrednosti.
     */
    static void cp1Fls007(ScenarioContext c) throws Exception {
        SplittableRandom rnd = c.random();
        AtomicInteger ops = new AtomicInteger();
        String label = "CP1-FLS-007";
        c.phase("SETUP");
        long s = 600 + rnd.nextInt(1400);
        NodeOptions options = new NodeOptions(s, null);
        ScenarioContext.TargetNode n1 = c.startNode(options, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        requireCleanVolume(c, kv);
        Path volume = n1.dataDir();
        ManifestView m0 = FlushOracles.fromStatus(kv.storageStatus(), label + ": the clean node");
        String kOld = key(rnd, "old");
        String kCur = key(rnd, "current");
        String kWait = key(rnd, "waiting");
        c.expect(!kOld.equals(kCur) && !kOld.equals(kWait) && !kCur.equals(kWait), label + ": the seed produced equal keys");
        byte[] vA = SeedData.bytes(rnd, (int) s, (int) s + 100);
        byte[] vB = SeedData.bytes(rnd, (int) s, (int) s + 100);
        byte[] vC = SeedData.bytes(rnd, (int) s, (int) s + 100);
        for (Object[] kv3 : new Object[][] {{kOld, vA}, {kCur, vB}, {kWait, vC}}) {
            long size = FlushBoundaryOracles.logicalRecordSize((String) kv3[0], ((byte[]) kv3[1]).length);
            c.expect(size >= s, label + ": the logical record size " + size + " must be at least S=" + s);
        }
        c.note(label + ".memtableMaxBytesS", s);
        c.note(label + ".requestDeadlineMs", FLS007_REQUEST_DEADLINE_MS);
        FailpointClient fp = c.failpoints(n1);
        String hold = c.failpointToken(label + "-pause");
        fp.arm(hold, FailpointClient.Rule.pause(HOLD_HOOK).filter("tableId", Long.valueOf(m0.nextTableId())).pauseTimeoutMs(HOLD_MS));
        ReferenceModel model = new ReferenceModel();

        c.phase("FIRST_PUT(old)");
        String r1 = c.requestId(ops.getAndIncrement());
        expectOk(kv.put(kOld, vA, r1), r1, "PUT old");
        model.put(kOld, vA);
        Map<String, Object> st1 = kv.storageStatus();
        FlushBoundaryOracles.thresholdReached(st1, s, label + ": after PUT old");
        c.expect(st1.get("immutableMemtable") == null, label + ": there must be no immutable MemTable before the rotation");
        long firstGeneration = num(obj(st1.get("activeMemtable"), "activeMemtable").get("generation"), "generation");

        c.phase("SECOND_PUT(current)");
        String r2 = c.requestId(ops.getAndIncrement());
        expectOk(kv.put(kCur, vB, r2), r2, "PUT current");
        model.put(kCur, vB);
        fp.awaitState(hold, "TRIGGERED", BUDGET_MS);         // flush stare generacije je stigao na PAUSE
        Map<String, Object> st2 = kv.storageStatus();
        FlushBoundaryOracles.oneActiveOneImmutable(st2, firstGeneration, label + ": flush paused");
        FlushBoundaryOracles.thresholdReached(st2, s, label + ": after PUT current");
        c.oracle(label + ": the first two PUTs succeeded, the flush of the old generation is held at " + HOLD_HOOK + ", and the new active generation reached S=" + s);

        c.phase("THIRD_PUT(waiting)");
        String rid3 = c.namedRequestId("put-waiting");
        long startedNs = System.nanoTime();
        ScenarioTask<KvClient.Attempt> third = c.spawn("writer-waiting", () -> kv.tryPutWithDeadline(kWait, vC, rid3, FLS007_REQUEST_DEADLINE_MS));
        int[] samples = {0};
        Map<String, Object> visible = Await.until("the writer to wait with writeBackpressure=true", BUDGET_MS / 2, () -> {
            Map<String, Object> s2 = kv.storageStatus();
            FlushBoundaryOracles.oneActiveOneImmutable(s2, firstGeneration, label + ": during the pause");
            FlushBoundaryOracles.waitingWriterNotConfirmed(third.isDone(), s2, 3, label + ": during the pause");
            samples[0]++;
            return FlushBoundaryOracles.backpressureVisible(s2) ? Await.Polled.done(s2)
                    : Await.Polled.pending("writeBackpressure=" + s2.get("writeBackpressure") + " writers=" + s2.get("backpressuredWriters"));
        });
        c.note(label + ".statusSamplesBeforeBackpressure", samples[0]);
        c.note(label + ".engineModeDuringBackpressure", String.valueOf(visible.get("engineMode")));
        long waitedMs = (System.nanoTime() - startedNs) / 1_000_000L;
        c.expect(waitedMs < BACKPRESSURE_TIMEOUT_MS - 1_500, label + ": the harness needed " + waitedMs + " ms to observe backpressure; the writer's own timeout is "
                + BACKPRESSURE_TIMEOUT_MS + " ms, so the scenario cannot prove anything on a machine this slow");
        verifyKey(c, kv, model, kOld, ops.getAndIncrement(), label + ": read during backpressure");
        verifyKey(c, kv, model, kCur, ops.getAndIncrement(), label + ": read during backpressure");
        verifyScan(c, kv, model, SCAN_FROM, SCAN_TO, 100, ops.getAndIncrement(), label + ": scan during backpressure");
        Map<String, Object> during = kv.storageStatus();
        FlushBoundaryOracles.oneActiveOneImmutable(during, firstGeneration, label + ": after the reads");
        FlushBoundaryOracles.waitingWriterNotConfirmed(third.isDone(), during, 3, label + ": after the reads");
        c.oracle(label + ": while paused exactly one active and one immutable MemTable (generation " + firstGeneration + "), writeBackpressure=true with "
                + visible.get("backpressuredWriters") + " writer(s) waiting, the third PUT is unfinished and consumed no sequence, reads are served");

        c.phase("RELEASE");
        fp.release(hold);
        KvClient.Attempt a3 = third.await(FLS007_REQUEST_DEADLINE_MS + 5_000);
        FlushBoundaryOracles.waitingWriterSucceeded(a3, rid3, FLS007_REQUEST_DEADLINE_MS, BACKPRESSURE_TIMEOUT_MS);
        model.put(kWait, vC);
        Map<String, Object> idle = Await.until("the maintenance to settle after the release", BUDGET_MS, () -> {
            Map<String, Object> s3 = kv.storageStatus();
            Map<String, Object> mt = obj(s3.get("maintenance"), "maintenance");
            boolean settled = "NONE".equals(mt.get("operation")) && "IDLE".equals(mt.get("phase")) && s3.get("immutableMemtable") == null;
            return settled ? Await.Polled.done(s3) : Await.Polled.pending("maintenance=" + mt.get("operation") + "/" + mt.get("phase") + " immutable=" + s3.get("immutableMemtable"));
        });
        FlushBoundaryOracles.backpressureEnded(idle, 1, label + ": after the release");
        ManifestView fin = FlushOracles.fromStatus(idle, label + ": after the release");
        c.expect(fin.flushedThrough() >= 1, label + ": the paused generation (sequence 1) must be covered by the manifest");
        verifyKey(c, kv, model, kOld, ops.getAndIncrement(), label + ": after the release");
        verifyKey(c, kv, model, kCur, ops.getAndIncrement(), label + ": after the release");
        verifyKey(c, kv, model, kWait, ops.getAndIncrement(), label + ": after the release");
        verifyScan(c, kv, model, SCAN_FROM, SCAN_TO, 100, ops.getAndIncrement(), label + ": scan after the release");
        c.note(label + ".flushPublications", ScenarioSupport.stat(idle, "flushPublications"));
        c.oracle(label + ": after the release the third PUT succeeded within its " + FLS007_REQUEST_DEADLINE_MS + " ms deadline, the paused flush published (flushPublications "
                + ScenarioSupport.stat(idle, "flushPublications") + "), backpressure ended and no writer waits");

        c.phase("RESTART");
        c.kill(n1);
        Path copy = c.copyVolume(n1, "after-backpressure");
        FlushOracles.fromInspect(inspectManifest(c, copy), label + ": stopped volume");
        ScenarioContext.TargetNode n2 = c.startNode(options, volume);
        c.awaitReady(n2);
        KvClient kv2 = n2.client();
        Map<String, Object> st3 = kv2.storageStatus();
        c.expect(st3.get("lastFatalError") == null && "READY".equals(st3.get("lifecycle")), label + ": the node is not healthy after the restart");
        verifyKey(c, kv2, model, kOld, ops.getAndIncrement(), label + ": after the restart");
        verifyKey(c, kv2, model, kCur, ops.getAndIncrement(), label + ": after the restart");
        verifyKey(c, kv2, model, kWait, ops.getAndIncrement(), label + ": after the restart");
        verifyScan(c, kv2, model, SCAN_FROM, SCAN_TO, 100, ops.getAndIncrement(), label + ": scan after the restart");
        c.oracle(label + ": after the restart all three exact values are present");
    }
}
