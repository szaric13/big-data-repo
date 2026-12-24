package dlsm.engine;

/** Zaglavlje ili footer SSTable-a je celo (magic i CRC važe), ali verzija formata nije podržana. Ponaša se kao oštećenje (FORMAT). */
public final class SSTableUnsupportedVersionException extends SSTableCorruptionException {
    private static final long serialVersionUID = 1L;

    public SSTableUnsupportedVersionException(String message) {
        super(message, CorruptionCategory.FORMAT);
    }
}
