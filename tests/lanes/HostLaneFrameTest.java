// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Random;
import kr.danpung.dnative.HostLaneLibrary;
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
        if (!LaneReference.encodeCpFrame(out, metadata, hint)) return DanpungLane.clearFrame(in);
        return Arrays.equals(in, out) ? null : out;
    }

    private static byte[] savedAa(DanpungNav.Step step) {
        if (step.laneOverflow || step.lanes.size() > 16) return null;
        byte[] out = DanpungLane.clearFrame(null);
        if (step.lanes.isEmpty()) return out;
        java.io.ByteArrayOutputStream rows = new java.io.ByteArrayOutputStream();
        for (DanpungNav.Lane lane : step.lanes) {
            rows.write(lane.directions.size());
            for (DanpungNav.Direction d : lane.directions) {
                if (!d.known()) return null;
                rows.write((!d.hasRecommendation ? 0 : d.recommended ? 0x20 : 0x10) | d.shape);
            }
        }
        return LaneReference.encodeAaFrame(rows.toByteArray(), step.type(), true, true, out) ? out : null;
    }

    private void carPlay() {
        byte[] f = DanpungLane.clearFrame(null);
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
            DanpungNav.Step step = NavigationMessageTest.laneStep(i % 55, lanes);
            record(reference ? savedAa(step) : DanpungNavBridge.frame(step));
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
        if (DanpungLane.encodeCp(original, new int[] {0x10300}, null, null, null) != null
                || DanpungLegacyLanes.parse("0102010000").valid)
            throw new AssertionError("missing module must not synthesize a frame");
        String reference = new HostLaneFrameTest(true).run();
        library.expect(false);
        if (!EXPECTED.equals(reference)) throw new AssertionError("r3 reference " + reference);
        library.enable(true);
        String nativeResult = new HostLaneFrameTest(false).run();
        library.expect(true);
        if (!reference.equals(nativeResult)) throw new AssertionError(reference + " != " + nativeResult);
        handoff();
        System.out.println(reference);
    }
}
