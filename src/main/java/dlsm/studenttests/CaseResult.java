package dlsm.studenttests;

import java.util.List;

/**
 * Rezultat jednog scenarija; neuspešne stavke nose fazu, sažetu dijagnostiku, putanju traga, poslednji uspešni oracle i
 * komandu za ponavljanje.
 */
record CaseResult(String id, String status, String seedText, long durationMs, String mode, List<String> artifactPaths,
                  String failurePhase, String diagnostic, String tracePath, String lastSuccessfulOracle, String replay) {
}
