package dlsm.studenttests;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Registrovan scenario: stabilan ID, naslov, podržani načini izvršavanja (po prioritetu) i telo.
 */
public record ScenarioDef(String id, String title, List<ExecutionMode> modes, Scenario body, long budgetMs) {

    private static final Pattern ID = Pattern.compile("CP1-(API|WAL|FLS|SST|CMP|MDL)-[0-9]{3}");

    /** Podrazumevani rok po scenariju (Runner.CASE_TIMEOUT_MS). */
    public ScenarioDef(String id, String title, List<ExecutionMode> modes, Scenario body) {
        this(id, title, modes, body, 0);
    }

    public ScenarioDef {
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("invalid scenario id: " + id);
        }
        if (modes.isEmpty()) {
            throw new IllegalArgumentException(id + " needs at least one execution mode");
        }
        if (budgetMs < 0) {
            throw new IllegalArgumentException("negative budget");
        }
        modes = List.copyOf(modes);
    }
}
