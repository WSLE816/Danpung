// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import kr.danpung.dnative.DCarPlayBridge;

/** Bplist 0x14(16 B 정수)·MAX_DEPTH=64·자기참조, UiSync 0x13 "preference", VehicleState vsfollow v=1, DCarPlayBridge 스트림 AEAD·uiSyncStep. */
public final class BplistUiSyncTest {
    private static int assertions;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        assertions++;
    }

    /** bplist00 from raw objects (offset table of 1 byte, 1-byte refs). */
    static byte[] plist(List<byte[]> objects, int top) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('b');
        for (byte c : "plist00".getBytes(StandardCharsets.US_ASCII)) out.write(c);
        int[] offsets = new int[objects.size()];
        for (int i = 0; i < objects.size(); i++) {
            offsets[i] = out.size();
            byte[] o = objects.get(i);
            out.write(o, 0, o.length);
        }
        int table = out.size();
        int width = table < 256 ? 1 : 2;
        for (int o : offsets) {
            if (width == 2) out.write(o >>> 8);
            out.write(o);
        }
        for (int i = 0; i < 6; i++) out.write(0);
        out.write(width);
        out.write(1);
        long[] tail = {objects.size(), top, table};
        for (long v : tail) for (int i = 7; i >= 0; i--) out.write((int) (v >>> (8 * i)));
        return out.toByteArray();
    }

    static byte[] wide(long high, long low) {
        byte[] b = new byte[17];
        b[0] = 0x14;
        for (int i = 0; i < 8; i++) {
            b[1 + i] = (byte) (high >>> (56 - 8 * i));
            b[9 + i] = (byte) (low >>> (56 - 8 * i));
        }
        return b;
    }

    static boolean refused(byte[] data) {
        try {
            Bplist.decode(data);
            return false;
        } catch (IllegalArgumentException expected) {
            return true;
        }
    }

    static void wideIntegers() {
        check(Long.valueOf(0x0102030405060708L).equals(Bplist.decode(plist(Arrays.asList(wide(0, 0x0102030405060708L)), 0))),
                "0x14 with a zero high half");
        check(Long.valueOf(-2L).equals(Bplist.decode(plist(Arrays.asList(wide(-1L, -2L)), 0))), "0x14 sign-extended -2");
        check(Long.valueOf(Long.MAX_VALUE).equals(Bplist.decode(plist(Arrays.asList(wide(0, Long.MAX_VALUE)), 0))),
                "0x14 holds Long.MAX_VALUE");
        check(refused(plist(Arrays.asList(wide(0, Long.MIN_VALUE)), 0)), "2^63 is out of a long's range");
        check(refused(plist(Arrays.asList(wide(1, 0)), 0)), "2^64 is out of range");
        check(refused(plist(Arrays.asList(wide(-1L, 5L)), 0)), "a negative high half needs a negative low half");
        check(refused(plist(Arrays.asList(Arrays.copyOf(wide(0, 1), 9)), 0)), "a truncated 0x14 integer is refused");
        check(refused(plist(Arrays.asList(new byte[] {0x15, 0, 0, 0, 0, 0, 0, 0, 0}), 0)), "0x15 (32 B) stays refused");
        // A 0x14 value inside a dictionary, as uiSync may send it.
        byte[] dict = {(byte) 0xD1, 1, 2};
        byte[] key = {0x5A, 'p', 'r', 'e', 'f', 'e', 'r', 'e', 'n', 'c', 'e'};
        Object map = Bplist.decode(plist(Arrays.asList(dict, key, wide(0, 2)), 0));
        check(map instanceof Map && Long.valueOf(2).equals(((Map<?, ?>) map).get("preference")), "0x14 in a dictionary");
        // Ordinary 1..8 byte integers are unchanged.
        check(Long.valueOf(300).equals(Bplist.decode(Bplist.encode(300L))), "2-byte integer round trip");
        check(Long.valueOf(-7).equals(Bplist.decode(Bplist.encode(-7L))), "8-byte negative round trip");
    }

    /** depth nested one-element arrays around a leaf integer: object i -> object i + 1. */
    static byte[] nested(int depth) {
        List<byte[]> objects = new ArrayList<byte[]>();
        for (int i = 0; i < depth; i++) objects.add(new byte[] {(byte) 0xA1, (byte) (i + 1)});
        objects.add(new byte[] {0x10, 9});
        return plist(objects, 0);
    }

    static void depthBounds() {
        check(Bplist.MAX_DEPTH == 64, "MAX_DEPTH is 64");
        Object v = Bplist.decode(nested(64));
        int depth = 0;
        while (v instanceof List) {
            v = ((List<?>) v).get(0);
            depth++;
        }
        check(depth == 64 && Long.valueOf(9).equals(v), "64 levels decode");
        check(refused(nested(65)), "65 levels are refused");
        check(refused(plist(Arrays.asList(new byte[] {(byte) 0xA1, 0}), 0)), "a self-referencing array ends in an error");
        check(refused(plist(Arrays.asList(new byte[] {(byte) 0xA2, 0, 0}), 0)), "a doubly self-referencing array too");
        byte[] huge = {(byte) 0xAF, 0x12, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
        check(refused(plist(Arrays.asList(huge), 0)), "a claimed 2^31 element array is refused without allocating it");
    }

    static void sharedDataBudget() {
        byte[] data = new byte[130];
        data[0] = 0x4f;
        data[1] = 0x10;
        data[2] = 127;
        byte[] once = plist(Arrays.asList(new byte[] {(byte) 0xA1, 1}, data), 0);
        byte[] twice = plist(Arrays.asList(new byte[] {(byte) 0xA2, 1, 1}, data), 0);
        check(((List<?>) Bplist.decode(once, 384)).size() == 1, "one data value fits the small decode budget");
        check(((List<?>) Bplist.decode(twice)).size() == 2, "ordinary shared references remain valid");
        try {
            Bplist.decode(twice, 384);
            throw new AssertionError("the second materialization must also consume the budget");
        } catch (IllegalArgumentException expected) {
            check("bplist decode budget exceeded".equals(expected.getMessage()), "shared data consumes the budget per visit");
        }
    }

    static byte[] input(Object uuid, long type, long ssn, long psn, Map<String, Object> command) {
        return input(uuid, type, ssn, psn, command, false, null);
    }

    static byte[] input(Object uuid, long type, long ssn, long psn, Map<String, Object> command,
                        boolean noAck, String phoneId) {
        Map<String, Object> h = new LinkedHashMap<String, Object>(), frame = new LinkedHashMap<String, Object>();
        h.put("type", type);
        h.put("ssn", ssn);
        h.put("psn", psn);
        h.put("version", 2L);
        if (phoneId != null) h.put("id", phoneId);
        if (noAck) h.put("noAck", Boolean.TRUE);
        if (command != null) h.put("data", Bplist.encode(command));
        frame.put("displayUUID", uuid);
        frame.put("data", Bplist.encode(h));
        return OpackCodec.encode(frame);
    }

    static int appearance(UiSync s, Object payload) {
        Map<String, Object> cmd = new LinkedHashMap<String, Object>();
        cmd.put("type", 19L);
        if (payload != null) cmd.put("data", payload);
        List<byte[]> out = s.handle(input("Cluster_Display", UiSync.COMMAND, s.session, s.lastRx + 1, cmd));
        check(out.size() == 1, "0x13 is acknowledged");
        return s.takePhonePref();
    }

    static Map<String, Object> pref(Object value) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("preference", value);
        return m;
    }

    static void phonePreference() {
        UiSync s = new UiSync();
        s.reopen();
        check(s.handle(input("Cluster_Display", UiSync.RESET, 0, 1, null)).size() == 1, "reset");
        check(s.handle(input("Cluster_Display", UiSync.RESET_COMPLETE, 1, 2, null)).size() == 3 && s.ready, "ready");
        check(s.takePhonePref() == -2, "nothing before 0x13");
        check(appearance(s, pref(0L)) == 0, "automatic");
        check(s.takePhonePref() == -2, "read once");
        check(appearance(s, pref(1L)) == 1, "light");
        check(appearance(s, pref(2L)) == 2, "dark");
        check(appearance(s, pref(5L)) == UiSync.PREF_OTHER && appearance(s, pref(-1L)) == 9, "other integers are 9");
        check(appearance(s, pref("dark")) == UiSync.PREF_MALFORMED, "a string is 99");
        check(appearance(s, pref(Boolean.TRUE)) == 99 && appearance(s, pref(1.5)) == 99, "boolean and real are 99");
        Map<String, Object> legacy = new LinkedHashMap<String, Object>();
        legacy.put("uiAppearance", Boolean.TRUE);
        legacy.put("mapAppearance", 1L);
        check(appearance(s, legacy) == -2 && s.phonePref == 99, "no preference key: no new value, last one kept");
        check(appearance(s, "not a dictionary") == -2 && appearance(s, null) == -2, "payload without a dictionary");
        check(UiSync.preferenceCode(pref(2L)) == 2 && UiSync.preferenceCode(new LinkedHashMap<String, Object>()) == -1,
                "preferenceCode");
        // A 0x14-encoded preference from the phone.
        byte[] dict = {(byte) 0xD1, 1, 2};
        byte[] key = {0x5A, 'p', 'r', 'e', 'f', 'e', 'r', 'e', 'n', 'c', 'e'};
        check(UiSync.preferenceCode(Bplist.decode(plist(Arrays.asList(dict, key, wide(0, 1)), 0))) == 1,
                "0x14 preference 1");
    }

    static void followSummary() {
        List<Object> iids = new ArrayList<Object>(Arrays.<Object>asList(512L, 530L, 767L, 768L, 770L, 1024L, 1279L, 1280L,
                5L, "x", 511L));
        String line = VehicleState.followSummary(iids);
        check(line.equals("vsfollow v=1 total=11 c512=3 c1024=2 c768=2"), line);
        List<Object> many = new ArrayList<Object>();
        for (int i = 0; i < 200000; i++) many.add(Long.valueOf(512 + (i % 768)));
        String big = VehicleState.followSummary(many);
        check(big.equals("vsfollow v=1 total=99999 c512=66816 c1024=66560 c768=66624"), big);
        check(big.length() <= 120 && big.matches("[a-z0-9= ]+"), "numbers only and at most 120 bytes");
    }

    static void rfc8439Vectors() {
        // RFC 8439 Section 2.5.2 Poly1305 test vector
        byte[] polyKey = {
            (byte) 0x85, (byte) 0xd6, (byte) 0xbe, (byte) 0x78, (byte) 0x57, (byte) 0x55, (byte) 0x6d, (byte) 0x33,
            (byte) 0x7f, (byte) 0x44, (byte) 0x52, (byte) 0xfe, (byte) 0x42, (byte) 0xd5, (byte) 0x06, (byte) 0xa8,
            (byte) 0x01, (byte) 0x03, (byte) 0x80, (byte) 0x8a, (byte) 0xfb, (byte) 0x0d, (byte) 0xb2, (byte) 0xfd,
            (byte) 0x4a, (byte) 0xbf, (byte) 0xf6, (byte) 0xaf, (byte) 0x41, (byte) 0x49, (byte) 0xf5, (byte) 0x1b
        };
        byte[] polyMsg = "Cryptographic Forum Research Group".getBytes(StandardCharsets.US_ASCII);
        byte[] expectedMac = {
            (byte) 0xa8, (byte) 0x06, (byte) 0x1d, (byte) 0xc1, (byte) 0x30, (byte) 0x51, (byte) 0x36, (byte) 0xc6,
            (byte) 0xc2, (byte) 0x2b, (byte) 0x8b, (byte) 0xaf, (byte) 0x0c, (byte) 0x01, (byte) 0x27, (byte) 0xa9
        };
        check(Arrays.equals(ChaChaPoly.poly1305Mac(polyKey, polyMsg), expectedMac), "RFC 8439 2.5.2 Poly1305 vector");

        // RFC 8439 Section 2.8.2 ChaCha20-Poly1305 AEAD test vector
        byte[] aeadKeyBytes = new byte[32];
        for (int i = 0; i < 32; i++) aeadKeyBytes[i] = (byte) (0x80 + i);
        byte[] nonceBytes = { 0x07, 0x00, 0x00, 0x00, 0x40, 0x41, 0x42, 0x43, 0x44, 0x45, 0x46, 0x47 };
        byte[] aad = { 0x50, 0x51, 0x52, 0x53, (byte) 0xc0, (byte) 0xc1, (byte) 0xc2, (byte) 0xc3,
                       (byte) 0xc4, (byte) 0xc5, (byte) 0xc6, (byte) 0xc7 };
        byte[] pt = ("Ladies and Gentlemen of the class of '99: "
                + "If I could offer you only one tip for the future, sunscreen would be it.")
                .getBytes(StandardCharsets.US_ASCII);
        byte[] expectedTag = {
            (byte) 0x1a, (byte) 0xe1, (byte) 0x0b, (byte) 0x59, (byte) 0x4f, (byte) 0x09, (byte) 0xe2, (byte) 0x6a,
            (byte) 0x7e, (byte) 0x90, (byte) 0x2e, (byte) 0xcb, (byte) 0xd0, (byte) 0x60, (byte) 0x06, (byte) 0x91
        };
        int[] kw = ChaChaPoly.words(aeadKeyBytes, 0, 8);
        int[] nw = ChaChaPoly.words(nonceBytes, 0, 3);
        byte[] sealed = ChaChaPoly.seal(kw, nw, pt, 0, pt.length, aad);
        check(Arrays.equals(Arrays.copyOfRange(sealed, pt.length, pt.length + 16), expectedTag),
                "RFC 8439 2.8.2 AEAD tag");
        check(Arrays.equals(ChaChaPoly.open(kw, nw, sealed, 0, pt.length, aad, 0, aad.length), pt),
                "RFC 8439 2.8.2 AEAD decrypt");
    }

    static List<byte[]> parseStepReplies(byte[] buf, int totalBytes) {
        check(totalBytes >= 8, "step output >= 8 bytes");
        int count = buf[6] & 0xff;
        List<byte[]> replies = new ArrayList<byte[]>(count);
        int pos = 8;
        for (int i = 0; i < count; i++) {
            check(totalBytes - pos >= 4, "reply length header");
            int len = (buf[pos] & 0xff)
                    | ((buf[pos + 1] & 0xff) << 8)
                    | ((buf[pos + 2] & 0xff) << 16)
                    | ((buf[pos + 3] & 0xff) << 24);
            pos += 4;
            check(len >= 0 && len <= totalBytes - pos, "reply frame bounds");
            replies.add(Arrays.copyOfRange(buf, pos, pos + len));
            pos += len;
        }
        check(pos == totalBytes, "exact step output byte count");
        return replies;
    }

    @SuppressWarnings("unchecked")
    static void bridgeStreamAndUiSyncStep() {
        CpStreamBridgeFixture.install();
        try {
            // 1. Stream AEAD: round-trip, > 0x4000 multi-chunk sealing, and destination buffer zero-wipe on tag mismatch
            byte[] senderKeys = new byte[64];
            byte[] receiverKeys = new byte[64];
            for (int i = 0; i < 32; i++) {
                byte r = (byte) (0x10 + i);
                byte w = (byte) (0x90 + i);
                senderKeys[i] = r;
                senderKeys[32 + i] = w;
                receiverKeys[i] = w;
                receiverKeys[32 + i] = r;
            }
            check(DCarPlayBridge.streamCipherInit(0, senderKeys) == 0, "init sender slot 0");
            check(DCarPlayBridge.streamCipherInit(1, receiverKeys) == 0, "init receiver slot 1");

            // Empty frame (0 B plaintext -> 18 B frame)
            byte[] emptySealed = new byte[18];
            check(DCarPlayBridge.streamSeal(0, new byte[0], 0, 0, emptySealed, 0) == 18, "empty seal 18 B");
            check(DCarPlayBridge.streamOpen(1, emptySealed, 0, 18, new byte[0], 0) == 0, "empty open 0 B");

            // Single-frame round-trip with non-zero offsets
            byte[] msg = new byte[517];
            for (int i = 0; i < msg.length; i++) msg[i] = (byte) (i * 13 + 7);
            byte[] sealOut = new byte[10 + msg.length + 18];
            int sealedLen = DCarPlayBridge.streamSeal(0, msg, 5, 500, sealOut, 4);
            check(sealedLen == 518, "single chunk sealedLen 518");
            byte[] openOut = new byte[16 + 500];
            Arrays.fill(openOut, (byte) 0x77);
            int openedLen = DCarPlayBridge.streamOpen(1, sealOut, 4, sealedLen, openOut, 8);
            check(openedLen == 500, "single chunk openedLen 500");
            check(Arrays.equals(Arrays.copyOfRange(msg, 5, 505), Arrays.copyOfRange(openOut, 8, 508)),
                    "single chunk plaintext matches");
            check(openOut[7] == (byte) 0x77 && openOut[508] == (byte) 0x77, "surrounding guard bytes untouched");

            // Multi-chunk (> 0x4000) sealing: 2 * 0x4000 + 321 = 33089 B -> 3 frames
            int bigLen = 2 * CpStreamBridgeFixture.MAX_PAYLOAD + 321;
            byte[] bigPlain = new byte[bigLen];
            for (int i = 0; i < bigLen; i++) bigPlain[i] = (byte) ((i * 31) ^ (i >>> 8));
            byte[] bigSealed = new byte[bigLen + 3 * CpStreamBridgeFixture.FRAME_OVERHEAD];
            int bigSealedBytes = DCarPlayBridge.streamSeal(0, bigPlain, 0, bigLen, bigSealed, 0);
            check(bigSealedBytes == bigSealed.length, "multi-chunk > 0x4000 sealed 3 frames");

            byte[] reassembled = new byte[bigLen];
            int inCursor = 0;
            int outCursor = 0;
            int[] expectedChunkSizes = { 0x4000, 0x4000, 321 };
            for (int chunkIdx = 0; chunkIdx < expectedChunkSizes.length; chunkIdx++) {
                int wantChunk = expectedChunkSizes[chunkIdx];
                int hdrLen = (bigSealed[inCursor] & 0xff) | ((bigSealed[inCursor + 1] & 0xff) << 8);
                check(hdrLen == wantChunk, "chunk #" + chunkIdx + " 2-byte LE header == " + wantChunk);
                int fLen = 2 + wantChunk + 16;
                int got = DCarPlayBridge.streamOpen(1, bigSealed, inCursor, fLen, reassembled, outCursor);
                check(got == wantChunk, "chunk #" + chunkIdx + " opened " + wantChunk);
                inCursor += fLen;
                outCursor += got;
            }
            check(inCursor == bigSealedBytes && outCursor == bigLen && Arrays.equals(bigPlain, reassembled),
                    "multi-chunk > 0x4000 round-trip exact match");

            // Destination buffer zero-wipe on Poly1305 tag mismatch + non-advancing read counter
            byte[] secretPlain = "sensitive-carplay-control-payload-64-bytes-must-never-leak-out!!".getBytes(StandardCharsets.US_ASCII);
            check(secretPlain.length == 64, "64-byte test plaintext");
            byte[] validFrame = new byte[64 + 18];
            check(DCarPlayBridge.streamSeal(0, secretPlain, 0, 64, validFrame, 0) == 82, "seal 64-byte frame");
            byte[] tamperedFrame = validFrame.clone();
            tamperedFrame[81] ^= 0x01; // flip last bit of Poly1305 tag
            byte[] dst = new byte[80];
            Arrays.fill(dst, (byte) 0xAA);
            check(DCarPlayBridge.streamOpen(1, tamperedFrame, 0, 82, dst, 8) == -1,
                    "tampered Poly1305 tag rejected with -1");
            for (int i = 0; i < 8; i++) check(dst[i] == (byte) 0xAA, "prefix guard byte " + i + " preserved");
            for (int i = 8; i < 72; i++) check(dst[i] == 0, "destination byte " + i + " zero-wiped on tag mismatch");
            for (int i = 72; i < 80; i++) check(dst[i] == (byte) 0xAA, "suffix guard byte " + i + " preserved");

            // Untampered frame still opens because readCount did not advance on authentication failure
            check(DCarPlayBridge.streamOpen(1, validFrame, 0, 82, dst, 8) == 64,
                    "valid frame succeeds after rejected tampered frame");
            check(Arrays.equals(secretPlain, Arrays.copyOfRange(dst, 8, 72)), "decrypted 64 bytes match");

            // Null keys64 wipes slot
            check(DCarPlayBridge.streamCipherInit(0, null) == 0, "wipe slot 0");
            check(DCarPlayBridge.streamSeal(0, secretPlain, 0, 64, validFrame, 0) == -1, "wiped slot refuses seal");

            // 2. Direct DCarPlayBridge.uiSyncStep: reopen -> RESET -> RESET_COMPLETE -> 0x08 focus -> 0x13 preferences 0/1/2/9/99
            check(DCarPlayBridge.uiSyncStep(0, null, 0, 0, null) == 0, "uiSyncStep op=0 reopen");
            byte[] stepOut = new byte[4096];

            // RESET
            byte[] resetIn = input("Cluster_Display", UiSync.RESET, 0L, 1L, null, false, "iphone-id-1");
            int n = DCarPlayBridge.uiSyncStep(1, resetIn, 0, resetIn.length, stepOut);
            List<byte[]> replies = parseStepReplies(stepOut, n);
            check(stepOut[0] == -2 && stepOut[1] == 0 && stepOut[2] == 1 && stepOut[3] == 0
                    && stepOut[4] == -1 && stepOut[5] == -1 && stepOut[6] == 1 && stepOut[7] == 0,
                    "RESET metadata header");
            Map<Object, Object> r0 = (Map<Object, Object>) OpackCodec.decode(replies.get(0));
            Map<Object, Object> r0Hdr = (Map<Object, Object>) Bplist.decode((byte[]) r0.get("data"));
            check(Long.valueOf(0L).equals(OpackCodec.asLong(r0Hdr.get("type")))
                    && Long.valueOf(1L).equals(OpackCodec.asLong(r0Hdr.get("ssn")))
                    && "iphone-id-1".equals(r0Hdr.get("id")), "RESET reply carries ssn=1 and phone id");

            // RESET_COMPLETE
            byte[] rcIn = input("Cluster_Display", UiSync.RESET_COMPLETE, 1L, 2L, null);
            n = DCarPlayBridge.uiSyncStep(1, rcIn, 0, rcIn.length, stepOut);
            replies = parseStepReplies(stepOut, n);
            check(stepOut[0] == -2 && stepOut[1] == 1 && stepOut[2] == 1 && replies.size() == 3,
                    "RESET_COMPLETE ready=1 and 3 replies");
            Map<Object, Object> allowFrame = (Map<Object, Object>) OpackCodec.decode(replies.get(1));
            Map<Object, Object> allowHdr = (Map<Object, Object>) Bplist.decode((byte[]) allowFrame.get("data"));
            Map<Object, Object> allowCmd = (Map<Object, Object>) Bplist.decode((byte[]) allowHdr.get("data"));
            check(Long.valueOf(UiSync.ALLOW_LAYOUT_CHANGE).equals(OpackCodec.asLong(allowCmd.get("type")))
                    && Boolean.TRUE.equals(((Map<Object, Object>) allowCmd.get("data")).get("allow")),
                    "RESET_COMPLETE reply #1 is 0x11 allow=true");
            Map<Object, Object> focusFrame = (Map<Object, Object>) OpackCodec.decode(replies.get(2));
            Map<Object, Object> focusHdr = (Map<Object, Object>) Bplist.decode((byte[]) focusFrame.get("data"));
            Map<Object, Object> focusCmd = (Map<Object, Object>) Bplist.decode((byte[]) focusHdr.get("data"));
            check(Long.valueOf(UiSync.GIVE_FOCUS).equals(OpackCodec.asLong(focusCmd.get("type")))
                    && Long.valueOf(UiSync.FOCUS_TOKEN).equals(
                            OpackCodec.asLong(((Map<Object, Object>) focusCmd.get("data")).get("tokenID"))),
                    "RESET_COMPLETE reply #2 is 0x07 tokenID=4711");

            // 0x08 REQUEST_FOCUS command -> COMMAND_ACK + 0x07 GIVE_FOCUS (2 replies)
            Map<String, Object> reqFocus = new LinkedHashMap<String, Object>();
            reqFocus.put("type", Long.valueOf(UiSync.REQUEST_FOCUS));
            byte[] focusIn = input("Cluster_Display", UiSync.COMMAND, 1L, 3L, reqFocus);
            n = DCarPlayBridge.uiSyncStep(1, focusIn, 0, focusIn.length, stepOut);
            replies = parseStepReplies(stepOut, n);
            check(stepOut[0] == -2 && stepOut[1] == 1 && replies.size() == 2 && (stepOut[7] & 0xff) == 8,
                    "0x08 REQUEST_FOCUS emits ACK + GIVE_FOCUS and cmdCode=8");
            Map<Object, Object> giveAgainHdr = (Map<Object, Object>) Bplist.decode(
                    (byte[]) ((Map<Object, Object>) OpackCodec.decode(replies.get(1))).get("data"));
            Map<Object, Object> giveAgainCmd = (Map<Object, Object>) Bplist.decode((byte[]) giveAgainHdr.get("data"));
            check(Long.valueOf(UiSync.GIVE_FOCUS).equals(OpackCodec.asLong(giveAgainCmd.get("type"))),
                    "0x08 second reply is 0x07 GIVE_FOCUS");

            // 0x13 PHONE_APPEARANCE preferences 0, 1, 2, 9, 99
            Object[] prefInputs = { Long.valueOf(0L), Long.valueOf(1L), Long.valueOf(2L), Long.valueOf(7L), "dark" };
            int[] expectedPrefs = { 0, 1, 2, 9, 99 };
            long psn = 3L;
            for (int i = 0; i < prefInputs.length; i++) {
                psn++;
                Map<String, Object> cmd19 = new LinkedHashMap<String, Object>();
                cmd19.put("type", Long.valueOf(19L));
                cmd19.put("data", pref(prefInputs[i]));
                byte[] cmdIn = input("Cluster_Display", UiSync.COMMAND, 1L, psn, cmd19);
                n = DCarPlayBridge.uiSyncStep(1, cmdIn, 0, cmdIn.length, stepOut);
                replies = parseStepReplies(stepOut, n);
                check(stepOut[0] == expectedPrefs[i] && stepOut[1] == 1 && stepOut[3] == 1
                        && replies.size() == 1 && (stepOut[7] & 0xff) == 19,
                        "0x13 preference " + expectedPrefs[i]);
            }
        } finally {
            CpStreamBridgeFixture.uninstall();
        }
    }

    /** [P1-5] endSession() racing a new 7135 connection never wipes the newer connection's lane-3 cipher. */
    static void themeEndSessionRace() throws Exception {
        CpStreamBridgeFixture.install();
        java.net.Socket oldSock = new java.net.Socket();
        java.net.Socket newSock = new java.net.Socket();
        try {
            byte[] keys = new byte[64];
            for (int i = 0; i < 64; i++) keys[i] = (byte) (i + 1);
            byte[] sealed = new byte[64];
            ThemeChannels.Listener sync = new ThemeChannels.Listener(null, 7135, true);
            // Connection A is current and owns lane 3.
            sync.current = oldSock;
            int[] rc = new int[1];
            long genA = ThemeChannels.installSyncCipher(sync, oldSock, keys.clone(), rc);
            check(genA != 0L && rc[0] == 0, "connection A installs lane 3");
            // endSession() detaches A and captures A's generation ...
            long[] endGen = new long[1];
            check(sync.detachSession(endGen) == oldSock && endGen[0] == genA, "detach captures A and its generation");
            // ... then connection B is accepted and installs its own cipher before the old end resumes.
            sync.current = newSock;
            long genB = ThemeChannels.installSyncCipher(sync, newSock, keys.clone(), rc);
            check(genB > genA && rc[0] == 0, "connection B installs a newer generation");
            check(!ThemeChannels.retireSyncCipher(endGen[0]), "the resumed old end does not retire B");
            check(ThemeChannels.syncCipherGeneration() == genB, "lane generation stays B's (B's pump keeps running)");
            check(DCarPlayBridge.streamSeal(ThemeChannels.SYNC_LANE, new byte[0], 0, 0, sealed, 0) == 18,
                    "B's cipher is still installed");
            // A socket that is no longer current never installs (superseded accept).
            check(ThemeChannels.installSyncCipher(sync, oldSock, keys.clone(), rc) == 0L, "superseded socket");
            // B's own end retires exactly B.
            check(ThemeChannels.retireSyncCipher(genB), "B's end retires lane 3");
            check(ThemeChannels.syncCipherGeneration() == genB + 1L, "generation advanced once");
            check(DCarPlayBridge.streamSeal(ThemeChannels.SYNC_LANE, new byte[0], 0, 0, sealed, 0) < 0,
                    "lane 3 cipher wiped");
            // A full endSession() with no live connection is harmless and does not stall later installs.
            sync.current = null;
            sync.endSession();
            check(sync.current == null, "endSession leaves no socket");
        } finally {
            oldSock.close();
            newSock.close();
            CpStreamBridgeFixture.uninstall();
        }
    }

    /** [P1-5] Listener A's delayed run() finally cannot retire listener B's installed cipher. */
    static void themeListenerShutdownRace() throws Exception {
        CpStreamBridgeFixture.install();
        ThemeChannels.Listener oldListener = new ThemeChannels.Listener(null, 7135, true);
        ThemeChannels.Listener newListener = new ThemeChannels.Listener(null, 7135, true);
        java.net.Socket oldSock = new java.net.Socket();
        java.net.Socket newSock = new java.net.Socket();
        try {
            byte[] keys = new byte[64];
            Arrays.fill(keys, (byte) 7);
            int[] rc = new int[1];
            oldListener.current = oldSock;
            long genA = ThemeChannels.installSyncCipher(oldListener, oldSock, keys, rc);
            check(genA != 0L && rc[0] == 0, "listener A installs its cipher");
            oldListener.running = false;
            check(ThemeChannels.installSyncCipher(oldListener, oldSock, keys, rc) == 0L
                    && ThemeChannels.syncCipherGeneration() == genA,
                    "listener A cannot install after shutdown marks it stopped and before detach");
            oldListener.shutdown();
            check(oldSock.isClosed(), "listener A shutdown closes its socket");

            newListener.current = newSock;
            check(ThemeChannels.installSyncCipher(newListener, newSock, new byte[1], rc) == 0L && rc[0] < 0,
                    "failed cipher installation does not give the listener a generation");
            long genB = ThemeChannels.installSyncCipher(newListener, newSock, keys, rc);
            check(genB > genA && rc[0] == 0, "listener B installs after A's shutdown");
            // This is the cleanup call made by A's run() finally after its server wakes from close().
            oldListener.endSession();
            byte[] sealed = new byte[18];
            int sealedBytes = DCarPlayBridge.streamSeal(ThemeChannels.SYNC_LANE, new byte[0], 0, 0, sealed, 0);
            check(sealedBytes == 18, "listener B still seals a frame after A's finally, got " + sealedBytes);
            check(!newSock.isClosed() && ThemeChannels.syncCipherGeneration() == genB,
                    "listener A's finally leaves B's live socket and generation");

            newListener.endSession();
            check(newSock.isClosed() && DCarPlayBridge.streamSeal(
                    ThemeChannels.SYNC_LANE, new byte[0], 0, 0, sealed, 0) < 0,
                    "B's own end closes its socket and wipes its cipher");
        } finally {
            oldListener.shutdown();
            newListener.shutdown();
            oldSock.close();
            newSock.close();
            CpStreamBridgeFixture.uninstall();
        }
    }

    /** [P2-1] 45 ms kicks are answered at once while the 250 ms retry clock keeps ticking on the monotonic clock. */
    static void uiSyncPollClockKickStorm() {
        long now = 10_000L;
        ThemeChannels.PollClock clock = new ThemeChannels.PollClock(now);
        int timer = 0;
        int kicked = 0;
        long end = now + 2_000L;
        long nextKick = now + 45L;
        while (now < end) {
            long wait = clock.waitMs(now);
            long kickIn = nextKick - now;
            boolean kick = kickIn <= wait || wait == 0L && kickIn == 0L;
            now = now + (kick ? kickIn : wait);
            if (kick) nextKick = nextKick + 45L;
            int action = clock.onWake(now, kick);
            if (action == ThemeChannels.PollClock.TIMER) timer++;
            if (action == ThemeChannels.PollClock.KICKED) kicked++;
            check(action != ThemeChannels.PollClock.IDLE || !kick, "a kick is never dropped");
        }
        check(timer == 8, "2 s of 45 ms kicks still yields 8 timer polls (was " + timer + ")");
        check(kicked >= 30, "kicks are answered immediately (" + kicked + ")");
        // A spurious wake-up before the deadline polls nothing; a stall does not cause a catch-up burst.
        ThemeChannels.PollClock idle = new ThemeChannels.PollClock(0L);
        check(idle.onWake(100L, false) == ThemeChannels.PollClock.IDLE, "spurious wake-up is idle");
        check(idle.waitMs(100L) == 150L, "deadline kept on the monotonic clock");
        check(idle.onWake(5_000L, false) == ThemeChannels.PollClock.TIMER, "stalled deadline fires once");
        check(idle.onWake(5_001L, false) == ThemeChannels.PollClock.IDLE, "no catch-up burst after a stall");
        check(idle.waitMs(5_001L) == 249L, "next deadline one period after the stall");
    }

    static void sharedFraming() throws Exception {
        byte[] first = VsChannel.pack(VsChannel.SYNC,VsChannel.COMMAND,0xf000000100000007L,new byte[]{9,8,7});
        byte[] second = VsChannel.pack(VsChannel.REPLY,0,29,new byte[0]);
        VsChannel.Inbox in = new VsChannel.Inbox();
        for (int i=0;i<first.length;i++) {
            in.reserve(1);
            in.bytes[in.used++]=first[i];
            check(in.next()==(i+1==first.length),"partial packet");
        }
        check(in.header[2]==0xf0000001 && in.header[3]==7 && in.header[4]==7
                && Arrays.equals(in.body(),new byte[]{9,8,7}),"wire token and body");
        for(int i=0;i<2;i++){
            in.reserve(first.length+second.length);
            System.arraycopy(second,0,in.bytes,in.used,second.length);
            in.used+=second.length;
            System.arraycopy(first,0,in.bytes,in.used,first.length);
            in.used+=first.length;
            check(in.next() && in.length()==0 && in.header[4]==0 && in.header[2]==0 && in.header[3]==29,"reply never invokes a command");
            check(in.next() && in.length()==3 && in.header[4]==7 && !in.next(),"second coalesced frame");
        }
        in.reserve(32);
        in.used=32;
        in.bytes[0]=1;
        boolean failed=false;
        try { in.next(); } catch (java.io.IOException expected) { failed=true; }
        check(failed,"oversized packet");
    }

    static void sessionCountsStayWithTheirSocket() throws Exception {
        for (int i=0;i<2;i++) {
            ThemeChannels channels=new ThemeChannels(null);
            final ThemeChannels.Listener link=i==0?channels.cluster:channels.sync;
            ThemeChannels.Count prior=link.count;
            prior.messages=7;
            link.current=new java.net.Socket() {
                @Override public void close() throws java.io.IOException {
                    // A new accept is allowed after detaching the previous socket.
                    link.count.accepted++;
                    link.count.ready=1;
                    super.close();
                }
            };
            channels.endSession();
            check(link.count!=prior && prior.accepted==0 && link.count.accepted==1
                    && link.count.ready==1 && link.count.messages==0,
                    "listener handoff lost the next session's counters "+i);
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        wideIntegers();
        depthBounds();
        sharedDataBudget();
        phonePreference();
        followSummary();
        sharedFraming();
        rfc8439Vectors();
        bridgeStreamAndUiSyncStep();
        themeEndSessionRace();
        sessionCountsStayWithTheirSocket();
        themeListenerShutdownRace();
        uiSyncPollClockKickStorm();
        System.out.println("Bplist 0x14 and depth 64, UiSync 0x13 preference, vsfollow v=1, DCarPlayBridge stream AEAD & uiSyncStep: "
                + assertions + " checks");
    }
}
