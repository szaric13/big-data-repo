package dlsm.server;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URI;

/**
 * Sitna ulazna tačka za Docker HEALTHCHECK i za {@code ./dbctl} (slika nema curl). Izlazni kod 0 samo ako
 * {@code GET http://127.0.0.1:<ADMIN_PORT>/health/ready} vrati 200; 1 = nije spreman ili nedostupan; 2 = nevažeća
 * konfiguracija porta. Port je prvi argument, inače {@code ADMIN_PORT}, inače 8082. Ne čita ni ne menja podatke.
 */
public final class HealthProbe {

    private static final int CONNECT_TIMEOUT_MS = 1500;
    private static final int READ_TIMEOUT_MS = 2000;

    private HealthProbe() {
    }

    /** @return izlazni kod procesa (vidi klasu) */
    public static int probe(String portText) {
        int port;
        if (portText == null) {
            port = NodeConfig.DEFAULT_ADMIN_PORT;
        } else if (portText.matches("[0-9]{1,5}") && Integer.parseInt(portText) >= 1 && Integer.parseInt(portText) <= 65535) {
            port = Integer.parseInt(portText);
        } else {
            System.err.println("health-probe: invalid port '" + portText + "'");
            return 2;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) URI.create("http://127.0.0.1:" + port + "/health/ready").toURL().openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT_MS);
            c.setReadTimeout(READ_TIMEOUT_MS);
            c.setRequestMethod("GET");
            return c.getResponseCode() == 200 ? 0 : 1;
        } catch (IOException e) {
            return 1;
        } finally {
            if (c != null) {
                c.disconnect();
            }
        }
    }

    public static void main(String[] args) {
        String port = args.length > 0 ? args[0] : System.getenv("ADMIN_PORT");
        System.exit(probe(port));
    }
}
