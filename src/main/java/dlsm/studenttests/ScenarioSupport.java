package dlsm.studenttests;

import java.util.List;
import java.util.Map;

/** Zajedničke provere javnog API-ja i statusa za scenarije (poruke imenuju pravilo koje je prekršeno). */
final class ScenarioSupport {

    private ScenarioSupport() {
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> obj(Object o, String what) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        throw new ScenarioFailure(what + " is not a JSON object: " + o);
    }

    static List<?> list(Object o, String what) {
        if (o instanceof List<?> l) {
            return l;
        }
        throw new ScenarioFailure(what + " is not a JSON array: " + o);
    }

    static long num(Object o, String what) {
        if (o instanceof Long l) {
            return l;
        }
        throw new ScenarioFailure(what + " is not an integer: " + o);
    }

    /** Standalone: HTTP 200, {@code status=OK}, vraćen ID zahteva, {@code partitionId=0}, {@code epoch=0}, no-store. */
    static void expectOk(KvClient.Response r, String requestId, String what) {
        expectOk(r, requestId, what, true);
    }

    /** Kao {@link #expectOk(KvClient.Response, String, String)}; SCAN nosi {@code observedPartitions} umesto polja particije. */
    static void expectOk(KvClient.Response r, String requestId, String what, boolean partitionFields) {
        if (r.status() != 200) {
            throw new ScenarioFailure(what + ": expected HTTP 200 but got " + r.status() + (r.errorCode() != null ? " " + r.errorCode() : ""));
        }
        expectCommon(r, requestId, what, partitionFields);
        if (!"OK".equals(r.field("status"))) {
            throw new ScenarioFailure(what + ": status field is not OK: " + r.field("status"));
        }
    }

    /** Standalone omotač za {@code 404 NOT_FOUND}. */
    static void expectNotFound(KvClient.Response r, String requestId, String what) {
        if (r.status() != 404 || !"NOT_FOUND".equals(r.errorCode())) {
            throw new ScenarioFailure(what + ": expected 404 NOT_FOUND but got " + r.status() + " " + r.errorCode());
        }
        expectCommon(r, requestId, what, true);
        if (!"ERROR".equals(r.field("status"))) {
            throw new ScenarioFailure(what + ": error envelope status is not ERROR");
        }
    }

    private static void expectCommon(KvClient.Response r, String requestId, String what, boolean partitionFields) {
        if (r.json() == null) {
            throw new ScenarioFailure(what + ": response body is not a JSON object");
        }
        if (!requestId.equals(r.field("requestId"))) {
            throw new ScenarioFailure(what + ": requestId not echoed (sent " + requestId + ", got " + r.field("requestId") + ")");
        }
        if (partitionFields && (!Long.valueOf(0).equals(r.field("partitionId")) || !Long.valueOf(0).equals(r.field("epoch")))) {
            throw new ScenarioFailure(what + ": standalone must report partitionId=0 and epoch=0, got "
                    + r.field("partitionId") + "/" + r.field("epoch"));
        }
        String cc = r.header("Cache-Control");
        if (cc == null || !cc.contains("no-store")) {
            throw new ScenarioFailure(what + ": Cache-Control: no-store is missing");
        }
    }

    /** GET mora vratiti tačno ova dekodirana bajta (prazan niz je 200, ne 404). */
    static void expectValue(KvClient.Response r, String requestId, byte[] expected, String what) {
        expectOk(r, requestId, what);
        byte[] actual = r.valueBytes();
        if (!java.util.Arrays.equals(expected, actual)) {
            throw new ScenarioFailure(what + ": value bytes differ (expected length " + expected.length + " sha256 "
                    + KvClient.sha256(expected) + ", got length " + actual.length + " sha256 " + KvClient.sha256(actual) + ")");
        }
    }

    static Map<String, Object> stats(Map<String, Object> storageStatus) {
        return obj(storageStatus.get("stats"), "stats");
    }

    static long stat(Map<String, Object> storageStatus, String name) {
        return num(stats(storageStatus).get(name), "stats." + name);
    }

    static Map<String, Object> partition0(Map<String, Object> nodeStatus) {
        List<?> parts = list(nodeStatus.get("partitions"), "partitions");
        if (parts.size() != 1) {
            throw new ScenarioFailure("standalone must report exactly one synthetic partition, got " + parts.size());
        }
        return obj(parts.get(0), "partitions[0]");
    }

    /** Segment aktivnog WAL-a iz statusa skladišta (tačno jedan sa ulogom ACTIVE). */
    static long activeWalSegmentId(Map<String, Object> storageStatus) {
        long found = -1;
        int count = 0;
        for (Object o : list(storageStatus.get("walSegments"), "walSegments")) {
            Map<String, Object> seg = obj(o, "walSegments[]");
            if ("ACTIVE".equals(seg.get("role"))) {
                found = num(seg.get("segmentId"), "walSegments[].segmentId");
                count++;
            }
        }
        if (count != 1) {
            throw new ScenarioFailure("expected exactly one ACTIVE WAL segment, found " + count);
        }
        return found;
    }

    /** GET jednog ključa mora odgovarati modelu: tačni bajtovi, odnosno 404 NOT_FOUND za odsutan ključ. */
    static void verifyKey(ScenarioContext c, KvClient kv, ReferenceModel model, String key, int op, String what)
            throws java.io.IOException, InterruptedException {
        String rid = c.requestId(op);
        KvClient.Response r = kv.get(key, rid);
        byte[] expected = model.get(key);
        if (expected == null) {
            expectNotFound(r, rid, what + " GET " + key);
        } else {
            expectValue(r, rid, expected, what + " GET " + key);
        }
    }

    /** SCAN mora vratiti tačno uređenu listu iz modela, sa {@code count} i jednom opaženom veštačkom particijom (0,0). */
    static void verifyScan(ScenarioContext c, KvClient kv, ReferenceModel model, String start, String end, int limit,
                           int op, String what) throws java.io.IOException, InterruptedException {
        String rid = c.requestId(op);
        KvClient.Response r = kv.scan(start, end, limit, rid);
        checkScan(r, rid, model.scan(start, end, limit), what + " SCAN [" + start + "," + end + ") limit " + limit);
    }

    /**
     * Oracle jednog odgovora skeniranja (bez mreže, pa ga samoprovere mogu hraniti fabrikovanim opažanjima): HTTP 200 i
     * omotač, strogo rastući ključevi bez duplikata, tačno očekivane stavke (ključ i bajtovi), tačan {@code count} i
     * tačno jedna opažena particija (0,0).
     */
    static void checkScan(KvClient.Response r, String requestId, List<ReferenceModel.Entry> expected, String label) {
        expectOk(r, requestId, label, false);
        List<?> items = list(r.field("items"), "items");
        List<ReferenceModel.Entry> actual = decodeItems(items, label);
        for (int i = 1; i < actual.size(); i++) {
            int cmp = actual.get(i - 1).key().compareTo(actual.get(i).key());
            if (cmp == 0) {
                throw new ScenarioFailure(label + ": duplicate key " + actual.get(i).key() + " at items " + (i - 1) + " and " + i);
            }
            if (cmp > 0) {
                throw new ScenarioFailure(label + ": keys are not in strictly ascending order (" + actual.get(i - 1).key()
                        + " before " + actual.get(i).key() + ")");
            }
        }
        if (actual.size() != expected.size()) {
            throw new ScenarioFailure(label + ": expected " + expected.size() + " items " + keysOf(expected) + ", got "
                    + actual.size() + " " + keysOf(actual));
        }
        for (int i = 0; i < actual.size(); i++) {
            ReferenceModel.Entry e = expected.get(i);
            ReferenceModel.Entry a = actual.get(i);
            if (!e.key().equals(a.key())) {
                throw new ScenarioFailure(label + ": item " + i + " key expected " + e.key() + ", got " + a.key());
            }
            if (!java.util.Arrays.equals(e.value(), a.value())) {
                throw new ScenarioFailure(label + ": item " + i + " (" + e.key() + ") value bytes differ (expected length "
                        + e.value().length + " sha256 " + KvClient.sha256(e.value()) + ", got length " + a.value().length
                        + " sha256 " + KvClient.sha256(a.value()) + ")");
            }
        }
        if (!Long.valueOf(expected.size()).equals(r.field("count"))) {
            throw new ScenarioFailure(label + ": count field is " + r.field("count") + ", expected " + expected.size());
        }
        List<?> observed = list(r.field("observedPartitions"), "observedPartitions");
        if (observed.size() != 1 || !Long.valueOf(0).equals(obj(observed.get(0), "observedPartitions[0]").get("partitionId"))
                || !Long.valueOf(0).equals(obj(observed.get(0), "observedPartitions[0]").get("epoch"))) {
            throw new ScenarioFailure(label + ": standalone must report exactly one observed partition (0,0)");
        }
    }

    /** Dekodira stavke skeniranja (ključ, strogi Base64 vrednost); neispravna stavka je neuspeh. */
    static List<ReferenceModel.Entry> decodeItems(List<?> items, String label) {
        List<ReferenceModel.Entry> out = new java.util.ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            Map<String, Object> it = obj(items.get(i), "items[" + i + "]");
            if (!(it.get("key") instanceof String key)) {
                throw new ScenarioFailure(label + ": item " + i + " has no string key");
            }
            byte[] value;
            try {
                value = java.util.Base64.getDecoder().decode((String) it.get("value"));
            } catch (RuntimeException bad) {
                throw new ScenarioFailure(label + ": item " + i + " has an invalid Base64 value");
            }
            out.add(new ReferenceModel.Entry(key, value));
        }
        return out;
    }

    static List<String> keysOf(List<ReferenceModel.Entry> entries) {
        return entries.stream().map(ReferenceModel.Entry::key).toList();
    }

    /** Standalone omotač greške sa tačnim HTTP statusom i kodom (npr. 503 NODE_NOT_READY). */
    static void expectError(KvClient.Response r, String requestId, int status, String code, String what) {
        if (r.status() != status || !code.equals(r.errorCode())) {
            throw new ScenarioFailure(what + ": expected " + status + " " + code + " but got " + r.status() + " " + r.errorCode());
        }
        expectCommon(r, requestId, what, true);
        if (!"ERROR".equals(r.field("status"))) {
            throw new ScenarioFailure(what + ": error envelope status is not ERROR");
        }
    }

    /** Scenario počinje na čistom volumenu: {@code nextSequence == 1}; inače iskren neuspeh faze SETUP. */
    static void requireCleanVolume(ScenarioContext c, KvClient kv) throws java.io.IOException, InterruptedException {
        long next = num(kv.storageStatus().get("nextSequence"), "nextSequence");
        if (next != 1) {
            throw new ScenarioFailure("SETUP", "the volume is not clean (nextSequence=" + next + ", expected 1); use an empty volume (./dbctl reset)");
        }
    }
}
