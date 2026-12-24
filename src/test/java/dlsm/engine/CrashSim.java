package dlsm.engine;

import java.io.IOException;
import java.nio.file.Path;

/** Simulirani pad procesa: {@link Error}, da produkcione {@code catch (IOException | RuntimeException)} grane ne reaguju. */
final class SimulatedCrash extends Error {
    private static final long serialVersionUID = 1L;

    SimulatedCrash(String message) {
        super(message);
    }
}

/**
 * Zamenjivi crasher za testove: u trenutku CRASH hook-a pravi snimak diska (kopija direktorijuma podataka, stanje
 * ako bi proces stao TAČNO tu) i prekida operaciju {@link SimulatedCrash}-om. Posle toga se otvara nov Engine nad snimkom.
 */
final class CrashSim implements FailpointRegistry.Crasher {
    private final Path live;
    private final Path image;
    volatile String crashedAt;

    CrashSim(Path live, Path image) {
        this.live = live;
        this.image = image;
    }

    Path image() {
        return image;
    }

    @Override
    public void crash(String failpointName, String token) {
        try {
            FaultIo.copyTree(live, image);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        crashedAt = failpointName;
        throw new SimulatedCrash("simulated crash at " + failpointName);
    }
}
