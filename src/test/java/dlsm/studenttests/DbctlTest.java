package dlsm.studenttests;

import dlsm.engine.Json;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static dlsm.studenttests.StudentTestsSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Skripta {@code dbctl} (POSIX sh) pozvana kao pravi proces: lokalni (razvojni) režim bez Dockera, DBCTL_DRY_RUN koji
 * ispisuje docker komande (jedini način provere Docker režima bez Dockera) i statičke provere Docker konfiguracije.
 * Prave Docker slika i Compose se OVDE NE izvršavaju.
 */
@DisabledOnOs(OS.WINDOWS)
class DbctlTest {

    @TempDir
    Path dir;

    record Out(int code, String out, String err) {
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private Out dbctl(Map<String, String> env, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add("sh");
        cmd.add(repoRoot().resolve("dbctl").toString());
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(dir.toFile());
        pb.environment().keySet().removeIf(k -> k.startsWith("DBCTL_") || k.equals("TEST_MODE"));
        pb.environment().putAll(env);
        Path o = Files.createTempFile(dir, "out", ".txt");
        Path e = Files.createTempFile(dir, "err", ".txt");
        pb.redirectOutput(o.toFile()).redirectError(e.toFile());
        Process p = pb.start();
        if (!p.waitFor(180, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            fail("dbctl timed out: " + String.join(" ", args));
        }
        return new Out(p.exitValue(), Files.readString(o), Files.readString(e));
    }

    private Map<String, String> localEnv() throws IOException {
        return new java.util.HashMap<>(Map.of(
                "DBCTL_LOCAL", "1",
                "DBCTL_CLASSPATH", System.getProperty("java.class.path"),
                "DBCTL_JAVA", Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "DBCTL_LOCAL_DIR", dir.resolve("state").toString(),
                "DBCTL_REPORTS_DIR", dir.resolve("reports").toString(),
                "DBCTL_LOCAL_PUBLIC_PORT", String.valueOf(freePort()),
                "DBCTL_LOCAL_ADMIN_PORT", String.valueOf(freePort())));
    }

    private static List<String> lines(String s) {
        return s.isBlank() ? List.of() : List.of(s.strip().split("\\R"));
    }

    // ---------------------------------------------------------------- lokalni režim

    @Test
    void localListPrintsExactlyThirtyThreeIdsAndRunsNothing() throws Exception {
        Out r = dbctl(localEnv(), "test", "checkpoint-1", "--list");
        assertEquals(0, r.code(), r.err());
        assertEquals(EXPECTED_IDS, lines(r.out()));
        assertFalse(Files.exists(dir.resolve("reports/checkpoint-1-0.json")));
    }

    @Test
    void localRunOfOneCaseWritesTheReportAndReturnsTheRunnersExitCode() throws Exception {
        Map<String, String> env = localEnv();
        Out ok = dbctl(env, "test", "checkpoint-1", "--seed", "12345", "--case", "CP1-API-001");
        assertEquals(0, ok.code(), ok.out() + ok.err());
        Map<String, Object> report = readJson(dir.resolve("reports/checkpoint-1-12345.json"));
        assertEquals("12345", report.get("seed"));
        assertEquals(List.of("CP1-API-001"), report.get("selectedCaseIds"));

        // u registru nema više neimplementiranog scenarija: neuspeh se prenosi preko izlaznog koda izvršavača (ReportTest), ovde samo greške upotrebe
        Out badSeed = dbctl(env, "test", "checkpoint-1", "--seed", "-1");
        assertEquals(2, badSeed.code());
        Out unknown = dbctl(env, "test", "checkpoint-1", "--case", "CP1-NOPE-001");
        assertEquals(2, unknown.code());
    }

    @Test
    void localLifecycleUpStatusDownInspectResetAndDataSurvivesDown() throws Exception {
        Map<String, String> env = localEnv();
        Out up = dbctl(env, "up", "standalone");
        assertEquals(0, up.code(), up.err());
        try {
            assertTrue(up.err().contains("waiting for standalone readiness"), "progress is printed");
            Out st = dbctl(env, "status");
            assertEquals(0, st.code(), st.err());
            @SuppressWarnings("unchecked")
            Map<String, Object> status = (Map<String, Object>) Json.parse(st.out().strip());
            assertEquals(Boolean.TRUE, status.get("running"));
            assertEquals(Boolean.TRUE, status.get("ready"));

            int pub = Integer.parseInt(env.get("DBCTL_LOCAL_PUBLIC_PORT"));
            java.net.http.HttpResponse<String> put = java.net.http.HttpClient.newHttpClient().send(
                    java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:" + pub + "/v1/kv/alpha"))
                            .header("X-Request-Id", "dbctl-put").PUT(java.net.http.HttpRequest.BodyPublishers.ofString("{\"value\":\"QQ==\"}")).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, put.statusCode(), put.body());
        } finally {
            Out down = dbctl(env, "down");
            assertEquals(0, down.code(), down.err());
        }
        Out st2 = dbctl(env, "status");
        assertTrue(st2.out().contains("\"running\":false"), st2.out());

        // down ne briše podatke: inspector vidi zapis u WAL-u zaustavljenog servisa
        Out wal = dbctl(env, "inspect", "wal");
        assertEquals(0, wal.code(), wal.err());
        @SuppressWarnings("unchecked")
        Map<String, Object> walDoc = (Map<String, Object>) Json.parse(wal.out());
        assertEquals("wal", walDoc.get("command"));
        assertEquals(Boolean.TRUE, ((Long) walDoc.get("segmentCount")) >= 1);
        Out manifest = dbctl(env, "inspect", "manifest");
        assertEquals(0, manifest.code(), manifest.err());
        assertEquals("manifest", ((Map<?, ?>) Json.parse(manifest.out())).get("command"));

        Out reset = dbctl(env, "reset");
        assertEquals(0, reset.code(), reset.err());
        assertFalse(Files.exists(dir.resolve("state/data")), "reset removes the data");
        Out after = dbctl(env, "inspect", "manifest");
        assertEquals(4, after.code(), "after reset the inspector reports a missing object: " + after.out() + after.err());
    }

    @Test
    void localUrlModeStartsTheServiceWithTestModeAndRunsBlackBox() throws Exception {
        Map<String, String> env = localEnv();
        try {
            Out r = dbctl(env, "test", "checkpoint-1", "--seed", "21", "--case", "CP1-API-001", "--url");
            assertEquals(0, r.code(), r.out() + r.err());
            assertEquals("COMPOSE_URL", ((Map<?, ?>) ((List<?>) readJson(dir.resolve("reports/checkpoint-1-21.json")).get("cases")).get(0)).get("mode"));
        } finally {
            dbctl(env, "down");
        }
    }

    @Test
    void resetNeverDeletesADirectoryWithoutTheDbctlMarker() throws Exception {
        Path foreign = Files.createDirectories(dir.resolve("student-state/data"));
        Files.writeString(foreign.resolve("keep.txt"), "keep");
        Map<String, String> env = localEnv();
        env.put("DBCTL_LOCAL_DIR", dir.resolve("student-state").toString());
        Out r = dbctl(env, "reset");
        assertEquals(0, r.code(), r.err());
        assertTrue(Files.exists(foreign.resolve("keep.txt")));
        assertTrue(r.err().contains("marker"), r.err());
    }

    @Test
    void invalidArgumentsGiveANonZeroCode() throws Exception {
        Map<String, String> env = localEnv();
        for (String[] args : new String[][] {{}, {"bogus"}, {"up"}, {"up", "bogus"}, {"up", "cluster"}, {"down", "x"}, {"build", "x"},
                {"test"}, {"test", "checkpoint-9"}, {"test", "checkpoint-2"}, {"test", "checkpoint-1", "--bogus"},
                {"test", "checkpoint-1", "--seed"}, {"test", "checkpoint-1", "--seed", "abc"}, {"inspect"}, {"inspect", "foo"},
                {"inspect", "sstable"}, {"logs", "-x"}, {"status", "x"}}) {
            Out r = dbctl(env, args);
            assertNotEquals(0, r.code(), String.join(" ", args));
        }
        assertEquals(2, dbctl(env, "bogus").code());
        Out cluster = dbctl(env, "up", "cluster");
        assertEquals(1, cluster.code());
        assertTrue(cluster.err().contains("not part of checkpoint 1"), cluster.err());
        Map<String, String> bad = new java.util.HashMap<>(env);
        bad.put("DBCTL_LOCAL", "2");
        assertEquals(2, dbctl(bad, "status").code());
        Map<String, String> both = new java.util.HashMap<>(env);
        both.put("DBCTL_DRY_RUN", "1");
        assertEquals(2, dbctl(both, "status").code(), "dry-run and local mode are mutually exclusive");
    }

    // ---------------------------------------------------------------- DBCTL_DRY_RUN: docker komande (B.3)

    private Out dry(String... args) throws Exception {
        return dbctl(Map.of("DBCTL_DRY_RUN", "1"), args);
    }

    private static final String COMPOSE = "docker compose -p dlsm-";

    @Test
    void dryRunBuildBuildsEveryImageWithoutStartingServices() throws Exception {
        Out r = dry("build");
        assertEquals(0, r.code(), r.err());
        assertTrue(r.out().matches("(?s)docker compose -p dlsm-\\d+ -f docker-compose.yml --profile standalone --profile tests build\\n"), r.out());
        assertFalse(r.out().contains(" up "));
    }

    @Test
    void dryRunUpUsesDetachedStartAndPollsReadinessThroughTheHealthProbe() throws Exception {
        Out r = dry("up", "standalone");
        assertEquals(0, r.code(), r.err());
        List<String> l = lines(r.out());
        assertEquals(3, l.size(), r.out());
        assertTrue(l.get(0).startsWith(COMPOSE) && l.get(0).endsWith(" up -d --build standalone"), l.get(0));
        assertTrue(l.get(1).contains(" exec -T standalone java ") && l.get(1).endsWith("dlsm.server.HealthProbe"), l.get(1));
        // posle sopstvene provere ceka se i Docker-ov zdravstveni status kontejnera (najvise 10 s, samo upozorenje)
        assertTrue(l.get(2).startsWith("docker inspect --format '{{.State.Health.Status}}'"), l.get(2));
        assertTrue(r.err().contains("container health: healthy"), r.err());
        assertTrue(r.err().contains("budget 20 s"), "the 20 s budget is announced");
        assertFalse(r.out().contains("sleep"));
    }

    @Test
    void dryRunDownKeepsVolumesAndResetDeletesOnlyThisProjectsVolumes() throws Exception {
        Out down = dry("down");
        assertEquals(0, down.code());
        assertTrue(down.out().strip().endsWith(" down --remove-orphans"), down.out());
        assertFalse(down.out().contains(" -v"), "down must not delete volumes: " + down.out());
        assertFalse(down.out().contains("volume rm"));

        Out reset = dry("reset");
        assertEquals(0, reset.code(), reset.err());
        List<String> l = lines(reset.out());
        assertTrue(l.get(0).contains(" down -v --remove-orphans"), l.get(0));
        String project = l.get(0).replaceAll("^docker compose -p (dlsm-\\d+) .*", "$1");
        assertTrue(project.startsWith("dlsm-"), project);
        assertTrue(reset.out().contains("docker volume ls -q --filter label=com.docker.compose.project=" + project), reset.out());
        assertTrue(reset.out().contains("rm -rf reports/artifacts reports/checkpoint-*.json"), reset.out());
        assertFalse(reset.out().contains("prune"), "never a broad cleanup");
        assertFalse(reset.out().contains("volume rm") && !reset.out().contains("<each volume listed above>"));

        // projekat koji ne počinje sa dlsm- se odbija pre ikakve komande
        Out foreign = dbctl(Map.of("DBCTL_DRY_RUN", "1", "DBCTL_PROJECT", "students-prod"), "reset");
        assertNotEquals(0, foreign.code());
        assertEquals("", foreign.out());
    }

    @Test
    void dryRunStatusAndLogsAreReadOnly() throws Exception {
        Out st = dry("status");
        assertTrue(lines(st.out()).get(0).endsWith(" ps -a --format json"), st.out());
        assertTrue(lines(st.out()).get(1).startsWith("docker inspect --format '{{.State.Health.Status}}'"), st.out());
        @SuppressWarnings("unchecked")
        Map<String, Object> doc = (Map<String, Object>) Json.parse(lines(st.out()).get(lines(st.out()).size() - 1));
        assertEquals("docker", doc.get("mode"));
        assertEquals("healthy", doc.get("health"), "status carries the Docker health field");
        assertInstanceOf(List.class, doc.get("services"));
        Out logs = dry("logs");
        assertTrue(logs.out().strip().endsWith(" logs --no-color"), logs.out());
        Out follow = dry("logs", "-f");
        assertTrue(follow.out().strip().endsWith(" logs --no-color --follow"), follow.out());
        for (Out o : List.of(st, logs, follow)) {
            assertFalse(o.out().matches("(?s).* (up|down|run|rm|restart|stop) .*"), o.out());
        }
        // lokalni status takodje ima polje health (none kad servis ne radi)
        Out local = dbctl(localEnv(), "status");
        assertEquals("none", ((Map<?, ?>) Json.parse(local.out().strip())).get("health"), local.out());
    }

    @Test
    void dryRunTestRunsAOneOffContainerInAUniqueProjectAndForwardsTheArguments() throws Exception {
        Out a = dry("test", "checkpoint-1", "--seed", "12345", "--case", "CP1-WAL-005");
        assertEquals(0, a.code(), a.err());
        List<String> l = lines(a.out()).stream().filter(x -> !x.startsWith("#")).toList();
        assertEquals(3, l.size(), a.out());
        assertTrue(l.get(0).endsWith(" build student-tests"), l.get(0));
        assertTrue(l.get(2).endsWith(" down --remove-orphans"), "the per-run project is torn down afterwards (no -v): " + l.get(2));
        assertEquals(l.get(1).replaceAll("^docker compose -p (\\S+) .*", "$1"), l.get(2).replaceAll("^docker compose -p (\\S+) .*", "$1"));
        assertTrue(l.get(1).endsWith(" run --rm --no-deps -T student-tests --seed 12345 --case CP1-WAL-005"), l.get(1));
        String p1 = l.get(1).replaceAll("^docker compose -p (\\S+) .*", "$1");
        String lifecycle = dry("status").out().replaceAll("^docker compose -p (\\S+) .*(?s:.*)", "$1");
        assertTrue(p1.startsWith(lifecycle + "-t"), "unique per-run project derived from the lifecycle project: " + p1 + " vs " + lifecycle);
        assertNotEquals(lifecycle, p1, "a test run must not share the lifecycle project (reset/down stay unaffected)");
        assertFalse(a.out().contains(" -v "), "tests never remove volumes");

        Out list = dry("test", "checkpoint-1", "--list", "--url");
        assertEquals(0, list.code());
        assertFalse(list.out().contains(" up "), "--list never starts a service: " + list.out());
        assertTrue(lines(list.out()).stream().filter(x -> !x.startsWith("#")).toList().get(1).endsWith("run --rm --no-deps -T student-tests --list"), list.out());

        Out url = dry("test", "checkpoint-1", "--case", "CP1-API-001", "--url");
        assertTrue(url.out().contains(" up -d --build standalone"), url.out());
        assertTrue(url.out().contains("--public-url http://standalone:8080 --admin-url http://standalone:8082 --case CP1-API-001"), url.out());
    }

    private static String hostUid(String flag) throws Exception {
        Process p = new ProcessBuilder("id", flag).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        p.waitFor(10, TimeUnit.SECONDS);
        return out;
    }

    private String envLine(Map<String, String> env) throws Exception {
        Map<String, String> e = new java.util.HashMap<>(env);
        e.put("DBCTL_DRY_RUN", "1");
        Out r = dbctl(e, "test", "checkpoint-1", "--list");
        assertEquals(0, r.code(), r.err());
        return lines(r.out()).stream().filter(x -> x.startsWith("# env:")).findFirst().orElseThrow();
    }

    @Test
    void uidAndGidAreTheHostsOnLinuxAndTenThousandOneElsewhereUnlessTheUserSetsThem() throws Exception {
        String uid = hostUid("-u");
        String gid = hostUid("-g");
        assertEquals("# env: DBCTL_UID=" + uid + " DBCTL_GID=" + gid + " TEST_MODE=true", envLine(Map.of("DBCTL_UNAME", "Linux")));
        assertEquals("# env: DBCTL_UID=10001 DBCTL_GID=10001 TEST_MODE=true", envLine(Map.of("DBCTL_UNAME", "Darwin")));
        assertEquals("# env: DBCTL_UID=10001 DBCTL_GID=10001 TEST_MODE=true", envLine(Map.of("DBCTL_UNAME", "MINGW64_NT-10.0")));
        assertEquals("# env: DBCTL_UID=4242 DBCTL_GID=4343 TEST_MODE=true",
                envLine(Map.of("DBCTL_UNAME", "Darwin", "DBCTL_UID", "4242", "DBCTL_GID", "4343")));
        assertEquals("# env: DBCTL_UID=4242 DBCTL_GID=" + gid + " TEST_MODE=true",
                envLine(Map.of("DBCTL_UNAME", "Linux", "DBCTL_UID", "4242")), "a user-given value wins, the other one keeps its default");
    }

    @Test
    void dryRunInspectMountsTheProjectVolumeReadOnlyWithoutNetwork() throws Exception {
        Out r = dry("inspect", "sstable", "1");
        assertEquals(0, r.code(), r.err());
        String run = lines(r.out()).stream().filter(x -> x.startsWith("docker run")).findFirst().orElseThrow();
        assertTrue(run.contains(" --rm "), run);
        assertTrue(run.contains(" --network none "), run);
        assertTrue(run.matches(".* -v dlsm-\\d+_standalone-data:/var/lib/dlsm:ro .*"), run);
        assertTrue(run.endsWith("dlsm.tools.Inspect sstable 1 --data-dir /var/lib/dlsm"), run);
        assertTrue(r.out().contains("label=com.docker.compose.volume=standalone-data"));
    }

    // ---------------------------------------------------------------- statičke provere (bez Dockera)

    @Test
    void scriptIsPosixShWithStrictModeLfEndingsAndNoEvalOrBashisms() throws Exception {
        byte[] raw = Files.readAllBytes(repoRoot().resolve("dbctl"));
        String s = new String(raw, StandardCharsets.UTF_8);
        assertTrue(s.startsWith("#!/bin/sh\n"));
        assertFalse(s.contains("\r"), "dbctl must have LF line endings");
        assertTrue(s.contains("\nset -eu\n"));
        String code = s.lines().filter(x -> !x.stripLeading().startsWith("#")).collect(java.util.stream.Collectors.joining("\n"));
        assertFalse(code.matches("(?s).*(^|[\\s;|&(])eval\\s.*"), "no eval");
        for (String bashism : new String[] {"[[ ", "function ", "<<<", "$'", "${!", "source ", "declare ", "local ", "&>>", "<(", "echo -e", "== "}) {
            assertFalse(code.contains(bashism), "bashism: " + bashism);
        }
        assertTrue(Files.isExecutable(repoRoot().resolve("dbctl")), "dbctl must be executable");
        String attrs = Files.readString(repoRoot().resolve(".gitattributes"));
        assertTrue(attrs.contains("dbctl text eol=lf") && attrs.contains("*.sh text eol=lf"), attrs);
    }

    @Test
    void shellcheckAndDashAcceptTheScript() throws Exception {
        Process dash = new ProcessBuilder("sh", "-n", repoRoot().resolve("dbctl").toString()).redirectErrorStream(true).start();
        assertTrue(dash.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, dash.exitValue(), new String(dash.getInputStream().readAllBytes()));
        Process probe;
        try {
            probe = new ProcessBuilder("shellcheck", "--version").redirectErrorStream(true).start();
        } catch (IOException notInstalled) {
            Assumptions.assumeTrue(false, "shellcheck is not installed (static check skipped)");
            return;
        }
        probe.waitFor(30, TimeUnit.SECONDS);
        Process sc = new ProcessBuilder("shellcheck", "-s", "sh", repoRoot().resolve("dbctl").toString()).redirectErrorStream(true).start();
        assertTrue(sc.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, sc.exitValue(), new String(sc.getInputStream().readAllBytes()));
    }

    @Test
    void dockerFilesNeverMountTheDockerSocketAndFollowTheRequiredShape() throws Exception {
        String compose = Files.readString(repoRoot().resolve("docker-compose.yml"));
        String docker = Files.readString(repoRoot().resolve("Dockerfile"));
        String dbctl = Files.readString(repoRoot().resolve("dbctl"));
        for (String f : List.of(compose, docker)) {
            assertFalse(f.contains("docker.sock"), "the Docker socket must never be mounted");
        }
        assertFalse(dbctl.contains("docker.sock"));
        // compose: profili, jedan imenovani volumen na /var/lib/dlsm, portovi samo na 127.0.0.1, bez depends_on
        assertTrue(compose.contains("profiles: [\"standalone\"]") && compose.contains("profiles: [\"tests\"]"));
        assertTrue(compose.contains("standalone-data:/var/lib/dlsm"));
        assertEquals(1, compose.split("standalone-data:/var/lib/dlsm", -1).length - 1);
        for (String line : compose.split("\\R")) {
            if (line.trim().startsWith("- \"") && line.contains(":8080") || line.contains(":8082\"")) {
                assertTrue(line.contains("\"127.0.0.1:"), "published ports must be bound to 127.0.0.1: " + line);
            }
        }
        assertFalse(compose.contains("depends_on"), "correctness must not depend on the start order");
        assertTrue(compose.contains("NODE_ID=standalone") && compose.contains("TEST_MODE=${TEST_MODE:-false}"));
        assertTrue(compose.contains("./reports:/work/reports"));
        assertFalse(compose.matches("(?s).*\\n\\s+internal:\\s*true.*"), "internal:true would break the published ports");
        // Dockerfile: višestepena izgradnja, bez root-a, exec forma, bez curl-a
        assertTrue(docker.contains("maven:") && docker.contains("eclipse-temurin:21-jre"));
        assertTrue(docker.contains("USER 10001:10001"));
        assertTrue(docker.contains("ENV NODE_ID=standalone \\\n    DATA_DIR=/var/lib/dlsm"));
        assertTrue(docker.contains("EXPOSE 8080 8082"));
        for (String line : docker.split("\\R")) {
            if (line.startsWith("ENTRYPOINT")) {
                assertTrue(line.startsWith("ENTRYPOINT [\""), "exec form: " + line);
            }
        }
        assertFalse(docker.matches("(?s).*(^|\\n)\\s*(RUN|CMD)\\b[^\\n]*\\bcurl\\b.*"), "the image must not rely on curl");
        assertTrue(docker.contains("dlsm.server.HealthProbe"));
    }
}
