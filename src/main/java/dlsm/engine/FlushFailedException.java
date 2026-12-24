package dlsm.engine;

/**
 * Flush nije uspeo PRE objavljivanja manifesta: stari manifest i WAL i dalje su merodavni, nepromenljiva
 * MemTable je ostala, a privremeni i neobjavljeni izlaz je uklonjen (odeljak 19.3). Engine NIJE u FAILED.
 */
public final class FlushFailedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public FlushFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
