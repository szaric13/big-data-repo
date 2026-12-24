package dlsm.server;

import dlsm.engine.BackpressureTimeoutException;
import dlsm.engine.DeadlineExceededException;
import dlsm.engine.EngineErrorCode;
import dlsm.engine.EngineFailedException;

import java.util.concurrent.TimeoutException;

/**
 * Greška sa definisanim HTTP statusom i kodom iz omotača greške (Project_Info 18.7). Poruka je UVEK fiksan, bezbedan
 * tekst: nikad poruka izuzetka, koja može sadržati putanje domaćina ili ključeve.
 */
final class ApiError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final int status;
    private final String code;
    private final boolean retryable;

    ApiError(int status, String code, String message, boolean retryable) {
        super(message, null, false, false);   // bez stack trace-a: ništa od ovoga ne ide klijentu
        this.status = status;
        this.code = code;
        this.retryable = retryable;
    }

    int status() {
        return status;
    }

    String code() {
        return code;
    }

    boolean retryable() {
        return retryable;
    }

    // ---- kodovi iz tabele 18.7 (400 / 404 / 500 / 503 / 504) ----

    static ApiError invalid(String message) {
        return new ApiError(400, "INVALID_REQUEST", message, false);
    }

    static ApiError valueTooLarge(String message) {
        return new ApiError(400, "VALUE_TOO_LARGE", message, false);
    }

    static ApiError notFound(String message) {
        return new ApiError(404, "NOT_FOUND", message, false);
    }

    static ApiError notReady(NodeLifecycle lifecycle) {
        boolean retry = lifecycle == NodeLifecycle.STARTING || lifecycle == NodeLifecycle.RECOVERING;
        return new ApiError(503, "NODE_NOT_READY", "The node is not ready: lifecycle is " + lifecycle + ".", retry);
    }

    static ApiError deadline() {
        return new ApiError(504, "DEADLINE_EXCEEDED", "The request deadline expired; the outcome of a mutation may be unknown.", true);
    }

    /** Preslikava izuzetka engine-a ({@link EngineErrorCode#of}) u omotač; vidi DESIGN.md (mapa grešaka). */
    static ApiError of(Throwable t) {
        if (t instanceof ApiError a) {
            return a;
        }
        if (t instanceof TimeoutException || t instanceof DeadlineExceededException) {
            return deadline();
        }
        if (t instanceof BackpressureTimeoutException) {
            return new ApiError(503, "NODE_NOT_READY", "The node is overloaded: write backpressure did not clear in time.", true);
        }
        if (t instanceof EngineFailedException f) {
            // Zahtev čiji je upis POMOGAO da engine postane FAILED nosi uzrok (I/O greška); svaki kasniji nema uzrok.
            return f.getCause() != null
                    ? new ApiError(500, "STORAGE_IO", "A storage operation failed; the mutation was not confirmed.", false)
                    : new ApiError(503, "NODE_NOT_READY", "The node is not ready: the storage engine is FAILED.", false);
        }
        if (t instanceof NullPointerException) {
            return internal();   // EngineErrorCode bi ga prijavio kao 400, ali je server već validirao: to je greška u kodu
        }
        EngineErrorCode code = EngineErrorCode.of(t);
        return switch (code) {
            case INVALID_REQUEST -> invalid("The request is invalid.");
            case STORAGE_IO -> new ApiError(500, "STORAGE_IO", "A storage operation failed.", false);
            case NODE_NOT_READY -> new ApiError(503, "NODE_NOT_READY", "The node is not ready.", true);
            case DEADLINE_EXCEEDED -> deadline();
            case MAINTENANCE_CONFLICT -> new ApiError(409, "MAINTENANCE_CONFLICT", "A conflicting maintenance operation is running.", true);
            case INTERNAL_ERROR -> internal();
        };
    }

    static ApiError internal() {
        return new ApiError(500, "INTERNAL_ERROR", "An internal error occurred.", false);
    }
}
