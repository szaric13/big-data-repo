package dlsm.engine;

/**
 * {@code PAUSE} je dostigao {@code pauseTimeoutMs} bez {@code release}: operacija nastavlja sa ovom determinističkom
 * greškom (nikad ne blokira zauvek). Šifra greške je {@link #CODE}.
 */
public final class FailpointTimeoutException extends FailpointException {
    private static final long serialVersionUID = 1L;

    public static final String CODE = "FAILPOINT_PAUSE_TIMEOUT";

    public FailpointTimeoutException(String failpointName, long timeoutMs) {
        super(CODE, failpointName, "failpoint " + failpointName + " was paused for " + timeoutMs
                + " ms and not released");
    }
}
