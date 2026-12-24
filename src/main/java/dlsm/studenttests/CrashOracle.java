package dlsm.studenttests;

/**
 * Oracle za kraj procesa izazvan CRASH akcijom failpoint-a (CP1 26.1, 26.4: "CRASH odmah završava proces bez urednog
 * čišćenja"). Specifikacija NE propisuje izlazni kod, pa ga oracle samo ZABELEŽAVA. Proverava tri stvari koje se mogu
 * opaziti: (1) proces je stao SAM (ne zato što ga je izvršavač ubio), (2) u dnevniku procesa nema poruke o urednom
 * gašenju ({@code node.stopped}), (3) klijent koji je poslao zahtev nije dobio nikakav odgovor. Čista funkcija nad
 * opažanjima: nema mreže ni procesa, pa je samoprovera hrani fabrikovanim pogrešnim opažanjima.
 */
final class CrashOracle {

    /** Dnevnik čvora je strukturiran (DESIGN.md 11); poruka o urednom gašenju je događaj {@code node.stopped}. */
    static final String ORDERLY_SHUTDOWN_EVENT = "node.stopped";

    private CrashOracle() {
    }

    /**
     * @param stoppedOnItsOwn  proces je prestao da radi a da ga izvršavač nije ubio
     * @param exitCode         izlazni kod (samo se beleži; {@code null} ako proces još radi)
     * @param logText          ceo dnevnik procesa (stdout/stderr)
     * @param clientGotResponse da li je klijent dobio ikakav HTTP odgovor na zahtev koji je trebalo da obori proces
     */
    record Observation(boolean stoppedOnItsOwn, Integer exitCode, String logText, boolean clientGotResponse) {
    }

    /** @return izlazni kod, samo radi beleženja */
    static int verify(Observation o) {
        if (o.exitCode() == null) {
            throw new ScenarioFailure("the process is still running: a CRASH failpoint must stop it");
        }
        if (!o.stoppedOnItsOwn()) {
            throw new ScenarioFailure("the process did not stop on its own (the harness ended it with SIGKILL, exit code "
                    + o.exitCode() + "): this is not an observed CRASH");
        }
        if (o.logText() != null && (o.logText().contains("\"" + ORDERLY_SHUTDOWN_EVENT + "\"")
                || o.logText().contains(ORDERLY_SHUTDOWN_EVENT))) {
            throw new ScenarioFailure("the process shut down in an orderly way (log has " + ORDERLY_SHUTDOWN_EVENT
                    + ", exit code " + o.exitCode() + "): a CRASH failpoint must end it without cleanup");
        }
        if (o.clientGotResponse()) {
            throw new ScenarioFailure("the client received a response although the process was to crash before answering");
        }
        return o.exitCode();
    }
}
