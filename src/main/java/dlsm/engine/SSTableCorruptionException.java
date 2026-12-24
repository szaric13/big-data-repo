package dlsm.engine;

/**
 * Oštećen SSTable (strukturno ili kontrolna suma). Nosi {@link #category()}, {@link #file()} i {@link #offset()}
 * ({@code -1} kad pomeraj nije poznat); poruka počinje sa {@code ime} ili {@code ime@pomeraj}.
 */
public class SSTableCorruptionException extends RuntimeException implements CorruptionInfo {
    private static final long serialVersionUID = 1L;

    private final CorruptionCategory category;
    private final String file;
    private final long offset;

    public SSTableCorruptionException(String message, CorruptionCategory category) {
        super(message);
        CorruptionInfo.Where w = CorruptionInfo.Where.parse(message, -1);
        this.category = category;
        this.file = w.file;
        this.offset = w.offset;
    }

    @Override
    public CorruptionCategory category() {
        return category;
    }

    @Override
    public String file() {
        return file;
    }

    @Override
    public long offset() {
        return offset;
    }
}
