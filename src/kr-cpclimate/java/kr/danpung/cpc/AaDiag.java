// SPDX-License-Identifier: GPL-3.0-or-later
// Danpung shared climate diagnostics: new file. Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

/**
 * 수집 설정 판정만 남는다. AA 공조 동작은 DCore가 소유하며, CarPlay 배치 진단(CpLayoutDiag)이 같은 설정을 읽는다.
 */
final class AaDiag {
    private AaDiag() {
    }

    static boolean on() {
        String v = DanpungClimate.prop("persist.danpung.log");
        if (v == null || v.length() == 0) v = DanpungClimate.prop("persist.danpung.lane.log");
        return "1".equals(v);
    }
}
