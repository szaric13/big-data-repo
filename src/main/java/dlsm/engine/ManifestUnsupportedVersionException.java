package dlsm.engine;

/** {@code formatVersion} manifesta nije podržan. Kategorija ostaje {@code MANIFEST_INVALID}. */
public final class ManifestUnsupportedVersionException extends ManifestException {
    private static final long serialVersionUID = 1L;

    public ManifestUnsupportedVersionException(String message) {
        super(message, CorruptionCategory.MANIFEST_INVALID, "formatVersion");
    }
}
