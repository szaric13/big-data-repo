package dlsm.engine;

import java.io.IOException;
import java.io.UncheckedIOException;

/**
 * Mapa grešaka engine-a za kasniji HTTP sloj (CP1 odeljak 23). Engine ne pravi HTTP odgovore; samo imenuje kod i
 * status koji sloj iznad treba da vrati.
 *
 * <pre>
 * INVALID_REQUEST      400  neispravan zahtev (nevažeći argument)
 * MAINTENANCE_CONFLICT 409  rezervisano za sloj iznad: zahtev održavanja koji ne sme da čeka drugi posao. Engine
 *                           ga sam ne baca: pozivi održavanja se serijalizuju i čekaju red.
 * STORAGE_IO           500  neuspeh čuvanja (FlushFailed/CompactionFailed sa I/O uzrokom, IOException)
 * INTERNAL_ERROR       500  neočekivana greška
 * NODE_NOT_READY       503  oporavak je u toku, ili je engine FAILED/zatvoren, ili je istekao backpressure
 * DEADLINE_EXCEEDED    504  istekao je rok zahteva (posao je možda ipak završio: proveriti status)
 * </pre>
 */
public enum EngineErrorCode {
    INVALID_REQUEST(400),
    MAINTENANCE_CONFLICT(409),
    STORAGE_IO(500),
    INTERNAL_ERROR(500),
    NODE_NOT_READY(503),
    DEADLINE_EXCEEDED(504);

    private final int httpStatus;

    EngineErrorCode(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }

    /** Kod za izuzetak koji je engine bacio pozivaocu. */
    public static EngineErrorCode of(Throwable t) {
        if (t instanceof DeadlineExceededException) {
            return DEADLINE_EXCEEDED;
        }
        if (t instanceof BackpressureTimeoutException || t instanceof EngineFailedException
                || t instanceof IllegalStateException) {
            return NODE_NOT_READY;
        }
        if (t instanceof IllegalArgumentException || t instanceof NullPointerException) {
            return INVALID_REQUEST;
        }
        if (t instanceof FlushFailedException || t instanceof CompactionFailedException
                || t instanceof RotationFailedException || t instanceof IOException
                || t instanceof UncheckedIOException || t instanceof WalCorruptionException
                || t instanceof SSTableCorruptionException || t instanceof ManifestException) {
            return STORAGE_IO;
        }
        return INTERNAL_ERROR;
    }
}
