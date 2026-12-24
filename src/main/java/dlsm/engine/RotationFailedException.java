package dlsm.engine;

/**
 * Stvaranje novog WAL segmenta pri rotaciji nije uspelo (odeljak 10.1, korak 1). Stari par (MemTable + WAL)
 * ostaje trenutna generacija, engine nije FAILED, mutacija koja je pokrenula rotaciju nije primljena.
 */
public class RotationFailedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public RotationFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
