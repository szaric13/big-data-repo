package dlsm.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** HealthProbe: izlazni kod 0 samo ako je /health/ready 200 (Docker HEALTHCHECK i dbctl, slika nema curl). */
class HealthProbeTest {

    @TempDir
    Path dir;

    @Test
    void zeroWhenReadyOneWhenUnreachableTwoWhenThePortIsInvalid() throws Exception {
        try (NodeHost host = new NodeHost(new NodeConfig("standalone", dir, false, 0, 0, 1 << 20, 4), name -> null)) {
            host.start();
            assertEquals(NodeLifecycle.READY, host.awaitSettled(20_000));
            assertEquals(0, HealthProbe.probe(String.valueOf(host.adminPort())));
            // javni port odgovara na /health/ready sa 404, ne sme važiti kao spreman
            assertEquals(1, HealthProbe.probe(String.valueOf(host.publicPort())));
        }
        int closed;
        try (ServerSocket s = new ServerSocket(0)) {
            closed = s.getLocalPort();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        assertEquals(1, HealthProbe.probe(String.valueOf(closed)));
        for (String bad : new String[] {"0", "65536", "abc", "", "-1"}) {
            assertEquals(2, HealthProbe.probe(bad), "'" + bad + "'");
        }
    }

    @Test
    void notReadyWhileRecoveryFailedIsOne() throws Exception {
        // identitet na volumenu drugog čvora: čvor ostaje živ u FAILED i /health/ready je 503
        NodeConfig a = new NodeConfig("node-a", dir, false, 0, 0, 1 << 20, 4);
        try (NodeHost h = new NodeHost(a, name -> null)) {
            h.start();
            assertEquals(NodeLifecycle.READY, h.awaitSettled(20_000));
        }
        NodeConfig b = new NodeConfig("node-b", dir, false, 0, 0, 1 << 20, 4);
        try (NodeHost h = new NodeHost(b, name -> null)) {
            h.start();
            assertEquals(NodeLifecycle.FAILED, h.awaitSettled(20_000));
            assertEquals(1, HealthProbe.probe(String.valueOf(h.adminPort())));
        }
    }
}
