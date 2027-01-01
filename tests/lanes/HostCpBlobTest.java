// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import kr.danpung.dnative.DLanesProbe;

import static kr.danpung.DanpungCpLaneSet.*;
import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import kr.danpung.dnative.HostLaneLibrary;
import kr.danpung.dnative.DLanesBridge;

/** Replay the complete message parser, including unchanged rows and public rejection reasons. */
public final class HostCpBlobTest {
    // The pre-port TLV decoder is a host-only oracle, independent of JNI.
    private static final class Original {
        private static final int I_RECV = 0, I_WHY = 1, I_UNK = 2, I_UID = 3, I_ULEN = 4, I_WID = 5, I_LANES = 6, I_ITEMS = 7, I_SIZE = 8;
        private static int u16(byte[] b, int at) {
            return ((b[at] & 255) << 8) | (b[at + 1] & 255);
        }

        /** Big-endian value of width 1, 2 or 4; signed sign-extends by the width. */
        static int value(byte[] b, int at, int width, boolean signed) {
            if (width == 1) return signed ? b[at] : b[at] & 255;
            if (width == 2) return signed ? (short) u16(b, at) : u16(b, at);
            return ((b[at] & 255) << 24) | ((b[at + 1] & 255) << 16) | ((b[at + 2] & 255) << 8) | (b[at + 3] & 255);
        }

        private static void unknown(int[] info, int itemId, int length) {
            if (info[I_UNK]++ == 0) {
                info[I_UID] = itemId < 0 || itemId > 65535 ? 65535 : itemId;
                info[I_ULEN] = length;
            }
        }

        private static int[] head(int[] values, int n) {
            if (n == 0) return null;
            int[] out = new int[n];
            System.arraycopy(values, 0, out, 0, n);
            return out;
        }

        /**
         * One lane blob: inner big-endian TLVs (u16 length including the 4-byte header, u16 id). Ids 0 position
         * (at most once, value unused), 1 status (unsigned, once), 2 angle and 3 highlight angle (signed by width,
         * each at most three). Widths 1, 2, 4; unknown ids are counted, not read. Returns a WHY code or 0 and writes
         * the four cpLane words at data[4 * lane].
         */
        static int lane(byte[] blob, int[] data, int lane, int[] info) {
            int p = 0, status = -1, positions = 0, position = -1, na = 0, nh = 0;
            int[] angles = new int[MAX_ANGLES], highlights = new int[MAX_ANGLES];
            while (p < blob.length) {
                if (blob.length - p < 4) return WHY_TRAILING;
                int length = u16(blob, p), inner = u16(blob, p + 2);
                if (length < 4) return WHY_SHORT;
                if (length > blob.length - p) return WHY_OVERRUN;
                int at = p + 4, width = length - 4;
                p += length;
                if (inner > 3) { unknown(info, inner, length); continue; }
                if (width != 1 && width != 2 && width != 4) return WHY_WIDTH;
                info[I_WID] |= width;
                switch (inner) {
                    case 0:
                        if (++positions > 1) return WHY_POSITION;
                        position = value(blob, at, width, false); // stage 11 only, never a decision
                        break;
                    case 1:
                        if (status != -1) return WHY_DUPLICATE;
                        status = value(blob, at, width, false);
                        if (status < 0) status = Integer.MAX_VALUE;
                        break;
                    case 2:
                        if (na == MAX_ANGLES) return WHY_ANGLES;
                        angles[na++] = value(blob, at, width, true);
                        break;
                    default:
                        if (nh == MAX_ANGLES) return WHY_ANGLES;
                        highlights[nh++] = value(blob, at, width, true);
                        break;
                }
            }
            int[] row = na + nh == 0 ? null : kr.danpung.dnative.LaneReference.cpLane(new int[] {1, 0, 0, 0}, head(angles, na), head(highlights, nh), status);
            boolean valid = row != null && row.length >= 4 && (row[0] & DanpungLane.CP_INFO) != 0 && (row[0] & DanpungLane.CP_INVALID) == 0;

            DanpungCpInput.laneRaw(lane, status, position, angles, 0, na, highlights, 0, nh, valid);
            if (na + nh == 0) return WHY_NOARROW;
            if (!valid) return WHY_INVALID;
            System.arraycopy(row, 0, data, 4 * lane, 4);
            DanpungCpInput.lane(lane, status, na, nh);
            return 0;
        }

        static int parse(Object group, int[] data, int[] info) {
            info[I_RECV] = RECV_NONE;
            try {
                int n = DanpungCpRoute.number(group, "getItemCnt");
                info[I_ITEMS] = n;
                if (n < 0) return WHY_READ;
                if (n > MAX_ITEMS) return WHY_ITEMS;
                boolean indexed = false;
                int lanes = 0;
                for (int i = 0; i < n; i++) {
                    Object entry = DanpungCpRoute.item(group, i);
                    if (entry == null) return WHY_READ;
                    int top = DanpungCpRoute.number(entry, "getItemId");
                    if (top == 0 || top == 3) continue;
                    if (top != 1 && top != 2) { unknown(info, top, -1); continue; }
                    boolean blobType = DanpungCpRoute.number(entry, "getItemParamType") == TYPE_BYTES;
                    byte[] blob = blobType ? (byte[]) DanpungCpRoute.call(entry, "getItemByteArray") : null;
                    if (blob != null && blob.length > MAX_BLOB) return WHY_BLOB;
                    if (top == 1) {
                        if (indexed) return WHY_DUPLICATE;
                        indexed = true;
                        int w = blob == null ? 0 : blob.length;
                        int v = w == 1 || w == 2 || w == 4 ? value(blob, 0, w, false) : -1;
                        info[I_RECV] = v >= 0 && v <= 65535 ? v : RECV_BAD;
                        continue;
                    }
                    if (!blobType) return WHY_TYPE;
                    if (blob == null) return WHY_READ;
                    if (lanes == MAX_LANES) return WHY_LANES;
                    int why = lane(blob, data, lanes, info);
                    if (why != 0) return why;
                    lanes++;
                }
                info[I_LANES] = lanes;
                return 0;
            } catch (Throwable t) {
                return WHY_READ;
            }
        }

    }

    private static boolean compareOriginal;
    private static int decode(Group group, int[] data, int[] info) {
        return compareOriginal ? Original.parse(group, data, info) : DanpungCpLaneSet.parse(group, data, info);
    }

    private static final String EXPECTED = "58353 3a16f67388fc28d5caa4e43867d2ed68eeb76c6dbf1d3a54dcfd4562bbfe3d92";
    private final MessageDigest hash = MessageDigest.getInstance("SHA-256");
    private int count;

    public static final class Item {
        final int id, type;
        final byte[] bytes;
        int reads;
        Item(int id, int type, byte[] bytes) { this.id = id; this.type = type; this.bytes = bytes; }
        public int getItemId() { return id; }
        public int getItemParamType() { return type; }
        public byte[] getItemByteArray() { reads++; return bytes; }
        public int[] getItemIntArray() { throw new AssertionError("wrong parameter type"); }
    }

    public static final class Group {
        final Item[] items;
        Group(Item[] items) { this.items = items; }
        public int getItemCnt() { return items.length; }
        public Object getObjItem(int at) { return items[at]; }
    }

    private HostCpBlobTest() throws Exception { }

    private void mix(int x) {
        for (int i = 0; i < 32; i += 8) hash.update((byte)(x >>> i));
    }

    private void message(Item... entries) {
        byte[][] original = new byte[entries.length][];
        for (int i = 0; i < entries.length; i++) {
            Item it = entries[i];
            if (it == null) continue;
            it.reads = 0;
            if (it.bytes != null) original[i] = it.bytes.clone();
        }
        int[] data = new int[32], info = new int[8];
        Arrays.fill(data, 0x234521);
        info[3] = info[4] = -1;
        int why = decode(new Group(entries), data, info);
        mix(why);
        for (int x : data) mix(x);
        for (int x : info) mix(x);
        for (int i = 0; i < entries.length; i++) {
            Item it = entries[i];
            if (it == null) continue;
            if (!Arrays.equals(original[i], it.bytes) || it.reads > 1
                    || (it.type != 11 || it.id != 1 && it.id != 2) && it.reads != 0)
                throw new AssertionError("touching unrelated data");
            mix(it.reads);
        }
        count++;
    }

    private static Item lane(byte[] b) { return new Item(2, 11, b); }
    private static void put(ByteArrayOutputStream b, int id, int width, int v) {
        b.write((width + 4) >>> 8); b.write(width + 4); b.write(id >>> 8); b.write(id);
        for (int n = width - 1; n >= 0; --n) b.write(v >>> (n * 8));
    }

    private static byte[] record(int width, int status, int angle, int hi, int pos) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        put(b, 0, width, pos);
        put(b, 1, width, status);
        put(b, 3, width, hi);
        put(b, 2, width, angle);
        return b.toByteArray();
    }

    private String replay() {
        Item ok = lane(record(2, 2, 0, -45, 3));
        message(); message((Item)null); message(lane(null));
        message(new Item(2, 1, null)); message(new Item(0, 11, null), new Item(3, 11, null));
        message(new Item(1, 11, new byte[]{1}), new Item(1, 11, new byte[]{1}));
        message(new Item(65538, 11, null), ok, lane(new byte[]{0,4,-1,-1,0,3,0,1}));
        message(lane(new byte[4097]));
        byte[] max = new byte[4096];
        for (int i = 0; i < max.length; i += 4) { max[i + 1] = 4; max[i + 3] = 5; }
        message(lane(max));
        for (int n = 1; n <= 9; n++) {
            Item[] entries = new Item[n];
            for (int i = 0; i < n; i++) entries[i] = lane(record(2, i, i, i * 41, i));
            message(entries);
        }
        for (int width : new int[]{1, 2, 4}) for (int status : new int[]{-1, 0, 1, 2, 254, 255, Integer.MIN_VALUE})
            for (int angle = -182; angle <= 362; angle++) {
                message(lane(record(width, status, angle, 0, -1)));
                message(lane(record(width, status, 0, angle, 7)));
                message(lane(record(width, status, angle, angle, 0)));
            }
        Random r = new Random(0x5204);
        for (int i = 0; i < 24000; i++) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            int n = r.nextInt(12);
            for (int j = 0; j < n; j++) {
                int id = r.nextInt(8);
                if (id > 4) id = r.nextBoolean() ? 2 : 3;
                if (id == 4) id = 4 + r.nextInt(65532);
                int width = i % 3 == 0 ? r.nextInt(6) : 1 << r.nextInt(3);
                put(b, id, width, j % 4 == 2 ? r.nextInt() : r.nextInt(541) - 180);
            }
            byte[] blob = b.toByteArray();
            if (i % 5 == 0 && blob.length != 0) blob[r.nextInt(blob.length)] ^= r.nextInt(256);
            if (i % 7 == 0) blob = Arrays.copyOf(blob, r.nextInt(blob.length + 1));
            message(ok, lane(blob));
        }
        StringBuilder s = new StringBuilder();
        for (byte b : hash.digest()) s.append(String.format(Locale.ROOT, "%02x", b & 255));
        return count + " " + s;
    }

    private static String diagnostic() {
        android.os.SystemProperties.P.put("sys.danpung.recent", 1);
        DanpungLog.reset();
        android.util.Log.LINES.clear();
        try {
            int why = decode(new Group(new Item[]{
                lane(record(2, 2, -45, 90, 5)), lane(record(4, 0, 1024, -90, 6))
            }), new int[32], new int[8]);
            if (why != DanpungCpLaneSet.WHY_INVALID) throw new AssertionError("invalid second row");
            StringBuilder b = new StringBuilder();
            for (String line : android.util.Log.LINES) {
                int start = line.indexOf("stage=");
                if (start >= 0) b.append(line.substring(start)).append('\n');
            }
            String s = b.toString();
            if (!s.contains("stage=11 index=0 st=2 pos=5 na=1 a0=-45 a1=32767 a2=32767 nh=1 h0=90")
                    || !s.contains("stage=5 index=0 status=2 angles=1 highlights=1")
                    || !s.contains("stage=11 index=1 st=0 pos=6 na=1 a0=1024")
                    || !s.contains("h0=-90 h1=32767 h2=32767 ok=0") || s.contains("stage=5 index=1"))
                throw new AssertionError("diagnostic " + s);
            return s;
        } finally {
            android.os.SystemProperties.P.clear();
            DanpungLog.reset();
            android.util.Log.LINES.clear();
        }
    }

    private static void nativeContract() {
        int[] scratch = DLanesProbe.cpLaneBuffer();
        byte[] input = record(2, 2, 0, -90, 2);
        if (scratch == null || scratch.length != 18
                || DLanesBridge.cpLaneRecord(input, scratch) != 0
                || scratch[0] != 0x10301 || scratch[1] != 1 || scratch[2] != 0x107
                || DLanesBridge.cpLaneRecord(new byte[0], scratch) != DanpungCpLaneSet.WHY_NOARROW
                || scratch[0] != 0 || scratch[1] != 0 || scratch[2] != 0 || scratch[3] != 0)
            throw new AssertionError("stale row or absent library");
        Arrays.fill(scratch, 318);
        if (DLanesBridge.cpLaneRecord(new byte[4097], scratch) != -1 || scratch[0] != 318
                || DLanesBridge.cpLaneRecord(input, new int[0]) != -1
                || DLanesBridge.cpLaneRecord(input, new int[17]) != -1
                || DLanesBridge.cpLaneRecord(input, new int[19]) != -1
                || DLanesBridge.cpLaneRecord(null, scratch) != -1
                || DLanesBridge.cpLaneRecord(input, null) != -1)
            throw new AssertionError("JNI bounds");
    }

    public static void main(String[] args) throws Exception {
        HostLaneLibrary library = new HostLaneLibrary(args[0]);
        library.enable(false);
        if (DLanesProbe.cpLaneBuffer() != null) throw new AssertionError("fuse");
        int[] data = new int[32];
        Arrays.fill(data, 99);
        int rejected = DanpungCpLaneSet.parse(new Group(new Item[]{
                new Item(2, 11, new byte[]{0,5,0,2,0})}), data, new int[8]);
        if (rejected != WHY_READ || data[0] != 99) throw new AssertionError("no row without DLanes");
        compareOriginal = true;
        String old = new HostCpBlobTest().replay();
        if (!EXPECTED.equals(old)) throw new AssertionError("Java " + old);
        library.expect(false);
        library.enable(true);
        // The old parser above still executes with the native encoder off.
        // Both diagnostic rows use the actual file/incident logging gate.
        String expected = diagnostic();
        compareOriginal = false;
        nativeContract();
        if (!expected.equals(diagnostic())) throw new AssertionError("diagnostic fields");
        String actual = new HostCpBlobTest().replay();
        library.expect(true);
        if (!old.equals(actual)) throw new AssertionError("JNI " + actual);
        System.out.println(actual);
    }
}
