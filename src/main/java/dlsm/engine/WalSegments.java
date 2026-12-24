package dlsm.engine;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Protokol stvaranja WAL segmenta (odeljak 16.1). */
final class WalSegments {

    private WalSegments() {
    }

    /**
     * Zaglavlje u privremeni fajl jedinstvenog imena → force fajla → atomsko preimenovanje na rezervisanu
     * putanju → force {@code lsm/wal/}. Tek posle toga se otvara writer; segment pre toga ne sme primiti zapis.
     * Postojeće konačno odredište je greška i nikada se ne prepisuje.
     */
    static WalWriter create(DataLayout layout, long id, WalChannelDecorator decorator, WalCounters counters)
            throws IOException {
        return create(layout, id, decorator, counters, FailpointRegistry.DISABLED);
    }

    static WalWriter create(DataLayout layout, long id, WalChannelDecorator decorator, WalCounters counters,
                            FailpointRegistry failpoints) throws IOException {
        Path tmp = layout.tmpDir().resolve(
                String.format("wal-%020d.%s.tmp", id, UUID.randomUUID()));
        Path target = layout.walFile(id);
        DurableFiles.publishNew(tmp, target, WalFormat.encodeHeader(id));

        FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE);
        try {
            channel.position(WalFormat.HEADER_LENGTH);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        return new WalWriter(decorator.decorate(WalChannel.of(channel), id), id, WalFormat.HEADER_LENGTH, counters,
                failpoints);
    }
}
