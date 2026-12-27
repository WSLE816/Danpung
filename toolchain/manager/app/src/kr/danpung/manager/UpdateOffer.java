// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 지금 차량에서 고를 수 있는 버전인지와 설치 전에 알릴 내용. */
final class UpdateOffer {
    /**
     * 1.0.4보다 낮은 버전 가운데 돌아갈 수 있는 것. 설정과 후크를 새 버전과 대조한 것만 적는다. 표에 없으면 열지 않는다.
     * 등록 차량이 모두 V039나 V040이라 펌웨어는 따로 보지 않는다. 다른 펌웨어를 등록하면 1.0.1-r7 이하를 다시 확인한다.
     */
    private static final String[][] OLDER = {
        {"1.0.3-r4", "no_updater"},
        {"1.0.2-r7", "no_updater", "settings_lost", "climate_on"},
        {"1.0.1-r7", "no_updater", "settings_lost", "climate_off"},
        {"1.0.0-r4", "no_updater", "settings_lost", "climate_off", "guidance_lost", "old_step"},
    };
    /**
     * 업데이트 기능이 있는 첫 버전. 여기부터는 표에 적지 않아도 돌아갈 수 있다. 이 버전의 후크가 더 새 버전이 남긴 설정과 상태
     * 파일에서 읽을 수 있는 값을 지키고 실패하지 않는지는 tests/core/test_update_path.py가 버전을 낼 때마다 확인한다.
     */
    private static final UpdateVersion RETURNS = UpdateVersion.parse("1.0.4-r0");
    private static final String[] KEPT = {"", "settings_newer"};
    private static final Pattern NEMESIS = Pattern.compile("([0-9]{1,4})\\.([0-9]{1,4})(?:\\.([0-9]{1,4}))?");

    /**
     * 고를 수 없는 이유. 고를 수 있으면 null.
     * vehicle(미등록 차량. 주차 확인이 안 됨), installed(설치된 버전), unchecked(1.0.4보다 낮고 대조하지 않은 버전),
     * nemesis(1.17.4 미만이거나 모름. 설치에 실패하면 단풍이 남지 않을 수 있음). nemesis는 NEMESIS만 올리면 설치할 수 있을 때만 나온다.
     */
    final String refuse;
    /**
     * 설치 확인 창에 함께 적을 내용. older(이전 버전), no_updater(이 기능이 없어 되올릴 때 USB가 필요함),
     * settings_lost(그 버전에 없는 설정 6개를 잃고, 새 버튼을 쓴 공조 배치는 기본값으로 보임),
     * climate_on(꺼 둔 공조가 켜짐), climate_off(CarPlay 공조와 테마가 꺼져 다시 켜야 함), guidance_lost(안내 필터를 쓰지 않고 설정 5개가 더 빠짐),
     * old_step(‘이전 버전 더 보기’ 안에만 표시), settings_newer(표에 없는 1.0.4 이후 버전. 그 버전이 모르는 설정과 값은 기본값이 됨).
     */
    final List<String> notices;

    private UpdateOffer(String refuse, List<String> notices) {
        this.refuse = refuse;
        this.notices = Collections.unmodifiableList(notices);
    }

    /** nemesis는 com.nemesis.manager의 versionName, registered는 등록된 차량으로 확인됐는지다. */
    static UpdateOffer of(UpdateVersion target, UpdateVersion current, String nemesis, boolean registered) {
        List<String> notices = new ArrayList<String>();
        if (!registered) return new UpdateOffer("vehicle", notices);
        int order = current == null ? -1 : target.compareTo(current);
        if (order == 0) return new UpdateOffer("installed", notices);
        if (order < 0) {
            String[] row = current == null ? null : older(target);
            if (row == null) return new UpdateOffer("unchecked", notices);
            notices.add("older");
            for (int i = 1; i < row.length; i++) notices.add(row[i]);
        }
        return new UpdateOffer(enough(nemesis) ? null : "nemesis", notices);
    }

    /** 돌아갈 수 있는 버전이면 첫 칸 다음부터 알릴 내용을 적은 줄. 돌아갈 수 없으면 null. */
    static String[] older(UpdateVersion version) {
        for (String[] known : OLDER) if (known[0].equals(version.toString())) return known;
        return version.compareTo(RETURNS) < 0 ? null : KEPT;
    }

    /** NEMESIS가 1.17.4 이상인지. 읽을 수 없는 값은 아니라고 본다. */
    private static boolean enough(String version) {
        Matcher m = NEMESIS.matcher(version == null ? "" : version);
        if (!m.matches()) return false;
        int[] need = {1, 17, 4};
        for (int i = 0; i < 3; i++) {
            String part = m.group(i + 1);
            int have = part == null ? 0 : Integer.parseInt(part);
            if (have != need[i]) return have > need[i];
        }
        return true;
    }
}
