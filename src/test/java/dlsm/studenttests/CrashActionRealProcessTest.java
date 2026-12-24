package dlsm.studenttests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CRASH akcija failpoint-a nad PRAVIM procesom (CP1 §26): zaustavlja proces odmah ({@code Runtime.halt}, bez shutdown
 * hook-ova). Specifikacija NE propisuje izlazni kod, pa ga oracle ({@link CrashOracle}) samo beleži; proverava da je proces
 * stao sam, da nema {@code node.stopped} i da klijent nije dobio odgovor ({@link ScenarioContext#awaitCrash}). Uredno
 * zaustavljen proces (SIGTERM, {@code node.stopped}) i proces koji je ubio izvršavač moraju biti odbijeni kao CRASH.
 * Windows: POSIX semantika procesa (SIGTERM) nije predmet ovog izvršavača (README).
 */
@DisabledOnOs(OS.WINDOWS)
class CrashActionRealProcessTest {

    @TempDir
    Path dir;

    private ScenarioContext context(Trace trace) {
        return new ScenarioContext("CP1-WAL-005", 5, ExecutionMode.CHILD_PROCESS, dir, "tst" + Long.toHexString(System.nanoTime()),
                System.getProperty("java.class.path"), null, trace);
    }

    private static String log(ScenarioContext.TargetNode n) throws Exception {
        return Files.readString(n.child().logFile(), StandardCharsets.UTF_8);
    }

    @Test
    void aRuntimeCrashHaltsTheProcessWithoutShutdownHooksAndTheHarnessTreatsItAsExpected() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context(trace);
        try {
            ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n1);
            KvClient kv = n1.client();
            assertEquals(200, kv.put("base", new byte[] {1, 2, 3}, c.requestId(0)).status());

            String rid = c.namedRequestId("put");
            c.failpoints(n1).arm(c.failpointToken("crash"), FailpointClient.Rule.crash("wal.after-sync.before-memtable").forRequest(rid));
            // filter na tačan ID: zahtev sa drugim ID-jem ne sme da obori proces
            assertEquals(200, kv.put("other", new byte[] {9}, c.requestId(1)).status());
            assertTrue(n1.child().alive(), "a request that does not match the filter must not crash the process");

            KvClient.Attempt attempt = kv.tryPut("alpha", new byte[] {4, 5}, rid);
            assertEquals(ClientOutcome.CONNECTION_LOST, attempt.outcome(), "no response may arrive from a halted process");
            int code = c.awaitCrash(n1, 10_000, attempt);   // kod se samo beleži: nije predmet provere
            assertFalse(n1.child().alive());
            assertEquals(code, n1.child().exitCodeIfDead(), "the recorded code is the real exit code");

            String text = log(n1);
            assertFalse(text.contains("node.stopped") || text.contains("\"STOPPING\""), "halt() must skip every shutdown hook: " + text);
            String json = trace.toJson(Map.of());
            assertTrue(json.contains("\"action\": \"EXITED\"") && json.contains("\"exitCode\": " + code), "the harness must record the expected end");
            assertTrue(json.contains("CRASH_OBSERVED"), "the oracle verdict is recorded");
            assertFalse(json.contains("\"action\": \"SIGKILL\""), "an expected end must not be recorded as a SIGKILL");

            // restart i čišćenje posle očekivanog kraja ne prave lažan SIGKILL; trajnost: force je prethodio hook-u
            ScenarioContext.TargetNode n2 = c.restart(n1, NodeOptions.DEFAULTS);
            c.awaitReady(n2);
            assertFalse(trace.toJson(Map.of()).contains("\"action\": \"SIGKILL\""), "restart after a crash must not kill again");
            KvClient.Response alpha = n2.client().get("alpha", c.requestId(2));
            assertEquals(200, alpha.status(), "the record was durable before the hook, so it must survive");
            assertArrayEquals(new byte[] {4, 5}, alpha.valueBytes());
            assertEquals(200, n2.client().get("base", c.requestId(3)).status());
        } finally {
            c.cleanup();
        }
    }

    @Test
    void aBootstrapCrashDuringRecoveryIsExpectedOnlyWhenACrashIsAwaitedAndAnErrorWhenReadinessIsAwaited() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context(trace);
        try {
            ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n1);
            assertEquals(200, n1.client().put("kept", new byte[] {7}, c.requestId(0)).status());
            c.kill(n1);

            String rule = "[{\"token\":\"boot\",\"name\":\"recovery.after-manifest-load\",\"action\":\"CRASH\"}]";
            ScenarioContext.TargetNode expected = c.startNode(NodeOptions.DEFAULTS.withBootstrapFailpoints(rule), n1.dataDir());
            c.awaitCrash(expected, 20_000);   // pad pri oporavku: nijedan klijentski zahtev nije u letu

            ScenarioContext.TargetNode unexpected = c.startNode(NodeOptions.DEFAULTS.withBootstrapFailpoints(rule), n1.dataDir());
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> c.awaitReady(unexpected));
            assertTrue(f.getMessage().matches("(?s).*exited with code \\d+ before readiness.*"), f.getMessage());

            ScenarioContext.TargetNode last = c.startNode(NodeOptions.DEFAULTS, n1.dataDir());
            c.awaitReady(last);
            assertEquals(200, last.client().get("kept", c.requestId(1)).status(), "a crashed recovery loses nothing");
        } finally {
            c.cleanup();
        }
    }

    @Test
    void awaitingACrashThatNeverComesIsBounded() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context(trace);
        try {
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n);
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> c.awaitCrash(n, 300));
            assertTrue(f.getMessage().contains("still running"), f.getMessage());
        } finally {
            c.cleanup();
        }
    }

    @Test
    void aProcessKilledByTheHarnessIsRejectedAsACrashEvenThoughItsExitCodeLooksTheSame() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context(trace);
        try {
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n);
            n.child().sigkill();
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> c.awaitCrash(n, 5_000));
            assertTrue(f.getMessage().contains("did not stop on its own"), f.getMessage());
        } finally {
            c.cleanup();
        }
    }

    @Test
    void aProcessThatExitedInAnOrderlyWayIsRejectedAsACrash() throws Exception {
        Trace trace = new Trace();
        ScenarioContext c = context(trace);
        try {
            ScenarioContext.TargetNode n = c.startNode(NodeOptions.DEFAULTS, null);
            c.awaitReady(n);
            assertTrue(ProcessHandle.of(n.child().pid()).orElseThrow().destroy(), "SIGTERM must be delivered");   // uredno gašenje
            ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> c.awaitCrash(n, 20_000));
            assertTrue(f.getMessage().contains("orderly") && f.getMessage().contains("node.stopped"), f.getMessage());
            assertTrue(log(n).contains("node.stopped"), "the premise: the orderly exit logged node.stopped");
        } finally {
            c.cleanup();
        }
    }
}
