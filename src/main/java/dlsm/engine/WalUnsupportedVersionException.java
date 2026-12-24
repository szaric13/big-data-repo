package dlsm.engine;

/** Zaglavlje WAL segmenta je celo (magic i CRC važe), ali verzija formata nije podržana. Ponaša se kao oštećenje (FORMAT). */
public final class WalUnsupportedVersionException extends WalCorruptionException {
    private static final long serialVersionUID = 1L;

    public WalUnsupportedVersionException(String message) {
        super(message, CorruptionCategory.FORMAT);
    }
}
