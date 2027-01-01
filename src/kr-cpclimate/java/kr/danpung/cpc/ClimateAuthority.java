// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.io.File;
import kr.danpung.dnative.DCarPlayBridge;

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
            for (String name : CRASH_FUSES)
                if (DCarPlayBridge.fusedBeforeLoad(new File(control, name), bootId)) return false;
            return true;
        } catch (Throwable unavailable) {
            return false;
        }
    }
}
