// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.Random;
import kr.danpung.dnative.HostLaneLibrary;
import kr.danpung.dnative.DLanesBridge;

/** Replay the complete message parser, including unchanged rows and public rejection reasons. */
public final class HostCpBlobTest {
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
        int why = DanpungCpLaneSet.parse(new Group(entries), data, info);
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
            int why = DanpungCpLaneSet.parse(new Group(new Item[]{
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
        int[] scratch = DLanesBridge.cpLaneBuffer();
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
        if (DLanesBridge.cpLaneBuffer() != null) throw new AssertionError("fuse");
        String expected = diagnostic();
        String old = new HostCpBlobTest().replay();
        if (!EXPECTED.equals(old)) throw new AssertionError("Java " + old);
        library.expect(false);
        library.enable(true);
        nativeContract();
        if (!expected.equals(diagnostic())) throw new AssertionError("diagnostic fields");
        String actual = new HostCpBlobTest().replay();
        library.expect(true);
        if (!old.equals(actual)) throw new AssertionError("JNI " + actual);
        System.out.println(actual);
    }
}
