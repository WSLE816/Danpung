// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import android.os.SystemProperties;
import java.io.File;
import java.util.Arrays;

/** 실제 DiPO의 StartSession 모드 선택과 S2 인코더를 같은 설정 순서로 검사한다. */
public final class BootstrapModeReplay {
    public static void main(String[] args) throws Exception {
        File climate = new File("climate.on");
        File theme = new File("theme.on");
        climate.createNewFile();
        theme.delete();
        SystemProperties.set("persist.danpung.cp.climate", "1");
        SystemProperties.set("persist.danpung.cp.theme", "0");
        SystemProperties.set("persist.danpung.cp.dock", "left");
        if (DanpungTheme.bootstrapMode(climate, theme) != 0)
            throw new AssertionError("S1에서 0x4301 생성 경로가 열림");
        SystemProperties.set("persist.danpung.cp.theme", "1");
        theme.createNewFile();
        if (DanpungTheme.bootstrapMode(climate, theme) != 2)
            throw new AssertionError("S2 서명 애셋 생성 경로 누락");
        byte[] reply = StartSession.encode("Fixture", "fixture-key", 36, Arrays.asList("192.0.2.1"),
                "02:00:00:00:00:01", "00000000-0000-4000-8000-000000000001", "320.0", 7000);
        if (reply.length < 6 || reply[0] != 0x40 || reply[1] != 0x40 || reply[4] != 0x43 || reply[5] != 1 ||
                (((reply[2] & 255) << 8) | (reply[3] & 255)) != reply.length)
            throw new AssertionError("S2 0x4301 헤더");
        int mask = 0;
        for (int pos = 6; pos < reply.length;) {
            int length = ((reply[pos] & 255) << 8) | (reply[pos + 1] & 255);
            int type = ((reply[pos + 2] & 255) << 8) | (reply[pos + 3] & 255);
            if (length < 4 || pos + length > reply.length || type < 1 || type > 7 || (mask & (1 << type)) != 0)
                throw new AssertionError("S2 TLV 경계 또는 중복");
            mask |= 1 << type;
            pos += length;
        }
        if (mask != 0xfe) throw new AssertionError("S2 서명 마스크 " + mask);
        File record = new File("identity-check").getCanonicalFile();
        java.nio.file.Files.write(record.toPath(), ("deviceID=02:00:00:00:00:01\n"
                + "pi=00000000-0000-4000-8000-000000000001\nsourceVersion=320.0\n").getBytes("US-ASCII"));
        if (StartSession.identityMatch(reply, record, -1) != 1
                || StartSession.identityMatch(reply,record,record.lastModified()) != -1)
            throw new AssertionError("identity sample age or offset");
        for (int pos=0; pos<10; pos++) {
            byte[] bad = reply.clone();
            bad[pos] ^= 1;
            if (StartSession.identityMatch(bad,record,-1) != -1)
                throw new AssertionError("accepted mismatched frame header at " + pos);
        }
    }
}
