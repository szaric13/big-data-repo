package dlsm.studenttests;

/** Neuspeh oracle-a scenarija. Poruka je sažeta dijagnostika; faza dolazi iz konteksta osim ako je ovde zadata. */
public class ScenarioFailure extends RuntimeException {

    public static final String NOT_IMPLEMENTED_PHASE = "NOT_IMPLEMENTED";

    private final String phase;

    public ScenarioFailure(String message) {
        this(null, message);
    }

    public ScenarioFailure(String phase, String message) {
        super(message);
        this.phase = phase;
    }

    public ScenarioFailure(String message, Throwable cause) {
        super(message, cause);
        this.phase = null;
    }

    /** Faza koju je neuspeh sam zadao, ili {@code null} (tada važi poslednja faza iz konteksta). */
    public String phase() {
        return phase;
    }

    /** Scenario je registrovan ali nije implementisan: uvek FAILED, nikad SKIPPED i nikad lažni PASSED. */
    public static ScenarioFailure notImplemented(String id) {
        return new ScenarioFailure(NOT_IMPLEMENTED_PHASE, id + " is registered but not implemented yet");
    }
}
