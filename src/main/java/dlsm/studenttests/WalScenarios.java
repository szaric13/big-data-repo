package dlsm.studenttests;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static dlsm.studenttests.ScenarioSupport.*;

/** CP1-WAL-001..008 (odeljak 29.2). Implementirani: CP1-WAL-001..008 (002-004 u WalFaultScenarios, 005-008 u WalRecoveryScenarios). */
final class WalScenarios {

    private static final String LAST_KEY_EXCLUSIVE = "k99";

    private WalScenarios() {
    }

    /**
     * CP1-WAL-001: najmanje 25 sekvencijalnih potvrđenih mutacija (PUT, prepisivanje, DELETE, DELETE nepostojećeg,
     * prazna vrednost, binarne vrednosti), pa SIGKILL i restart nad ISTIM direktorijumom (I1, I6). Posle oporavka:
     * model, replay brojač, nov aktivni WAL, nextSequence, jedna dodatna mutacija i drugi SIGKILL + restart.
     * Ne dokazuje gubitak celog volumena niti uređaj koji lažno prijavljuje force.
     */
    static void cp1Wal001(ScenarioContext c) throws Exception {
        AtomicInteger ops = new AtomicInteger();
        c.phase("SETUP");
        ScenarioContext.TargetNode n1 = c.startNode(NodeOptions.DEFAULTS, null);
        KvClient kv = n1.client();
        c.awaitReady(n1);
        long start = num(kv.storageStatus().get("nextSequence"), "nextSequence");
        c.expect(start == 1, "the volume is not clean (nextSequence=" + start + ")");
        c.expect(kv.resetStats().status() == 200, "stats reset failed (TEST_MODE=true is required)");

        SplittableRandom rnd = c.random();
        ReferenceModel model = new ReferenceModel();
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            keys.add(String.format("k%02d", i));
        }
        keys.add("ghost");

        c.phase("MUTATIONS");
        int total = 25 + rnd.nextInt(16);
        int done = 0;
        // Ugrađena pokrivenost: PUT, prazna vrednost, prepisivanje, DELETE postojećeg, DELETE nepostojećeg, binarna vrednost.
        put(c, kv, model, ops, "k00", binary(rnd, 8 + rnd.nextInt(24)));
        put(c, kv, model, ops, "k01", new byte[0]);
        put(c, kv, model, ops, "k00", binary(rnd, 3 + rnd.nextInt(30)));
        delete(c, kv, model, ops, "k00");
        delete(c, kv, model, ops, "ghost");
        put(c, kv, model, ops, "k02", binary(rnd, 1 + rnd.nextInt(60)));
        done = 6;
        while (done < total) {
            String key = keys.get(rnd.nextInt(10));
            int r = rnd.nextInt(10);
            if (r < 6) {
                put(c, kv, model, ops, key, rnd.nextInt(8) == 0 ? new byte[0] : binary(rnd, rnd.nextInt(41)));
            } else {
                delete(c, kv, model, ops, key);
            }
            done++;
            if (done % 5 == 0) {
                verifyKey(c, kv, model, keys.get(rnd.nextInt(keys.size())), ops.getAndIncrement(), "during run");
            }
        }

        c.phase("PRE_KILL_ORACLE");
        Map<String, Object> pre = kv.storageStatus();
        c.expect(num(pre.get("nextSequence"), "nextSequence") == total + 1L,
                "nextSequence before the kill is " + pre.get("nextSequence") + ", expected " + (total + 1));
        c.expect(stat(pre, "walAppendsCompleted") == total && stat(pre, "walForcesSucceeded") == total,
                "expected one completed append and one successful force per confirmed mutation (" + total + "), got appends="
                        + stat(pre, "walAppendsCompleted") + " forces=" + stat(pre, "walForcesSucceeded"));
        long walBefore = activeWalSegmentId(pre);

        c.phase("SIGKILL");
        int exit = n1.child().sigkill();
        c.expect(exit != 0, "a killed process must not exit with code 0");

        c.phase("RESTART");
        ScenarioContext.TargetNode n2 = c.startNode(NodeOptions.DEFAULTS, n1.dataDir());
        KvClient kv2 = n2.client();
        c.awaitReady(n2);

        c.phase("LOGICAL_ORACLE");
        verifyAll(c, kv2, model, keys, ops, "after the first restart");

        c.phase("PHYSICAL_ORACLE");
        Map<String, Object> post = kv2.storageStatus();
        c.expect(stat(post, "walRecordsReplayed") == total,
                "recovery must report the replay of every valid record (" + total + "), got " + stat(post, "walRecordsReplayed"));
        long nextAfter = num(post.get("nextSequence"), "nextSequence");
        c.expect(nextAfter >= total + 1L, "nextSequence after recovery (" + nextAfter + ") must be above the highest valid sequence " + total);
        long walAfter = activeWalSegmentId(post);
        c.expect(walAfter > walBefore, "recovery must create a new active WAL before readiness (active segment " + walBefore + " -> " + walAfter + ")");

        c.phase("EXTRA_MUTATION");
        put(c, kv2, model, ops, "extra", binary(rnd, 1 + rnd.nextInt(40)));
        Map<String, Object> afterExtra = kv2.storageStatus();
        c.expect(num(afterExtra.get("nextSequence"), "nextSequence") == nextAfter + 1,
                "the extra mutation must consume exactly the next sequence " + nextAfter);
        c.expect(Long.valueOf(nextAfter).equals(partition0(kv2.nodeStatus()).get("lastAcceptedSequence")),
                "the extra mutation must get sequence " + nextAfter);
        keys.add("extra");

        c.phase("SECOND_SIGKILL");
        c.expect(n2.child().sigkill() != 0, "a killed process must not exit with code 0");

        c.phase("SECOND_RESTART");
        ScenarioContext.TargetNode n3 = c.startNode(NodeOptions.DEFAULTS, n1.dataDir());
        c.awaitReady(n3);
        verifyAll(c, n3.client(), model, keys, ops, "after the second restart");
        long nextFinal = num(n3.client().storageStatus().get("nextSequence"), "nextSequence");
        c.expect(nextFinal >= nextAfter + 1, "nextSequence after the second recovery (" + nextFinal
                + ") must be above the sequence of the extra mutation (" + nextAfter + ")");
    }

    private static void put(ScenarioContext c, KvClient kv, ReferenceModel model, AtomicInteger ops, String key, byte[] value)
            throws Exception {
        String rid = c.requestId(ops.getAndIncrement());
        expectOk(kv.put(key, value, rid), rid, "PUT " + key);
        model.put(key, value);      // model se menja tek posle uspešnog odgovora
    }

    private static void delete(ScenarioContext c, KvClient kv, ReferenceModel model, AtomicInteger ops, String key)
            throws Exception {
        String rid = c.requestId(ops.getAndIncrement());
        expectOk(kv.delete(key, rid), rid, "DELETE " + key);
        model.delete(key);
    }

    private static void verifyAll(ScenarioContext c, KvClient kv, ReferenceModel model, List<String> keys, AtomicInteger ops,
                                  String when) throws Exception {
        for (String key : keys) {
            verifyKey(c, kv, model, key, ops.getAndIncrement(), when);
        }
        verifyScan(c, kv, model, "k00", LAST_KEY_EXCLUSIVE, 100, ops.getAndIncrement(), when);
        verifyScan(c, kv, model, "k03", "k07", 100, ops.getAndIncrement(), when);
        verifyScan(c, kv, model, "k00", LAST_KEY_EXCLUSIVE, 3, ops.getAndIncrement(), when);
        verifyScan(c, kv, model, "e", "f", 10, ops.getAndIncrement(), when);   // obuhvata "extra" kad postoji
    }

    private static byte[] binary(SplittableRandom rnd, int length) {
        byte[] b = new byte[length];
        for (int i = 0; i < length; i++) {
            b[i] = (byte) rnd.nextInt(256);
        }
        return b;
    }

    static void cp1Wal002(ScenarioContext c) throws Exception {
        WalFaultScenarios.cp1Wal002(c);
    }

    static void cp1Wal003(ScenarioContext c) throws Exception {
        WalFaultScenarios.cp1Wal003(c);
    }

    static void cp1Wal004(ScenarioContext c) throws Exception {
        WalFaultScenarios.cp1Wal004(c);
    }

    static void cp1Wal005(ScenarioContext c) throws Exception {
        WalRecoveryScenarios.cp1Wal005(c);
    }

    static void cp1Wal006(ScenarioContext c) throws Exception {
        WalRecoveryScenarios.cp1Wal006(c);
    }

    static void cp1Wal007(ScenarioContext c) throws Exception {
        WalRecoveryScenarios.cp1Wal007(c);
    }

    static void cp1Wal008(ScenarioContext c) throws Exception {
        WalRecoveryScenarios.cp1Wal008(c);
    }
}
