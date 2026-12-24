package dlsm.engine;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/**
 * Najmanji deo kanala koji WAL writer koristi. Postoji da bi testovi mogli da ubace kratke upise i I/O greške
 * bez failpoint API-ja u produkcionom kodu.
 */
interface WalChannel extends Closeable {

    /** Jedan poziv sme da upiše manje od {@code src.remaining()}; pozivalac ponavlja. */
    int write(ByteBuffer src) throws IOException;

    /** Prinudna sinhronizacija sadržaja i metapodataka fajla sa trajnim skladištem ({@code force(true)}). */
    void force() throws IOException;

    static WalChannel of(FileChannel channel) {
        return new WalChannel() {
            @Override
            public int write(ByteBuffer src) throws IOException {
                return channel.write(src);
            }

            @Override
            public void force() throws IOException {
                channel.force(true);
            }

            @Override
            public void close() throws IOException {
                channel.close();
            }
        };
    }
}
