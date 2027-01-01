// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.HostLaneLibrary;
import kr.danpung.dnative.DLanesCodec;
import kr.danpung.dnative.LaneReference;
import kr.danpung.NavigationMessageTest.Wire;

/** 입력을 바꾸지 않고 r3의 출력 전체(거부, 유지, 지움, 여분 바이트 포함)를 재현해야 한다. */
public final class HostLaneFrameTest {
    private static final int[] LENGTHS = {43, 67, 81, 113, 337};
    private static final int[] INVALID = {-1, 0, 10, 257};
    // r3의 Java와 호스트 JNI 두 구현에서 독립적으로 확인한 출력 모음의 길이와 지문.
    private static final String EXPECTED = "30496 f383843bc0bad20663c8c2b018362d452b233d5d625b0558ba33bfb61c1c32cc";
    private final MessageDigest digest;
    private int total;

    private final boolean reference;
    private HostLaneFrameTest(boolean reference) throws Exception {
        this.reference = reference;
        digest = MessageDigest.getInstance("SHA-256");
    }

    private void record(byte[] result) {
        total++;
        int length = result == null ? -1 : result.length;
        digest.update((byte) (length >> 8));
        digest.update((byte) length);
        if (result != null) digest.update(result);
    }

    private void cp(byte[] in, int[] state, int[] a, int[] b, int[] c) {
        byte[] before = in.clone();
        byte[] out = reference ? savedCp(in, state, a, b, c) : DanpungLane.encodeCp(in, state, a, b, c);
        if (!Arrays.equals(in, before)) throw new AssertionError("mutated CP input " + total);
        record(out);
    }

    private static byte[] savedCp(byte[] in, int[] status, int[] a, int[] b, int[] c) {
        long metadata = 0;
        int[][] arrows = {a,b,c};
        for (int k = 0; k < in[1]; k++) {
            int item = status == null || k >= status.length ? 0 : status[k];
            int raw = (item & 0x10000) == 0 ? 0 : (item >>> 8) & 255;
            int info = raw > 3 ? 0 : raw << 3;
            for (int j = 0; j < 3; j++) {
                int[] marks = arrows[j];
                if (marks != null && k < marks.length && (marks[k] & 0x100) != 0) info |= 1 << j;
            }
            metadata |= (long)info << (8 * k);
        }
        int hint = status == null || status.length == 0 ? 0 : (status[0] >>> 24) & 15;
        byte[] out = in.clone();
        if (!LaneReference.encodeCpFrame(out, metadata, hint)) return LaneReference.clearFrame(in);
        return Arrays.equals(in, out) ? null : out;
    }

    private static byte[] savedAa(DanpungNav.Snapshot step) {
        if (step.detail(0,6)<0 || step.laneCount(0) > 16) return null;
        byte[] out = LaneReference.clearFrame(null);
        if (step.laneCount(0) == 0) return out;
        // This oracle uses the raw shape and flags, never the projected tokens.
        java.nio.IntBuffer fields = step.laneFields(0);
        java.io.ByteArrayOutputStream rows = new java.io.ByteArrayOutputStream();
        for (int lane = 0; lane < step.laneCount(0); lane++) {
            int size = fields.get();
            rows.write(size);
            for (int i = 0; i < size; i++) {
                int shape = fields.get(), flags = fields.get();
                if ((flags & 2) == 0 || shape < 1 || shape > 9) return null;
                rows.write(((flags & 4) == 0 ? 0 : (flags & 1) != 0 ? 0x20 : 0x10) | shape);
            }
        }
        if (fields.hasRemaining()) throw new AssertionError("unexpected tail");
        return LaneReference.encodeAaFrame(rows.toByteArray(), step.type(0), true, true, out) ? out : null;
    }

    private void carPlay() {
        byte[] f = LaneReference.clearFrame(null);
        f[1] = 1;
        f[2] = 7;
        int[] flag = {DanpungLane.ARROW_HIGHLIGHT};
        int[] state = new int[1];
        // 0(빈 칸)과 단독 화살표 1..8의 모든 배치. 중복, 비연속, 빈 칸에 붙은 강조도 포함한다.
        for (int raw = 0; raw < 4; raw++) for (int mask = 0; mask < 8; mask++) {
            for (int x = 0; x < 729; x++) {
                f[19] = (byte) (x % 9);
                f[20] = (byte) (x / 9 % 9);
                f[21] = (byte) (x / 81);
                state[0] = DanpungLane.CP_INFO | (raw << 8) | ((x + mask) % 9 << 24);
                cp(f, state, (mask & 1) != 0 ? flag : null, (mask & 2) != 0 ? flag : null,
                        (mask & 4) != 0 ? flag : null);
            }
        }
        Random r = new Random(0x5701);
        for (int i = 0; i < 4096; i++) {
            int n = i % 8 + 1;
            int[] status = new int[i % 13 == 0 ? n - 1 : n];
            int[] a = new int[n], b = new int[n], c = new int[n];
            f = new byte[LENGTHS[i % LENGTHS.length]];
            r.nextBytes(f);
            f[0] = (byte) 0xf1;
            f[1] = (byte) n;
            for (int j = 0; j < n; j++) {
                if (j < status.length) status[j] = (r.nextBoolean() ? DanpungLane.CP_INFO : 0)
                        | (r.nextInt(6) << 8) | (r.nextInt(i % 10 == 0 ? 16 : 9) << 24);
                a[j] = r.nextInt();
                b[j] = r.nextInt();
                c[j] = r.nextInt();
                for (int k = 0; k < 3; k++) f[19 + j * 3 + k] = (byte) r.nextInt(i % 11 == 0 ? 10 : 9);
            }
            cp(f, i % 17 == 0 ? null : status, a, b, c);
        }
    }

    private static void add(Wire lane, int shape, int mode) {
        Wire d = new Wire();
        if (shape >= 0) d.integer(1, shape);
        if (mode >= 0) d.integer(2, mode);
        lane.message(1, d.bytes());
    }

    private void androidAuto() {
        Random r = new Random(0x8006);
        for (int i = 0; i < 3072; i++) {
            int count = i % 59 == 0 ? 17 : i % 16 + 1;
            byte[][] lanes = new byte[count][];
            for (int j = 0; j < count; j++) {
                Wire lane = new Wire();
                int n = i % 3 == 0 ? r.nextInt(3) + 1 : 1;
                for (int k = 0; k < n; k++) add(lane, r.nextInt(9) + 1, r.nextInt(3) - 1);
                if (j == 0 && i % 7 == 0) {
                    lane = new Wire();
                    int size = i % 18;
                    for (int k = 0; k < size; k++)
                        add(lane, i % 2 == 0 ? 8 + k % 2 : k % 9 + 1, r.nextInt(3) - 1);
                }
                if (j == count - 1 && i % 13 == 0) add(lane, INVALID[i % INVALID.length], 1);
                lanes[j] = lane.bytes();
            }
            DanpungNav.Snapshot step = NavigationMessageTest.laneStep(i % 55, lanes);
            record(reference ? savedAa(step) : DanpungNavBridge.frame(step,0));
        }
    }

    private String run() {
        carPlay();
        androidAuto();
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b & 255));
        return total + " " + hex;
    }

    // 순정 표시 직후 첫 전화 프레임이 도착하기 전까지 정확히 한 번만 빈 화면을 보낸다.
    // AA와 CP가 이미 차선을 표시하는 중에는 새 순정 콜백이 그 화면을 지우면 안 된다.
    private static void handoff() {
        long clock = 123456789012345678L;
        String primary = "1;" + clock + ";1;3;" + (clock-1)
                + ";111111;222222;333333;444444;555555;0;1000000000";
        String last = primary.replace(";3;", ";0;");
        int[] both = DanpungGuide.phones(primary, last, clock);
        if (primary.length()!=91 || both==null || both[9]!=1 || both[10]!=3
                || DanpungGuide.time(both,4)!=clock-1 || DanpungGuide.time(both,6)!=clock)
            throw new AssertionError("both full KitKat properties must fit, including 64-bit claims");
        int[] cp = DanpungGuide.phones(primary+"!", primary, clock);
        if (cp==null || cp[9]!=2 || cp[1]!=0 || cp[8]!=0)
            throw new AssertionError("oversized primary property must not hide the second");
        int[] old = DanpungGuide.phones(primary, null, clock+15000);
        if (old==null || DanpungGuide.phones(primary, null, clock+15001)!=null || old[9]!=1)
            throw new AssertionError("snapshot deadline and independent ownership");
        for (String key : new String[]{DanpungGuide.KEY_AA, DanpungGuide.KEY_CP}) {
            for (int age : new int[]{0, 1, 199, 201}) {
                HostStockLanesTest.Cluster c = HostStockLanesTest.reset(false);
                byte[] f = HostStockLanesTest.lane(3);
                DanpungLane.naviDataGate(c, f, false);
                if (DanpungGuide.phones(android.os.SystemProperties.get(DanpungGuide.KEY_AA, ""),
                        android.os.SystemProperties.get(DanpungGuide.KEY_CP, ""), android.os.SystemClock.T) != null)
                    throw new AssertionError("seed empty");
                android.os.SystemClock.T += age;
                HostStockLanesTest.phone(key, 2, 0);
                if (age == 201) {
                    android.os.SystemClock.T++;
                    HostStockLanesTest.phone(key.equals(DanpungGuide.KEY_AA)
                            ? DanpungGuide.KEY_CP : DanpungGuide.KEY_AA, 0, 0);
                }
                DanpungLane.projForTest = Boolean.TRUE;
                if (DanpungLane.naviParserGate(c, f, true) != null)
                    throw new AssertionError("cached hint erased phone lanes " + key + " age " + age);
                android.os.SystemProperties.set(key, "");
                if (DanpungLane.naviDataGate(c, f, true) != null)
                    throw new AssertionError("retired stock blank after handover");
            }
        }
        for (String key : new String[]{DanpungGuide.KEY_AA, DanpungGuide.KEY_CP}) {
            for (boolean shown : new boolean[]{false, true}) for (int phone : new int[]{-1, 0, 2}) {
                HostStockLanesTest.Cluster cluster = HostStockLanesTest.reset(false);
                byte[] f = HostStockLanesTest.lane(4);
                if (shown && DanpungLane.naviDataGate(cluster, f, false) != f)
                    throw new AssertionError("stock passthrough");
                android.os.SystemClock.T += 500;
                if (phone >= 0) HostStockLanesTest.phone(key, phone, 0);
                byte[] first = DanpungLane.naviParserGate(cluster, f, true);
                byte[] second = DanpungLane.naviDataGate(cluster, f, true);
                if (!Arrays.equals(first, shown && phone <= 0 ? DanpungLane.clearFrame(f) : null)
                        || second != null || cluster.labels != 0 || cluster.lanes != 0)
                    throw new AssertionError("handoff " + key + "/" + shown + "/" + phone);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(args[1]); // The unmodified AA STATE is decoded by libDAA.
        HostLaneLibrary library = new HostLaneLibrary(args[0]);
        library.enable(false);
        byte[] original = HostStockLanesTest.lane(1);
        if (DLanesCodec.arrivalFrame(3) != null || DanpungLane.clearFrame(null) != null || DanpungLane.encodeCp(original, new int[] {0x10300}, null, null, null) != null
                || DanpungLegacyLanes.parse("0102010000").valid)
            throw new AssertionError("missing module must not synthesize a frame");
        String reference = new HostLaneFrameTest(true).run();
        library.expect(false);
        if (!EXPECTED.equals(reference)) throw new AssertionError("r3 reference " + reference);
        library.enable(true);
        for (int symbol = -1; symbol < 512; ++symbol) {
            byte[] expected = symbol == 0 ? new byte[]{(byte)242,0}
                    : symbol == 3 || symbol >= 112 && symbol <= 114
                    ? new byte[]{(byte)242,1,(byte)symbol,0,0} : null;
            byte[] result = DLanesCodec.arrivalFrame(symbol);
            if (!Arrays.equals(expected,result)) throw new AssertionError("arrival " + symbol);
            if (result != null) {
                result[0]=0;
                if (!Arrays.equals(expected,DLanesCodec.arrivalFrame(symbol)))
                    throw new AssertionError("reused Binder frame " + symbol);
            }
        }
        for (int size : LENGTHS) {
            byte[] in = new byte[size];
            if (!Arrays.equals(DanpungLane.clearFrame(in), LaneReference.clearFrame(in)))
                throw new AssertionError("blank length " + size);
        }
        String nativeResult = new HostLaneFrameTest(false).run();
        library.expect(true);
        if (!reference.equals(nativeResult)) throw new AssertionError(reference + " != " + nativeResult);
        handoff();
        System.out.println(reference);
    }
}
