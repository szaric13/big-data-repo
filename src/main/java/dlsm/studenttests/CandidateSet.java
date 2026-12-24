package dlsm.studenttests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Skup kandidata referentnog modela za testove pada (CP1 28.3): najviše DVA kompletna stanja. Ne poziva nijednu klasu
 * engine-a. Pravila: uspeh primenjuje mutaciju u SVAKOM kandidatu; izričito odbijanje ne menja ništa; neizvestan ishod
 * (timeout, gubitak veze, bez odgovora) zadržava oba kandidata (bez mutacije i sa kompletnom mutacijom, nikad delimičnu
 * vrednost); dokaz da je WAL force završen zadržava samo kandidat sa mutacijom. Posle oporavka tačna opažanja
 * ({@code GET}/{@code SCAN}) eliminišu nekonzistentne kandidate. Osnovni harness drži najviše jednu neizvesnu mutaciju;
 * druga bi dala četiri stanja i traži pravi proverivač linearizabilnosti, pa baca {@link IllegalStateException}.
 */
public final class CandidateSet {

    /** Jedna mutacija; {@code value == null} znači DELETE. */
    public record Mutation(String key, byte[] value) {
        public static Mutation put(String key, byte[] value) {
            return new Mutation(key, value.clone());
        }

        public static Mutation delete(String key) {
            return new Mutation(key, null);
        }

        public boolean isDelete() {
            return value == null;
        }

        void applyTo(ReferenceModel model) {
            if (value == null) {
                model.delete(key);
            } else {
                model.put(key, value);
            }
        }
    }

    public static final int MAX_CANDIDATES = 2;

    private List<ReferenceModel> candidates = new ArrayList<>(List.of(new ReferenceModel()));

    public int size() {
        return candidates.size();
    }

    /** {@code true} kada je ishod potpuno razrešen (jedan kandidat). */
    public boolean exact() {
        return candidates.size() == 1;
    }

    /** Jedini preostali kandidat; baca izuzetak ako je ishod još neizvestan. */
    public ReferenceModel only() {
        if (candidates.size() != 1) {
            throw new IllegalStateException("the outcome is still ambiguous: " + candidates.size() + " candidates");
        }
        return candidates.get(0);
    }

    /** Kopije svih kandidata (za pregled; izmena kopije ne utiče na skup). */
    public List<ReferenceModel> candidates() {
        List<ReferenceModel> copy = new ArrayList<>();
        for (ReferenceModel m : candidates) {
            copy.add(m.copy());
        }
        return copy;
    }

    /** Primena ishoda jedne mutacije; vidi pravila u opisu klase. */
    public void apply(Mutation mutation, ClientOutcome outcome, boolean walForceProven) {
        if (outcome == ClientOutcome.EXPLICIT_FAILURE && walForceProven) {
            throw new IllegalArgumentException("an explicit failure cannot coexist with a proven WAL force");
        }
        if (outcome == ClientOutcome.EXPLICIT_FAILURE) {
            return;
        }
        if (outcome == ClientOutcome.SUCCESS || walForceProven) {
            for (ReferenceModel m : candidates) {
                mutation.applyTo(m);
            }
            return;
        }
        List<ReferenceModel> next = new ArrayList<>();
        for (ReferenceModel without : candidates) {
            addDistinct(next, without);
            ReferenceModel with = without.copy();
            mutation.applyTo(with);
            addDistinct(next, with);
        }
        if (next.size() > MAX_CANDIDATES) {
            throw new IllegalStateException("a second uncertain mutation would need " + next.size()
                    + " candidate states; resolve the first one with GET/SCAN or use a linearizability checker");
        }
        candidates = next;
    }

    private static void addDistinct(List<ReferenceModel> list, ReferenceModel m) {
        for (ReferenceModel existing : list) {
            if (existing.sameState(m)) {
                return;
            }
        }
        list.add(m);
    }

    /** Zadržava samo kandidate koje opažanje dozvoljava; ako nijedan ne preostane, to je neuspeh oracle-a. */
    public void retain(String what, Predicate<ReferenceModel> consistent) {
        List<ReferenceModel> kept = new ArrayList<>();
        for (ReferenceModel m : candidates) {
            if (consistent.test(m)) {
                kept.add(m);
            }
        }
        if (kept.isEmpty()) {
            throw new ScenarioFailure("the observation (" + what + ") is consistent with none of the " + candidates.size()
                    + " allowed candidate state(s): " + describe());
        }
        candidates = kept;
    }

    /** Opaženi {@code GET}: {@code null} znači odsutan ključ (NOT_FOUND), prazan niz je prisutna vrednost. */
    public void observeGet(String key, byte[] observed) {
        retain("GET " + key, m -> {
            byte[] expected = m.get(key);
            return expected == null ? observed == null : observed != null && java.util.Arrays.equals(expected, observed);
        });
    }

    public void observeScan(String start, String end, int limit, List<ReferenceModel.Entry> observed) {
        retain("SCAN [" + start + "," + end + ") limit " + limit, m -> {
            List<ReferenceModel.Entry> expected = m.scan(start, end, limit);
            if (expected.size() != observed.size()) {
                return false;
            }
            for (int i = 0; i < expected.size(); i++) {
                if (!expected.get(i).key().equals(observed.get(i).key())
                        || !java.util.Arrays.equals(expected.get(i).value(), observed.get(i).value())) {
                    return false;
                }
            }
            return true;
        });
    }

    /** Sažetak za izveštaj o neuspehu: po kandidatu ključ → dužina i SHA-256 (vrednosti korisnika se ne ispisuju). */
    public List<Map<String, Object>> describe() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ReferenceModel m : candidates) {
            out.add(m.describe());
        }
        return out;
    }

    Map<String, Object> describeForTrace() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("candidateCount", (long) candidates.size());
        m.put("candidates", new ArrayList<Object>(describe()));
        return m;
    }
}
