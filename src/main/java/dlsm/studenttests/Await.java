package dlsm.studenttests;

/**
 * "Eventually" (CP1 29, zajednička pravila): ograničeno periodično proveravanje dokumentovanog statusa. Nikad fiksno
 * čekanje kao dokaz i nikad beskonačna petlja: probe se poziva dok ne vrati rezultat ili dok rok ne istekne; pauza
 * između dva ispitivanja je samo interval ispitivanja, ne pretpostavka da je "dovoljno".
 */
final class Await {

    static final long POLL_INTERVAL_MS = 20;

    private Await() {
    }

    /** Jedno ispitivanje: ili gotov rezultat, ili opis onoga što je viđeno (ulazi u poruku o isteku roka). */
    record Polled<T>(T value, boolean done, String observation) {
        static <T> Polled<T> done(T value) {
            return new Polled<>(value, true, null);
        }

        static <T> Polled<T> pending(String observation) {
            return new Polled<>(null, false, observation);
        }
    }

    @FunctionalInterface
    interface Probe<T> {
        Polled<T> poll() throws Exception;
    }

    static <T> T until(String what, long budgetMs, Probe<T> probe) throws Exception {
        long deadline = System.nanoTime() + budgetMs * 1_000_000L;
        String last = "(no observation)";
        while (true) {
            Polled<T> p = probe.poll();
            if (p.done()) {
                return p.value();
            }
            last = p.observation();
            if (System.nanoTime() >= deadline) {
                throw new ScenarioFailure("timed out after " + budgetMs + " ms waiting for " + what + "; last observation: " + last);
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
    }
}
