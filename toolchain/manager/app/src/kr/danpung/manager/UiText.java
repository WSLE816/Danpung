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
            default: return key;
        }
    }
}
