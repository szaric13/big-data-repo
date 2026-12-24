package dlsm.studenttests;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Samoprovera CRASH oracle-a: izlazni kod se NE proverava (specifikacija ga ne propisuje), ali proces koji je uredno izašao
 * (kod 0 sa {@code node.stopped}), proces koji je ubio izvršavač, proces koji još radi i klijent koji je dobio odgovor moraju biti
 * odbijeni kao CRASH. Nema mreže ni procesa.
 */
class CrashOracleSelfCheckTest {

    private static final String CRASH_LOG = "{\"event\":\"engine.opened\"}\n{\"event\":\"failpoint.triggered\"}\n";
    private static final String ORDERLY_LOG = CRASH_LOG + "{\"event\":\"node.stopped\",\"lifecycle\":\"STOPPING\"}\n";

    private static void fails(String fragment, CrashOracle.Observation o) {
        ScenarioFailure f = assertThrows(ScenarioFailure.class, () -> CrashOracle.verify(o));
        assertTrue(f.getMessage().contains(fragment), f.getMessage());
    }

    @Test
    void anyExitCodeIsAcceptedAndOnlyRecordedWhenTheProcessStoppedByItselfWithoutAnOrderlyShutdownAndWithoutAnAnswer() {
        for (int code : new int[] {137, 1, 0, 134, 255}) {
            assertEquals(code, CrashOracle.verify(new CrashOracle.Observation(true, code, CRASH_LOG, false)));
        }
    }

    @Test
    void anOrderlyExitWithCodeZeroAndTheShutdownMessageIsRejected() {
        fails("orderly", new CrashOracle.Observation(true, 0, ORDERLY_LOG, false));
        fails("node.stopped", new CrashOracle.Observation(true, 143, ORDERLY_LOG, false));
    }

    @Test
    void aProcessKilledByTheHarnessIsRejectedWhateverItsExitCode() {
        fails("did not stop on its own", new CrashOracle.Observation(false, 137, CRASH_LOG, false));
    }

    @Test
    void aProcessThatIsStillRunningIsRejected() {
        fails("still running", new CrashOracle.Observation(false, null, CRASH_LOG, false));
    }

    @Test
    void aClientThatReceivedAnAnswerIsRejected() {
        fails("received a response", new CrashOracle.Observation(true, 137, CRASH_LOG, true));
    }
}
