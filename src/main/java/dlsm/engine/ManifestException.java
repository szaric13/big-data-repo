package dlsm.engine;

/**
 * Manifest nije važeći ili se ne slaže sa SSTable fajlovima. Nosi {@link #category()} ({@code MANIFEST_INVALID} ili
 * {@code MANIFEST_REFERENCE}), {@link #file()} i {@link #offset()} ({@code -1}).
 */
public class ManifestException extends DataDirectoryException implements CorruptionInfo {
    private static final long serialVersionUID = 1L;

    private final CorruptionCategory category;
    private final String location;

    public ManifestException(String message, CorruptionCategory category) {
        this(message, category, (String) null);
    }

    /** @param location tačno mesto u manifestu (npr. {@code generation} ili {@code sstables[2].minKey}), ili {@code null} */
    public ManifestException(String message, CorruptionCategory category, String location) {
        super(message);
        this.category = category;
        this.location = location;
    }

    public ManifestException(String message, Throwable cause, CorruptionCategory category) {
        super(message, cause);
        this.category = category;
        this.location = null;
    }

    /** Polje ili stavka manifesta na koje se greška odnosi, ili {@code null} kada nije vezana za jedno polje. */
    public String location() {
        return location;
    }

    @Override
    public CorruptionCategory category() {
        return category;
    }

    @Override
    public String file() {
        return "MANIFEST.json";
    }

    @Override
    public long offset() {
        return -1;
    }
}
