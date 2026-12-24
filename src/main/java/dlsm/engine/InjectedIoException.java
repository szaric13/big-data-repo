package dlsm.engine;

import java.io.IOException;

/**
 * Ubrizgan I/O otkaz ({@link FailpointAction#IO_ERROR}). Običan {@link IOException}: produkcioni kod ga ne razlikuje
 * od stvarnog otkaza istog poziva skladišta i obrađuje ga ISTOM granom greške (odeljak 26.4).
 */
public final class InjectedIoException extends IOException {
    private static final long serialVersionUID = 1L;

    private final String errorCode;
    private final String failpointName;

    public InjectedIoException(String errorCode, String failpointName) {
        super("injected I/O error " + errorCode + " at failpoint " + failpointName);
        this.errorCode = errorCode;
        this.failpointName = failpointName;
    }

    public String errorCode() {
        return errorCode;
    }

    public String failpointName() {
        return failpointName;
    }
}
