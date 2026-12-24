package dlsm.engine;

import java.io.IOException;

/**
 * Direktorijum podataka nije ispravno stanje za pokretanje (odeljak 14): brava, identitet čvora,
 * nepotpuna ili nepoznata inicijalizacija, nepodržan manifest.
 */
public class DataDirectoryException extends IOException {
    private static final long serialVersionUID = 1L;

    public DataDirectoryException(String message) {
        super(message);
    }

    public DataDirectoryException(String message, Throwable cause) {
        super(message, cause);
    }
}
