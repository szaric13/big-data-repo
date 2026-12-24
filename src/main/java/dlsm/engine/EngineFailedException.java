package dlsm.engine;

/**
 * Engine je u stanju FAILED (odeljak 9.3): neizvestan WAL završetak ili iscrpljen opseg rednih brojeva.
 * Mutacija koja dobije ovaj izuzetak nije potvrđena. Podtip {@link IllegalStateException}.
 */
public class EngineFailedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    public EngineFailedException(String message) {
        super(message);
    }

    public EngineFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
