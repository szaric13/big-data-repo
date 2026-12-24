package dlsm.studenttests;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Dnevnik pozivanja i završetka operacija konkurentnog scenarija (CP1 28.1 deo 2): svaka operacija dobija logički tik
 * pri pozivanju (neposredno pre slanja) i pri završetku (neposredno posle odgovora). Tikovi određuju realno vremensko
 * prethodjenje ("X je završen pre nego što je Y pozvan"), nezavisno od redosleda kojim su odgovori stigli.
 */
final class OpLog {

    /** Nepromenljiv snimak jedne operacije; {@code completedTick == -1} dok nije završena. */
    record Op(String id, String role, String kind, String key, int valueLength, long invokedTick, long completedTick,
              ClientOutcome outcome) {
        boolean completed() {
            return completedTick >= 0;
        }
    }

    /** Mutabilni zapis u toku; vidi {@link #invoke}. */
    final class Handle {
        private final String id;
        private final String role;
        private final String kind;
        private final String key;
        private final int valueLength;
        private final long invoked;
        private volatile long completed = -1;
        private volatile ClientOutcome outcome;

        private Handle(String id, String role, String kind, String key, int valueLength, long invoked) {
            this.id = id;
            this.role = role;
            this.kind = kind;
            this.key = key;
            this.valueLength = valueLength;
            this.invoked = invoked;
        }

        void complete(ClientOutcome result) {
            outcome = result;
            completed = clock.incrementAndGet();
            trace.event("OP_COMPLETE", "id", id, "role", role, "tick", completed, "outcome", result == null ? null : result.name());
        }

        Op snapshot() {
            return new Op(id, role, kind, key, valueLength, invoked, completed, outcome);
        }
    }

    private final AtomicLong clock = new AtomicLong();
    private final Trace trace;
    private final List<Handle> handles = new ArrayList<>();

    OpLog(Trace trace) {
        this.trace = trace;
    }

    /** Logički sat; koristi se i za dokaze koji nisu operacije (npr. trenutak u kom je failpoint postao TRIGGERED). */
    long tick() {
        return clock.incrementAndGet();
    }

    Handle invoke(String role, String id, String kind, String key, int valueLength) {
        long t = tick();
        Handle h = new Handle(id, role, kind, key, valueLength, t);
        synchronized (this) {
            handles.add(h);
        }
        trace.event("OP_INVOKE", "id", id, "role", role, "kind", kind, "key", key, "tick", t);
        return h;
    }

    synchronized boolean invoked(String id) {
        return handles.stream().anyMatch(h -> h.id.equals(id));
    }

    synchronized List<Op> snapshot() {
        List<Op> out = new ArrayList<>();
        for (Handle h : handles) {
            out.add(h.snapshot());
        }
        return out;
    }
}
