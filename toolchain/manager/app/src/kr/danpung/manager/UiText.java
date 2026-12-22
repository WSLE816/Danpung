// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.util.Locale;

/** Resolve display text at render time. Wire values and saved layout IDs never change. */
final class UiText {
    private static volatile boolean english;

    private UiText() {}

    static boolean select(String saved, Locale system) {
        boolean next = "en".equals(saved) || (!"ko".equals(saved) && system != null
                && !"ko".equals(system.getLanguage()));
        boolean changed = english != next;
        english = next;
        return changed;
    }

    static boolean english() { return english; }

    static String t(String ko, String en) {
        return english ? en : ko;
    }

    static String[] labels(String[] original) {
        if (!english) return original;
        String[] result = new String[original.length];
        for (int i = 0; i < original.length; i++) result[i] = label(original[i]);
        return result;
    }

    /** Static catalogs outlive a language switch. Translate only complete catalog entries. */
    static String label(String key) {
        if (!english) return key;
        switch (key) {
            case "운전석 온도 (+/-)": return "Driver temperature (+/–)";
            case "온도(좌)": return "Temp L";
            case "운전석": return "Driver";
            case "3칸 스텝퍼": return "3 slots";
            case "조수석 온도 (+/-)": return "Passenger temperature (+/–)";
            case "온도(우)": return "Temp R";
            case "조수석": return "Passenger";
            case "풍량 조절": return "Fan speed";
            case "풍량": return "Fan";
            case "1열": return "Front";
            case "공통": return "Shared";
            case "송풍 방향 (풍향)": return "Air direction";
            case "풍향": return "Airflow";
            case "1칸 순환": return "Cycle · 1 slot";
            case "A/C (에어컨)": return "A/C";
            case "1칸 토글": return "Toggle · 1 slot";
            case "내/외기 순환": return "Air recirculation";
            case "내기": return "Recirc";
            case "SYNC (좌우 동기화)": return "SYNC (both sides)";
            case "전면 성에 제거": return "Front defrost";
            case "전면 유리": return "Front";
            case "뒷유리 열선": return "Rear defogger";
            case "후면 유리": return "Rear";
            case "운전석 스마트 시트 (열선↔통풍)": return "Driver smart seat (heat/cool)";
            case "스마트(좌)": return "Smart L";
            case "외기자동 1칸": return "Auto · 1 slot";
            case "조수석 스마트 시트 (열선↔통풍)": return "Passenger smart seat (heat/cool)";
            case "스마트(우)": return "Smart R";
            case "운전석 열선 시트 (고정)": return "Driver seat heat";
            case "열선(좌)": return "Heat L";
            case "1칸 3단": return "3 levels · 1 slot";
            case "조수석 열선 시트 (고정)": return "Passenger seat heat";
            case "열선(우)": return "Heat R";
            case "운전석 통풍 시트 (고정)": return "Driver seat ventilation";
            case "통풍(좌)": return "Cool L";
            case "조수석 통풍 시트 (고정)": return "Passenger seat ventilation";
            case "통풍(우)": return "Cool R";
            case "2열 좌측 열선 시트": return "Rear left seat heat";
            case "2열(좌)": return "Rear L";
            case "2열 좌": return "Rear L";
            case "1칸 2단": return "2 levels · 1 slot";
            case "2열 우측 열선 시트": return "Rear right seat heat";
            case "2열(우)": return "Rear R";
            case "2열 우": return "Rear R";
            case "핸들 열선 (스티어링 휠)": return "Heated steering wheel";
            case "핸들열선": return "Wheel";
            case "스마트 핸들 열선 / MAX A/C": return "Smart wheel heat / MAX A/C";
            case "스마트 핸들": return "Smart wheel";
            case "열선 ↔ MAX A/C": return "Wheel heat ↔ MAX A/C";
            case "운전석 스마트 시트": return "Driver smart seat";
            case "동승석 스마트 시트": return "Passenger smart seat";
            case "1칸 사양별": return "1 slot · varies";
            case "1. 기본 (좌 온도/우 풍량)": return "1. Default (temp L, fan R)";
            case "기본 · 좌 온도/우 풍량": return "Default · temp L, fan R";
            case "2. 운전석 공조집중": return "2. Driver controls";
            case "운전석 공조집중": return "Driver controls";
            case "3. 열선·핸들열선·성에": return "3. Heat and defrost";
            case "열선·핸들열선·성에 우선": return "Seat heat, wheel and defrost";
            case "4. 열선 제외 핵심": return "4. Essentials";
            case "열선 제외 핵심": return "Essentials without heat";
            case "5. 최소 3항목 진단": return "5. Test 3 controls";
            case "최소 3항목 진단 (온도2·풍량)": return "Test both temperatures and fan";
            case "6. ★추천 실속형": return "6. ★ Smart";
            case "★추천 스마트시트·핸들열선·풍량": return "★ Smart seats, wheel and fan";
            case "7. 물리온도 제외 · 열선·풍량 집중": return "7. Seats and fan";
            case "물리온도 제외 · 열선·스마트시트·풍량 집중": return "Heat, smart seats and fan without temperature";
            case "최대 A/C": return "Max A/C";
            case "최대 성에 제거": return "Max defrost";
            case "운전석 온도": return "Driver temp";
            case "동승석 온도": return "Passenger temp";
            case "운전석 구역 전원": return "Driver zone power";
            case "동승석 구역 전원": return "Passenger zone power";
            case "내기 순환": return "Recirculation";
            case "자동 공조": return "Auto climate";
            case "좌우 온도 연동": return "Sync temperatures";
            case "앞유리 성에 제거": return "Front defrost";
            case "상체 송풍": return "Face vents";
            case "하체 송풍": return "Foot vents";
            case "운전석 시트 열선": return "Driver seat heat";
            case "동승석 시트 열선": return "Passenger seat heat";
            case "핸들 열선": return "Heated wheel";
            case "뒷좌석 왼쪽 열선": return "Rear left heat";
            case "뒷좌석 오른쪽 열선": return "Rear right heat";
            case "운전석 시트 통풍": return "Driver seat cooling";
            case "동승석 시트 통풍": return "Passenger seat cooling";
            case "기록": return "Logs";
            case "공통 설정": return "General";
            case "진단": return "Diagnostics";
            case "시나리오": return "Scenarios";
            case "설정 관리": return "Settings";
            case "정보": return "About";
            case "확인 중": return "Checking";
            case "차선 · 연결 · 상태 · 무결성": return "Lanes · Link · Status · Integrity";
            case "연결 전환 시험": return "Switch tests";
            case "라이선스와 크레디트": return "License and credits";
            case "작게 85%": return "Small 85%";
            case "약간 작게 92%": return "Smaller 92%";
            case "표준 100%": return "Normal 100%";
            case "약간 크게 108%": return "Larger 108%";
            case "크게 115%": return "Large 115%";
            case "자동": return "Auto";
            case "하단 독": return "Bottom";
            case "좌측 독": return "Left";
            case "연결 실패": return "Link failed";
            case "차선 없음": return "No lanes";
            case "게이지": return "Gauge";
            case "기타": return "Other";
            case "소리 문제": return "Audio";
            case "차선": return "Lanes";
            case "연결": return "Link";
            case "동글": return "Wi-Fi";
            case "공조": return "Climate";
            case "상태": return "Status";
            case "무결성": return "Integrity";
            case "막대": return "Bar";
            case "거리": return "Distance";
            case "함께": return "Both";
            case "남은 거리": return "Remaining";
            case "보조 화살표": return "2nd arrow";
            case "보조 거리": return "2nd dist.";
            case "옆길": return "Side road";
            case "눈금": return "Scale";
            case "차로 수": return "Lanes";
            case "빈 차로": return "Empty";
            case "짝 화살표": return "Arrow pair";
            case "덫 막대": return "Trap bar";
            case "전체": return "All";
            case "기본": return "Default";
            case "★ 실속형": return "★ Smart";
            case "열선·풍량 집중": return "Seats & fan";
            case "13개 · 좌 온도 / 우 풍량": return "13 · Temp L, fan R";
            case "12개 · 풍량 컴팩트": return "12 · Compact fan";
            case "12개 · 온도 제외": return "12 · No temp";
            case "냉간 부팅 뒤 AA 탭, 곧바로 iPhone 탭": return "Cold start, select AA, then immediately select iPhone";
            case "시작, 확인 창은 실행": return "Start and confirm if prompted";
            case "시동 끔, 문 열고 닫기, 꺼지고 1분": return "Turn the car off, open and close the door, then wait 1 minute after shutdown";
            case "시동 켜기, 폰 만지지 않기": return "Start the car. Leave the phones alone.";
            case "3분 화면 보기, 메뉴에서 두 폰 보기": return "Watch for 3 minutes and check both phones in the menu";
            case "앱에서 번호와 가동 시간 보기": return "Check the number and uptime in the app";
            case "화면과 상관없이 메뉴에서 AA 폰 탭": return "Select the AA phone in the menu regardless of the current screen";
            case "AA 화면 나오면 메뉴 다시 열고 iPhone 탭, 초 세기": return "When AA appears, reopen the menu, select iPhone and start timing";
            case "다시 누르지 않고 2분": return "Wait 2 minutes without tapping";
            case "그대로 AA면 iPhone 한 번 더 탭, 2분": return "If AA remains, select iPhone once more and wait 2 minutes";
            case "메뉴에서 CP를 AA로": return "Switch from CarPlay to AA in the menu";
            case "시작": return "Start";
            case "AA 폰 알림창에 Android Auto 알림 있는지 메모": return "Note whether Android Auto appears in the AA phone's notifications";
            case "메뉴에서 AA 폰 탭": return "Select the AA phone in the menu";
            case "화면 보기": return "Watch the display";
            case "메뉴에서 AA를 CP로 (같은 부팅 두 번째 CP)": return "Switch from AA to CarPlay in the menu (second CarPlay this boot)";
            case "메뉴에서 iPhone 탭": return "Select iPhone in the menu";
            case "연결 중에 마음 바꾸기": return "Change selection while connecting";
            case "AA 화면 전에 메뉴 다시 열고 iPhone 탭, 초 세기": return "Before AA appears, reopen the menu, select iPhone and start timing";
            case "화면과 메뉴의 두 폰 보기, 붙은 순서 메모": return "Watch the screen and both phones in the menu. Note the connection order.";
            case "화면 바뀌자마자 되돌리기": return "Switch back as soon as the screen changes";
            case "CP 대체 시도 중 다시 탭": return "Tap again during CarPlay takeover";
            case "CP 화면이면 AA 탭, AA 화면까지 2분": return "If CarPlay is active, select AA and allow 2 minutes for it to appear";
            case "메뉴에서 iPhone 탭, 50초 세기": return "Select iPhone in the menu and wait 50 seconds";
            case "50초에 CP 없으면 iPhone 한 번 더 탭": return "If CarPlay is absent at 50 seconds, select iPhone again";
            case "BT 목록에서 CP를 AA로": return "Switch from CarPlay to AA via Bluetooth";
            case "차 BT 목록에서 AA 폰 탭, 끊기 창이면 취소": return "Select the AA phone in the car's BT list. Cancel any disconnect prompt.";
            case "BT 목록에서 AA를 CP로": return "Switch from AA to CarPlay via Bluetooth";
            case "차 BT 목록에서 iPhone 탭, 끊기 창이면 취소": return "Select iPhone in the car's BT list. Cancel any disconnect prompt.";
            case "BT 목록에서 CP 끊고 AA 고르기": return "Disconnect CarPlay in Bluetooth, then select AA";
            case "BT 목록에서 iPhone 탭, 끊기 창에서 예": return "Select iPhone in the BT list and confirm disconnect";
            case "CP 사라지면 메뉴에서 AA 폰 탭": return "When CarPlay disappears, select the AA phone in the menu";
            case "BT 목록에서 AA 끊고 iPhone 고르기": return "Disconnect AA in Bluetooth, then select iPhone";
            case "BT 목록에서 AA 폰 탭, 끊기 창에서 예": return "Select the AA phone in the BT list and confirm disconnect";
            case "AA 사라지면 메뉴에서 iPhone 탭": return "When AA disappears, select iPhone in the menu";
            case "안내와 음악 중 CP를 AA로": return "Switch from CarPlay to AA with music and guidance";
            case "티맵 안내, 음악, 1분 듣기": return "Listen to TMAP guidance and music for 1 minute";
            case "메뉴에서 AA 폰 탭, 2분": return "Select the AA phone in the menu and wait 2 minutes";
            case "네이버 안내와 Melon 켜기": return "Start Naver navigation and Melon";
            case "1분 듣고 안내 끝, 음악 멈춤": return "After 1 minute, end guidance and pause music";
            case "안내와 음악 중 AA를 CP로": return "Switch from AA to CarPlay with music and guidance";
            case "네이버 안내, Melon, 1분 듣기": return "Listen to Naver guidance and Melon for 1 minute";
            case "메뉴에서 iPhone 탭, 2분": return "Select iPhone in the menu and wait 2 minutes";
            case "티맵 안내와 음악 켜기": return "Start TMAP guidance and music";
            case "AA 폰 BT 껐다 켜서 팝업으로 전환": return "Cycle AA phone Bluetooth and switch via popup";
            case "AA 폰 설정 앱에서 BT 끄고 10초": return "Turn BT off in the AA phone settings for 10 seconds";
            case "AA 폰 BT 켜기": return "Turn the AA phone's BT back on";
            case "팝업이면 예, 2분 없으면 메뉴에서 AA 탭": return "Accept the popup. If none appears in 2 minutes, select AA in the menu.";
            case "다시 누르지 않고 2분, 화면 보기": return "Wait 2 minutes without tapping and observe";
            case "iPhone BT 껐다 켜고 30초 뒤 탭": return "Cycle iPhone Bluetooth, then tap after 30 seconds";
            case "iPhone 설정 앱에서 BT 끄고 10초": return "Turn BT off in iPhone settings for 10 seconds";
            case "BT 켜고 30초, CP가 저절로 오는지": return "Turn BT on and watch for automatic CarPlay for 30 seconds";
            case "iPhone이 Wi-Fi로 CP를 끝낸 뒤 AA 탭": return "End CarPlay via Wi-Fi, then select AA";
            case "iPhone 설정 앱에서 Wi-Fi만 끄기": return "Turn off only Wi-Fi in iPhone settings";
            case "iPhone Wi-Fi 켜고 1분 보기, 팝업은 누르지 않기": return "Enable iPhone Wi-Fi and watch for 1 minute. Ignore prompts.";
            case "AA 폰이 Wi-Fi로 AA를 끝낸 뒤 iPhone 탭": return "End AA via Wi-Fi, then select iPhone";
            case "AA 폰 설정 앱에서 Wi-Fi만 끄기": return "Turn off only Wi-Fi in the AA phone settings";
            case "AA 폰 Wi-Fi 켜고 2분, 팝업이면 예": return "Enable AA phone Wi-Fi, wait 2 minutes and accept any prompt";
            case "AA 중 iPhone이 스스로 돌아오기": return "Automatic return of iPhone during AA";
            case "iPhone 설정 앱에서 BT와 Wi-Fi 켜기, 만지지 않기": return "Enable BT and Wi-Fi on the iPhone and leave it alone";
            case "2분 화면과 메뉴 보기, 팝업이면 예": return "Watch the screen and menu for 2 minutes. Accept any prompt.";
            case "둘 다 붙었을 때 iPhone 탭": return "Select iPhone with both connected";
            case "화면과 상관없이 메뉴에서 iPhone 탭": return "Select iPhone in the menu regardless of the current screen";
            case "iPhone 돌아오자마자 탭": return "Select iPhone immediately on return";
            case "차 메뉴 열어 두기": return "Leave the car menu open";
            case "iPhone 설정 앱에서 BT와 Wi-Fi 켜기": return "Turn on BT and Wi-Fi in iPhone settings";
            case "메뉴에 iPhone 보이면 바로 탭, 초 세기": return "Select iPhone as soon as it appears and start timing";
            case "재부팅 뒤 AA를 CP로": return "Reboot, then switch AA to CarPlay";
            case "AA 화면 아니면 AA 탭, AA 화면까지 2분": return "If AA is absent, select it and allow 2 minutes";
            case "둘 다 붙었을 때 AA 폰 탭 (선택)": return "Select AA with both connected (optional)";
            case "iPhone 꺼 둔 채 재부팅, 첫 CP를 탭으로 (선택)": return "Reboot with iPhone off, then select CarPlay (optional)";
            case "iPhone 설정 앱에서 BT와 Wi-Fi 끄기": return "Disable BT and Wi-Fi in iPhone settings";
            case "시동 끔, 문 열고 닫기, 1분 뒤 시동 켜기": return "Turn the car off, open and close the door, then restart after 1 minute";
            case "AA 화면까지 3분, iPhone은 꺼 둠": return "Allow 3 minutes for AA. Keep iPhone disconnected.";
            case "메뉴에서 iPhone 탭, 못 누르면 메모": return "Select iPhone in the menu. Note if unavailable.";
            case "곧바로 iPhone BT와 Wi-Fi 켜기": return "Immediately enable iPhone BT and Wi-Fi";
            default: return key;
        }
    }
}
