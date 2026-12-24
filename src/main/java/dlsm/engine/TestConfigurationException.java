package dlsm.engine;

/**
 * Neispravna testna konfiguracija (npr. {@code DLSM_TEST_BOOTSTRAP_FAILPOINTS_B64}) ili njena upotreba van testnog
 * režima. Podizanje se prekida pre ikakve izmene fajlova baze.
 */
public final class TestConfigurationException extends IllegalStateException {

    public TestConfigurationException(String message) {
        super(message);
    }

    public TestConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}
