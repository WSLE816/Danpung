// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.GuidanceDiagram.*;
import static kr.danpung.manager.UiText.t;

/** The examples have fixed inputs. The result and its caption share one
 * snapshot. A selected or edited preset is deliberately not the applied one. */
final class GuidancePreview {
    static final int UNKNOWN = -1, OFF = 0, FACTORY = 1, ESTIMATE = 2;
    final int lanes, tunnel, arrival, smart, focus, popup, splitClimate;
    final boolean paired, longGap, diagonal, match, climate;
    final RoutePreset policy;
    private final boolean draft;

    GuidancePreview(StatusModel status, RoutePreset candidate) {
        draft = candidate != null;
        policy = draft ? candidate : RoutePreset.applied(status);
        String selection = status.get("aa_stock_lanes", "");
        lanes = "estimate".equals(selection) ? ESTIMATE : "on".equals(selection) ? FACTORY
                : "off".equals(selection) ? OFF : UNKNOWN;
        smart = status.number("aa_seat_c", UNKNOWN);
        focus = toggle(status,"nav_focus");
        popup = toggle(status, "media_auto_popup");
        climate = status.on("projection_climate");
        splitClimate = climate ? toggle(status,"aa_split_cc") : OFF;
        tunnel = toggle(status, "tunnel_guide");
        arrival = toggle(status, "arrival_hold");
        int[] v = policy == null ? null : policy.values;
        // Rename at 348 m together with its own distance, one second
        // after the 677 m right turn. Vehicle speed is 36 km/h (10 m/s).
        paired = v != null && v[0] == 1 && 677 - 348 > v[2] + (677 >= v[3] ? v[4] : 0) + 10 + v[1];
        // In 45 seconds at 36 km/h, 450 of the original 900 m have been covered.
        longGap = v != null && v[7] != 0 && v[8] >= 45;
        diagonal = v != null && v[12] == 1;
        // Lane-section distance 30 m vs 39 m to turn, measured at the same instant.
        match = lanes == ESTIMATE && v != null && v[11] >= 9;
    }

    private static int toggle(StatusModel s, String key) {
        if (s.on(key)) return 1;
        String value = s.get(key, "");
        return "off".equals(value) || "0".equals(value) ? OFF : UNKNOWN;
    }

    boolean ready(int scene) {
        switch (scene) {
            case SMART: return !climate || (smart >= 0 && smart <= 35);
            case FOCUS: return focus != UNKNOWN;
            case SPLIT: return true;
            case TUNNEL: return tunnel != UNKNOWN;
            case CRAWL:
            case ARRIVAL: return arrival != UNKNOWN;
            case LANES: return lanes != UNKNOWN && (lanes != ESTIMATE || policy != null);
            default: return policy != null;
        }
    }

    private static String seconds(int ms) {
        if (ms % 1000 == 0) return Integer.toString(ms / 1000);
        String value = Integer.toString(1000 + ms % 1000);
        int end = 4;
        while (value.charAt(end - 1) == '0') end--;
        return ms / 1000 + "." + value.substring(1, end);
    }

    String caption(int scene) {
        if (!ready(scene)) return t("설정을 확인한 뒤 예시가 표시됩니다.", "Waiting for confirmed settings.");
        if (!climate && (scene == SMART || scene == SPLIT))
            return t("공조 꺼짐 · 공통 설정에서 공조를 켜고 휴대전화를 다시 연결하면 저장한 설정이 적용됩니다.",
                    "Climate off · Turn climate on in General and reconnect your phone to use the saved settings.");
        switch (scene) {
            case SMART:
                return t("스마트 핸들 배치 예시  ·  외기 ", "Smart wheel example  ·  Below ") + smart
                        + t("°C 미만은 열선, 이상은 MAX A/C를 표시합니다. 스마트 시트도 같은 기준으로 열선과 통풍을 전환합니다.",
                            "°C the button shows wheel heat, otherwise MAX A/C. Smart seats use the same threshold for heat or ventilation.");
            case FOCUS:
                // Focus mode only holds back automatic popups. They start off.
                if (popup == OFF) return t("자동 곡 전환 팝업 꺼짐 · 공통 설정에서 팝업과 길안내 집중 모드를 함께 켜면 회전 직전과 경고 중에만 자동 팝업을 숨깁니다.",
                    "Automatic track popups off · Turn on both popups and Navigation focus in General to hide them only near turns and during alerts.");
                return focus == 1 ? t("길안내 집중 켜짐 · 회전 직전과 경고 중에는 자동 곡 전환 팝업을 숨깁니다. 직접 넘긴 곡은 표시합니다.",
                    "Focus on · Automatic track popups are hidden near turns and during alerts. Manual skips still show.")
                    : t("길안내 집중 꺼짐 · 회전 직전에도 자동 곡 전환 팝업을 표시합니다. 직접 넘긴 곡도 표시합니다.",
                    "Focus off · Automatic track popups also appear near turns. Manual skips show too.");
            case SPLIT:
                if (splitClimate == 1) return t("AA 분할 공조 켜짐 · 파란색 휴대전화 화면에 공조를 요청합니다. 휴대전화에 따라 보이지 않을 수 있습니다. CarPlay는 순정 모드입니다.",
                    "AA split climate on · Controls are requested in the blue phone area. Some phones may hide them. CarPlay stays in stock mode.");
                return t("AA 분할 공조 꺼짐 · Android Auto에서 분할 화면 공조를 켜고 다시 연결하면 파란색 휴대전화 화면에 공조를 요청합니다. CarPlay는 순정 모드입니다.",
                        "AA split climate off · Turn on split-screen climate under Android Auto and reconnect to request controls in the blue phone area. CarPlay stays in stock mode.");
            case TUNNEL:
                return tunnel == OFF
                        ? t("꺼짐 · 이 예시에서는 정차 중에도 휴대전화가 남은 거리를 줄입니다. 단풍은 그 값을 그대로 표시합니다.",
                            "Off · This phone keeps counting down in traffic. Danpung passes through the reported distance.")
                        : t("켜짐 · 순정 터널 신호에 따라 차속으로 거리를 계산합니다. 정차 중에는 350m를 유지하고 출구에서 계산을 멈춥니다.",
                            "On · Factory entry starts speed correction. Distance pauses at 350 m when stopped. The exit signal ends automatic updates.");
            case CRAWL:
                return arrival == OFF
                        ? t("도착 안내 유지 꺼짐 · 목적지 40m 앞에서 AA 안내가 끝나면 거리 보정을 시작하지 않습니다.",
                            "Arrival hold off · When AA guidance ends 40 m from the destination, no distance is estimated.")
                        : t("도착 안내 유지 켜짐 · 40m 앞에서 안내가 끝나도 시속 5km로 계속 이동하면 약 29초 후 도착으로 추정합니다.",
                            "Arrival hold on · If guidance ends with 40 m left, driving at 5 km/h gives an estimated arrival about 29 seconds later.");
            case ARRIVAL:
                return arrival == OFF
                        ? t("꺼짐 · AA 안내가 종료되면 남은 거리를 추정하지 않습니다. CarPlay의 직접 도착 신호는 그대로 표시합니다.",
                            "Off · No distance estimate after AA guidance ends. Explicit CarPlay arrival still takes priority.")
                        : t("켜짐 · 목적지 8m 앞에서 안내가 끝났습니다. 3초간 정차하면 도착 기호가 3초간 보입니다. 안내 중 정차에는 적용되지 않습니다.",
                            "On · Guidance ended with 8 m left. Stop for 3 seconds to see the arrival icon for 3 seconds. A stop during active guidance does not qualify.");
            case LANES:
                if (lanes == OFF) return t("끔 · AA 추천이 없는 예시입니다. 주 안내는 유지하고 순정 차선을 추가하지 않습니다.",
                        "Off · Here AA has no recommendation. The main turn stays visible without a factory lane row.");
                if (lanes == FACTORY) return t("순정 차선 · 순정 그림과 해당 구간 거리 30m를 표시합니다. AA 회전까지의 거리는 위쪽에 따로 보입니다.",
                        "Factory lanes · This section is 30 m away. The distance to the AA turn appears separately above it.");
                return match
                        ? t("추천 추정 · 앞 교차로를 지나갈 때는 직진이 흰색입니다. 여기서 우회전하면 추천 방향만 파란색이고 나머지는 회색입니다.",
                            "Estimate lanes · At the junction 30 m ahead, white means continue straight and blue marks the right turn here. Other arrows are gray.")
                        : t("추천 추정 · 회전 39m와 차선 30m의 차이 9m가 현재 프리셋 범위를 벗어나서 순정 차선을 유지합니다.",
                            "Estimate lanes · The 9 m difference between 39 m and 30 m exceeds this preset’s window. Factory markings remain.");
            case GAP:
                if (policy.values[7] == 0) return t("기본 처리 · 일반 도로에서 시속 36km로 45초간 거리 수신이 끊긴 예시입니다. 연장 필터는 꺼져 있습니다.",
                        "Original · At 36 km/h on an open road there has been no distance update for 45 seconds. No extra hold is enabled.");
                int duration = policy.values[8];
                return t("일반 도로 · 최대 " + duration + "초. ", "Open road · Up to " + duration + " s. ")
                        + (longGap ? t("45초 뒤에도 회전 지점을 지나지 않아 마지막 안내를 유지합니다.",
                            "After 45 seconds the turn has not been passed, so the last instruction stays visible.")
                        : t("45초 뒤에는 유지 시간이 지나 이전 회전을 거둡니다.", "The hold has ended after 45 seconds."));
            case FORK:
                return diagonal ? t("주 안내는 두 갈래를 유지하고, 다음 갈림길만 비스듬한 화살표로 표시합니다.",
                        "The current fork stays split. The upcoming fork uses a diagonal arrow.")
                        : t("현재와 다음 갈림길을 모두 두 갈래로 표시합니다. 화살촉이 가리키는 쪽으로 진행합니다.",
                            "Both forks show the split. The arrowhead marks the direction to take.");
            default:
                String source = draft ? t("선택한 규칙 · ", "Selected rules · ") : policy.id == 0
                        ? t("필터 꺼짐 · ", "Filters off · ") : policy.id < 3
                        ? t("기본 프리셋 ", "Preset ") + policy.id + " · " : t("사용자 프리셋 · ", "User preset · ");
                if (!paired) return source + t("이 예시에서는 도로명 변경을 거르지 않아 348m 안내가 중간에 표시됩니다.",
                        "In this example the name change passes through, so 348 m appears between the turns.");
                String wait = seconds(policy.values[5]);
                return source + t("거리 급감과 도로명 변경을 최대 " + wait + "초 동안 대조합니다. 예시에서는 348m를 건너뛰고 우회전을 유지합니다.",
                    "Check a distance drop for up to " + wait + " s. Here the 348 m name change is skipped and the right turn stays visible.");
        }
    }
}
