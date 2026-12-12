package kr.danpung;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.zip.CRC32;

/** 문서의 합성 입력을 실제 단풍 파서와 프레임 인코더에 전달한다. */
public final class PacketWalkthrough {
    private static final String CURRENT = "0a120a0208031a0c0a04080110000a0408041001";
    private static final String UNKNOWN = "0a100a0208031a0a0a0208010a0408041001";
    private static final String NO_LANE = "0a040a020803";

    private static byte[] bytes(String hex) {
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(hex.substring(2*i, 2*i+2), 16);
        }
        return result;
    }

    private static void check(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }

    private static DanpungNav.Snapshot deliver(Object receiver, int kind, String hex, long now) {
        byte[] body = bytes(hex);
        CRC32 checksum = new CRC32();
        checksum.update(body);
        int crc = (int) checksum.getValue();
        check(DanpungNav.accept(receiver, "", kind, DanpungNav.BEGIN, body.length, crc, now)
                == DanpungNav.CONTROL, "BEGIN");
        for (int at = 0; at < body.length; at += DanpungNav.CHUNK_BYTES) {
            int end = Math.min(at + DanpungNav.CHUNK_BYTES, body.length);
            check(DanpungNav.accept(receiver, hex.substring(at * 2, end * 2), kind, DanpungNav.CHUNK, at, crc, now)
                    == DanpungNav.CONTROL, "CHUNK");
        }
        int expected = kind == DanpungNav.STATE_KIND ? DanpungNav.STATE : DanpungNav.POSITION;
        check(DanpungNav.accept(receiver, "", kind, DanpungNav.COMMIT, body.length, crc, now)
                == expected, "COMMIT");
        check(DanpungNav.accept(receiver, "", kind, DanpungNav.END, body.length, crc, now)
                == DanpungNav.CONTROL, "END");
        return DanpungNav.snapshot(receiver, now);
    }

    private static void show(String label, byte[] f, int lanes, int status, int first, int second) {
        check(f != null && f.length == 81 && (f[0] & 255) == 0xf1
                && f[1] == lanes && f[3] == status && f[19] == first && f[20] == second
                && f[21] == 0, label);
        System.out.printf("%s  n=%d status=%02x arrows=%02x %02x %02x%n",
                label, f[1], f[3], f[19], f[20], f[21]);
    }

    private static void junction(boolean highlight, int nextType, int expectedA, int expectedB) {
        int[] set = new int[2 + 4 * 3];
        set[0] = 3;
        set[1] = 7; // 이 실습에서 현재 회전에 연결한 차선 인덱스
        for (int i = 0; i < 3; i++) {
            boolean exit = i == 2;
            int[] row = DanpungLane.cpLane(new int[] {1, 0, 0, 0}, new int[] {exit ? 90 : 0},
                    exit && highlight ? new int[] {90} : new int[0], exit ? 2 : 1);
            System.arraycopy(row, 0, set, 2 + 4*i, 4);
        }
        int[] result = DanpungJunction.select(23, nextType, set);
        check(result[0] == expectedA && result[1] == expectedB, "junction template selection");
        System.out.printf("CP/junction  highlight=%s next=%d picture=[%d,%d] reason=%d%n",
                highlight, nextType, result[0], result[1], result[5]);
    }

    private static void study() throws Exception {
        int total = 0, accepted = 0, withLanes = 0, withFrame = 0, maxLanes = 0, maxRecommended = 0;
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, "US-ASCII"));
        String message;
        Object receiver = new Object();
        while ((message = input.readLine()) != null) {
            total++;
            // 한 건의 STATE가 가진 의미만 본다. 시간과 연결 간격을 복원하지 않는다.
            DanpungNav.Snapshot s = deliver(receiver, DanpungNav.STATE_KIND, message, total);
            accepted++;
            if (s.laneIndex() < 0) continue;
            withLanes++;
            DanpungNav.Step step = s.steps.get(s.laneIndex());
            byte[] frame = DanpungNavBridge.frame(step);
            if (frame != null && frame[1] != 0) withFrame++;
            maxLanes = Math.max(maxLanes, step.lanes.size());
            maxRecommended = Math.max(maxRecommended, DanpungNavBridge.counts(step)[DanpungNavBridge.C_REC]);
        }
        System.out.printf("STATE=%d accepted=%d withLane=%d withFrame=%d maxLanes=%d maxRecommended=%d%n",
                total, accepted, withLanes, withFrame, maxLanes, maxRecommended);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && args[0].equals("study")) {
            study();
            return;
        }
        Object aa = new Object();
        DanpungNav.Snapshot s = deliver(aa, DanpungNav.STATE_KIND, CURRENT, 1000);
        show("AA/explicit", DanpungNavBridge.frame(s.steps.get(0)), 1, 0x09, 0x09, 0x0c);
        s = deliver(aa, DanpungNav.STATE_KIND, UNKNOWN, 1010);
        show("AA/absent", DanpungNavBridge.frame(s.steps.get(0)), 1, 0x09, 0x09, 0x0c);
        s = deliver(aa, DanpungNav.STATE_KIND, NO_LANE, 1020);
        check(s.laneIndex() == -1 && s.primaryIndex() == 0, "lane absent, maneuver present");
        System.out.printf("AA/no-lane  primary=%d lane=%d%n",s.primaryIndex(),s.laneIndex());
        show("AA/legacy", DanpungLegacyLanes.parse("0102010000").frame(), 1, 1, 1, 0);

        String straight = "0a040a020824";
        deliver(aa, DanpungNav.STATE_KIND, straight + CURRENT, 1030);
        s = deliver(aa, DanpungNav.POSITION_KIND, "0a040a020878", 1040);
        check(s.currentIndex() == 0 && s.primaryIndex() == 1 && s.laneIndex() == 1
                && s.distanceForStep(0) == 120 && s.distanceForStep(1) == -1, "step identity");
        System.out.printf("AA/two-steps  current=%d primary=%d lane=%d meters=[%d,%d]%n",
                s.currentIndex(),s.primaryIndex(),s.laneIndex(),s.distanceForStep(0),s.distanceForStep(1));
        s = deliver(aa, DanpungNav.STATE_KIND, CURRENT, 1050);
        check(s.currentDistance == -1, "new step must not inherit prior distance");
        System.out.printf("AA/changed-step  meters=%d%n",s.currentDistance);

        // Android 객체 변환을 끝낸 정상적인 차선 항목 한 개를 Java 소비자에 전달한다.
        // 네이티브 라이브러리, 차량 장치, 실사용자 데이터는 이 실습에 필요 없다.
        byte[] blob = bytes("000500010200060002000000060003ffa6");
        int[] row = new int[4];
        check(DanpungCpLaneSet.lane(blob, row, 0, new int[8]) == 0, "CP lane");
        int[] status = {row[0]}, a = {row[1]}, b = {row[2]}, c = {row[3]};
        byte[] frame = DanpungCpLaneSet.frame(1, status, a, b, c);
        byte[] encoded = DanpungLane.encodeCp(frame, status, a, b, c);
        show("CP/union", encoded == null ? frame : encoded, 1, 0x09, 0x09, 0x0c);
        junction(true, -1, 10193, 10194);
        junction(true, 23, 10168, 10170);
        junction(false, -1, -1, -1);
    }
}
