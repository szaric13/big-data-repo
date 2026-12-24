package dlsm.engine;

import java.util.EnumSet;
import java.util.Set;

/**
 * Mašina stanja tokom rada (odeljak 22). Dozvoljeni prelazi su isti kao na dijagramu:
 *
 * <pre>
 *   RECOVERING  -> SERVING | FAILED
 *   SERVING     -> BACKPRESSURED | FAILED
 *   BACKPRESSURED -> SERVING | FAILED
 *   FAILED      -> (ništa: završno stanje, potreban restart procesa)
 * </pre>
 *
 * {@code SERVING} i {@code BACKPRESSURED} su interni režimi ispod zajedničke vrednosti životnog ciklusa
 * {@link Lifecycle#READY}; {@code RECOVERING} i {@code FAILED} se preslikavaju na istoimene vrednosti.
 */
public enum EngineState {
    RECOVERING, SERVING, BACKPRESSURED, FAILED;

    /** Zajedničke vrednosti životnog ciklusa koje izlaže provera spremnosti. */
    public enum Lifecycle { RECOVERING, READY, FAILED }

    private static final Set<EngineState> FROM_RECOVERING = EnumSet.of(SERVING, FAILED);
    private static final Set<EngineState> FROM_SERVING = EnumSet.of(BACKPRESSURED, FAILED);
    private static final Set<EngineState> FROM_BACKPRESSURED = EnumSet.of(SERVING, FAILED);

    /** Da li je prelaz {@code this -> next} na dijagramu iz odeljka 22. */
    public boolean canTransitionTo(EngineState next) {
        return switch (this) {
            case RECOVERING -> FROM_RECOVERING.contains(next);
            case SERVING -> FROM_SERVING.contains(next);
            case BACKPRESSURED -> FROM_BACKPRESSURED.contains(next);
            case FAILED -> false;
        };
    }

    public Lifecycle lifecycle() {
        return switch (this) {
            case RECOVERING -> Lifecycle.RECOVERING;
            case SERVING, BACKPRESSURED -> Lifecycle.READY;
            case FAILED -> Lifecycle.FAILED;
        };
    }
}
