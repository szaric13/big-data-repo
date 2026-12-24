package dlsm.studenttests;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static dlsm.studenttests.ScenarioSupport.list;
import static dlsm.studenttests.ScenarioSupport.num;
import static dlsm.studenttests.ScenarioSupport.obj;

/**
 * Oracle-i WAL scenarija (CP1 29.2, CP1-WAL-002..004) odvojeni od mreže i procesa: rade nad već pročitanim opažanjima
 * (JSON inspector-a, JSON statusa, odgovori, brojevi bajtova), pa ih {@code WalOraclesSelfCheckTest} hrani FABRIKOVANIM
 * pogrešnim opažanjima koja oni moraju da odbace ({@link ScenarioFailure}). Svaka poruka imenuje prekršeno pravilo.
 */
final class WalOracles {

    private WalOracles() {
    }

    // ---------------- CP1-WAL-002: nepotpun završni okvir ----------------

    /** Šta inspector mora da prijavi pre oporavka: strogi prefiks okvira na pomeraju {@code frameStart}. */
    static void tornTailInspection(InspectTool.Result r, String walFile, long frameStart, long prefixBytes, long frameLength,
                                   long validRecords, long maxSequence) {
        requireJson(r, "inspect wal before recovery");
        if (r.exitCode() != 0 || !"TORN_TAIL".equals(r.json().get("status"))) {
            throw new ScenarioFailure("inspect wal must classify the strict prefix as TORN_TAIL with exit code 0, got status "
                    + r.json().get("status") + " exit " + r.exitCode());
        }
        Map<String, Object> recovery = obj(r.json().get("recovery"), "recovery");
        if (!"STARTS".equals(recovery.get("outcome")) || recovery.get("error") != null) {
            throw new ScenarioFailure("a torn tail is repairable: inspect must predict that recovery STARTS without an error, got "
                    + recovery.get("outcome") + " / " + recovery.get("error"));
        }
        Map<String, Object> cut = obj(recovery.get("truncatesTail"), "recovery.truncatesTail");
        if (!walFile.equals(cut.get("file")) || !Long.valueOf(frameStart).equals(cut.get("atOffset"))
                || !Long.valueOf(prefixBytes).equals(cut.get("bytes"))) {
            throw new ScenarioFailure("recovery would truncate " + cut.get("file") + " at " + cut.get("atOffset") + " removing "
                    + cut.get("bytes") + " bytes; expected " + walFile + " at " + frameStart + " removing " + prefixBytes);
        }
        Map<String, Object> seg = segment(r.json(), walFile);
        if (!"TORN_TAIL".equals(seg.get("classification"))) {
            throw new ScenarioFailure("segment classification is " + seg.get("classification") + ", expected TORN_TAIL");
        }
        expectLong(seg, "sizeBytes", frameStart + prefixBytes, "the file ends exactly after the written prefix");
        expectLong(seg, "validLength", frameStart, "the valid length is the start of the incomplete frame (L)");
        expectLong(seg, "recordCount", validRecords, "the earlier complete frames stay valid");
        expectLong(seg, "maxSequence", maxSequence, "the highest valid sequence");
        Map<String, Object> torn = obj(seg.get("tornTail"), "tornTail");
        expectLong(torn, "frameStartOffset", frameStart, "the incomplete frame starts at L");
        expectLong(torn, "eofOffset", frameStart + prefixBytes, "EOF is right after the prefix");
        expectLong(torn, "incompleteBytes", prefixBytes, "number of bytes of the strict prefix");
        boolean insideGuard = prefixBytes < WalFiles.LENGTH_GUARD;
        String wantCut = insideGuard ? "INSIDE_LENGTH_HEADER" : "INSIDE_FRAME_BODY";
        if (!wantCut.equals(torn.get("cut"))) {
            throw new ScenarioFailure("a prefix of " + prefixBytes + " bytes cuts " + wantCut + " but inspect reports " + torn.get("cut"));
        }
        Object declared = torn.get("declaredFrameLength");
        if (insideGuard ? declared != null : !Long.valueOf(frameLength).equals(declared)) {
            throw new ScenarioFailure("declaredFrameLength is " + declared + ", expected " + (insideGuard ? "null (the length is not readable)" : frameLength));
        }
    }

    /** Popravka skraćuje TAČNO na {@code L}: ni bajt manje (ispravan okvir), ni bajt više (zaostao strogi prefiks). */
    static void truncatedExactly(long observedLength, long expectedLength, String what) {
        if (observedLength < expectedLength) {
            throw new ScenarioFailure(what + ": the file was truncated to " + observedLength + " bytes, below L=" + expectedLength
                    + ": a complete earlier frame was removed");
        }
        if (observedLength > expectedLength) {
            throw new ScenarioFailure(what + ": the file still has " + observedLength + " bytes, expected exactly L=" + expectedLength
                    + ": the incomplete tail was not removed");
        }
    }

    /** Brojač prekinutih završetaka posle jednog oporavka: tačno {@code expected}; ostale vrednosti znače pogrešnu popravku. */
    static void tornTailsTruncated(Map<String, Object> storageStatus, long expected, String when) {
        long actual = ScenarioSupport.stat(storageStatus, "walTornTailsTruncated");
        if (actual != expected) {
            throw new ScenarioFailure(when + ": walTornTailsTruncated is " + actual + ", expected " + expected
                    + (expected == 1 ? " (the tail must be truncated exactly once)" : " (a repaired log must not be truncated again)"));
        }
    }

    /** Oporavak nije prijavio oštećenje: čvor je spreman a {@code lastFatalError} je prazan. */
    static void noCorruptionReported(Map<String, Object> storageStatus, String when) {
        if (storageStatus.get("lastFatalError") != null) {
            throw new ScenarioFailure(when + ": recovery reported a fatal error " + storageStatus.get("lastFatalError")
                    + " for a repairable torn tail");
        }
        if (!"READY".equals(storageStatus.get("lifecycle"))) {
            throw new ScenarioFailure(when + ": lifecycle is " + storageStatus.get("lifecycle") + ", expected READY");
        }
    }

    /**
     * Posle popravke (i posle drugog restarta): ceo WAL je {@code VALID}, bez prekinutog završetka; ako popravljeni stari
     * segment još postoji, njegov važeći kraj je i dalje {@code L} sa istim brojem okvira.
     */
    static void walRepaired(InspectTool.Result r, String oldWalFile, long expectedLength, long validRecords) {
        requireJson(r, "inspect wal after recovery");
        if (r.exitCode() != 0 || !"VALID".equals(r.json().get("status"))) {
            throw new ScenarioFailure("after the repair the log must be VALID, got status " + r.json().get("status") + " exit " + r.exitCode());
        }
        for (Object o : list(r.json().get("segments"), "segments")) {
            Map<String, Object> seg = obj(o, "segments[]");
            if (!"VALID".equals(seg.get("classification"))) {
                throw new ScenarioFailure(seg.get("file") + " is " + seg.get("classification") + " after the repair");
            }
            if (oldWalFile.equals(seg.get("file"))) {
                expectLong(seg, "validLength", expectedLength, "the repaired old segment ends at L");
                expectLong(seg, "sizeBytes", expectedLength, "the repaired old segment has exactly L bytes");
                expectLong(seg, "recordCount", validRecords, "no complete frame was removed or added");
            }
        }
    }

    // ---------------- CP1-WAL-003: oštećenje kompletnog okvira ----------------

    /**
     * Inspector pre pokretanja: {@code CORRUPT} (izlazni kod 3), oporavak bi OTKAZAO, a greška nosi tačan fajl, pomeraj i
     * kategoriju iz dozvoljenog skupa. Nikakvo "odsecanje": {@code truncatesTail} je prazno.
     */
    static void corruptInspection(InspectTool.Result r, String walFile, long offset, Set<String> categories) {
        requireJson(r, "inspect wal on the damaged volume");
        if (r.exitCode() != 3 || !"CORRUPT".equals(r.json().get("status"))) {
            throw new ScenarioFailure("inspect wal must report CORRUPT with exit code 3, got status " + r.json().get("status")
                    + " exit " + r.exitCode() + (r.json().get("status") != null && "TORN_TAIL".equals(r.json().get("status"))
                    ? " (a complete damaged frame was presented as a repairable torn tail)" : ""));
        }
        Map<String, Object> recovery = obj(r.json().get("recovery"), "recovery");
        if (!"FAILS".equals(recovery.get("outcome"))) {
            throw new ScenarioFailure("recovery must FAIL on a damaged complete frame, inspect predicts " + recovery.get("outcome"));
        }
        if (recovery.get("truncatesTail") != null) {
            throw new ScenarioFailure("a damaged complete frame must never be truncated as a torn tail: " + recovery.get("truncatesTail"));
        }
        Map<String, Object> err = obj(recovery.get("error"), "recovery.error");
        diagnosis("inspect wal", String.valueOf(err.get("file")), err.get("offset"), String.valueOf(err.get("category")), walFile, offset, categories);
        Map<String, Object> seg = segment(r.json(), walFile);
        if (!"CORRUPT".equals(seg.get("classification"))) {
            throw new ScenarioFailure("segment classification is " + seg.get("classification") + ", expected CORRUPT");
        }
        Map<String, Object> corruption = obj(seg.get("corruption"), "corruption");
        diagnosis("inspect wal segment", String.valueOf(corruption.get("file")), corruption.get("offset"),
                String.valueOf(corruption.get("category")), walFile, offset, categories);
    }

    /** Dijagnostika FAILED čvora ({@code GET /admin/v1/status}): životni ciklus, izričita kategorija, fajl i pomeraj. */
    static void failedNodeStatus(Map<String, Object> nodeStatus, String walFile, long offset, Set<String> categories) {
        if (!"FAILED".equals(nodeStatus.get("lifecycle"))) {
            throw new ScenarioFailure("lifecycle is " + nodeStatus.get("lifecycle") + ", expected FAILED");
        }
        Object fatal = nodeStatus.get("lastFatalError");
        if (!(fatal instanceof Map<?, ?> f) || !(f.get("code") instanceof String code) || code.isBlank()) {
            throw new ScenarioFailure("a FAILED node must report lastFatalError with a code, got " + fatal);
        }
        Map<String, Object> diag = obj(nodeStatus.get("diagnostics"), "diagnostics");
        diagnosis("node status", String.valueOf(diag.get("file")), diag.get("offset"), String.valueOf(diag.get("category")),
                walFile, offset, categories);
    }

    private static void diagnosis(String who, String file, Object offset, String category, String wantFile, long wantOffset,
                                  Set<String> categories) {
        if (!wantFile.equals(file)) {
            throw new ScenarioFailure(who + " names file " + file + ", expected " + wantFile);
        }
        if (!Long.valueOf(wantOffset).equals(offset)) {
            throw new ScenarioFailure(who + " reports offset " + offset + ", expected " + wantOffset);
        }
        if (!categories.contains(category)) {
            throw new ScenarioFailure(who + " reports category " + category + ", expected one of " + categories);
        }
    }

    /** Bajtovi WAL direktorijuma posle pokušaja pokretanja moraju biti identični (nema skraćivanja, "best effort" ni popravke). */
    static void walUntouched(Map<String, String> before, Map<String, String> after, String when) {
        if (!Objects.equals(before, after)) {
            for (Map.Entry<String, String> e : before.entrySet()) {
                String now = after.get(e.getKey());
                if (now == null) {
                    throw new ScenarioFailure(when + ": " + e.getKey() + " was removed");
                }
                if (!now.equals(e.getValue())) {
                    throw new ScenarioFailure(when + ": " + e.getKey() + " changed (" + e.getValue().substring(0, e.getValue().indexOf(':'))
                            + " -> " + now.substring(0, now.indexOf(':')) + " bytes or different content): the damage was repaired, cut or "
                            + "partially skipped instead of being reported");
                }
            }
            throw new ScenarioFailure(when + ": the WAL directory gained files " + after.keySet() + " (before " + before.keySet() + ")");
        }
    }

    /** Dužina oštećenog fajla se nikad ne smanjuje. */
    static void notShrunk(long before, long after, String when) {
        if (after < before) {
            throw new ScenarioFailure(when + ": the damaged WAL shrank from " + before + " to " + after
                    + " bytes: a complete damaged frame was cut as if it were a torn tail");
        }
    }

    /** Spremnost ostaje 503 NODE_NOT_READY, bez ijednog dozvoljenog uspešnog odgovora. */
    static void notReady(KvClient.Response r, String requestId, String what) {
        ScenarioSupport.expectError(r, requestId, 503, "NODE_NOT_READY", what);
    }

    // ---------------- CP1-WAL-004: ubrizgane greške dopisivanja i force-a ----------------

    /** Odgovor na mutaciju čiji je I/O ubrizgano pao: nikad uspeh; STORAGE_IO ili NODE_NOT_READY, ne 4xx ni 504. */
    static void failedMutation(KvClient.Attempt a, String requestId, String what) {
        if (a.response() == null) {
            throw new ScenarioFailure(what + ": the connection was lost (" + a.failure() + "); the node must stay alive in FAILED and "
                    + "answer with an error instead");
        }
        KvClient.Response r = a.response();
        if (r.status() == 200) {
            throw new ScenarioFailure(what + ": the mutation was confirmed with HTTP 200 although its WAL I/O failed");
        }
        boolean storage = r.status() == 500 && "STORAGE_IO".equals(r.errorCode());
        boolean notReady = r.status() == 503 && "NODE_NOT_READY".equals(r.errorCode());
        if (!storage && !notReady) {
            throw new ScenarioFailure(what + ": expected a storage or not-ready error (500 STORAGE_IO / 503 NODE_NOT_READY) but got "
                    + r.status() + " " + r.errorCode());
        }
        if (!"ERROR".equals(r.field("status")) || !requestId.equals(r.field("requestId"))) {
            throw new ScenarioFailure(what + ": the error envelope must have status ERROR and echo the request id");
        }
    }

    /** GET kandidata posle otkaza: odbijen (503) ili odsutan (404), ali nikad vidljiv (200). */
    static void candidateNotVisible(KvClient.Response r, String requestId, String what) {
        if (r.status() == 200) {
            throw new ScenarioFailure(what + ": the candidate is visible in the live process although its WAL I/O failed");
        }
        boolean refused = r.status() == 503 && "NODE_NOT_READY".equals(r.errorCode());
        boolean absent = r.status() == 404 && "NOT_FOUND".equals(r.errorCode());
        if (!refused && !absent) {
            throw new ScenarioFailure(what + ": expected 503 NODE_NOT_READY or 404 NOT_FOUND, got " + r.status() + " " + r.errorCode());
        }
    }

    /** Ranije potvrđena vrednost se tokom otkaza ili ne servira (503) ili je tačna; nikad drugačija. */
    static void baseNeverWrong(KvClient.Response r, String requestId, byte[] expected, String what) {
        if (r.status() == 503 && "NODE_NOT_READY".equals(r.errorCode())) {
            return;
        }
        ScenarioSupport.expectValue(r, requestId, expected, what);
    }

    /** Naredna mutacija posle otkaza: odbijena (503 NODE_NOT_READY), nikad uspešna. */
    static void laterMutationRefused(KvClient.Attempt a, String requestId, String what) {
        if (a.response() == null) {
            throw new ScenarioFailure(what + ": the connection was lost (" + a.failure() + "); the FAILED node must answer");
        }
        if (a.response().status() == 200) {
            throw new ScenarioFailure(what + ": a later mutation was accepted after the WAL write path failed: it would be appended behind "
                    + "an uncertain end of the log");
        }
        ScenarioSupport.expectError(a.response(), requestId, 503, "NODE_NOT_READY", what);
    }

    /** Očekivani priraštaji WAL brojača jednog podslučaja (od epohe reseta). */
    record WalDelta(long appendAttempts, long appendsCompleted, long forceAttempts, long forcesSucceeded, long bytesWritten) {
    }

    /** Poređenje sa stvarnim priraštajima; {@code actual} je mapa ime brojača → razlika. */
    static void walDelta(Map<String, Long> actual, WalDelta expected, String what) {
        check(actual, "walAppendAttempts", expected.appendAttempts(), what);
        check(actual, "walAppendsCompleted", expected.appendsCompleted(), what);
        check(actual, "walForceAttempts", expected.forceAttempts(), what);
        check(actual, "walForcesSucceeded", expected.forcesSucceeded(), what);
        check(actual, "walBytesWritten", expected.bytesWritten(), what);
    }

    private static void check(Map<String, Long> actual, String counter, long expected, String what) {
        Long v = actual.get(counter);
        if (v == null || v != expected) {
            throw new ScenarioFailure(what + ": " + counter + " grew by " + v + ", expected " + expected);
        }
    }

    /** Opaženo GET stanje posle restarta: 200 daje bajtove, 404 NOT_FOUND je {@code null}; sve ostalo je neuspeh. */
    static byte[] observedValue(KvClient.Response r, String requestId, String what) {
        if (r.status() == 200) {
            ScenarioSupport.expectOk(r, requestId, what);
            return r.valueBytes();
        }
        ScenarioSupport.expectNotFound(r, requestId, what);
        return null;
    }

    /**
     * Inspector pre oporavka kada je poslednji okvir KOMPLETAN (ubrizgan otkaz force-a): segment je {@code VALID}, bez
     * prekinutog završetka, sa tačnim brojem okvira, najvećim rednim brojem i veličinom.
     */
    static void validInspection(InspectTool.Result r, String walFile, long records, long maxSequence, long sizeBytes) {
        requireJson(r, "inspect wal");
        if (r.exitCode() != 0 || !"VALID".equals(r.json().get("status"))) {
            throw new ScenarioFailure("inspect wal must report VALID (all frames complete), got " + r.json().get("status")
                    + " exit " + r.exitCode());
        }
        Map<String, Object> seg = segment(r.json(), walFile);
        if (!"VALID".equals(seg.get("classification")) || seg.get("tornTail") != null) {
            throw new ScenarioFailure("segment " + walFile + " must be VALID without a torn tail, got " + seg.get("classification"));
        }
        expectLong(seg, "recordCount", records, "number of complete frames");
        expectLong(seg, "maxSequence", maxSequence, "highest sequence in the log");
        expectLong(seg, "sizeBytes", sizeBytes, "file size");
        expectLong(seg, "validLength", sizeBytes, "the whole file is valid");
    }

    /** Okviri iz {@code inspect wal --frames} počinju tačno na pomerajima koje je formula izračunala, sa ispravnim zbirom. */
    static void framesAtOffsets(InspectTool.Result r, String walFile, List<WalFiles.Frame> expected) {
        requireJson(r, "inspect wal --frames");
        List<?> frames = list(segment(r.json(), walFile).get("frames"), "frames");
        if (frames.size() != expected.size()) {
            throw new ScenarioFailure("inspect reports " + frames.size() + " frames, the layout formula gives " + expected.size());
        }
        for (int i = 0; i < expected.size(); i++) {
            Map<String, Object> f = obj(frames.get(i), "frames[" + i + "]");
            WalFiles.Frame e = expected.get(i);
            expectLong(f, "offset", e.offset(), "frame " + i + " offset from the 30+k+v formula");
            expectLong(f, "totalLength", e.length(), "frame " + i + " length from the 30+k+v formula");
            if (!"OK".equals(f.get("checksum")) || !Boolean.FALSE.equals(f.get("damaged"))) {
                throw new ScenarioFailure("frame " + i + " must be complete and undamaged before any change: " + f.get("checksum"));
            }
        }
    }

    // ---------------- pomoćne ----------------

    private static void requireJson(InspectTool.Result r, String what) {
        if (r.json() == null) {
            throw new ScenarioFailure(what + " printed no JSON document (exit " + r.exitCode() + "): " + r.stderr().strip());
        }
    }

    private static Map<String, Object> segment(Map<String, Object> inspectJson, String file) {
        for (Object o : list(inspectJson.get("segments"), "segments")) {
            Map<String, Object> seg = obj(o, "segments[]");
            if (file.equals(seg.get("file"))) {
                return seg;
            }
        }
        List<Object> names = list(inspectJson.get("segments"), "segments").stream().map(s -> obj(s, "segments[]").get("file")).toList();
        throw new ScenarioFailure("inspect wal does not list " + file + " (listed: " + names + ")");
    }

    private static void expectLong(Map<String, Object> m, String field, long expected, String meaning) {
        long actual = num(m.get(field), field);
        if (actual != expected) {
            throw new ScenarioFailure(field + " is " + actual + ", expected " + expected + " (" + meaning + ")");
        }
    }
}
