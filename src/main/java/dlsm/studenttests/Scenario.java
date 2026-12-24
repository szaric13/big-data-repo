package dlsm.studenttests;

/** Telo jednog scenarija. Neuspeh = {@link ScenarioFailure} (ili bilo koji izuzetak); uspeh = uredan povratak. */
@FunctionalInterface
public interface Scenario {
    void run(ScenarioContext ctx) throws Exception;
}
