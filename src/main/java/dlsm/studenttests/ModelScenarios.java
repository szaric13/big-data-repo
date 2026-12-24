package dlsm.studenttests;

import dlsm.studenttests.FlushOracles.ManifestView;
import dlsm.studenttests.MdlOracles.CompactResult;
import dlsm.studenttests.MdlOracles.FlushResult;
import dlsm.studenttests.MdlOracles.MdlFailure;
import dlsm.studenttests.MdlOracles.Reject;
import dlsm.studenttests.MdlOracles.Session;
import dlsm.studenttests.MdlPlan.Kind;
import dlsm.studenttests.MdlPlan.Maint;
import dlsm.studenttests.ScenarioContext.TargetNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.TreeSet;

import static dlsm.studenttests.ScenarioSupport.*;
import static dlsm.studenttests.WalFaultScenarios.BUDGET_MS;

/**
 * CP1-MDL-001 (odeljak 29.6) tačno po {@code docs/spec/tests/15_MDL.md}: test modela mašine stanja sa zadatim seed-om. Plan ({@link MdlPlan}) je čista
 * funkcija seed-a; svako čitanje se poredi ODMAH sa nezavisnim modelom ({@link ReferenceModel}, TreeMap), a model se menja tek posle uspešnog odgovora
 * ({@link MdlOracles.Session}). Održavanje (ručni flush/compaction, nagli prekid + restart, sonda automatskog compaction-a) menja samo fizički prikaz.
 * CHILD_PROCESS (SIGKILL i restart nad istim volumenom). Vidi DESIGN.md 14.14.
 *
 * <p>Brzi klijent ({@link FastHttp}) umesto {@link KvClient}: izmereno ~1,2 ms prema ~45 ms po zahtevu (DESIGN.md 14.14). Hook-ovi {@code flush.*},
 * {@code sstable.*}, {@code manifest.*} i {@code compaction.*} se ovde ne koriste (MDL-001 ne aktivira failpoint-e).
 */
final class ModelScenarios {

    private ModelScenarios() {
    }

    static void cp1Mdl001(ScenarioContext c) throws Exception {
        MdlPlan plan = MdlPlan.generate(c.seed());
        c.phase("SETUP");
        c.trace().event("MDL_PLAN", "seed", c.seedText(), "digest", plan.digest(), "operations", (long) plan.ops().size(), "keys", (long) plan.keys().size(),
                "memtableMaxBytes", plan.memtableMaxBytes(), "compactionThreshold", (long) MdlPlan.COMPACTION_THRESHOLD,
                "flushEvents", plan.count(Maint.FLUSH), "compactEvents", plan.count(Maint.COMPACT), "restartEvents", plan.count(Maint.RESTART),
                "puts", plan.count(Kind.PUT), "deletes", plan.count(Kind.DELETE), "gets", plan.count(Kind.GET), "scans", plan.count(Kind.SCAN),
                "schedule", scheduleText(plan.schedule()));
        c.note("planDigest", plan.digest());
        Run run = new Run(c, plan);
        try {
            run.execute();
        } catch (MdlFailure f) {
            throw run.report(f);
        } catch (ScenarioFailure f) {
            throw run.report(run.session.failure(c.phase(), f.getMessage()));
        }
    }

    static void cp1Mdl002(ScenarioContext c) throws Exception {
        CrashCampaign.run(c);
    }

    private static String scheduleText(TreeMap<Integer, Maint> schedule) {
        StringBuilder sb = new StringBuilder();
        schedule.forEach((i, m) -> sb.append(i).append(':').append(m.name().charAt(0)).append(m == Maint.AUTO_PROBE ? "P" : "").append(' '));
        return sb.toString().trim();
    }

    // ================================================================================================================
    // izvršavanje
    // ================================================================================================================

    private static final class Run {
        private final ScenarioContext ctx;
        private final MdlPlan plan;
        private final Session session;
        private final NodeOptions options;
        private final SplittableRandom extraRnd;
        private final SplittableRandom chunkRnd;
        private final Set<Long> seenTableIds = new TreeSet<>();
        private long maxPublishedTableId;

        private TargetNode node;
        private FastHttp http;

        // pokrivenost
        private long mainOps;
        private long extraOps;
        private long puts;
        private long deletes;
        private long gets;
        private long scans;
        private long flushesPublished;
        private long flushesNoOp;
        private long compactionsPublished;
        private long compactionsNoOp;
        private long manualCompactionCalls;
        private long restarts;
        private long autoObserved;
        private long rejected;
        private long rotations;
        private long organicAuto;
        private long verifyRequests;
        private int extras;
        private boolean idleAtEnd;
        // računovodstvo jednog procesa
        private long sessionStartGeneration;
        private long manualPublishedSinceBaseline;
        private long statBaselineCompactionPublications;

        Run(ScenarioContext ctx, MdlPlan plan) {
            this.ctx = ctx;
            this.plan = plan;
            this.session = new Session(ctx.seed());
            this.options = new NodeOptions(plan.memtableMaxBytes(), MdlPlan.COMPACTION_THRESHOLD);
            SplittableRandom root = new SplittableRandom(ctx.seed() ^ Seed.fnv1a("CP1-MDL-001.run"));
            this.extraRnd = root.split();
            this.chunkRnd = root.split();
        }

        /** Detalji neuspeha ulaze u trag (poslednjih 100 operacija, digest modela, generacija); poruka ostaje kratka. */
        ScenarioFailure report(MdlFailure f) {
            Map<String, Object> d = new LinkedHashMap<>(f.details());
            ctx.trace().event("MDL_FAILURE", d.entrySet().stream().flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue())).toArray());
            ctx.note("failureOperationIndex", d.get("operationIndex"));
            ctx.note("failureModelDigest", d.get("modelDigest"));
            return new ScenarioFailure(ctx.phase(), f.getMessage());
        }

        // ---------------- tok ----------------

        void execute() throws Exception {
            node = ctx.startNode(options, null);
            ctx.awaitReady(node);
            http = new FastHttp(node.client().endpoint());
            requireClean();
            beginProcess();
            ctx.oracle("CP1-MDL-001: clean volume, plan " + plan.digest().substring(0, 12) + " (" + plan.ops().size() + " operations, " + plan.keys().size() + " keys)");

            ctx.phase("MODEL");
            for (int i = 0; i < plan.ops().size(); i++) {
                session.at(i);
                Maint m = plan.schedule().get(i);
                if (m != null) {
                    maintain(m, i);
                    session.at(i);
                }
                runOp(plan.ops().get(i));
                mainOps++;
                if ((i + 1) % 500 == 0) {
                    ctx.trace().event("MDL_BATCH", "upTo", (long) i, "modelKeys", (long) session.model().size(), "modelDigest", session.digest(),
                            "acceptedMutations", session.acceptedMutations());
                }
            }
            ctx.oracle("CP1-MDL-001: every one of " + mainOps + " operations compared immediately with the independent model (" + puts + " PUT, " + deletes
                    + " DELETE, " + gets + " GET, " + scans + " SCAN)");

            ctx.phase("COVERAGE");
            session.at(plan.ops().size() + extras);
            topUpCoverage();

            ctx.phase("VALIDATION");
            validationPhase();

            ctx.phase("FINAL");
            restart("final", true);
            awaitSettled("after the final restart");
            idleAtEnd = true;
            ctx.oracle("CP1-MDL-001: maintenance returned to idle after the final restart; the files on disk are exactly the manifest's");
            finish();
        }

        // ---------------- operacije ----------------

        private void requireClean() throws Exception {
            long next = num(http.storageStatus().get("nextSequence"), "nextSequence");
            if (next != 1) {
                throw new ScenarioFailure("SETUP", "the volume is not clean (nextSequence=" + next + ")");
            }
        }

        private long nextSequence() throws IOException {
            return num(http.storageStatus().get("nextSequence"), "nextSequence");
        }

        private void runOp(MdlPlan.Op op) throws Exception {
            String rid = ctx.nextRequestId();
            switch (op.kind()) {
                case PUT -> {
                    session.put(op.key(), op.value(), http.put(op.key(), op.value(), rid), rid);
                    session.sequence(nextSequence());
                    puts++;
                }
                case DELETE -> {
                    session.delete(op.key(), http.delete(op.key(), rid), rid);
                    session.sequence(nextSequence());
                    deletes++;
                }
                case GET -> {
                    session.get(op.key(), http.get(op.key(), rid), rid);
                    gets++;
                }
                case SCAN -> {
                    session.scan(op.key(), op.end(), op.limit(), http.scan(op.key(), op.end(), op.limit(), rid), rid);
                    scans++;
                }
            }
        }

        /** Dodatna mutacija koju planira SAM scenario (ponovo pravljenje stanja za održavanje); ide istim putem i istom proverom kao planirane. */
        private void extraMutation(String purpose) throws Exception {
            session.at(plan.ops().size() + extras++);
            String key = plan.keys().get(extraRnd.nextInt(plan.keys().size()));
            String rid = ctx.nextRequestId();
            if (extraRnd.nextInt(5) == 0) {
                session.delete(key, http.delete(key, rid), rid);
            } else {
                byte[] value = SeedData.bytes(extraRnd, 1, 48);
                session.put(key, value, http.put(key, value, rid), rid);
            }
            session.record("   (extra mutation: " + purpose + ")");
            session.sequence(nextSequence());
            extraOps++;
        }

        // ---------------- održavanje ----------------

        private void maintain(Maint m, int index) throws Exception {
            switch (m) {
                case FLUSH -> manualFlush("scheduled flush before op " + index);
                case COMPACT -> scheduledCompaction(index);
                case RESTART -> restart("restart before op " + index, false);
                case AUTO_PROBE -> autoProbe(index);
            }
        }

        private Map<String, Object> awaitIdle(String why) throws Exception {
            return Await.until(why + ": maintenance to become idle", BUDGET_MS, () -> {
                Map<String, Object> st = http.storageStatus();
                String reason = MdlOracles.notIdle(st);
                return reason == null ? Await.Polled.done(st) : Await.Polled.pending(reason);
            });
        }

        private ManifestView observe(Map<String, Object> st, String when) {
            ManifestView m = FlushOracles.fromStatus(st, when);
            observeManifest(m, when);
            return m;
        }

        /** ID-jevi tabela se ne sudaraju i ne vraćaju: novi ID je uvek iznad svih ikad objavljenih (STRICTER THAN SPEC, isto kao CMP-003). */
        private void observeManifest(ManifestView m, String when) {
            for (long id : m.tableIds()) {
                if (seenTableIds.add(id)) {
                    if (id <= maxPublishedTableId) {
                        throw new ScenarioFailure(when + ": the table ID " + id + " is new but not above the highest ID ever published (" + maxPublishedTableId
                                + "): an ID was reused or allocated out of order");
                    }
                    maxPublishedTableId = id;
                }
            }
            MdlOracles.distinctIds(m.tableIds(), when);
            session.manifestGeneration(Math.max(session.manifestGeneration(), m.generation()));
        }

        private FlushResult manualFlush(String when) throws Exception {
            String rid = ctx.nextRequestId();
            KvClient.Response r = http.flush(rid);
            FlushResult fr = MdlOracles.flushResponse(r, rid, when);
            session.record(when + " -> " + (fr.published() ? "PUBLISHED gen " + fr.generation() : "NO_OP"));
            if (fr.published()) {
                if (fr.target() != session.acceptedMutations()) {
                    throw new ScenarioFailure(when + ": the flush target is " + fr.target() + " but " + session.acceptedMutations()
                            + " mutations were accepted (sequential client, so the target must be the highest sequence)");
                }
                if (fr.flushedThrough() < fr.target()) {
                    throw new ScenarioFailure(when + ": flushedThroughSequence " + fr.flushedThrough() + " is below the target " + fr.target());
                }
                flushesPublished++;
            } else {
                if (fr.target() > fr.flushedThrough()) {
                    throw new ScenarioFailure(when + ": NO_OP flush with target " + fr.target() + " above flushedThroughSequence " + fr.flushedThrough());
                }
                flushesNoOp++;
            }
            session.manifestGeneration(Math.max(session.manifestGeneration(), fr.generation()));
            return fr;
        }

        private CompactResult manualCompact(String when) throws Exception {
            ManifestView before = observe(http.storageStatus(), when + " (before)");
            String rid = ctx.nextRequestId();
            manualCompactionCalls++;
            CompactResult cr = MdlOracles.compactResponse(http.compact(rid), rid, before, when);
            session.record(when + " -> " + (cr.published() ? "PUBLISHED inputs " + cr.inputs() + " output " + cr.output() : "NO_OP") + " (" + before.tableIds().size()
                    + " tables before)");
            if (cr.published()) {
                ManifestView after = observe(http.storageStatus(), when + " (after)");
                for (long in : cr.inputs()) {
                    if (after.tableIds().contains(in)) {
                        throw new ScenarioFailure(when + ": the consumed input " + in + " is still published next to the output " + cr.output() + " (HYBRID manifest)");
                    }
                }
                if (!after.tableIds().contains(cr.output())) {
                    throw new ScenarioFailure(when + ": the output " + cr.output() + " is not published: " + after.tableIds());
                }
                if (after.generation() < cr.generation()) {
                    throw new ScenarioFailure(when + ": the status shows generation " + after.generation() + " below the compaction's " + cr.generation());
                }
                compactionsPublished++;
                manualPublishedSinceBaseline++;
            } else {
                compactionsNoOp++;
            }
            return cr;
        }

        /** Zakazani compaction: potrebne su bar dve tabele (inače se najpre pravi još jedna ručnim flush-om); NO_OP zbog trke sa automatskim se ponavlja. */
        private void scheduledCompaction(int index) throws Exception {
            for (int attempt = 0; attempt < 6; attempt++) {
                ManifestView m = observe(http.storageStatus(), "scheduled compaction before op " + index);
                if (m.tableIds().size() < 2) {
                    extraMutation("a second table for the scheduled compaction");
                    manualFlush("flush that builds a second table before op " + index);
                    continue;
                }
                CompactResult cr = manualCompact("scheduled compaction before op " + index);
                if (cr.published()) {
                    return;
                }
                session.record("   (NO_OP: a background compaction merged the tables first; trying again)");
            }
            throw new ScenarioFailure("the scheduled compaction before op " + index + " could not be made to merge two tables in 6 attempts");
        }

        /** Mirovanje: nema posla, nema nepromenljive MemTable, aktivna MemTable prazna i najviše jedna tabela (prag od četiri se ne može prekoračiti). */
        private ManifestView quiesce(String why) throws Exception {
            for (int round = 0; round < 10; round++) {
                Map<String, Object> st = awaitIdle(why);
                ManifestView m = observe(st, why);
                boolean empty = Long.valueOf(0).equals(obj(st.get("activeMemtable"), "activeMemtable").get("entryCount"));
                if (!empty) {
                    manualFlush(why + ": flush of the active MemTable");
                } else if (m.tableIds().size() >= 2) {
                    manualCompact(why + ": compaction down to one table");
                } else {
                    return m;
                }
            }
            throw new ScenarioFailure(why + ": the node did not settle (empty MemTable, at most one table) in 10 rounds");
        }

        // ---------------- sonda automatskog compaction-a ----------------

        /**
         * Automatski compaction izazvan pragom od četiri tabele, OPAŽEN: mirovanje (jedna tabela), reset brojača, mutacije + ručni flush dok ne ostane tačno
         * jedan do praga, poslednji flush prekoračuje prag, a NIJEDAN poziv compaction-a se ne šalje. Čeka se (Await) da brojač objavljivanja poraste.
         */
        private void autoProbe(int index) throws Exception {
            String when = "automatic compaction probe before op " + index;
            quiesce(when);
            collectProcessAccounting();
            StatsWindow window = StatsWindow.open(node.client());
            statBaselineCompactionPublications = 0;
            long manualCallsAtStart = manualCompactionCalls;
            ManifestView m = observe(http.storageStatus(), when);
            int need = MdlPlan.COMPACTION_THRESHOLD - m.tableIds().size();
            ManifestView beforeTrigger = null;
            FlushResult trigger = null;
            for (int k = 1; k <= need; k++) {
                extraMutation("probe table " + k);
                if (k == need) {
                    beforeTrigger = observe(http.storageStatus(), when + " (before the triggering flush)");
                }
                trigger = manualFlush(when + ": flush " + k + " of " + need);
                if (!trigger.published()) {
                    throw new ScenarioFailure(when + ": flush " + k + " published nothing although a mutation was just accepted");
                }
            }
            if (beforeTrigger == null || beforeTrigger.tableIds().size() + 1 != MdlPlan.COMPACTION_THRESHOLD) {
                throw new ScenarioFailure(when + ": the probe could not reach exactly " + MdlPlan.COMPACTION_THRESHOLD + " tables");
            }
            FlushResult fin = trigger;
            Map<String, Object> st = Await.until(when + ": the automatic compaction to be published", BUDGET_MS, () -> {
                Map<String, Object> s = http.storageStatus();
                long pubs = window.delta(s, "compactionPublications");
                String idle = MdlOracles.notIdle(s);
                return pubs >= 1 && idle == null ? Await.Polled.done(s) : Await.Polled.pending("compactionPublications +" + pubs + ", " + (idle == null ? "idle" : idle));
            });
            ManifestView after = observe(st, when);
            MdlOracles.autoCompaction(beforeTrigger, fin.generation(), fin.flushedThrough(), after, manualCompactionCalls - manualCallsAtStart,
                    window.delta(st, "compactionAttempts"), window.delta(st, "compactionPublications"), MdlPlan.COMPACTION_THRESHOLD, when);
            autoObserved++;
            statBaselineCompactionPublications = stat(st, "compactionPublications");
            manualPublishedSinceBaseline = 0;
            ctx.note("autoCompactionInputs", new ArrayList<Object>(beforeTrigger.tableIds()));
            ctx.note("autoCompactionOutput", after.tableIds().get(0));
            session.record(when + " -> automatic compaction merged " + beforeTrigger.tableIds() + " + the new table into " + after.tableIds());
            ctx.oracle("CP1-MDL-001: observed an automatic compaction caused by the four-table threshold (no manual call; +1 attempt, +1 publication; "
                    + "one output table; generation +1 over the triggering flush)");
            verifyAll("after the automatic compaction");
        }

        // ---------------- računovodstvo procesa ----------------

        private void beginProcess() throws IOException {
            Map<String, Object> st = http.storageStatus();
            sessionStartGeneration = num(obj(st.get("activeMemtable"), "activeMemtable").get("generation"), "activeMemtable.generation");
            manualPublishedSinceBaseline = 0;
            statBaselineCompactionPublications = stat(st, "compactionPublications");
            observe(st, "process start");
        }

        /** Rotacije MemTable (generacije) i automatski compaction-i (objavljeni bez ručnog poziva) trenutnog procesa; poziva se pre kraja procesa. */
        private void collectProcessAccounting() throws IOException {
            Map<String, Object> st = http.storageStatus();
            long gen = num(obj(st.get("activeMemtable"), "activeMemtable").get("generation"), "activeMemtable.generation");
            rotations += Math.max(0, gen - sessionStartGeneration);
            sessionStartGeneration = gen;
            long pubs = stat(st, "compactionPublications") - statBaselineCompactionPublications;
            organicAuto += Math.max(0, pubs - manualPublishedSinceBaseline);
            statBaselineCompactionPublications = stat(st, "compactionPublications");
            manualPublishedSinceBaseline = 0;
        }

        // ---------------- restart ----------------

        private void verifyAll(String when) throws Exception {
            int chunk = 20 + chunkRnd.nextInt(41);
            long n = session.verifyAll(when, plan.keys(), chunk, new MdlOracles.Reader() {
                @Override
                public KvClient.Response get(String key, String rid) throws Exception {
                    return http.get(key, rid);
                }

                @Override
                public KvClient.Response scan(String s, String e, int l, String rid) throws Exception {
                    return http.scan(s, e, l, rid);
                }
            }, ctx::nextRequestId);
            verifyRequests += n;
            session.sequence(nextSequence());
        }

        /**
         * Nagli prekid (SIGKILL) VAN mutacije u toku, pa nov proces nad istim volumenom. Pre pokretanja: offline inspector nad KOPIJOM zaustavljenog volumena
         * (manifest potpun i važeći, WAL važeći, orphan fajlovi izračunati); posle: spremnost, redni broj, manifest u odnosu na merodavan, čišćenje
         * orphan fajlova i ceo prostor ključeva prema modelu.
         */
        private void restart(String label, boolean last) throws Exception {
            String when = label;
            ctx.phase(last ? "FINAL" : "RESTART");
            collectProcessAccounting();
            long acceptedBefore = session.acceptedMutations();
            String digestBefore = session.digest();
            session.record("RESTART (" + label + "): SIGKILL");
            int code = ctx.kill(node);
            Path copy = ctx.copyVolume(node, "restart-" + (restarts + 1));
            Map<String, Object> manifestJson = ctx.inspect().manifest(copy);
            ManifestView pre = FlushOracles.fromInspect(manifestJson, when + " (stopped volume)");
            observeManifest(pre, when + " (stopped volume)");
            MdlOracles.walAfterKill(ctx.inspect().wal(copy, false), when + " (stopped volume)");
            Set<String> sstFiles = VolumeFiles.names(VolumeFiles.sstDir(copy));
            Set<String> tmpFiles = VolumeFiles.names(VolumeFiles.tmpDir(copy));
            Set<Long> orphanIds = MdlOracles.orphans(pre, sstFiles, when + " (stopped volume)");
            Set<Long> fileIds = VolumeFiles.finalTableIds(sstFiles);
            ctx.trace().event("MDL_RESTART", "label", label, "exitCode", (long) code, "manifestGeneration", pre.generation(), "tables",
                    new ArrayList<Object>(pre.tableIds()), "orphanTableFiles", new ArrayList<Object>(orphanIds), "temporaryFiles", (long) tmpFiles.size(),
                    "acceptedMutations", acceptedBefore, "modelDigest", digestBefore);
            ctx.oracle("CP1-MDL-001: " + label + ": the stopped volume holds a complete valid manifest (generation " + pre.generation()
                    + "), a valid WAL, and " + orphanIds.size() + " orphan table file(s)");

            node = ctx.restart(node, options);
            ctx.awaitReady(node);
            http = new FastHttp(node.client().endpoint());
            restarts++;
            session.at(plan.ops().size() + extras);
            Map<String, Object> st = http.storageStatus();
            if (!"READY".equals(st.get("lifecycle")) || !"SERVING".equals(st.get("engineMode"))) {
                throw new ScenarioFailure(when + ": after the restart the lifecycle is " + st.get("lifecycle") + " / " + st.get("engineMode") + ", expected READY / SERVING");
            }
            ManifestView post = observe(st, when + " (restarted)");
            long removed = stat(st, "orphanFilesRemoved");
            if (removed != orphanIds.size()) {
                throw new ScenarioFailure(when + ": recovery removed " + removed + " orphan file(s), the stopped volume held " + orphanIds.size() + " " + orphanIds);
            }
            MdlOracles.restarted(pre, fileIds, post, stat(st, "compactionPublications"), when);
            beginProcess();
            ctx.oracle("CP1-MDL-001: " + label + ": the node reached READY over a complete manifest; no orphan became authoritative and the removed orphan count matches");
            awaitSettled(when);
            verifyAll(when + " (after restart " + restarts + ")");
            if (!digestBefore.equals(session.digest()) || acceptedBefore != session.acceptedMutations()) {
                throw new ScenarioFailure(when + ": the model changed across the restart (maintenance must never change it)");
            }
            ctx.oracle("CP1-MDL-001: " + label + ": every GET over the whole key space and the chunked / whole-range scans equal the model");
        }

        /** Posle mirovanja, na živom volumenu: fajlovi su tačno oni iz manifesta i nema privremenih (periodično čitanje uz rok). */
        private void awaitSettled(String when) throws Exception {
            Await.until(when + ": the volume to settle (maintenance idle, files equal the manifest)", BUDGET_MS, () -> {
                Map<String, Object> st = http.storageStatus();
                String reason = MdlOracles.notIdle(st);
                if (reason != null) {
                    return Await.Polled.pending(reason);
                }
                ManifestView m = FlushOracles.fromStatus(st, when);
                Set<String> sst = VolumeFiles.names(VolumeFiles.sstDir(node.dataDir()));
                Set<String> tmp = VolumeFiles.names(VolumeFiles.tmpDir(node.dataDir()));
                if (!sst.equals(m.files()) || !tmp.isEmpty()) {
                    return Await.Polled.pending("sst " + sst + " vs manifest " + m.files() + ", tmp " + tmp);
                }
                return Await.Polled.done(st);
            });
            MdlOracles.filesMatchManifest(observe(http.storageStatus(), when), VolumeFiles.names(VolumeFiles.sstDir(node.dataDir())),
                    VolumeFiles.names(VolumeFiles.tmpDir(node.dataDir())), when);
        }

        // ---------------- pokrivenost (dopuna) ----------------

        private void topUpCoverage() throws Exception {
            for (int i = 0; flushesPublished < MdlPlan.MIN_FLUSHES && i < 80; i++) {
                extraMutation("top-up of the manual flush minimum");
                manualFlush("top-up flush");
            }
            for (int i = 0; compactionsPublished < MdlPlan.MIN_COMPACTIONS && i < 40; i++) {
                scheduledCompaction(plan.ops().size());
            }
            while (restarts < MdlPlan.MIN_RESTARTS) {
                restart("top-up restart", false);
            }
            if (autoObserved < 1) {
                autoProbe(plan.ops().size());
            }
        }

        // ---------------- faza validacije ----------------

        private Map<String, Long> walFileSizes() throws IOException {
            Map<String, Long> sizes = new TreeMap<>();
            Path wal = VolumeFiles.walDir(node.dataDir());
            try (var stream = Files.list(wal)) {
                for (Path p : (Iterable<Path>) stream::iterator) {
                    String name = p.getFileName().toString();
                    if (name.startsWith("wal-") && name.endsWith(".log")) {
                        sizes.put(name, Files.size(p));
                    }
                }
            }
            return sizes;
        }

        private MdlOracles.Snapshot snapshot() throws IOException {
            return MdlOracles.Snapshot.of(http.storageStatus(), http.nodeStatus(), walFileSizes());
        }

        /**
         * Zasebna deterministička faza: neispravni zahtevi bez ijednog važećeg usred njih. Pre nje čvor miruje (jedna tabela, bez nepromenljive MemTable), pa
         * nijedna pozadinska radnja ne može promeniti manifest; aktivna MemTable nosi nekoliko mutacija da bi se video i nepromenjen sadržaj i WAL.
         */
        private void validationPhase() throws Exception {
            quiesce("before the validation phase");
            for (int i = 0; i < 3; i++) {
                extraMutation("content for the validation phase");
            }
            awaitIdle("before the validation phase");
            session.at(plan.ops().size() + extras);
            long generationBefore = num(obj(http.storageStatus().get("activeMemtable"), "activeMemtable").get("generation"), "activeMemtable.generation");
            List<Reject> cases = MdlOracles.rejections(ctx.seed(), ctx::namedRequestId);
            ctx.trace().event("MDL_VALIDATION", "cases", (long) cases.size());
            for (Reject rc : cases) {
                MdlOracles.Snapshot before = snapshot();
                KvClient.Response r = http.send(false, rc.method(), rc.pathAndQuery(), rc.headers(), rc.body());
                session.record("REJECT " + rc.label() + " -> HTTP " + r.status() + " " + r.errorCode());
                MdlOracles.rejection(rc, r);
                MdlOracles.Snapshot after = snapshot();
                MdlOracles.unchanged(before, after, "rejected request " + rc.label());
                rejected++;
            }
            long generationAfter = num(obj(http.storageStatus().get("activeMemtable"), "activeMemtable").get("generation"), "activeMemtable.generation");
            if (generationAfter != generationBefore) {
                throw new ScenarioFailure("the MemTable generation changed " + generationBefore + " -> " + generationAfter + " during the validation phase");
            }
            ctx.oracle("CP1-MDL-001: " + rejected + " invalid requests each got the prescribed 400 error and left the sequence number, the WAL (status and file sizes), "
                    + "the MemTable and the manifest unchanged");
            verifyAll("after the validation phase");
        }

        // ---------------- kraj ----------------

        private void finish() throws Exception {
            ctx.phase("INSPECT");
            collectProcessAccounting();
            long accepted = session.acceptedMutations();
            ctx.kill(node);
            Path copy = ctx.copyVolume(node, "final");
            Map<String, Object> manifestJson = ctx.inspect().manifest(copy);
            ManifestView m = FlushOracles.fromInspect(manifestJson, "final inspection");
            MdlOracles.walAfterKill(ctx.inspect().wal(copy, false), "final inspection");
            Set<Long> orphans = MdlOracles.orphans(m, VolumeFiles.names(VolumeFiles.sstDir(copy)), "final inspection");
            if (!orphans.isEmpty()) {
                throw new ScenarioFailure("final inspection: the volume holds orphan table files " + orphans + " after maintenance went idle");
            }
            long entries = 0;
            for (long id : m.tableIds()) {
                Map<String, Object> t = ctx.inspect().sstable(copy, id, false);
                if (!"VALID".equals(t.get("status"))) {
                    throw new ScenarioFailure("final inspection: table " + id + " is " + t.get("status"));
                }
                entries += num(obj(t.get("entries"), "entries").get("total"), "entries.total");
            }
            ctx.note("finalManifestGeneration", m.generation());
            ctx.note("finalTableIds", new ArrayList<Object>(m.tableIds()));
            ctx.note("finalTableEntries", entries);
            ctx.note("acceptedMutations", accepted);
            ctx.note("restarts", restarts);
            ctx.note("rotations", rotations);
            ctx.note("organicAutomaticCompactions", organicAuto);
            ctx.note("manualFlushesPublished", flushesPublished);
            ctx.note("manualFlushesNoOp", flushesNoOp);
            ctx.note("manualCompactionsPublished", compactionsPublished);
            ctx.note("manualCompactionsNoOp", compactionsNoOp);
            ctx.note("verificationRequests", verifyRequests);
            ctx.oracle("CP1-MDL-001: the final offline inspectors report the manifest (generation " + m.generation() + "), all " + m.tableIds().size()
                    + " referenced table(s) and the WAL as valid; no orphan or temporary file remains");

            ctx.phase("COVERAGE");
            MdlOracles.Coverage cov = new MdlOracles.Coverage(mainOps + extraOps, puts, deletes, gets, scans, plan.keys().size(), flushesPublished,
                    compactionsPublished, restarts, autoObserved, rejected, rotations, idleAtEnd);
            ctx.trace().event("MDL_COVERAGE", cov.describe().entrySet().stream().flatMap(e -> java.util.stream.Stream.of(e.getKey(), e.getValue())).toArray());
            MdlOracles.coverage(cov);
            ctx.oracle("CP1-MDL-001: coverage met (" + cov.clientOperations() + " operations, " + flushesPublished + " manual flushes, " + compactionsPublished
                    + " manual compactions, " + restarts + " abrupt restarts, " + autoObserved + " observed automatic compaction(s) + " + organicAuto + " organic)");
        }
    }
}
