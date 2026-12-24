package dlsm.engine;

import java.io.IOException;

/**
 * Oštećen WAL (invarijanta I7): neslaganje koje NIJE obično skraćen kraj poslednjeg segmenta. Nosi strukturirane podatke:
 * {@link #category()}, {@link #file()} i {@link #offset()}; poruka počinje sa {@code ime} ili {@code ime@pomeraj}.
 */
public class WalCorruptionException extends IOException implements CorruptionInfo {
    private static final long serialVersionUID = 1L;

    private final CorruptionCategory category;
    private final String file;
    private final long offset;

    /** Fajl i pomeraj se čitaju iz prefiksa poruke; bez pomeraja u prefiksu to je zaglavlje segmenta (0). */
    public WalCorruptionException(String message, CorruptionCategory category) {
        super(message);
        CorruptionInfo.Where w = CorruptionInfo.Where.parse(message, 0);
        this.category = category;
        this.file = w.file;
        this.offset = w.offset;
    }

    public WalCorruptionException(String message, CorruptionCategory category, String file, long offset) {
        super(message);
        this.category = category;
        this.file = file;
        this.offset = offset;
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
