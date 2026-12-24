package dlsm.server;

import dlsm.engine.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static dlsm.server.NodeTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Pravi OS proces ({@link Main}): SIGKILL pa restart nad istim direktorijumom, i SIGTERM sa izlaznim kodom 0. */
class RealProcessTest {

    @TempDir
    Path dir;

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private Process launch(Path data, int pub, int adm, Path stdout) throws IOException {
        String cp = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", cp, "dlsm.server.Main");
        pb.environment().put("DATA_DIR", data.toString());
        pb.environment().put("PUBLIC_PORT", String.valueOf(pub));
        pb.environment().put("ADMIN_PORT", String.valueOf(adm));
        pb.environment().put("NODE_ID", "proc-1");
        pb.environment().put("TEST_MODE", "true");
        pb.redirectErrorStream(true).redirectOutput(stdout.toFile());
        return pb.start();
    }

    private static void awaitReady(int adm) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < end) {
            try {
                Resp r = call(adm, "GET", "/health/ready", null);
                if (r.status() == 200) {
                    return;
                }
            } catch (IOException notUpYet) {
                // proces još podiže server
            }
            Thread.sleep(50);
        }
        fail("node not ready within 20 s");
    }

    @Test
    void sigkillThenRestartKeepsEveryConfirmedMutation() throws Exception {
        Path data = dir.resolve("data");
        Files.createDirectories(data);
        int pub = freePort();
        int adm = freePort();
        Path out1 = dir.resolve("out1.log");
        Process p = launch(data, pub, adm, out1);
        try {
            awaitReady(adm);
            List<String> confirmed = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                String key = "k" + i;
                if (call(pub, "PUT", "/v1/kv/" + key, valueBody(b64("v" + i))).status() == 200) {
                    confirmed.add(key);
                }
            }
            assertEquals(200, call(pub, "DELETE", "/v1/kv/k7", null).status());
            confirmed.remove("k7");
            p.destroyForcibly();                       // SIGKILL
            assertTrue(p.waitFor(10, TimeUnit.SECONDS));
            if (OS.current() == OS.WINDOWS) {
                // Windows nema SIGKILL/137: TerminateProcess daje izlazni kod 1; bitna je trajnost, ne kod
                assertNotEquals(0, p.exitValue());
            } else {
                assertEquals(137, p.exitValue());
            }
        } finally {
            p.destroyForcibly();
        }
        int pub2 = freePort();
        int adm2 = freePort();
        Process q = launch(data, pub2, adm2, dir.resolve("out2.log"));
        try {
            long t0 = System.nanoTime();
            awaitReady(adm2);
            assertTrue(System.nanoTime() - t0 < TimeUnit.SECONDS.toNanos(20));
            for (int i = 0; i < 200; i++) {
                Resp g = call(pub2, "GET", "/v1/kv/k" + i, null);
                if (i == 7) {
                    assertEquals(404, g.status());
                } else {
                    assertEquals(200, g.status(), "k" + i);
                    assertEquals(b64("v" + i), g.get("value"));
                }
            }
        } finally {
            q.destroyForcibly();
            q.waitFor(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)   // Windows nema SIGTERM: Process.destroy() je tamo prinudan prekid sa kodom 1
    void sigtermStopsTheProcessWithExitCodeZero() throws Exception {
        Path data = dir.resolve("data");
        Files.createDirectories(data);
        int adm = freePort();
        int pub = freePort();
        Path out = dir.resolve("out.log");
        Process p = launch(data, pub, adm, out);
        try {
            awaitReady(adm);
            assertEquals(200, call(pub, "PUT", "/v1/kv/a", valueBody(b64("x"))).status());
            p.destroy();                               // SIGTERM
            assertTrue(p.waitFor(20, TimeUnit.SECONDS), "must exit after SIGTERM");
            assertEquals(0, p.exitValue());
        } finally {
            p.destroyForcibly();
        }
        // stdout je isključivo JSON Lines i sadrži zaustavljanje
        String text = Files.readString(out, StandardCharsets.UTF_8);
        boolean stopped = false;
        for (String l : text.split("\\R")) {
            if (l.isBlank()) {
                continue;
            }
            if (l.startsWith("Picked up JAVA_TOOL_OPTIONS")) {
                continue;
            }
            try {
                Json.parse(l);
            } catch (RuntimeException e) {
                fail("not JSON: " + l);
            }
            stopped |= l.contains("\"node.stopped\"");
        }
        assertTrue(stopped, text);
    }
}