// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * DiPO 프로세스의 OEM Binder 공조 레일 판정. D-네이티브 단일 경로이며 대체 Java 엔진은 없다.
 * 킬스위치·충돌 퓨즈·libDCarPlay.so 미결속이면 공조 레일을 열지 않고(off) 순정 CarPlay만 동작한다.
 */
final class ClimateAuthority {
    static final File CONTROL = new File("/data/nemesis/danpung-control");
    static final File BOOT_ID = new File("/proc/sys/kernel/random/boot_id");
    static final String DCORE = "dcore", OFF = "off";
    private static final String[] DISABLE = {
        "D.off", "D.off.safemode", "DCore.off", "DClimate.off", "DCarPlay.off"
    };
    private static final String[] CRASH_FUSES = {
        "dcrash.climate", "dcrash.carplay"
    };

    private ClimateAuthority() {
    }

    static boolean enabled(File control, File bootId) {
        if (control == null || bootId == null) return false;
        try {
            for (String name : DISABLE) if (new File(control, name).isFile()) return false;
            String boot = null;
            for (String name : CRASH_FUSES) {
                File fuse = new File(control, name);
                if (!fuse.exists()) continue;
                if (!fuse.isFile()) {
                    if (!fuse.exists()) continue;
                    return false;
                }
                String raw;
                try {
                    raw = record(fuse);
                } catch (FileNotFoundException gone) {
                    if (!fuse.exists()) continue;
                    return false;
                }
                if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) return false;
                String[] fields = raw.split("[ \\t]+");
                if (fields.length != 2) return false;
                if (boot == null) {
                    boot = record(bootId);
                    if (boot.length() == 0) return false;
                }
                if (!boot.equals(fields[0])) continue;
                if (!"0".equals(fields[1]) && !"1".equals(fields[1])) return false;
            }
            return true;
        } catch (Throwable unavailable) {
            return false;
        }
    }

    private static String record(File file) throws IOException {
        // procfs boot_id는 stat 크기가 0이다. 레코드 크기는 실제 읽기로 제한한다.
        byte[] bytes = new byte[128];
        FileInputStream in = new FileInputStream(file);
        try {
            int n = 0, count;
            while (n < bytes.length && (count = in.read(bytes, n, bytes.length - n)) > 0) n += count;
            if (n == bytes.length) throw new IOException("climate fuse record too long");
            return new String(bytes, 0, n, "US-ASCII").trim();
        } finally {
            in.close();
        }
    }
}
