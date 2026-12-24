package dlsm.studenttests;

import dlsm.server.NodeConfig;
import dlsm.server.NodeHost;
import dlsm.server.NodeLifecycle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Zajednička infrastruktura scenarija: failpoint klijent, statistika, mutator fajlova, niti, proces dete, inspector. */
@DisabledOnOs(OS.WINDOWS)
class ScenarioInfrastructureTest {

    @TempDir
    Path dir;

    private ScenarioContext context(String id, long seed, ExecutionMode mode, NodeEndpoint remote, Trace trace) {
        return new ScenarioContext(id, seed, mode, dir, "tst" + Long.toHexString(System.nanoTime()), System.getProperty("java.class.path"),
                remote, trace);
    }

    private NodeHost host() throws Exception {
        Path data = Files.createDirectories(dir.resolve("inproc-" + System.nanoTime()));
        NodeHost host = new NodeHost(new NodeConfig("standalone", data, true, 0, 0, 1 << 20, 4), name -> null);
        host.start();
        assertEquals(NodeLifecycle.READY, host.awaitSettled(20_000));
        return host;
    }

    private static NodeEndpoint endpoint(NodeHost h) {
        return NodeEndpoint.localhost(h.publicPort(), h.adminPort());
    }

    @Test
    void aPausedWriteIsObservedByPollingStaysPausedWhileAdminAnswersAndFinishesAfterRelease() throws Exception {
        try (NodeHost host = host()) {
            Trace trace = new Trace();
            ScenarioContext c = context("CP1-API-004", 5, ExecutionMode.COMPOSE_URL, endpoint(host), trace);
            ScenarioContext.TargetNode node = c.startNode(NodeOptions.DEFAULTS, null);
            KvClient kv = node.client();
            FailpointClient fp = c.failpoints(node);
            String rid = c.requestId(0);
            String token = c.failpointToken("pause-A");
            assertTrue(token.matches("[A-Za-z0-9._-]{1,128}"), token);

            fp.arm(token, FailpointClient.Rule.pause("wal.after-sync.before-memtable").forRequest(rid));
            ScenarioTask<KvClient.Response> a = c.spawn("client-A", () -> kv.put("alpha", new byte[] {1}, rid));
            Map<String, Object> reached = fp.awaitState(token, "TRIGGERED", 10_000);
            assertEquals(1L, reached.get("triggers"));
            assertFalse(a.isDone(), "the paused write must not have answered");
            assertNotNull(kv.storageStatus(), "admin must answer while a write is paused");
            assertEquals(Boolean.TRUE, fp.release(token).get("released"));
            KvClient.Response r = a.await(10_000);
            assertEquals(200, r.status());
            c.cleanup();
            String json = trace.toJson(Map.of());
            assertTrue(json.contains("\"role\": \"client-A\""), "the thread role must be in the trace");
            assertTrue(json.contains("\"action\": \"AWAIT\"") && json.contains("\"action\": \"RELEASE\""), "failpoint evidence must be traced");
            assertTrue(json.contains("\"type\": \"INVOKE\""), "invocation events must precede responses");
        }
    }

    @Test
    void awaitingAHookThatIsNeverReachedIsBoundedAndCleanupStillRemovesTheRule() throws Exception {
        try (NodeHost host = host()) {
            Trace trace = new Trace();
            ScenarioContext c = context("CP1-API-004", 6, ExecutionMode.COMPOSE_URL, endpoint(host), trace);
            ScenarioContext.TargetNode node = c.startNode(NodeOptions.DEFAULTS, null);
            FailpointClient fp = c.failpoints(node);
            String token = c.failpointToken("never");
            fp.arm(token, FailpointClient.Rule.pause("wal.after-sync.before-memtable").forRequest("nobody-sends-this"));
            long t0 = System.nanoTime();
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> fp.awaitState(token, "TRIGGERED", 300));
            assertTrue(f.getMessage().contains("state=ARMED"), f.getMessage());
            assertTrue((System.nanoTime() - t0) / 1_000_000L < 5_000);
            c.cleanup();
            assertEquals("UNKNOWN", node.client().adminGet("/admin/v1/failpoints/" + token).field("state"), "cleanup must clear the rules");
        }
    }

    @Test
    void anUnknownTokenFailsImmediatelyInsteadOfWaitingForTheWholeBudget() throws Exception {
        try (NodeHost host = host()) {
            Trace trace = new Trace();
            FailpointClient fp = new FailpointClient(new KvClient(endpoint(host), trace), trace);
            long t0 = System.nanoTime();
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> fp.awaitState("no-such-token", "TRIGGERED", 20_000));
            assertTrue(f.getMessage().contains("UNKNOWN"), f.getMessage());
            assertTrue((System.nanoTime() - t0) / 1_000_000L < 3_000);
        }
    }

    @Test
    void statsWindowReportsDifferencesFromTheResetEpochAndRefusesAStaleWindow() throws Exception {
        try (NodeHost host = host()) {
            KvClient kv = new KvClient(endpoint(host), new Trace());
            kv.put("k0", new byte[] {1}, "pre-1");                  // istorijski zbir koji se ne sme računati
            StatsWindow w = StatsWindow.open(kv);
            kv.put("k1", new byte[] {1}, "w-1");
            kv.put("k2", new byte[] {2}, "w-2");
            Map<String, Object> st = kv.storageStatus();
            assertEquals(2, w.delta(st, "walAppendsCompleted"));
            assertEquals(2, w.delta(st, "walForcesSucceeded"));
            StatsWindow second = StatsWindow.open(kv);
            assertEquals(0, second.delta(kv.storageStatus(), "walAppendsCompleted"));
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> w.delta(kv.storageStatus(), "walAppendsCompleted"));
            assertTrue(f.getMessage().contains("epoch"), f.getMessage());
        }
    }

    @Test
    void fileMutatorChangesExactlyOneByteAndRecordsFileOffsetBytesAndLength() throws Exception {
        Path f = dir.resolve("victim.bin");
        byte[] original = new byte[64];
        for (int i = 0; i < original.length; i++) {
            original[i] = (byte) (i * 7);
        }
        Files.write(f, original);
        Trace trace = new Trace();
        FileMutator.Change ch = FileMutator.setByte(f, 20, 0xAB, trace);
        assertEquals(20L, ch.offset());
        assertEquals(original[20] & 0xFF, ch.oldByte());
        assertEquals(0xAB, ch.newByte());
        assertEquals(64L, ch.fileLength());
        byte[] now = Files.readAllBytes(f);
        assertEquals(64, now.length);
        for (int i = 0; i < now.length; i++) {
            assertEquals(i == 20 ? (byte) 0xAB : original[i], now[i], "byte " + i);
        }
        String json = trace.toJson(Map.of());
        assertTrue(json.contains("FILE_MUTATION") && json.contains("\"offset\": 20") && json.contains("\"fileLength\": 64"), json);
        assertThrows(ScenarioFailure.class, () -> FileMutator.setByte(f, 64, 1, trace), "offset past the end");
    }

    @Test
    void filesCanOnlyBeChangedForAStoppedChildProcess() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context("CP1-WAL-003", 1, ExecutionMode.CHILD_PROCESS, null, trace);
        try {
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n);
            Path victim = n.dataDir().resolve("LOCK");
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> c.mutateFile(n, victim, 0, 1));
            assertTrue(f.getMessage().contains("still runs"), f.getMessage());
            ScenarioFailure copy = assertThrows(ScenarioFailure.class, () -> c.copyVolume(n, "x"));
            assertTrue(copy.getMessage().contains("still runs"), copy.getMessage());
            c.kill(n);
            assertNotNull(c.copyVolume(n, "after-stop"));
        } finally {
            c.cleanup();
        }
    }

    @Test
    void scenarioTaskAwaitIsBoundedAndPropagatesFailures() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context("CP1-API-004", 1, ExecutionMode.COMPOSE_URL, NodeEndpoint.localhost(1, 2), trace);
        try {
            ScenarioTask<String> ok = c.spawn("worker-ok", () -> "done");
            assertEquals("done", ok.await(5_000));
            ScenarioTask<String> bad = c.spawn("worker-bad", () -> {
                throw new ScenarioFailure("boom");
            });
            assertEquals("boom", assertThrows(ScenarioFailure.class, () -> bad.await(5_000)).getMessage());
            ScenarioTask<String> slow = c.spawn("worker-slow", () -> {
                Thread.sleep(60_000);
                return "never";
            });
            long t0 = System.nanoTime();
            assertTrue(assertThrows(ScenarioFailure.class, () -> slow.await(200)).getMessage().contains("worker-slow"));
            assertTrue((System.nanoTime() - t0) / 1_000_000L < 3_000);
        } finally {
            c.cleanup();
        }
    }

    @Test
    void aRestartIsAlwaysANewProcessOverTheSameVolumeAndRecoversConfirmedWrites() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context("CP1-WAL-001", 2, ExecutionMode.CHILD_PROCESS, null, trace);
        try {
            ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n1);
            assertEquals(200, n1.client().put("k", new byte[] {5, 6}, "r-1").status());
            ScenarioContext.TargetNode n2 = c.restart(n1, NodeOptions.DEFAULTS);
            assertFalse(n1.child().alive(), "the old process must be dead");
            assertNotEquals(n1.child().endpoint(), n2.child().endpoint());
            assertEquals(n1.dataDir(), n2.dataDir());
            c.awaitReady(n2);
            KvClient.Response r = n2.client().get("k", "r-2");
            assertArrayEquals(new byte[] {5, 6}, r.valueBytes());
        } finally {
            c.cleanup();
        }
    }

    @Test
    void aBootstrapFailpointPausesRecoveryAndIsObservableThroughLifecyclePolling() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context("CP1-WAL-008", 3, ExecutionMode.CHILD_PROCESS, null, trace);
        try {
            String rule = "[{\"token\":\"boot-1\",\"name\":\"recovery.after-manifest-load\",\"action\":\"PAUSE\",\"afterHits\":0,"
                    + "\"maxTriggers\":1,\"filters\":{}}]";
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS.withBootstrapFailpoints(rule), null);
            FailpointClient fp = c.failpoints(n);
            String lifecycle = c.awaitLifecycle(n, Set.of("RECOVERING"), 15_000);
            assertEquals("RECOVERING", lifecycle);
            fp.awaitState("boot-1", "TRIGGERED", 15_000);
            assertFalse(n.client().ready(), "recovery is paused, so the node must not be ready");
            fp.release("boot-1");
            c.awaitReady(n);
        } finally {
            c.cleanup();
        }
    }

    @Test
    void inspectToolReadsManifestWalAndSstableOfACopiedVolume() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context("CP1-FLS-001", 4, ExecutionMode.CHILD_PROCESS, null, trace);
        try {
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n);
            KvClient kv = n.client();
            assertEquals(200, kv.put("alpha", new byte[] {1}, "i-1").status());
            assertEquals(200, kv.delete("alpha", "i-2").status());
            assertEquals(200, kv.flush().status());
            c.kill(n);
            Path copy = c.copyVolume(n, "inspect");
            InspectTool inspect = c.inspect();
            Map<String, Object> manifest = inspect.manifest(copy);
            assertEquals("VALID", manifest.get("status"));
            assertEquals(1L, manifest.get("tableCount"));
            Map<String, Object> sst = inspect.sstable(copy, 1, true);
            assertEquals("VALID", sst.get("status"));
            assertEquals(1L, ((Map<?, ?>) sst.get("entries")).get("tombstones"));
            assertEquals("VALID", inspect.wal(copy, true).get("status"));
            assertEquals(2, inspect.runAny("sstable").exitCode(), "usage errors are reported, not thrown");
            assertTrue(trace.toJson(Map.of()).contains("\"type\": \"INSPECT\""));
        } finally {
            c.cleanup();
        }
    }

    @Test
    void cleanupIsIdempotentAndRemovesOnlyThisRunsDirectories() throws Exception {
        Path foreign = Files.createDirectory(dir.resolve("somebody-elses-data"));
        Trace trace = new Trace();
        ScenarioContext c = context("CP1-API-002", 7, ExecutionMode.CHILD_PROCESS, null, trace);
        ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
        c.awaitReady(n);
        Path mine = n.dataDir();
        c.cleanup();
        c.cleanup();
        assertFalse(Files.exists(mine));
        assertTrue(Files.exists(foreign), "unrelated data must never be touched");
    }
}
