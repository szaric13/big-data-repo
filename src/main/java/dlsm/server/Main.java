package dlsm.server;

/**
 * Ulazna tačka procesa baze. Konfiguracija iz okruženja ({@link NodeConfig}); SIGTERM pokreće uredno gašenje i
 * izlazni kod 0. Trajnost se NE oslanja na uredno gašenje (CP1 odeljak 3): SIGKILL je podržan način prekida.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("sun.net.httpserver.nodelay", "true");
        NodeConfig config;
        try {
            config = NodeConfig.fromEnv(System::getenv);
        } catch (IllegalArgumentException e) {
            System.err.println("dlsm: " + e.getMessage());
            System.exit(2);
            return;
        }
        NodeHost host = new NodeHost(config, System::getenv);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            host.stop();
            Runtime.getRuntime().halt(0);   // SIGTERM: izlazni kod 0 (JVM bi inače izašao sa 143)
        }, "dlsm-shutdown"));
        try {
            host.start();
        } catch (java.io.IOException e) {
            System.err.println("dlsm: cannot bind the HTTP ports: " + e.getMessage());
            System.exit(1);
            return;
        }
        host.awaitStopped();
    }
}
