// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import kr.danpung.dnative.DCarPlayBridge;
import kr.danpung.dnative.HostDCarPlayBridgeTest;

/**
 * Host-only stream AEAD (RFC 8439 ChaCha20-Poly1305) and uiSync protocol engine
 * mirroring {@code d-danpung-cp} ({@code chacha_poly.rs}, {@code bplist.rs}, {@code ui_sync.rs}).
 * Compiled only in {@code tests/}; never included in production DEX builds.
 */
public final class CpStreamBridgeFixture implements HostDCarPlayBridgeTest.StreamEngine {
    public static final int MAX_PAYLOAD = 0x4000;
    public static final int HEADER_BYTES = 2;
    public static final int TAG_BYTES = 16;
    public static final int FRAME_OVERHEAD = HEADER_BYTES + TAG_BYTES;
    public static final int STEP_HEADER_BYTES = 8;

    private static final class SlotState {
        final Object readLock = new Object();
        final Object writeLock = new Object();
        final int[] readKey = new int[8];
        final int[] writeKey = new int[8];
        long readCount;
        long writeCount;
        boolean readActive;
        boolean writeActive;

        void init(byte[] keys64) {
            synchronized (readLock) {
                synchronized (writeLock) {
                    clearLocked();
                    if (keys64 != null) {
                        int[] rk = ChaChaPoly.words(keys64, 0, 8);
                        int[] wk = ChaChaPoly.words(keys64, 32, 8);
                        System.arraycopy(rk, 0, readKey, 0, 8);
                        System.arraycopy(wk, 0, writeKey, 0, 8);
                        Arrays.fill(rk, 0);
                        Arrays.fill(wk, 0);
                        readActive = true;
                        writeActive = true;
                    }
                }
            }
        }

        private void clearLocked() {
            Arrays.fill(readKey, 0);
            Arrays.fill(writeKey, 0);
            readCount = 0L;
            writeCount = 0L;
            readActive = false;
            writeActive = false;
        }

        int seal(byte[] plain, int plainOff, int plainLen, byte[] out, int outOff) {
            synchronized (writeLock) {
                if (!writeActive) return -1;
                long frames = plainLen == 0 ? 1L : ((long) plainLen + MAX_PAYLOAD - 1L) / MAX_PAYLOAD;
                long totalLen = (long) plainLen + frames * FRAME_OVERHEAD;
                if (totalLen > (long) (out.length - outOff) || totalLen > Integer.MAX_VALUE) {
                    return -1;
                }
                if (writeCount < 0L && Long.compareUnsigned(writeCount, Long.MAX_VALUE - frames) > 0) {
                    // Prevent unsigned 64-bit counter wraparound.
                    if (Long.compareUnsigned(writeCount + frames, writeCount) < 0) return -1;
                }
                byte[] src = (plain == out && plainLen > 0)
                        ? Arrays.copyOfRange(plain, plainOff, plainOff + plainLen)
                        : plain;
                int srcBase = (src == plain) ? plainOff : 0;

                if (plainLen == 0) {
                    byte[] head = { 0, 0 };
                    byte[] sealed = ChaChaPoly.seal(writeKey, ChaChaPoly.nonce(writeCount), head, 0, 0, head);
                    out[outOff] = 0;
                    out[outOff + 1] = 0;
                    System.arraycopy(sealed, 0, out, outOff + 2, TAG_BYTES);
                    writeCount++;
                    return FRAME_OVERHEAD;
                }

                int cursor = outOff;
                long count = writeCount;
                for (int pos = 0; pos < plainLen; pos += MAX_PAYLOAD) {
                    int n = Math.min(MAX_PAYLOAD, plainLen - pos);
                    byte[] head = { (byte) n, (byte) (n >>> 8) };
                    byte[] sealed = ChaChaPoly.seal(writeKey, ChaChaPoly.nonce(count), src, srcBase + pos, n, head);
                    out[cursor] = head[0];
                    out[cursor + 1] = head[1];
                    System.arraycopy(sealed, 0, out, cursor + HEADER_BYTES, n + TAG_BYTES);
                    count++;
                    cursor += HEADER_BYTES + n + TAG_BYTES;
                }
                writeCount = count;
                return cursor - outOff;
            }
        }

        int open(byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff) {
            synchronized (readLock) {
                if (!readActive || sealedLen < FRAME_OVERHEAD) return -1;
                int n = (sealed[sealedOff] & 0xff) | ((sealed[sealedOff + 1] & 0xff) << 8);
                if (n > MAX_PAYLOAD || sealedLen != HEADER_BYTES + n + TAG_BYTES) return -1;
                if (out.length - outOff < n) return -1;
                if (readCount == -1L) return -1; // u64::MAX checked_add(1) overflow guard

                byte[] frame = (sealed == out)
                        ? Arrays.copyOfRange(sealed, sealedOff, sealedOff + sealedLen)
                        : sealed;
                int base = (frame == sealed) ? sealedOff : 0;

                int rc = ChaChaPoly.openInto(
                        readKey,
                        ChaChaPoly.nonce(readCount),
                        frame,
                        base + HEADER_BYTES,
                        n,
                        frame,
                        base,
                        HEADER_BYTES,
                        out,
                        outOff);
                if (rc < 0) {
                    Arrays.fill(out, outOff, outOff + n, (byte) 0);
                    return -1;
                }
                readCount++;
                return n;
            }
        }
    }

    private final SlotState slot0 = new SlotState();
    private final SlotState slot1 = new SlotState();
    private final SlotState slot3 = new SlotState();
    private final Object uiSyncLock = new Object();
    private final UiSync uiSync = new UiSync();

    public static void install() {
        HostDCarPlayBridgeTest.installStreams(new CpStreamBridgeFixture());
    }

    public static void uninstall() {
        HostDCarPlayBridgeTest.installStreams(null);
    }

    private SlotState slot(int id) {
        if (id == 0) return slot0;
        if (id == 1) return slot1;
        if (id == 3) return slot3;
        return null;
    }

    @Override
    public int cipherInit(int slot, byte[] keys64) {
        SlotState target = slot(slot);
        if (target == null) return -1;
        if (keys64 != null && keys64.length != DCarPlayBridge.KEY_BYTES) return -1;
        target.init(keys64);
        return 0;
    }

    @Override
    public int cipherSeal(int slot, byte[] plain, int plainOff, int plainLen, byte[] out, int outOff) {
        SlotState target = slot(slot);
        if (target == null || plain == null || out == null
                || plainOff < 0 || plainLen < 0 || plainOff > plain.length - plainLen
                || outOff < 0 || outOff > out.length) {
            return -1;
        }
        return target.seal(plain, plainOff, plainLen, out, outOff);
    }

    @Override
    public int cipherOpen(int slot, byte[] sealed, int sealedOff, int sealedLen, byte[] out, int outOff) {
        SlotState target = slot(slot);
        if (target == null || sealed == null || out == null
                || sealedOff < 0 || sealedLen < FRAME_OVERHEAD || sealedOff > sealed.length - sealedLen
                || outOff < 0 || outOff > out.length) {
            return -1;
        }
        return target.open(sealed, sealedOff, sealedLen, out, outOff);
    }

    @Override
    public int uiSyncStep(int op, byte[] in, int inOff, int inLen, byte[] out) {
        synchronized (uiSyncLock) {
            if (op == 0) {
                uiSync.reopen();
                return 0;
            }
            if (op != 1 || in == null || out == null
                    || inOff < 0 || inLen < 0 || inOff > in.length - inLen
                    || out.length < STEP_HEADER_BYTES) {
                return -1;
            }
            byte[] msg = (inOff == 0 && inLen == in.length) ? in : Arrays.copyOfRange(in, inOff, inOff + inLen);
            return uiSync.step(msg, out);
        }
    }
}

/**
 * Host-test RFC 8439 ChaCha20-Poly1305 AEAD and AirPlay DataStream framing matching {@code chacha_poly.rs}.
 */
final class ChaChaPoly {
    static final int MAX_PAYLOAD = 0x4000;

    private final int[] readKey, writeKey;
    private long readCount, writeCount;

    ChaChaPoly(byte[] readKey, byte[] writeKey) {
        this.readKey = words(readKey, 0, 8);
        this.writeKey = words(writeKey, 0, 8);
    }

    int open(byte[] in, int len, ByteArrayOutputStream plain) {
        int at = 0;
        while (len - at >= 2) {
            int n = (in[at] & 0xff) | ((in[at + 1] & 0xff) << 8);
            if (n > MAX_PAYLOAD) return -1;
            if (len - at < 2 + n + 16) break;
            byte[] out = open(readKey, nonce(readCount), in, at + 2, n, in, at, 2);
            if (out == null) return -1;
            plain.write(out, 0, out.length);
            readCount++;
            at += 2 + n + 16;
        }
        return at;
    }

    byte[] seal(byte[] plain) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0;
        do {
            int n = Math.min(MAX_PAYLOAD, plain.length - i);
            byte[] head = { (byte) n, (byte) (n >>> 8) };
            byte[] sealed = seal(writeKey, nonce(writeCount++), plain, i, n, head);
            out.write(head, 0, 2);
            out.write(sealed, 0, sealed.length);
            i += MAX_PAYLOAD;
        } while (i < plain.length);
        return out.toByteArray();
    }

    static int[] nonce(long count) {
        return new int[] { 0, (int) count, (int) (count >>> 32) };
    }

    static int[] words(byte[] b, int off, int n) {
        int[] w = new int[n];
        for (int i = 0; i < n; i++) {
            int p = off + 4 * i;
            w[i] = (b[p] & 0xff)
                    | ((b[p + 1] & 0xff) << 8)
                    | ((b[p + 2] & 0xff) << 16)
                    | ((b[p + 3] & 0xff) << 24);
        }
        return w;
    }

    static void block(int[] key, int counter, int[] nonce, byte[] out) {
        int[] s = {
            0x61707865, 0x3320646e, 0x79622d32, 0x6b206574,
            key[0], key[1], key[2], key[3], key[4], key[5], key[6], key[7],
            counter, nonce[0], nonce[1], nonce[2]
        };
        int[] x = s.clone();
        for (int r = 0; r < 10; r++) {
            quarter(x, 0, 4, 8, 12); quarter(x, 1, 5, 9, 13); quarter(x, 2, 6, 10, 14); quarter(x, 3, 7, 11, 15);
            quarter(x, 0, 5, 10, 15); quarter(x, 1, 6, 11, 12); quarter(x, 2, 7, 8, 13); quarter(x, 3, 4, 9, 14);
        }
        for (int i = 0; i < 16; i++) {
            int v = x[i] + s[i];
            out[4 * i] = (byte) v;
            out[4 * i + 1] = (byte) (v >>> 8);
            out[4 * i + 2] = (byte) (v >>> 16);
            out[4 * i + 3] = (byte) (v >>> 24);
        }
        Arrays.fill(x, 0);
    }

    private static void quarter(int[] x, int a, int b, int c, int d) {
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] ^ x[a], 16);
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] ^ x[c], 12);
        x[a] += x[b]; x[d] = Integer.rotateLeft(x[d] ^ x[a], 8);
        x[c] += x[d]; x[b] = Integer.rotateLeft(x[b] ^ x[c], 7);
    }

    static void xor(int[] key, int counter, int[] nonce, byte[] in, int off, int n, byte[] out, int outOff) {
        byte[] ks = new byte[64];
        try {
            for (int i = 0; i < n; i += 64) {
                block(key, counter++, nonce, ks);
                int chunk = Math.min(64, n - i);
                for (int j = 0; j < chunk; j++) {
                    out[outOff + i + j] = (byte) (in[off + i + j] ^ ks[j]);
                }
            }
        } finally {
            Arrays.fill(ks, (byte) 0);
        }
    }

    static byte[] seal(int[] key, int[] nonce, byte[] plain, int off, int n, byte[] aad) {
        byte[] out = new byte[n + 16];
        xor(key, 1, nonce, plain, off, n, out, 0);
        byte[] tag = tag(key, nonce, aad, 0, aad.length, out, 0, n);
        System.arraycopy(tag, 0, out, n, 16);
        return out;
    }

    static byte[] open(int[] key, int[] nonce, byte[] in, int off, int n, byte[] aad, int aadOff, int aadLen) {
        byte[] out = new byte[n];
        if (openInto(key, nonce, in, off, n, aad, aadOff, aadLen, out, 0) < 0) {
            return null;
        }
        return out;
    }

    static int openInto(int[] key, int[] nonce, byte[] in, int off, int n,
                        byte[] aad, int aadOff, int aadLen, byte[] out, int outOff) {
        if (in == null || out == null || aad == null
                || off < 0 || n < 0 || off > in.length - (n + 16)
                || aadOff < 0 || aadLen < 0 || aadOff > aad.length - aadLen
                || outOff < 0 || outOff > out.length - n) {
            return -1;
        }
        byte[] expected = tag(key, nonce, aad, aadOff, aadLen, in, off, n);
        int diff = 0;
        for (int i = 0; i < 16; i++) {
            diff |= (expected[i] ^ in[off + n + i]) & 0xff;
        }
        Arrays.fill(expected, (byte) 0);
        if (diff != 0) {
            Arrays.fill(out, outOff, outOff + n, (byte) 0);
            return -1;
        }
        xor(key, 1, nonce, in, off, n, out, outOff);
        return n;
    }

    static byte[] poly1305Mac(byte[] otk32, byte[] msg) {
        LimbPoly1305 p = new LimbPoly1305(otk32);
        p.updateRawMessage(msg, 0, msg.length);
        return p.finish();
    }

    static byte[] tag(int[] key, int[] nonce, byte[] aad, int aadOff, int aadLen, byte[] c, int cOff, int cLen) {
        byte[] otkBlock = new byte[64];
        try {
            block(key, 0, nonce, otkBlock);
            LimbPoly1305 p = new LimbPoly1305(otkBlock);
            p.updatePadded16(aad, aadOff, aadLen);
            p.updatePadded16(c, cOff, cLen);
            byte[] lens = new byte[17];
            long al = aadLen;
            long cl = cLen;
            for (int i = 0; i < 8; i++) {
                lens[i] = (byte) (al >>> (8 * i));
                lens[8 + i] = (byte) (cl >>> (8 * i));
            }
            lens[16] = 1;
            p.block17(lens);
            return p.finish();
        } finally {
            Arrays.fill(otkBlock, (byte) 0);
        }
    }

    /** 5x26-bit limb constant-time Poly1305 matching {@code d-danpung-cp/src/chacha_poly.rs}. */
    private static final class LimbPoly1305 {
        private int r0, r1, r2, r3, r4;
        private int s1, s2, s3, s4;
        private int h0, h1, h2, h3, h4;
        private int pad0, pad1, pad2, pad3;

        LimbPoly1305(byte[] otk) {
            int b0 = otk[0] & 0xff, b1 = otk[1] & 0xff, b2 = otk[2] & 0xff, b3 = otk[3] & 15;
            int b4 = otk[4] & 252, b5 = otk[5] & 0xff, b6 = otk[6] & 0xff, b7 = otk[7] & 15;
            int b8 = otk[8] & 252, b9 = otk[9] & 0xff, b10 = otk[10] & 0xff, b11 = otk[11] & 15;
            int b12 = otk[12] & 252, b13 = otk[13] & 0xff, b14 = otk[14] & 0xff, b15 = otk[15] & 15;

            int t0 = b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
            int t1 = b4 | (b5 << 8) | (b6 << 16) | (b7 << 24);
            int t2 = b8 | (b9 << 8) | (b10 << 16) | (b11 << 24);
            int t3 = b12 | (b13 << 8) | (b14 << 16) | (b15 << 24);

            r0 = t0 & 0x03ffffff;
            r1 = ((t0 >>> 26) | (t1 << 6)) & 0x03ffffff;
            r2 = ((t1 >>> 20) | (t2 << 12)) & 0x03ffffff;
            r3 = ((t2 >>> 14) | (t3 << 18)) & 0x03ffffff;
            r4 = t3 >>> 8;

            s1 = r1 * 5;
            s2 = r2 * 5;
            s3 = r3 * 5;
            s4 = r4 * 5;

            pad0 = le32(otk, 16);
            pad1 = le32(otk, 20);
            pad2 = le32(otk, 24);
            pad3 = le32(otk, 28);
        }

        private static int le32(byte[] b, int at) {
            return (b[at] & 0xff)
                    | ((b[at + 1] & 0xff) << 8)
                    | ((b[at + 2] & 0xff) << 16)
                    | ((b[at + 3] & 0xff) << 24);
        }

        void block17(byte[] block) {
            int w0 = le32(block, 0);
            int w1 = le32(block, 4);
            int w2 = le32(block, 8);
            int w3 = le32(block, 12);
            int hi = block[16] & 0xff;

            long lh0 = (this.h0 + (w0 & 0x03ffffff)) & 0xffffffffL;
            long lh1 = (this.h1 + (((w0 >>> 26) | (w1 << 6)) & 0x03ffffff)) & 0xffffffffL;
            long lh2 = (this.h2 + (((w1 >>> 20) | (w2 << 12)) & 0x03ffffff)) & 0xffffffffL;
            long lh3 = (this.h3 + (((w2 >>> 14) | (w3 << 18)) & 0x03ffffff)) & 0xffffffffL;
            long lh4 = (this.h4 + ((w3 >>> 8) | (hi << 24))) & 0xffffffffL;

            long lr0 = r0 & 0xffffffffL, lr1 = r1 & 0xffffffffL, lr2 = r2 & 0xffffffffL;
            long lr3 = r3 & 0xffffffffL, lr4 = r4 & 0xffffffffL;
            long ls1 = s1 & 0xffffffffL, ls2 = s2 & 0xffffffffL, ls3 = s3 & 0xffffffffL, ls4 = s4 & 0xffffffffL;

            long d0 = lh0 * lr0 + lh1 * ls4 + lh2 * ls3 + lh3 * ls2 + lh4 * ls1;
            long d1 = lh0 * lr1 + lh1 * lr0 + lh2 * ls4 + lh3 * ls3 + lh4 * ls2;
            long d2 = lh0 * lr2 + lh1 * lr1 + lh2 * lr0 + lh3 * ls4 + lh4 * ls3;
            long d3 = lh0 * lr3 + lh1 * lr2 + lh2 * lr1 + lh3 * lr0 + lh4 * ls4;
            long d4 = lh0 * lr4 + lh1 * lr3 + lh2 * lr2 + lh3 * lr1 + lh4 * lr0;

            long c = d0 >>> 26;
            int out0 = ((int) d0) & 0x03ffffff;

            long d1c = d1 + c;
            c = d1c >>> 26;
            int out1 = ((int) d1c) & 0x03ffffff;

            long d2c = d2 + c;
            c = d2c >>> 26;
            int out2 = ((int) d2c) & 0x03ffffff;

            long d3c = d3 + c;
            c = d3c >>> 26;
            int out3 = ((int) d3c) & 0x03ffffff;

            long d4c = d4 + c;
            c = d4c >>> 26;
            int out4 = ((int) d4c) & 0x03ffffff;

            long out0Wide = (out0 & 0xffffffffL) + c * 5L;
            out0 = ((int) out0Wide) & 0x03ffffff;
            out1 += (int) (out0Wide >>> 26);

            this.h0 = out0;
            this.h1 = out1;
            this.h2 = out2;
            this.h3 = out3;
            this.h4 = out4;
        }

        void updatePadded16(byte[] data, int off, int len) {
            byte[] block = new byte[17];
            for (int pos = 0; pos < len; pos += 16) {
                Arrays.fill(block, (byte) 0);
                int chunk = Math.min(16, len - pos);
                System.arraycopy(data, off + pos, block, 0, chunk);
                block[16] = 1;
                block17(block);
            }
        }

        void updateRawMessage(byte[] data, int off, int len) {
            byte[] block = new byte[17];
            for (int pos = 0; pos < len; pos += 16) {
                Arrays.fill(block, (byte) 0);
                int chunk = Math.min(16, len - pos);
                System.arraycopy(data, off + pos, block, 0, chunk);
                block[chunk] = 1;
                block17(block);
            }
        }

        byte[] finish() {
            int lh0 = this.h0, lh1 = this.h1, lh2 = this.h2, lh3 = this.h3, lh4 = this.h4;

            int c = lh1 >>> 26;
            lh1 &= 0x03ffffff;
            lh2 += c;
            c = lh2 >>> 26;
            lh2 &= 0x03ffffff;
            lh3 += c;
            c = lh3 >>> 26;
            lh3 &= 0x03ffffff;
            lh4 += c;
            c = lh4 >>> 26;
            lh4 &= 0x03ffffff;
            lh0 += c * 5;
            c = lh0 >>> 26;
            lh0 &= 0x03ffffff;
            lh1 += c;

            int g0 = lh0 + 5;
            c = g0 >>> 26;
            g0 &= 0x03ffffff;
            int g1 = lh1 + c;
            c = g1 >>> 26;
            g1 &= 0x03ffffff;
            int g2 = lh2 + c;
            c = g2 >>> 26;
            g2 &= 0x03ffffff;
            int g3 = lh3 + c;
            c = g3 >>> 26;
            g3 &= 0x03ffffff;
            int g4 = lh4 + c - (1 << 26);

            int selectG = (g4 >>> 31) - 1;
            g0 &= selectG;
            g1 &= selectG;
            g2 &= selectG;
            g3 &= selectG;
            g4 &= selectG;
            int selectH = ~selectG;
            lh0 = (lh0 & selectH) | g0;
            lh1 = (lh1 & selectH) | g1;
            lh2 = (lh2 & selectH) | g2;
            lh3 = (lh3 & selectH) | g3;
            lh4 = (lh4 & selectH) | g4;

            long w0 = ((long) lh0 | ((long) lh1 << 26)) & 0xffffffffL;
            long w1 = (((long) lh1 >>> 6) | ((long) lh2 << 20)) & 0xffffffffL;
            long w2 = (((long) lh2 >>> 12) | ((long) lh3 << 14)) & 0xffffffffL;
            long w3 = (((long) lh3 >>> 18) | ((long) lh4 << 8)) & 0xffffffffL;

            long f = w0 + (pad0 & 0xffffffffL);
            int t0 = (int) f;
            f = w1 + (pad1 & 0xffffffffL) + (f >>> 32);
            int t1 = (int) f;
            f = w2 + (pad2 & 0xffffffffL) + (f >>> 32);
            int t2 = (int) f;
            f = w3 + (pad3 & 0xffffffffL) + (f >>> 32);
            int t3 = (int) f;

            r0 = r1 = r2 = r3 = r4 = 0;
            s1 = s2 = s3 = s4 = 0;
            pad0 = pad1 = pad2 = pad3 = 0;

            byte[] out = new byte[16];
            putLe32(out, 0, t0);
            putLe32(out, 4, t1);
            putLe32(out, 8, t2);
            putLe32(out, 12, t3);
            return out;
        }

        private static void putLe32(byte[] out, int at, int v) {
            out[at] = (byte) v;
            out[at + 1] = (byte) (v >>> 8);
            out[at + 2] = (byte) (v >>> 16);
            out[at + 3] = (byte) (v >>> 24);
        }
    }
}

/**
 * Host-test binary property list ({@code bplist00}) codec matching {@code d-danpung-cp/src/bplist.rs}.
 */
final class Bplist {
    static final Charset ASCII = Charset.forName("US-ASCII");
    static final Charset UTF8 = Charset.forName("UTF-8");
    static final Charset UTF16 = Charset.forName("UTF-16BE");
    static final int MAX_OBJECTS = 100000;
    static final int DEFAULT_BUDGET_BYTES = 262144;
    static final int MAX_DECODED_BYTES = 8 * 1024 * 1024;
    static final int MAX_DEPTH = 64;

    private final byte[] b;
    private final int offsetSize, refSize, count, tableAt;
    private final int[] path = new int[MAX_DEPTH + 1];
    private int visits;
    private int bytesLeft;

    private Bplist(byte[] b, int byteBudget) {
        if (b == null || b.length < 40 || !"bplist00".equals(new String(b, 0, 8, ASCII))) {
            throw new IllegalArgumentException("not a bplist00");
        }
        this.b = b;
        this.bytesLeft = byteBudget;
        int t = b.length - 32;
        offsetSize = b[t + 6] & 0xff;
        refSize = b[t + 7] & 0xff;
        long n = be(t + 8, 8), top = be(t + 16, 8), table = be(t + 24, 8);
        if (offsetSize < 1 || offsetSize > 8 || refSize < 1 || refSize > 8
                || n < 1 || n > MAX_OBJECTS || top < 0 || top >= n
                || table < 8 || table > t - n * offsetSize) {
            throw new IllegalArgumentException("bad bplist trailer");
        }
        count = (int) n;
        tableAt = (int) table;
    }

    static Object decode(byte[] b) {
        return decode(b, MAX_DECODED_BYTES);
    }

    static Object decode(byte[] b, int byteBudget) {
        if (byteBudget < 0 || byteBudget > MAX_DECODED_BYTES) {
            throw new IllegalArgumentException("bad decode budget");
        }
        try {
            Bplist p = new Bplist(b, byteBudget);
            long top = p.be(b.length - 16, 8);
            return p.object(top, 0);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(e.toString());
        }
    }

    private void charge(long bytes) {
        if (bytes < 0 || bytes > bytesLeft) {
            throw new IllegalArgumentException("bplist decode budget exceeded");
        }
        bytesLeft -= (int) bytes;
    }

    private long be(int at, int n) {
        if (n < 1 || n > 8 || at < 0 || at > b.length - n) {
            throw new IllegalArgumentException("short bplist integer");
        }
        long v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | (b[at + i] & 0xff);
        return v;
    }

    private Object object(long ref, int depth) {
        if (ref < 0 || ref >= count) throw new IllegalArgumentException("bad object ref");
        int idx = (int) ref;
        int checkDepth = Math.min(depth, path.length);
        for (int i = 0; i < checkDepth; i++) {
            if (path[i] == idx) throw new IllegalArgumentException("bplist cycle");
        }
        if (depth > MAX_DEPTH || ++visits > MAX_OBJECTS) {
            throw new IllegalArgumentException("bad object ref");
        }
        charge(64);
        long offset = be(tableAt + idx * offsetSize, offsetSize);
        if (offset < 8 || offset >= tableAt) throw new IllegalArgumentException("bad object offset");
        int at = (int) offset;
        int marker = b[at] & 0xff, kind = marker >> 4, low = marker & 15;
        switch (kind) {
            case 0x0:
                if (low == 0) return null;
                if (low == 8) return Boolean.FALSE;
                if (low == 9) return Boolean.TRUE;
                throw new IllegalArgumentException("unknown bplist singleton");
            case 0x1: {
                if (low == 4) return wide(at + 1);
                if (low > 3) throw new IllegalArgumentException("int too wide");
                int w = 1 << low;
                if (at + 1 + w > tableAt) throw new IllegalArgumentException("short bplist integer");
                return be(at + 1, w);
            }
            case 0x2: {
                if (low != 2 && low != 3) throw new IllegalArgumentException("bad bplist real");
                int n = 1 << low;
                if (at + 1 + n > tableAt) throw new IllegalArgumentException("short bplist real");
                return n == 4
                        ? (double) Float.intBitsToFloat((int) be(at + 1, 4))
                        : Double.longBitsToDouble(be(at + 1, 8));
            }
            case 0x3:
                if (low != 3 || at + 9 > tableAt) throw new IllegalArgumentException("bad bplist date");
                return Double.longBitsToDouble(be(at + 1, 8));
            case 0x8: {
                int w = low + 1;
                if (w > 8 || at + 1 + w > tableAt) throw new IllegalArgumentException("bad bplist uid");
                return be(at + 1, w);
            }
        }
        int[] len = length(at, low);
        int start = len[1], n = len[0];
        switch (kind) {
            case 0x4:
                return copy(start, n);
            case 0x5:
                return asciiString(start, n);
            case 0x6:
                return string(start, n, 2, UTF16);
            case 0x7:
                return string(start, n, 1, UTF8);
            case 0xA: {
                if (n > MAX_OBJECTS || start > tableAt || n > (tableAt - start) / refSize) {
                    throw new IllegalArgumentException("short bplist array");
                }
                charge(8L * n);
                path[depth] = idx;
                List<Object> list = new ArrayList<Object>(n);
                for (int i = 0; i < n; i++) {
                    list.add(object(be(start + i * refSize, refSize), depth + 1));
                }
                return list;
            }
            case 0xD: {
                if (n > MAX_OBJECTS || start > tableAt || n > (tableAt - start) / (2 * refSize)) {
                    throw new IllegalArgumentException("short bplist dictionary");
                }
                charge(64L * n);
                path[depth] = idx;
                Map<String, Object> map = new LinkedHashMap<String, Object>();
                for (int i = 0; i < n; i++) {
                    Object k = object(be(start + i * refSize, refSize), depth + 1);
                    if (!(k instanceof String)) {
                        throw new IllegalArgumentException("bplist dictionary key must be a string");
                    }
                    map.put((String) k, object(be(start + (n + i) * refSize, refSize), depth + 1));
                }
                return map;
            }
        }
        throw new IllegalArgumentException("unknown bplist marker 0x" + Integer.toHexString(marker));
    }

    private long wide(int at) {
        if (at < 0 || at > tableAt - 16) throw new IllegalArgumentException("short bplist integer");
        long high = 0, low = 0;
        int middle = at + 8, end = at + 16;
        for (int i = at; i < middle; i++) high = (high << 8) | (b[i] & 0xff);
        for (int i = middle; i < end; i++) low = (low << 8) | (b[i] & 0xff);
        if (high != (low < 0 ? -1L : 0L)) throw new IllegalArgumentException("int out of range");
        return low;
    }

    private int[] length(int at, int low) {
        if (low != 15) return new int[] { low, at + 1 };
        if (at + 1 >= tableAt) throw new IllegalArgumentException("bad bplist length");
        int m = b[at + 1] & 0xff;
        if ((m >> 4) != 1) throw new IllegalArgumentException("bad bplist length");
        int shift = m & 15;
        if (shift > 3) throw new IllegalArgumentException("bplist length too wide");
        int w = 1 << shift;
        long n = be(at + 2, w);
        if (n < 0 || n > b.length) throw new IllegalArgumentException("bad bplist length");
        return new int[] { (int) n, at + 2 + w };
    }

    private byte[] copy(int at, int n) {
        if (at > tableAt || n > tableAt - at) throw new IllegalArgumentException("short bplist data");
        charge(n);
        byte[] d = new byte[n];
        System.arraycopy(b, at, d, 0, n);
        return d;
    }

    private String asciiString(int at, int n) {
        if (at > tableAt || n > tableAt - at) throw new IllegalArgumentException("short bplist string");
        for (int i = 0; i < n; i++) {
            if ((b[at + i] & 0x80) != 0) throw new IllegalArgumentException("non-ascii bplist string");
        }
        charge(4L * n);
        return new String(b, at, n, ASCII);
    }

    private String string(int at, int n, int width, Charset charset) {
        if (at > tableAt || n > (tableAt - at) / width) throw new IllegalArgumentException("short bplist string");
        charge(4L * n);
        return new String(b, at, n * width, charset);
    }

    static byte[] encode(Object top) {
        List<Object> flat = new ArrayList<Object>();
        flatten(top, flat);
        int n = flat.size(), ref = n < 256 ? 1 : n < 65536 ? 2 : 4;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('b');
        for (byte c : "plist00".getBytes(ASCII)) out.write(c);
        long[] offsets = new long[n];
        for (int i = 0; i < n; i++) {
            offsets[i] = out.size();
            write(out, flat.get(i), flat, i, ref);
        }
        long table = out.size();
        int off = table < 256 ? 1 : table < 65536 ? 2 : table < (1L << 32) ? 4 : 8;
        for (long o : offsets) put(out, o, off);
        for (int i = 0; i < 6; i++) out.write(0);
        out.write(off);
        out.write(ref);
        put(out, n, 8);
        put(out, 0, 8);
        put(out, table, 8);
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static void flatten(Object v, List<Object> flat) {
        flat.add(v);
        if (v instanceof Map) {
            for (Object k : ((Map<Object, Object>) v).keySet()) flatten(String.valueOf(k), flat);
            for (Object x : ((Map<Object, Object>) v).values()) flatten(x, flat);
        } else if (v instanceof List) {
            for (Object x : (List<Object>) v) flatten(x, flat);
        }
    }

    @SuppressWarnings("unchecked")
    private static int size(Object v) {
        int n = 1;
        if (v instanceof Map) {
            n += ((Map<Object, Object>) v).size();
            for (Object x : ((Map<Object, Object>) v).values()) n += size(x);
        } else if (v instanceof List) {
            for (Object x : (List<Object>) v) n += size(x);
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    private static void write(ByteArrayOutputStream out, Object v, List<Object> flat, int self, int ref) {
        if (v == null) {
            out.write(0x00);
        } else if (v instanceof Boolean) {
            out.write((Boolean) v ? 0x09 : 0x08);
        } else if (v instanceof Integer || v instanceof Long) {
            long x = ((Number) v).longValue();
            int w = x < 0 ? 8 : x < 256 ? 1 : x < 65536 ? 2 : x < (1L << 32) ? 4 : 8;
            out.write(0x10 | Integer.numberOfTrailingZeros(w));
            put(out, x, w);
        } else if (v instanceof Double || v instanceof Float) {
            out.write(0x23);
            put(out, Double.doubleToLongBits(((Number) v).doubleValue()), 8);
        } else if (v instanceof byte[]) {
            byte[] d = (byte[]) v;
            header(out, 0x40, d.length);
            out.write(d, 0, d.length);
        } else if (v instanceof String) {
            String s = (String) v;
            boolean ascii = true;
            for (int i = 0; i < s.length(); i++) ascii &= s.charAt(i) < 0x80;
            byte[] d = s.getBytes(ascii ? ASCII : UTF16);
            header(out, ascii ? 0x50 : 0x60, ascii ? d.length : d.length / 2);
            out.write(d, 0, d.length);
        } else if (v instanceof Map) {
            Map<Object, Object> m = (Map<Object, Object>) v;
            header(out, 0xD0, m.size());
            int at = self + 1;
            for (int i = 0; i < m.size(); i++) put(out, at++, ref);
            for (Object x : m.values()) {
                put(out, at, ref);
                at += size(x);
            }
        } else if (v instanceof List) {
            List<Object> l = (List<Object>) v;
            header(out, 0xA0, l.size());
            int at = self + 1;
            for (Object x : l) {
                put(out, at, ref);
                at += size(x);
            }
        } else {
            throw new IllegalArgumentException("can't write " + v.getClass().getName());
        }
    }

    private static void header(ByteArrayOutputStream out, int base, int n) {
        if (n < 15) {
            out.write(base | n);
            return;
        }
        out.write(base | 15);
        int w = n < 256 ? 1 : n < 65536 ? 2 : 4;
        out.write(0x10 | Integer.numberOfTrailingZeros(w));
        put(out, n, w);
    }

    private static void put(ByteArrayOutputStream out, long v, int w) {
        for (int i = w - 1; i >= 0; i--) out.write((int) (v >>> (8 * i)));
    }
}

/**
 * Host-test uiSync protocol engine matching {@code d-danpung-cp/src/ui_sync.rs} and {@code ThemeChannels}.
 */
final class UiSync {
    static final long RESET = 0, RESET_COMPLETE = 1, COMMAND = 2, COMMAND_ACK = 3, VERSION = 2;
    static final long GIVE_FOCUS = 0x07, REQUEST_FOCUS = 0x08, ALLOW_LAYOUT_CHANGE = 0x11;
    static final long PHONE_APPEARANCE = 0x13;
    static final long FOCUS_TOKEN = 4711;

    static final int PREF_UNREAD_NONE = -2, PREF_NONE = -1, PREF_OTHER = 9, PREF_MALFORMED = 99;

    long session, nextTx, lastRx, version;
    private long diagSeq;
    int phonePref = PREF_NONE;
    private boolean prefUnread;
    boolean ready, awaitingResetComplete;
    Object phoneId;
    Map<Object, Object> panel = new LinkedHashMap<Object, Object>();

    private int lastUiCode = -1;
    private int lastMapCode = -1;
    private boolean lastSawCmd19;
    private int lastCmdCode;

    void reopen() {
        session = nextTx = lastRx = version = 0;
        ready = awaitingResetComplete = false;
        phoneId = null;
        panel = new LinkedHashMap<Object, Object>();
    }

    private UiSync copyState() {
        UiSync c = new UiSync();
        c.session = session;
        c.nextTx = nextTx;
        c.lastRx = lastRx;
        c.version = version;
        c.diagSeq = diagSeq;
        c.phonePref = phonePref;
        c.prefUnread = prefUnread;
        c.ready = ready;
        c.awaitingResetComplete = awaitingResetComplete;
        c.phoneId = phoneId;
        c.panel = new LinkedHashMap<Object, Object>(panel);
        return c;
    }

    private void adoptState(UiSync s) {
        session = s.session;
        nextTx = s.nextTx;
        lastRx = s.lastRx;
        version = s.version;
        diagSeq = s.diagSeq;
        phonePref = s.phonePref;
        prefUnread = s.prefUnread;
        ready = s.ready;
        awaitingResetComplete = s.awaitingResetComplete;
        phoneId = s.phoneId;
        panel = s.panel;
    }

    /**
     * Direct {@code DCarPlayBridge.uiSyncStep(1, ...)} step format:
     * {@code out[0..8]} = {@code [pref, ready, resets, sawCmd19, uiCode, mapCode, replyCount, cmdCode]},
     * followed by {@code replyCount} frames of {@code [u32 LE len][opackBytes]}.
     */
    int step(byte[] message, byte[] out) {
        if (out == null || out.length < CpStreamBridgeFixture.STEP_HEADER_BYTES) return -1;
        UiSync staged = copyState();
        staged.prefUnread = false;
        List<byte[]> replies;
        try {
            replies = staged.handleInternal(message, Bplist.DEFAULT_BUDGET_BYTES, false);
        } catch (IllegalArgumentException bad) {
            return -1;
        }
        long total = CpStreamBridgeFixture.STEP_HEADER_BYTES;
        for (int i = 0; i < replies.size(); i++) {
            total += 4L + replies.get(i).length;
            if (total > out.length) return -1;
        }
        int takenPref = staged.takePhonePref();
        out[0] = (byte) takenPref;
        out[1] = (byte) (staged.ready ? 1 : 0);
        out[2] = (byte) Math.min(staged.session, 99L);
        out[3] = (byte) (staged.lastSawCmd19 ? 1 : 0);
        out[4] = (byte) staged.lastUiCode;
        out[5] = (byte) staged.lastMapCode;
        out[6] = (byte) replies.size();
        out[7] = (byte) staged.lastCmdCode;

        int cursor = CpStreamBridgeFixture.STEP_HEADER_BYTES;
        for (int i = 0; i < replies.size(); i++) {
            byte[] r = replies.get(i);
            int n = r.length;
            out[cursor] = (byte) n;
            out[cursor + 1] = (byte) (n >>> 8);
            out[cursor + 2] = (byte) (n >>> 16);
            out[cursor + 3] = (byte) (n >>> 24);
            cursor += 4;
            System.arraycopy(r, 0, out, cursor, n);
            cursor += n;
        }
        adoptState(staged);
        return cursor;
    }

    List<byte[]> handle(byte[] message) {
        return handleInternal(message, Bplist.MAX_DECODED_BYTES, true);
    }

    @SuppressWarnings("unchecked")
    private List<byte[]> handleInternal(byte[] message, int bplistBudget, boolean emitLog) {
        lastSawCmd19 = false;
        lastUiCode = -1;
        lastMapCode = -1;
        lastCmdCode = 0;

        List<byte[]> out = new ArrayList<byte[]>();
        Object f = OpackCodec.decode(message);
        if (!(f instanceof Map)) return out;
        Map<Object, Object> frame = (Map<Object, Object>) f;
        if (!"Cluster_Display".equals(frame.get("displayUUID"))) return out;
        Object d = frame.get("data");
        if (!(d instanceof byte[])) return out;
        Object h = Bplist.decode((byte[]) d, bplistBudget);
        if (!(h instanceof Map)) return out;
        Map<String, Object> header = (Map<String, Object>) h;
        panel = new LinkedHashMap<Object, Object>(frame);
        panel.remove("data");
        Long type = OpackCodec.asLong(header.get("type"));
        Long ssn = OpackCodec.asLong(header.get("ssn"));
        if (type != null && type == RESET) {
            if (awaitingResetComplete && nextTx == 2) return out;
            session++;
            nextTx = 1;
            lastRx = 0;
            ready = false;
            awaitingResetComplete = true;
            Object rawId = header.get("id");
            phoneId = (rawId instanceof List || rawId instanceof Map) ? null : rawId;
            Map<String, Object> extra = new LinkedHashMap<String, Object>();
            extra.put("version", VERSION);
            withId(extra);
            out.add(message(RESET, null, extra));
        } else if (ssn == null || ssn < 0 || ssn != session) {
            return out;
        } else if (type != null && type == RESET_COMPLETE && awaitingResetComplete) {
            awaitingResetComplete = false;
            ready = true;
            Long v = OpackCodec.asLong(header.get("version"));
            long rawVer = v == null ? 1L : v.longValue();
            version = rawVer <= 0L ? 0L : Math.min(rawVer, VERSION);
            lastRx = orLast(header.get("psn"));
            Map<String, Object> extra = new LinkedHashMap<String, Object>();
            extra.put("version", version);
            if (version >= 2) withId(extra);
            out.add(message(RESET_COMPLETE, null, extra));
            out.add(message(COMMAND, command(ALLOW_LAYOUT_CHANGE, "allow", Boolean.TRUE), null));
            out.add(message(COMMAND, command(GIVE_FOCUS, "tokenID", FOCUS_TOKEN), null));
        } else if (type != null && type == COMMAND && ready) {
            lastRx = orLast(header.get("psn"));
            boolean wantsFocus = followPhone(header, bplistBudget, emitLog);
            if (!Boolean.TRUE.equals(header.get("noAck"))) out.add(message(COMMAND_ACK, null, null));
            if (wantsFocus) out.add(message(COMMAND, command(GIVE_FOCUS, "tokenID", FOCUS_TOKEN), null));
        } else if (type != null && type == COMMAND_ACK) {
            lastRx = orLast(header.get("psn"));
        }
        return out;
    }

    private long orLast(Object psn) {
        Long p = OpackCodec.asLong(psn);
        return p == null ? lastRx : p;
    }

    @SuppressWarnings("unchecked")
    boolean followPhone(Map<String, Object> header) {
        return followPhone(header, Bplist.MAX_DECODED_BYTES, true);
    }

    @SuppressWarnings("unchecked")
    private boolean followPhone(Map<String, Object> header, int bplistBudget, boolean emitLog) {
        Object raw = header.get("data");
        if (!(raw instanceof byte[])) return false;
        Object c;
        try {
            c = Bplist.decode((byte[]) raw, bplistBudget);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (!(c instanceof Map)) return false;
        Map<String, Object> cmd = (Map<String, Object>) c;
        Long type = OpackCodec.asLong(cmd.get("type"));
        if (type == null) return false;
        long tv = type.longValue();
        lastCmdCode = tv <= 1L ? 1 : tv >= 255L ? 255 : (int) tv;
        if (tv == PHONE_APPEARANCE) {
            lastSawCmd19 = true;
            Object payload = cmd.get("data");
            int pref = preferenceCode(payload);
            if (pref != PREF_NONE) {
                phonePref = pref;
                prefUnread = true;
            }
            Map<?, ?> data = payload instanceof Map ? (Map<?, ?>) payload : null;
            int ui = appearanceCode(data, "uiAppearance");
            if (ui == -1) ui = appearanceCode(data, "appearance");
            lastUiCode = ui;
            lastMapCode = appearanceCode(data, "mapAppearance");
            if (emitLog) {
                logPhoneAppearance(lastUiCode, lastMapCode, pref);
            }
        }
        return tv == REQUEST_FOCUS;
    }

    static int preferenceCode(Object payload) {
        if (!(payload instanceof Map)) return PREF_NONE;
        Map<?, ?> data = (Map<?, ?>) payload;
        if (!data.containsKey("preference")) return PREF_NONE;
        Object value = data.get("preference");
        if (!(value instanceof Long) && !(value instanceof Integer)) return PREF_MALFORMED;
        long number = ((Number) value).longValue();
        return number >= 0 && number <= 2 ? (int) number : PREF_OTHER;
    }

    int takePhonePref() {
        if (!prefUnread) return PREF_UNREAD_NONE;
        prefUnread = false;
        return phonePref;
    }

    static int appearanceCode(Map<?, ?> data, String key) {
        if (data == null || !data.containsKey(key)) return -1;
        Object value = data.get(key);
        if (value instanceof Boolean) return (Boolean) value ? 1 : 0;
        Long number = OpackCodec.asLong(value);
        if (number != null && number >= 0 && number <= 9) return number.intValue();
        return 99;
    }

    private void logPhoneAppearance(int ui, int map, int pref) {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            int enabled = (Integer) props.getMethod("getInt", String.class, Integer.TYPE)
                    .invoke(null, "persist.danpung.log", 0);
            if (enabled != 1) return;
            if (++diagSeq == (1L << 31)) diagSeq = 1;
            Class.forName("android.util.Log").getMethod("i", String.class, String.class).invoke(null,
                    "DanpungTheme", "cpuisync v=1 seq=" + diagSeq + " cmd=19 ui=" + ui + " map=" + map
                            + (pref == PREF_NONE ? "" : " pref=" + pref));
        } catch (Throwable unavailable) {
        }
    }

    private void withId(Map<String, Object> fields) {
        if (phoneId != null) fields.put("id", phoneId);
    }

    static Map<String, Object> command(long type, String key, Object value) {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put(key, value);
        Map<String, Object> c = new LinkedHashMap<String, Object>();
        c.put("type", type);
        c.put("data", data);
        return c;
    }

    byte[] message(long kind, Map<String, Object> data, Map<String, Object> extra) {
        Map<String, Object> header = new LinkedHashMap<String, Object>();
        header.put("type", kind);
        header.put("ssn", session);
        header.put("psn", nextTx);
        header.put("asn", lastRx);
        if (extra != null) header.putAll(extra);
        if (data != null) header.put("data", Bplist.encode(data));
        nextTx++;
        Map<Object, Object> frame = new LinkedHashMap<Object, Object>(panel);
        frame.put("data", Bplist.encode(header));
        return OpackCodec.encode(frame);
    }
}
