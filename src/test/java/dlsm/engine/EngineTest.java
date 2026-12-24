package dlsm.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;

/** Ponašanje PUT/GET/DELETE/SCAN, obračun veličine, prag, validacija i iscrpljivanje (Delovi I i II). */
class EngineTest extends EngineTestSupport {

    @Nested
    class PutGetDelete {

        @Test
        void putThenGet() throws Exception {
            Engine engine = open();
            engine.put("alpha", b("A"));
            assertArrayEquals(b("A"), engine.get("alpha").orElseThrow());
        }

        @Test
        void getOfMissingKeyIsNotFound() throws Exception {
            assertTrue(open().get("alpha").isEmpty());
        }

        @Test
        void putOverwritesValue() throws Exception {
            Engine engine = open();
            engine.put("alpha", b("A1"));
            engine.put("alpha", b("A2"));
            assertArrayEquals(b("A2"), engine.get("alpha").orElseThrow());
        }

        @Test
        void deleteOfExistingKeyHidesIt() throws Exception {
            Engine engine = open();
            engine.put("alpha", b("A"));
            engine.delete("alpha");
            assertTrue(engine.get("alpha").isEmpty());
        }

        @Test
        void deleteOfMissingKeySucceedsAndLeavesTombstone() throws Exception {
            Engine engine = open();
            engine.delete("ghost");
            assertTrue(engine.get("ghost").isEmpty());
            // tombstone je prava verzija (I8): zauzima 32 + 5 bajtova ključa + 0 bajtova vrednosti
            assertEquals(37, engine.activeMemtableLogicalBytes());
        }

        @Test
        void putAfterDeleteMakesKeyVisibleAgain() throws Exception {
            Engine engine = open();
            engine.put("alpha", b("A1"));
            engine.delete("alpha");
            engine.put("alpha", b("A2"));
            assertArrayEquals(b("A2"), engine.get("alpha").orElseThrow());
        }

        @Test
        void emptyValueIsDistinctFromMissingKey() throws Exception {
            Engine engine = open();
            engine.put("empty", new byte[0]);

            assertEquals(0, engine.get("empty").orElseThrow().length);
            assertTrue(engine.get("missing").isEmpty());
            assertEquals(List.of("empty"), keys(engine.scan("a", "z", 10)));
        }

        @Test
        void mutationsConsumeOneSequenceEachAndReadsConsumeNone() throws Exception {
            Engine engine = open();
            assertEquals(1, engine.nextSequence());
            engine.put("a", b("1"));
            assertEquals(2, engine.nextSequence());
            engine.delete("a");
            assertEquals(3, engine.nextSequence());
            engine.get("a");
            engine.scan("a", "z", 10);
            assertEquals(3, engine.nextSequence());
        }
    }

    @Nested
    class Scan {

        private Engine engineWithAtoE() throws Exception {
            Engine engine = open();
            for (String k : List.of("c", "a", "e", "b", "d")) { // namerno neuređen redosled upisa
                engine.put(k, b(k.toUpperCase()));
            }
            return engine;
        }

        @Test
        void intervalIsHalfOpenAndOrdered() throws Exception {
            Engine engine = engineWithAtoE();
            assertEquals(List.of("b", "c"), keys(engine.scan("b", "d", 10)));
            assertEquals(List.of("a", "b", "c", "d", "e"), keys(engine.scan("a", "f", 10)));
        }

        @Test
        void startIsInclusiveEndIsExclusiveAlsoForAbsentBounds() throws Exception {
            Engine engine = engineWithAtoE();
            assertEquals(List.of("c"), keys(engine.scan("bb", "d", 10)));
            assertEquals(List.of("a"), keys(engine.scan("a", "b", 10)));
        }

        @Test
        void limitCapsTheNumberOfResults() throws Exception {
            Engine engine = engineWithAtoE();
            assertEquals(List.of("a", "b", "c"), keys(engine.scan("a", "z", 3)));
            assertEquals(5, engine.scan("a", "z", 100).size());
        }

        @Test
        void tombstoneIsNotEmitted() throws Exception {
            Engine engine = engineWithAtoE();
            engine.delete("b");
            engine.delete("zzz"); // tombstone za ključ koji nikad nije postojao, unutar opsega
            assertEquals(List.of("a", "c", "d", "e"), keys(engine.scan("a", "zzzz", 10)));
        }

        @Test
        void tombstoneIsNotCountedInLimit() throws Exception {
            Engine engine = engineWithAtoE();
            engine.delete("b");
            assertEquals(List.of("a", "c", "d"), keys(engine.scan("a", "z", 3)));

            engine.delete("a");
            assertEquals(List.of("c", "d"), keys(engine.scan("a", "z", 2)));
        }

        @Test
        void startNotBeforeEndReturnsEmpty() throws Exception {
            Engine engine = engineWithAtoE();
            assertTrue(engine.scan("c", "c", 10).isEmpty());
            assertTrue(engine.scan("d", "b", 10).isEmpty());
        }

        @Test
        void limitZeroReturnsEmpty() throws Exception {
            assertTrue(engineWithAtoE().scan("a", "z", 0).isEmpty());
        }

        @Test
        void scanReturnsNewestValuePerKey() throws Exception {
            Engine engine = engineWithAtoE();
            engine.put("b", b("B2"));
            List<Engine.KeyValue> result = engine.scan("b", "c", 10);
            assertEquals(1, result.size());
            assertArrayEquals(b("B2"), result.get(0).value());
        }
    }

    @Nested
    class SizeAccounting {

        @Test
        void startsAtZero() throws Exception {
            assertEquals(0, open().activeMemtableLogicalBytes());
        }

        @Test
        void newKeyAddsFixedOverheadPlusKeyPlusValue() throws Exception {
            Engine engine = open();
            engine.put("alpha", filled(5));
            assertEquals(32 + 5 + 5, engine.activeMemtableLogicalBytes());

            engine.put("k", new byte[0]);
            assertEquals(42 + 33, engine.activeMemtableLogicalBytes());
        }

        @Test
        void replacingWithLargerValueAddsTheDifference() throws Exception {
            Engine engine = open();
            engine.put("alpha", filled(5));
            engine.put("alpha", filled(10));
            assertEquals(32 + 5 + 10, engine.activeMemtableLogicalBytes());
        }

        @Test
        void replacingWithSmallerValueSubtractsTheDifference() throws Exception {
            Engine engine = open();
            engine.put("alpha", filled(10));
            engine.put("alpha", filled(3));
            assertEquals(32 + 5 + 3, engine.activeMemtableLogicalBytes());
        }

        @Test
        void tombstoneOverPutDropsValueBytes() throws Exception {
            Engine engine = open();
            engine.put("alpha", filled(10));
            engine.delete("alpha");
            assertEquals(32 + 5, engine.activeMemtableLogicalBytes());
        }

        @Test
        void putOverTombstoneAddsValueBytes() throws Exception {
            Engine engine = open();
            engine.delete("alpha");
            engine.put("alpha", filled(4));
            assertEquals(32 + 5 + 4, engine.activeMemtableLogicalBytes());
        }

        @Test
        void emptyValueCountsAsZeroStoredBytesLikeTombstone() throws Exception {
            Engine engine = open();
            engine.put("alpha", filled(10));
            engine.put("alpha", new byte[0]);
            assertEquals(32 + 5, engine.activeMemtableLogicalBytes());
        }

        @Test
        void manyConsecutiveReplacementsOfTheSameKeyKeepOnlyTheLastEntry() throws Exception {
            Engine engine = open();
            engine.put("other", filled(7)); // drugi ključ ne sme biti pogođen
            long otherBytes = 32 + 5 + 7;
            for (int i = 0; i < 100; i++) {
                int length = (i * 37) % 200;
                if (i % 7 == 6) {
                    engine.delete("alpha");
                    length = 0;
                } else {
                    engine.put("alpha", filled(length));
                }
                assertEquals(otherBytes + 32 + 5 + length, engine.activeMemtableLogicalBytes(), "iteration " + i);
            }
        }
    }

    @Nested
    class RotationFlag {

        @Test
        void defaultThresholdIsOneMiB() throws Exception {
            assertEquals(1_048_576L, Engine.DEFAULT_MEMTABLE_MAX_BYTES);
            Engine engine = open();
            engine.put("a", filled(100));
            assertFalse(engine.isRotationNeeded());
        }

        @Test
        void flagIsSetOnlyOnceTheSumReachesTheThreshold() throws Exception {
            Engine engine = open(100);
            assertFalse(engine.isRotationNeeded());

            engine.put("a", filled(10)); // 43
            assertFalse(engine.isRotationNeeded());
            engine.put("b", filled(10)); // 86
            assertFalse(engine.isRotationNeeded());

            engine.put("c", filled(10)); // 129 >= 100, mutacija se ipak normalno završava
            assertTrue(engine.isRotationNeeded());
            assertArrayEquals(filled(10), engine.get("c").orElseThrow());
        }

        @Test
        void thresholdComparisonIsGreaterOrEqual() throws Exception {
            Engine exact = open(43);
            exact.put("a", filled(10)); // tačno 43
            assertTrue(exact.isRotationNeeded());
            exact.close();

            Engine oneAbove = open(EngineConfig.of(dataDir.resolve("second")).withMemtableMaxBytes(44));
            oneAbove.put("a", filled(10)); // 43 < 44
            assertFalse(oneAbove.isRotationNeeded());
        }

        @Test
        void singleRecordLargerThanThresholdIsAcceptedIntoEmptyMemtable() throws Exception {
            Engine engine = open(100);
            engine.put("big", filled(1000));

            assertArrayEquals(filled(1000), engine.get("big").orElseThrow());
            assertEquals(32 + 3 + 1000, engine.activeMemtableLogicalBytes());
            assertTrue(engine.isRotationNeeded());
        }

        @Test
        void flagIsClearedByTheRotationThatTheNextMutationPerforms() throws Exception {
            Engine engine = open(100);
            engine.put("a", filled(100));
            assertTrue(engine.isRotationNeeded());
            assertTrue(engine.status().immutable().isEmpty());

            engine.put("a", new byte[0]); // rotira PRE dopisivanja, pa piše u novu aktivnu tabelu

            assertFalse(engine.isRotationNeeded());
            assertTrue(engine.status().immutable().isPresent());
            assertEquals(33, engine.activeMemtableLogicalBytes());
        }

        @Test
        void nonPositiveThresholdIsRejected() {
            assertThrows(IllegalArgumentException.class, () -> EngineConfig.of(dataDir).withMemtableMaxBytes(0));
            assertThrows(IllegalArgumentException.class, () -> EngineConfig.of(dataDir).withMemtableMaxBytes(-1));
        }
    }

    @Nested
    class Validation {

        static Stream<String> invalidKeys() {
            return Stream.of(
                    "",
                    "a".repeat(129),
                    "has space",
                    "slash/name",
                    "colon:name",
                    "star*",
                    "tab\tname",
                    "new\nline",
                    "nul\u0000char",
                    "\u010Dokolada",   // ne-ASCII znak
                    "key\u00e9");      // ne-ASCII znak na kraju
        }

        /** Engine sa jednim postojećim zapisom: posle nevažećeg ulaza sve mora ostati isto. */
        private Engine populated() throws Exception {
            Engine engine = open();
            engine.put("existing", b("v"));
            return engine;
        }

        private void assertUntouched(Engine engine, long walAppendAttemptsBefore) {
            assertEquals(2, engine.nextSequence(), "sequence must not be consumed");
            assertEquals(32 + 8 + 1, engine.activeMemtableLogicalBytes());
            assertEquals(List.of("existing"), keys(engine.scan("A", "~", 10)));
            assertFalse(engine.isRotationNeeded());
            assertEquals(walAppendAttemptsBefore, engine.status().wal().appendAttempts(), "WAL must not be touched");
        }

        @ParameterizedTest
        @NullSource
        @MethodSource("invalidKeys")
        void putWithInvalidKeyThrowsAndChangesNothing(String key) throws Exception {
            Engine engine = populated();
            long attempts = engine.status().wal().appendAttempts();
            assertThrows(IllegalArgumentException.class, () -> engine.put(key, b("x")));
            assertUntouched(engine, attempts);
        }

        @ParameterizedTest
        @NullSource
        @MethodSource("invalidKeys")
        void deleteWithInvalidKeyThrowsAndChangesNothing(String key) throws Exception {
            Engine engine = populated();
            long attempts = engine.status().wal().appendAttempts();
            assertThrows(IllegalArgumentException.class, () -> engine.delete(key));
            assertUntouched(engine, attempts);
        }

        @Test
        void nullValueThrowsAndChangesNothing() throws Exception {
            Engine engine = populated();
            long attempts = engine.status().wal().appendAttempts();
            assertThrows(IllegalArgumentException.class, () -> engine.put("alpha", null));
            assertUntouched(engine, attempts);
        }

        @Test
        void valueLargerThan256KiBThrowsAndChangesNothing() throws Exception {
            Engine engine = populated();
            long attempts = engine.status().wal().appendAttempts();
            assertThrows(IllegalArgumentException.class,
                    () -> engine.put("alpha", new byte[256 * 1024 + 1]));
            assertUntouched(engine, attempts);
        }

        @Test
        void boundaryValuesAreAccepted() throws Exception {
            Engine engine = open();
            String longestKey = "k".repeat(128);
            engine.put(longestKey, new byte[256 * 1024]);
            engine.put("k", new byte[0]);
            engine.put("AZaz09._~-", b("all-allowed-characters"));
            engine.put("x", filled(256 * 1024));

            assertEquals(256 * 1024, engine.get(longestKey).orElseThrow().length);
            assertTrue(engine.get("k").isPresent());
            assertTrue(engine.get("AZaz09._~-").isPresent());
            assertEquals(4, engine.nextSequence() - 1);
        }

        @Test
        void invalidInputDoesNotSetRotationFlagOrConsumeSequenceEvenWhenValueIsHuge() throws Exception {
            Engine engine = open(100);
            assertThrows(IllegalArgumentException.class,
                    () -> engine.put("alpha", new byte[Engine.MAX_VALUE_BYTES + 1]));
            assertFalse(engine.isRotationNeeded());
            assertEquals(1, engine.nextSequence());
            assertEquals(0, engine.activeMemtableLogicalBytes());
        }
    }

    @Nested
    class SequenceExhaustion {

        /** Seme: zapis sa zadatim rednim brojem dopisan u prvi segment, kao da ga je pisao stariji proces. */
        private void seedWal(long sequence) throws Exception {
            open().close(); // stvara raspored i prvi WAL segment
            TestWal.append(TestWal.file(dataDir, 1), TestWal.frame(TestWal.put("seed", sequence, "S")));
        }

        @Test
        void lastValidSequenceIsAssignedThenEngineFailsWithoutWrapping() throws Exception {
            seedWal(Long.MAX_VALUE - 2);
            Engine engine = open();
            assertEquals(Long.MAX_VALUE - 1, engine.nextSequence());

            engine.put("a", b("A")); // redni broj MAX-1
            engine.put("b", b("B")); // redni broj MAX, poslednji važeći
            long bytesBefore = engine.activeMemtableLogicalBytes();
            long attempts = engine.status().wal().appendAttempts();

            assertThrows(IllegalStateException.class, () -> engine.put("c", b("C")));
            assertThrows(EngineFailedException.class, () -> engine.delete("a"));

            assertTrue(engine.status().failed());
            assertEquals(Long.MAX_VALUE, engine.nextSequence(), "sequence must never overflow");
            assertEquals(bytesBefore, engine.activeMemtableLogicalBytes());
            assertEquals(attempts, engine.status().wal().appendAttempts(), "rejected mutations must not touch the WAL");
            // odbijena mutacija nije ostavila trag; ranije potvrđeni podaci su i dalje čitljivi
            assertArrayEquals(b("A"), engine.get("a").orElseThrow());
            assertArrayEquals(b("B"), engine.get("b").orElseThrow());
            assertTrue(engine.get("c").isEmpty());
        }

        @Test
        void recoveredMaximumSequenceLeavesTheEngineFailedFromTheStart() throws Exception {
            seedWal(Long.MAX_VALUE);
            Engine engine = open();
            assertTrue(engine.status().failed());
            assertThrows(EngineFailedException.class, () -> engine.put("a", b("A")));
            assertArrayEquals(b("S"), engine.get("seed").orElseThrow());
        }

        @Test
        void failedStateIsPermanent() throws Exception {
            seedWal(Long.MAX_VALUE - 1);
            Engine engine = open();
            engine.put("a", b("A")); // redni broj MAX
            for (int i = 0; i < 3; i++) {
                assertThrows(EngineFailedException.class, () -> engine.put("b", b("B")));
            }
        }
    }
}
