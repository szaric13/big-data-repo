package dlsm.engine;

/**
 * Greška koju failpoint vraća umesto operacije koja nije I/O ({@link FailpointAction#RETURN_ERROR}) ili kada
 * pauza istekne ({@link FailpointTimeoutException}). Nosi {@code errorCode} pravila.
 */
public class FailpointException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String errorCode;
    private final String failpointName;

    public FailpointException(String errorCode, String failpointName, String message) {
        super(message);
        this.errorCode = errorCode;
        this.failpointName = failpointName;
    }

    public String errorCode() {
        return errorCode;
    }

    public String failpointName() {
        return failpointName;
    }
}
