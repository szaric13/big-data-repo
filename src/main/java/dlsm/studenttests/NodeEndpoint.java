package dlsm.studenttests;

import java.net.URI;

/** Osnovne adrese javnog (8080) i admin (8082) API-ja jednog čvora. */
public record NodeEndpoint(URI publicBase, URI adminBase) {

    public static NodeEndpoint localhost(int publicPort, int adminPort) {
        return new NodeEndpoint(URI.create("http://127.0.0.1:" + publicPort), URI.create("http://127.0.0.1:" + adminPort));
    }
}
