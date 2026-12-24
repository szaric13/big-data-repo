package dlsm.studenttests;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dlsm.studenttests.ScenarioSupport.*;

/**
 * Sekvencijalni klijent sa nezavisnim referentnim modelom (CP1 28.3). Model se menja TEK posle uspešnog odgovora; svaka
 * mutacija ima sopstveni ID zahteva ({@link ScenarioContext#nextRequestId()}) i posle nje se čita dodeljeni redni broj
 * iz zajedničkog statusa ({@code lastAcceptedSequence}), pa scenario može da proveri strogo rastuće redne brojeve bez
 * oslanjanja na produkcioni kod. Svaki GET i SCAN se odmah proverava prema modelu.
 */
final class ModelClient {

    private final ScenarioContext ctx;
    private final KvClient kv;
    private final ReferenceModel model;
    private final List<Long> sequences = new ArrayList<>();

    ModelClient(ScenarioContext ctx, KvClient kv, ReferenceModel model) {
        this.ctx = ctx;
        this.kv = kv;
        this.model = model;
    }

    ModelClient(ScenarioContext ctx, KvClient kv) {
        this(ctx, kv, new ReferenceModel());
    }

    ReferenceModel model() {
        return model;
    }

    KvClient kv() {
        return kv;
    }

    /** Redni brojevi mutacija ovog klijenta, redom potvrđivanja. */
    List<Long> sequences() {
        return List.copyOf(sequences);
    }

    long lastSequence() {
        return sequences.get(sequences.size() - 1);
    }

    long put(String key, byte[] value) throws IOException, InterruptedException {
        String rid = ctx.nextRequestId();
        expectOk(kv.put(key, value, rid), rid, "PUT " + key);
        model.put(key, value);
        return recordSequence("PUT " + key);
    }

    long delete(String key) throws IOException, InterruptedException {
        String rid = ctx.nextRequestId();
        expectOk(kv.delete(key, rid), rid, "DELETE " + key);
        model.delete(key);
        return recordSequence("DELETE " + key);
    }

    private long recordSequence(String what) throws IOException, InterruptedException {
        Object last = partition0(kv.nodeStatus()).get("lastAcceptedSequence");
        long seq = num(last, "lastAcceptedSequence");
        if (!sequences.isEmpty() && seq <= sequences.get(sequences.size() - 1)) {
            throw new ScenarioFailure(what + " got sequence " + seq + " which is not above the previous mutation's "
                    + sequences.get(sequences.size() - 1));
        }
        sequences.add(seq);
        return seq;
    }

    /** GET prema modelu: tačni bajtovi, odnosno {@code 404 NOT_FOUND} za odsutan ključ. */
    void expectGet(String key, String what) throws IOException, InterruptedException {
        String rid = ctx.nextRequestId();
        KvClient.Response r = kv.get(key, rid);
        byte[] expected = model.get(key);
        if (expected == null) {
            expectNotFound(r, rid, what + " GET " + key);
        } else {
            expectValue(r, rid, expected, what + " GET " + key);
        }
    }

    void expectScan(String start, String end, int limit, String what) throws IOException, InterruptedException {
        String rid = ctx.nextRequestId();
        KvClient.Response r = kv.scan(start, end, limit, rid);
        checkScan(r, rid, model.scan(start, end, limit), what + " SCAN [" + start + "," + end + ") limit " + limit);
    }

    Map<String, Object> storageStatus() throws IOException, InterruptedException {
        return kv.storageStatus();
    }
}
