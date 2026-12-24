package dlsm.engine;

/**
 * Rok zahteva je istekao dok je pisac čekao backpressure (odeljak 9.1, korak 3): rotacija je potrebna,
 * a nepromenljiva MemTable još postoji. Mutacija nije primljena, redni broj nije potrošen, WAL nije dodirnut.
 */
public class BackpressureTimeoutException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public BackpressureTimeoutException(String message) {
        super(message);
    }
}
