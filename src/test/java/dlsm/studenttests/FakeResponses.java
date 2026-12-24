package dlsm.studenttests;

import dlsm.engine.Json;

import java.net.http.HttpHeaders;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** Fabrikovani odgovori čvora za samoprovere oracle-a (nikakva mreža): dokazuju da oracle javlja FAILED za pogrešna opažanja. */
final class FakeResponses {

    private FakeResponses() {
    }

    @SuppressWarnings("unchecked")
    static KvClient.Response raw(int status, String json) {
        return raw(status, json, true);
    }

    @SuppressWarnings("unchecked")
    static KvClient.Response raw(int status, String json, boolean noStore) {
        HttpHeaders headers = HttpHeaders.of(noStore ? Map.of("Cache-Control", List.of("no-store")) : Map.of(), (a, b) -> true);
        return new KvClient.Response(status, json, headers, (Map<String, Object>) Json.parse(json));
    }

    static String b64(byte[] v) {
        return Base64.getEncoder().encodeToString(v);
    }

    static KvClient.Response mutationOk(String rid) {
        return raw(200, "{\"status\":\"OK\",\"requestId\":\"" + rid + "\",\"partitionId\":0,\"epoch\":0}");
    }

    static KvClient.Response valueOk(String rid, byte[] value) {
        return raw(200, "{\"status\":\"OK\",\"requestId\":\"" + rid + "\",\"partitionId\":0,\"epoch\":0,\"value\":\"" + b64(value) + "\"}");
    }

    static KvClient.Response notFound(String rid) {
        return raw(404, "{\"status\":\"ERROR\",\"code\":\"NOT_FOUND\",\"message\":\"x\",\"requestId\":\"" + rid
                + "\",\"retryable\":false,\"partitionId\":0,\"epoch\":0}");
    }

    static KvClient.Response scan(String rid, List<ReferenceModel.Entry> items) {
        return scan(rid, items, items.size(), "[{\"partitionId\":0,\"epoch\":0}]");
    }

    static KvClient.Response scan(String rid, List<ReferenceModel.Entry> items, long count, String observed) {
        StringBuilder sb = new StringBuilder("{\"status\":\"OK\",\"requestId\":\"" + rid + "\",\"items\":[");
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append("{\"key\":\"").append(items.get(i).key()).append("\",\"value\":\"").append(b64(items.get(i).value())).append("\"}");
        }
        sb.append("],\"count\":").append(count).append(",\"observedPartitions\":").append(observed).append('}');
        return raw(200, sb.toString());
    }

    static ReferenceModel.Entry e(String key, byte[] value) {
        return new ReferenceModel.Entry(key, value);
    }
}
