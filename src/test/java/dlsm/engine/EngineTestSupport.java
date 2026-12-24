package dlsm.engine;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

/** Zajednička osnova: svaki test dobija svež direktorijum podataka, a svi otvoreni engine-i se zatvaraju. */
abstract class EngineTestSupport {

    @TempDir
    Path dataDir;

    private final List<Engine> opened = new ArrayList<>();

    /**
     * Bez pozadinskog flush-a: stariji testovi (WAL, rotacija, backpressure) dokazuju ponašanje dok nepromenljiva
     * tabela čeka; flush se u njima izvodi ručno ({@link Engine#flush()}) ili uopšte ne. Testovi flush-a uključuju
     * radnika izričito ({@code withAutoFlush(true)}).
     */
    EngineConfig config() {
        return EngineConfig.of(dataDir).withAutoFlush(false);
    }

    Engine open() throws IOException {
        return open(config());
    }

    Engine open(long memtableMaxBytes) throws IOException {
        return open(config().withMemtableMaxBytes(memtableMaxBytes));
    }

    Engine open(EngineConfig config) throws IOException {
        return track(Engine.open(config));
    }

    Engine open(EngineConfig config, WalChannelDecorator decorator) throws IOException {
        return track(Engine.open(config, decorator));
    }

    Engine open(EngineConfig config, DurableIo io) throws IOException {
        return track(Engine.open(config, WalChannelDecorator.IDENTITY, io));
    }

    /** Engine sa omogućenim registrom failpoint-a (testni režim); registar je naoružan pre oporavka ako treba. */
    Engine open(EngineConfig config, FailpointRegistry registry) throws IOException {
        return track(Engine.open(config, WalChannelDecorator.IDENTITY, DurableIo.SYSTEM, registry));
    }

    Engine open(EngineConfig config, DurableIo io, FailpointRegistry registry) throws IOException {
        return track(Engine.open(config, WalChannelDecorator.IDENTITY, io, registry));
    }

    Engine open(EngineConfig config, WalChannelDecorator decorator, FailpointRegistry registry) throws IOException {
        return track(Engine.open(config, decorator, DurableIo.SYSTEM, registry));
    }

    /** Čeka vidljivo stanje failpoint pravila (nikad fiksno spavanje). */
    static boolean awaitStatus(FailpointRegistry registry, String token, FailpointRegistry.Status status, long millis)
            throws InterruptedException {
        return await(() -> registry.state(token).status() == status, millis);
    }

    List<Engine> engines() {
        return opened;
    }

    Engine track(Engine engine) {
        opened.add(engine);
        return engine;
    }

    @AfterEach
    void closeAllEngines() {
        opened.forEach(Engine::close); // close() je idempotentan
    }

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] filled(int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) 'x');
        return bytes;
    }

    /** Čeka uslov najviše {@code millis}; vraća da li je ispunjen. */
    static boolean await(BooleanSupplier condition, long millis) throws InterruptedException {
        long deadline = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(2);
        }
        return condition.getAsBoolean();
    }

    static List<String> keys(List<Engine.KeyValue> entries) {
        return entries.stream().map(Engine.KeyValue::key).toList();
    }
}
