// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

/** 고정 요청값이나 예전 설정이 관측된 모드를 덮어쓰지 않는다. */
public final class CarPlayModeTest {
    public static void main(String[] args) {
        String[] flags = {"off", "on"};
        String[] observed = {"S0", "S1", "S2", "unknown", "FIELD_CANARY", ""};
        String[] labels = {"S0 순정", "S1 표준 외관·월페이퍼 + 공조", "S2 Ultra 테마 + 공조", "확인 대기"};
        for (String model : new String[]{"neev_kr", "ax1_kr", "nx4_kr", "ceev_kr"}) {
            for (int climate = 0; climate < 2; climate++) {
                for (int theme = 0; theme < 2; theme++) {
                    for (int i = 0; i < observed.length; i++) {
                        String cfg = "onebin_model=" + model + "\ncp_climate=" + flags[climate]
                                + "\ncp_theme=" + flags[theme];
                        if (observed[i].length() > 0) cfg += "\ncp_mode_live=" + observed[i];
                        String current = labels[Math.min(i, 3)];
                        String expected = "현재 CarPlay 모드  " + current;
                        String actual = StatusModel.parse(cfg).cpModeLine();
                        if (!expected.equals(actual)) throw new AssertionError(actual);
                    }
                }
            }
        }
        for (String cfg : new String[]{"", "cp_theme=on", "cp_climate=on", "cp_climate=on\ncp_theme=?"}) {
            String actual = StatusModel.parse(cfg + "\ncp_mode_live=S0").cpModeLine();
            if (!actual.equals("현재 CarPlay 모드  S0 순정")) {
                throw new AssertionError(actual);
            }
        }
    }
}
