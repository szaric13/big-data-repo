package dlsm.engine;

/**
 * Rok KONKRETNOG zahteva ({@link RequestContext}) je istekao dok je pisac čekao backpressure (odeljak 9.1, korak 3).
 * Mutacija nije primljena, redni broj nije potrošen, WAL nije dodirnut, engine nije FAILED. HTTP sloj ovo mapira na 504.
 *
 * <p>Podtip {@link BackpressureTimeoutException}: pozivalac koji hvata stariji tip i dalje hvata i ovaj. Ako je
 * ranije od roka zahteva istekao konfigurisani {@code backpressureTimeout}, baca se osnovni tip, ne ovaj.
 */
public final class DeadlineExceededException extends BackpressureTimeoutException {
    private static final long serialVersionUID = 1L;

    public DeadlineExceededException(String message) {
        super(message);
    }
}
