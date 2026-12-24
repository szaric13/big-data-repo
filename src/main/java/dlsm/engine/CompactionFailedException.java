package dlsm.engine;

/**
 * Compaction nije uspeo PRE objavljivanja manifesta (ili je revalidacija ulaza propala): stari skup tabela je i dalje
 * merodavan, privremeni i neobjavljeni izlaz je uklonjen, engine NIJE u FAILED (odeljak 20.5).
 */
public final class CompactionFailedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public CompactionFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
