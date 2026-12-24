package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dlsm.engine.FailpointRegistry.Status;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * CP1 §26, tačka 9: bootstrap pravila iz {@code DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64}. Pravila se naoružavaju pre
 * oporavka, greške prekidaju podizanje pre izmene fajlova, pravila se nikad ne upisuju na volumen.
 */
class FailpointBootstrapTest extends EngineTestSupport {

    private static final String ENV = FailpointBootstrap.ENV_VAR;

    private static String b64(String json) {
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static Function<String, String> env(String value) {
        return name -> ENV.equals(name) ? value : null;
    }

    private static final String PAUSE_ON_MANIFEST_LOAD =
            "[{\"token\":\"t1\",\"name\":\"recovery.after-manifest-load\",\"action\":\"PAUSE\"}]";

    /** Sadržaj stabla: relativna putanja -> SHA-256 (uključuje LOCK). */
    private static Map<String, String> tree(Path root) throws IOException {
        Map<String, String> m = new TreeMap<>();
        if (!Files.exists(root)) {
            return m;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                m.put(root.relativize(p).toString(), Files.isDirectory(p) ? "<dir>" : TestWal.sha256(p));
            }
        }
        return m;
    }

    private void populate(Path dir) throws IOException {
        Engine e = Engine.open(EngineConfig.of(dir).withAutoFlush(false));
        for (int i = 0; i < 5; i++) {
            e.put("k" + i, ("v" + i).getBytes(StandardCharsets.UTF_8));
        }
        e.close();
    }

    @Test
    void aValidRuleIsArmedBeforeTheRecoveryAlgorithmRuns() throws Exception {
        populate(dataDir);
        FailpointRegistry fp = FailpointRegistry.enabled();
        CompletableFuture<Engine> opening = CompletableFuture.supplyAsync(() -> {
            try {
                return Engine.open(config(), env(b64(PAUSE_ON_MANIFEST_LOAD)), fp);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        assertTrue(EngineTestSupport.awaitStatus(fp, "t1", Status.TRIGGERED, 5000),
                "open() is blocked inside recovery by the bootstrap rule");
        assertFalse(opening.isDone(), "recovery has not finished while the pause holds");
        assertTrue(fp.release("t1"));
        Engine engine = opening.get(5, TimeUnit.SECONDS);
        try {
            assertEquals(Status.RELEASED, engine.failpoints().state("t1").status());
            assertTrue(engine.get("k3").isPresent(), "recovery completed after the release");
        } finally {
            engine.close();
        }
    }

    @Test
    void thePublicOpenInTestModeReadsTheEnvironmentAndExposesTheRule() throws Exception {
        String rules = "[{\"token\":\"r\",\"name\":\"wal.after-sync.before-memtable\",\"action\":\"RETURN_ERROR\","
                + "\"errorCode\":\"BOOT\",\"afterHits\":1,\"filters\":{\"partitionId\":3}},"
                + "{\"token\":\"s\",\"name\":\"wal.after-sync.before-memtable\",\"action\":\"RETURN_ERROR\","
                + "\"errorCode\":\"BOOT\",\"afterHits\":1,\"maxTriggers\":2}]";
        Engine engine = Engine.open(config().withTestMode(true), env(b64(rules)));
        try {
            assertEquals(Status.ARMED, engine.failpoints().state("r").status());
            assertEquals(Status.ARMED, engine.failpoints().state("s").status());
            engine.put("a", new byte[] {1});                                   // dolazak 1: preskočen
            FailpointException e = assertThrows(FailpointException.class, () -> engine.put("b", new byte[] {2}));
            assertEquals("BOOT", e.errorCode());
            assertEquals(Status.TRIGGERED, engine.failpoints().state("s").status());
            assertEquals(Status.ARMED, engine.failpoints().state("r").status(), "partitionId is never provided");
        } finally {
            engine.close();
        }
    }

    @Test
    void anEmptyOrAbsentVariableArmsNothingAndAbsentIsNotAnError() throws Exception {
        Engine engine = Engine.open(config().withTestMode(true), env(null));
        try {
            assertTrue(engine.failpoints().isEnabled());
            assertEquals(Status.UNKNOWN, engine.failpoints().state("t1").status());
        } finally {
            engine.close();
        }
    }

    @Test
    void droppingTheVariableForTheNextRestartMeansNoRules() throws Exception {
        Engine first = Engine.open(config().withTestMode(true), env(b64(
                "[{\"token\":\"t1\",\"name\":\"wal.before-append\",\"action\":\"IO_ERROR\"}]")));
        assertEquals(Status.ARMED, first.failpoints().state("t1").status());
        first.close();
        Engine second = Engine.open(config().withTestMode(true), env(null));
        try {
            assertEquals(Status.UNKNOWN, second.failpoints().state("t1").status());
            second.put("ok", new byte[] {1});
        } finally {
            second.close();
        }
    }

    private static Map<String, String> invalidVariants() {
        Map<String, String> bad = new LinkedHashMap<>();
        String ok = "{\"token\":\"t\",\"name\":\"wal.before-append\",\"action\":\"PAUSE\"";
        bad.put("not base64", "!!!");
        bad.put("base64 with url alphabet", "-_-_");
        bad.put("empty value", "");
        bad.put("invalid UTF-8", Base64.getEncoder().encodeToString(new byte[] {(byte) 0xC3, 0x28}));
        bad.put("not json", b64("[{"));
        bad.put("trailing content", b64("[] x"));
        bad.put("not an array", b64("{}"));
        bad.put("element not an object", b64("[1]"));
        bad.put("missing token", b64("[{\"name\":\"wal.before-append\",\"action\":\"PAUSE\"}]"));
        bad.put("empty token", b64("[{\"token\":\"\",\"name\":\"wal.before-append\",\"action\":\"PAUSE\"}]"));
        bad.put("non-string token", b64("[{\"token\":1,\"name\":\"wal.before-append\",\"action\":\"PAUSE\"}]"));
        bad.put("missing name", b64("[{\"token\":\"t\",\"action\":\"PAUSE\"}]"));
        bad.put("missing action", b64("[{\"token\":\"t\",\"name\":\"wal.before-append\"}]"));
        bad.put("unknown name", b64("[{\"token\":\"t\",\"name\":\"nope.nothing\",\"action\":\"PAUSE\"}]"));
        bad.put("unknown action", b64("[{\"token\":\"t\",\"name\":\"wal.before-append\",\"action\":\"EXPLODE\"}]"));
        bad.put("lowercase action", b64("[{\"token\":\"t\",\"name\":\"wal.before-append\",\"action\":\"pause\"}]"));
        bad.put("action unsupported for the name",
                b64("[{\"token\":\"t\",\"name\":\"recovery.after-manifest-load\",\"action\":\"IO_ERROR\"}]"));
        bad.put("afterHits wrong type", b64("[" + ok + ",\"afterHits\":\"1\"}]"));
        bad.put("negative afterHits", b64("[" + ok + ",\"afterHits\":-1}]"));
        bad.put("zero maxTriggers", b64("[" + ok + ",\"maxTriggers\":0}]"));
        bad.put("filters not an object", b64("[" + ok + ",\"filters\":[1]}]"));
        bad.put("filter value null", b64("[" + ok + ",\"filters\":{\"requestId\":null}}]"));
        bad.put("parameters not an object", b64("[" + ok + ",\"parameters\":5}]"));
        bad.put("unknown parameter", b64("[" + ok + ",\"parameters\":{\"x\":1}}]"));
        bad.put("unknown field", b64("[" + ok + ",\"colour\":\"red\"}]"));
        bad.put("duplicate token", b64("[" + ok + "}," + ok + "}]"));
        bad.put("second rule invalid, first valid", b64("[" + ok + "},{\"token\":\"u\",\"name\":\"zzz\","
                + "\"action\":\"PAUSE\"}]"));
        return bad;
    }

    @Test
    void everyInvalidVariantAbortsStartupWithAPreciseErrorAndNoFileIsCreated() throws Exception {
        for (Map.Entry<String, String> v : invalidVariants().entrySet()) {
            Path fresh = dataDir.resolve("fresh-" + Math.abs(v.getKey().hashCode()));
            TestConfigurationException e = assertThrows(TestConfigurationException.class,
                    () -> Engine.open(EngineConfig.of(fresh).withAutoFlush(false).withTestMode(true),
                            env(v.getValue())), v.getKey());
            assertTrue(e.getMessage().contains(ENV), v.getKey() + ": " + e.getMessage());
            assertFalse(Files.exists(fresh), v.getKey() + ": nothing created");
        }
    }

    @Test
    void everyInvalidVariantLeavesAnExistingDatabaseByteIdentical() throws Exception {
        populate(dataDir);
        Map<String, String> before = tree(dataDir);
        assertTrue(before.containsKey("LOCK"));
        for (Map.Entry<String, String> v : invalidVariants().entrySet()) {
            assertThrows(TestConfigurationException.class,
                    () -> Engine.open(config().withTestMode(true), env(v.getValue())), v.getKey());
            assertEquals(before, tree(dataDir), v.getKey() + ": files untouched");
        }
        Engine engine = open(config());                                    // i dalje se normalno otvara
        assertTrue(engine.get("k0").isPresent());
    }

    @Test
    void errorsNameTheOffendingRuleByIndex() {
        TestConfigurationException e = assertThrows(TestConfigurationException.class,
                () -> Engine.open(config().withTestMode(true), env(b64(
                        "[{\"token\":\"a\",\"name\":\"wal.before-append\",\"action\":\"PAUSE\"},"
                                + "{\"token\":\"b\",\"name\":\"nope\",\"action\":\"PAUSE\"}]"))));
        assertTrue(e.getMessage().contains("rule #1"), e.getMessage());
    }

    @Test
    void theVariableOutsideTestModeAbortsStartupBeforeAnyChange() throws Exception {
        populate(dataDir);
        Map<String, String> before = tree(dataDir);
        TestConfigurationException e = assertThrows(TestConfigurationException.class,
                () -> Engine.open(config(), env(b64(PAUSE_ON_MANIFEST_LOAD))));
        assertTrue(e.getMessage().contains("test mode"), e.getMessage());
        assertEquals(before, tree(dataDir));
        Path fresh = dataDir.resolve("fresh");
        assertThrows(TestConfigurationException.class,
                () -> Engine.open(EngineConfig.of(fresh), env(b64(PAUSE_ON_MANIFEST_LOAD))));
        assertFalse(Files.exists(fresh));
    }

    @Test
    void outsideTestModeWithoutTheVariableTheEngineOpensWithDisabledFailpoints() throws Exception {
        Engine engine = Engine.open(config(), env(null));
        try {
            assertFalse(engine.failpoints().isEnabled());
        } finally {
            engine.close();
        }
    }

    @Test
    void rulesAreNeverWrittenToTheVolume() throws Exception {
        String json = "[{\"token\":\"tok-unique-7f3a\",\"name\":\"wal.after-sync.before-memtable\","
                + "\"action\":\"RETURN_ERROR\",\"errorCode\":\"CODE-unique-91bc\",\"afterHits\":100}]";
        String value = b64(json);
        Engine engine = Engine.open(config().withTestMode(true), env(value));
        for (int i = 0; i < 10; i++) {
            engine.put("k" + i, new byte[] {1});
        }
        engine.flush();
        engine.close();
        int files = 0;
        try (Stream<Path> walk = Files.walk(dataDir)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(p)) {
                    files++;
                    String content = new String(Files.readAllBytes(p), StandardCharsets.ISO_8859_1);
                    for (String needle : List.of(value, "tok-unique-7f3a", "CODE-unique-91bc",
                            ENV, "wal.after-sync.before-memtable")) {
                        assertFalse(content.contains(needle), p + " must not contain " + needle);
                    }
                }
            }
        }
        assertTrue(files > 0);
        assertNotNull(Files.list(dataDir));
    }
}
