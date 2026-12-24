package dlsm.engine;

/** Obmotava kanal svakog aktivnog WAL segmenta; produkcija koristi {@link #IDENTITY}. */
@FunctionalInterface
interface WalChannelDecorator {

    WalChannelDecorator IDENTITY = (channel, segmentId) -> channel;

    WalChannel decorate(WalChannel real, long segmentId);
}
