package dlsm.engine;

/** Validirani metapodaci jedne SSTable (odeljak 17.2). {@code entryCount} uključuje tombstone zapise. */
record SSTableMeta(long tableId, String minKey, String maxKey, long minSequence, long maxSequence,
                   long entryCount, long blockCount, long sizeBytes) {
}
