// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.dtbt;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Binder 대역과 불완전한 프레임을 넣어 읽기 전용 동작을 확인한다. */
public final class DTbtFixture {
    static void check(boolean valid) {
        if (!valid) throw new AssertionError();
    }

    public static final class Handle {
        boolean alive = true;
        String descriptor = "com.hkmc.cluster.IClusterService";
        public boolean pingBinder() { return alive; }
        public boolean isBinderAlive() { return alive; }
        public String getInterfaceDescriptor() { return descriptor; }
    }

    public static class Wrapper {
        public Wrapper(Object context) { throw new AssertionError("no OEM instances"); }
        public void updateTBTInfo(int a,int b,float c,float d,int e,int f,int g,int h,int i) { throw new AssertionError(); }
        public void updateLaneInfo(byte[] v) { throw new AssertionError(); }
        public void updateRemainDis(int a,int b,int c,int d) { throw new AssertionError(); }
        public void updateCluDataNew_14(int a,int b,int c,int d,int e) { throw new AssertionError(); }
        public void updateTBTTrapInfoNew(NaviTbtTrapInfo v) { throw new AssertionError(); }
        public void updateTPTurnListNew(byte[] v) { throw new AssertionError(); }
        public static class NaviTbtTrapInfo {
            public int fixedSpeed, mobileSpeed, overSpeedAlarm, redlineSpeed, nonSpeed,
                    warningZone, curveWarning, mergeWarning, tollGateCurrency, tollGate, displayTG,
                    barGraphLevel, speedLimit, busSpeed, speedLimitType, speedLimitUnit, speedInfoType,
                    warningZone2, warningZone3, warningZone4, displayCountry, cameraSafetyAlert;
        }
    }

    public interface Partial {
        void updateNavigationTBTInfo(int a,int b,float c,float d,int e,int f,int g,int h,int i);
        void updateNavigationLaneInfo(byte[] v);
        void updateNavigationRemainDis(int a,int b,int c,int d);
        void updateNavigationCluDataNew_14(int a,int b,int c,int d,int e);
        void updateNavigationTBTTrapInfoNew(Wrapper.NaviTbtTrapInfo v);
    }
    public interface Service extends Partial { void updateTPTurnListNew(byte[] v); }
    public interface Wrong extends Partial { int updateTPTurnListNew(byte[] v); }

    private static ClusterProbe probe(Handle h, Class<?> service) {
        return ClusterProbe.check(h, Handle.class, Wrapper.class, service, Object.class);
    }

    // This seven-kind display is only a host fixture. The production
    // observer validates the exact same bytes and never submits a frame.
    static boolean map(int kind, byte[] payload, Record sink) {
        if (!TbtFrame.validate(kind, payload)) return false;
        if (sink == null) return true;
        ByteBuffer b = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN);
        switch (kind) {
            case TbtFrame.TBT:
                float direction = b.getFloat(8), distance = b.getFloat(12);
                sink.turn(b.getInt(0), b.getInt(4), direction, distance, b.getInt(16),
                        b.getInt(20), b.getInt(24), b.getInt(28), b.getInt(32));
                return true;
            case TbtFrame.LANE:
                sink.lanes(payload.clone());
                return true;
            case TbtFrame.REMAIN:
                sink.remain(b.getInt(), b.getInt(), b.getInt(), b.getInt());
                return true;
            case TbtFrame.CLU14:
                sink.junction(b.getInt(), b.getInt(), b.getInt(), b.getInt(), b.getInt());
                return true;
            case TbtFrame.TRAP:
                int[] fields = new int[ClusterProbe.TRAP_FIELDS.length];
                b.asIntBuffer().get(fields);
                sink.trap(fields);
                return true;
            case TbtFrame.TURNS:
                sink.turns(payload.clone());
                return true;
            case TbtFrame.AA: return true;
            default: return false;
        }
    }

    static final class Record {
        int writes;
        public void turn(int a,int b,float c,float d,int e,int f,int g,int h,int i) {
            check(a == 1 && b == 2 && c == -3.5f && d == 4.25f && e == 5 && f == 6 && g == 7 && h == 8 && i == 9);
            writes |= 1;
        }
        public void lanes(byte[] v) { check(v.length == 81 && v[80] == 2); v[0] = 0; writes |= 2; }
        public void remain(int a,int b,int c,int d) { check(a == 9 && b == 8 && c == 7 && d == 6); writes |= 4; }
        public void junction(int a,int b,int c,int d,int e) {
            check(a == 1 && b == 2 && c == 65535 && d == 0 && e == 0); writes |= 8;
        }
        public void trap(int[] v) {
            check(v.length == 22);
            for (int i = 0; i < v.length; ++i) check(v[i] == i);
            writes |= 16;
        }
        public void turns(byte[] v) { check(Arrays.equals(v, new byte[]{(byte) 242, 0})); v[0] = 0; writes |= 32; }
    }

    static ByteBuffer buffer(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }

    static byte[] words(int... v) {
        ByteBuffer frame = buffer(v.length * 4);
        for (int n : v) frame.putInt(n);
        return frame.array();
    }

    static byte[] request(int kind, int seq, byte[] body) {
        return buffer(16 + body.length).putInt(0x31425444).put((byte)kind).put((byte)0)
                .putShort((short)body.length).putInt(seq).putInt(0).put(body).array();
    }

    static void reply(ByteBuffer b, int kind, int status, int seq, byte[] body) {
        check(b.getInt() == 0x31425444 && (b.get() & 255) == kind && b.get() == status);
        check(b.getShort() == (body == null ? 0 : 4) && b.getInt() == seq && b.getInt() == 63);
        if (body != null) {
            CRC32 crc = new CRC32();
            crc.update(body);
            check(b.getInt() == (int)crc.getValue());
        }
    }

    static void malformed(byte[] bytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            DTbtBinderMain.serve(new ByteArrayInputStream(bytes), out, probe(new Handle(), Service.class));
            throw new AssertionError("truncated or unsupported request was accepted");
        } catch (IOException ok) {
            check(out.size() == 16);
        }
    }

    static void validRequests() throws Exception {
        Handle handle = new Handle();
        check(probe(null, Service.class).capabilities() == 0);
        check(probe(handle, Wrong.class).capabilities() == 31);
        check(probe(handle, Partial.class).capabilities() == 31);
        handle.descriptor = "other";
        check(probe(handle, Service.class).capabilities() == 0);
        handle.descriptor = "com.hkmc.cluster.IClusterService";
        ClusterProbe ready = probe(handle, Service.class);
        check(ready.capabilities() == 63);
        byte[] lane = new byte[81]; lane[0] = (byte)241; lane[80] = 2;
        int[] trap = new int[22];
        for (int i = 0; i < trap.length; i++) trap[i] = i;
        byte[] state = Arrays.copyOf(words(0x8006, 1, 0, 36, 0, 2, -1, -1, 513, 256), 96);
        byte[] position = Arrays.copyOf(words(0x8007, -1, -1, -1, -1, -1, 230, 1), 96);
        byte[][] values = {
            words(1, 2, Float.floatToIntBits(-3.5f), Float.floatToIntBits(4.25f), 5, 6, 7, 8, 9),
            lane, words(9, 8, 7, 6), words(1, 2, 65535, 0, 0), words(trap), new byte[]{(byte)242, 0}, state, position
        };
        Record rec = new Record();
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        for (int i = 0; i < values.length; i++) {
            int kind = Math.min(i + 1, 7);
            check(map(kind, values[i], rec));
            stream.write(request(kind, i + 1, values[i]));
        }
        check(rec.writes == 63 && (lane[0] & 255) == 241 && (values[5][0] & 255) == 242);
        final byte[] broken = Arrays.copyOf(lane, 81);
        broken[0] = 0;
        stream.write(request(2, 9, broken));
        stream.write(request(7, 10, state));
        final int untilDeath = stream.size();
        stream.write(request(7, 11, state));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        InputStream fragmented = new ByteArrayInputStream(stream.toByteArray()) {
            @Override public int read(byte[] bytes, int start, int length) {
                return super.read(bytes, start, Math.min(1, length));
            }
            @Override public int read() {
                if (pos == untilDeath) handle.alive = false;
                return super.read();
            }
        };
        DTbtBinderMain.serve(fragmented, out, ready);
        ByteBuffer b = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN);
        reply(b, 0, 0, 0, null);
        for (int i = 0; i < values.length; i++) reply(b, 128 + Math.min(i + 1,7), 0, i + 1, values[i]);
        reply(b, 130, 1, 9, broken);
        reply(b, 135, 0, 10, state);
        reply(b, 135, 2, 11, state);
        check(!b.hasRemaining() && !ready.alive());
    }

    static void invalidRequests() throws Exception {
        byte[] request = request(3, 1, words(1,2,3,4));
        for (int i = 1; i < request.length; i++) malformed(Arrays.copyOf(request, i));
        for (int i : new int[]{0, 4, 5, 6, 7, 8, 12}) {
            byte[] bad = request.clone();
            bad[i] ^= i == 8 ? 1 : 127;
            malformed(bad);
        }
        malformed(request(6, 5, new byte[4097]));
        check(!TbtFrame.validate(1, words(1, 2, Float.floatToIntBits(Float.NaN), 4, 5, 6, 7, 8, 9)));
        check(!TbtFrame.validate(6, new byte[]{(byte)242,1}));
        byte[] state = Arrays.copyOf(words(0x8006, 1, 0, 36, 0, 1, -1, -1, 513), 96);
        for (int[] e : new int[][]{{0,0x8005},{1,65},{2,1},{3,2},{4,2},{5,17},{6,9},{7,0},{8,512},{8,1<<18},{9,1}}) {
            byte[] bad = state.clone();
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(e[0]*4, e[1]);
            check(!TbtFrame.validate(7, bad));
        }
        check(TbtFrame.validate(7, Arrays.copyOf(words(0x8006,0,-1,-1,-1,0,-1,-1), 96)));
        check(TbtFrame.validate(7, Arrays.copyOf(words(0x8006,2,0,4,1,-1,-1,-1), 96)));
        check(!TbtFrame.validate(7, Arrays.copyOf(words(0x8007,-1,-1,-1,-1,-1,0,0,1), 96)));
    }

    public static void main(String[] args) throws Exception {
        validRequests();
        invalidRequests();
        System.out.println("DTB1 shadow, all six call shapes, AA, CRC, malformed requests, EOF and service death passed");
    }
}
