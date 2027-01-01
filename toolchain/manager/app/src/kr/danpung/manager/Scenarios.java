package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

/** Display adapters. The test session, validity and one-shot delivery belong to DCore. */
final class Scenarios {
    private Scenarios() {}
    // IDs are shared with DCore, including the EV-only row and retired IDs 2 and 8.
    private static final int[] ALL = {0,1,3,4,5,6,7,9,10};
    private static final int[] GENERAL = {0,1,3,5,6,7,9,10};
    static int modeAt(boolean ev, int row) { return (ev ? ALL : GENERAL)[row]; }

    static String[] modes(boolean ev) {
        int[] choices = ev ? ALL : GENERAL;
        String[] options = new String[choices.length];
        for (int row = 0; row < options.length; row++) options[row] = modeName(choices[row]);
        return options;
    }

    static String modeName(int mode) {
        String both = t("AA·무선 CP  ", "AA / Wireless CP  ");
        String cp = t("무선 CP  ", "Wireless CP  ");
        String legacy = t(" · 하위 호환", " · Legacy");
        String inactive = t(" · 미동작", " · Inactive");
        switch (mode) {
            case 1: return both + t("입력 확인", "Input test");
            case 3: return both + t("포커스 이동·선택", "Focus and select") + legacy;
            case 4: return both + t("충전소 조회", "Station lookup") + inactive;
            case 5: return cp + t("상하 이동·선택", "Up / down and select") + inactive;
            case 6: return cp + t("좌우 이동·선택", "Left / right and select") + inactive;
            case 7: return cp + t("한 칸 이동·뒤로", "One step and back") + inactive;
            case 9: return cp + t("한 칸 이동·홈", "One step and Home") + inactive;
            case 10: return cp + t("지도 확대·축소", "Map zoom") + inactive;
            default: return t("시험 끔 · 공통 설정 사용", "Tests off · Use General settings");
        }
    }
    static String modeHint(int mode) {
        switch (mode) {
            case 1: return t("돌리거나 누른 후 입력 확인을 누르세요. 폰에는 보내지 않습니다.",
                    "Turn or press, then tap Read input. Nothing is sent to the phone.");
            case 3: return t("하위 호환용입니다. 평소에는 공통 설정에서 포커스 이동·선택을 켜세요.",
                    "Legacy test. For everyday use, enable Move focus and select in General.");
            case 4: return t("노브로 조회하는 시험입니다. 정차·P단에서 폰 화면으로 돌아가 90초 안에 한 번 누르세요.",
                    "Tests knob lookup. While parked in P, return to the phone view and press once within 90 s.");
            case 5: case 6: return t("하위 호환 시험입니다. 무선 CP에서 돌려 방향을 바꾸고 짧게 눌러 선택합니다.",
                    "Legacy test. In wireless CP, turn to move and press to select.");
            case 7: return t("하위 호환 시험입니다. 한 칸씩 이동하고 짧게 누르면 뒤로 가기를 요청합니다.",
                    "Legacy test. Turn one step at a time and press for Back.");
            case 9: return t("하위 호환 시험입니다. 한 칸씩 이동하고 짧게 누르면 홈을 요청합니다.",
                    "Legacy test. Turn one step at a time and press for Home.");
            case 10: return t("정차 후 무선 CP 지도를 열고 한 칸씩 돌리세요. 중앙 화면에 직접 요청합니다. 전송 기록이 있어도 지도가 바뀌지 않을 수 있습니다.",
                    "While parked, turn slowly on a wireless CP map. A direct request can be logged without a visible zoom change.");
            default: return t("공통 설정의 포커스 이동·선택이 꺼져 있으면 순정 동작을 유지합니다.",
                    "Factory behavior is preserved when Move focus and select is off in General.");
        }
    }

    static String station(String hex) {
        if (!hex.matches("(?:[0-9a-f]{2}){1,160}")) return "";
        byte[] data = new byte[hex.length() / 2];
        for (int i = 0; i < data.length; i++)
            data[i] = (byte)Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return new String(data, java.nio.charset.Charset.forName("UTF-8"));
    }
    static String event(String key) {
        String[] v = key.split(",", -1);
        if (v.length != 5) return t("입력 기록 없음", "No input recorded");
        String kind = "223".equals(v[1]) ? t("위·시계", "Up / CW")
                : "224".equals(v[1]) ? t("아래·반시계", "Down / CCW") : t("누름", "Press");
        return v[0].toUpperCase(java.util.Locale.US) + "  " + kind + " (" + v[1] + ")  "
                + v[2] + "  #" + v[3] + "  " + eventLabel(v[4]);
    }
    private static String eventLabel(String code) {
        switch (code) {
            case "input": return t("입력 확인", "Input observed");
            case "rotate": return t("회전 전송", "Rotation sent");
            case "click": return t("키 전송", "Key sent");
            case "hold": return t("누르는 중", "Pressed");
            case "cancel": return t("클릭 취소", "Click cancelled");
            case "vertical": return t("상하 입력 전송", "Vertical input sent");
            case "horizontal": return t("좌우 입력 전송", "Horizontal input sent");
            case "mapin": return t("확대 요청 대기 · 지도를 확인하세요.", "Zoom in queued. Check the map.");
            case "mapout": return t("축소 요청 대기 · 지도를 확인하세요.", "Zoom out queued. Check the map.");
            case "mapbusy": return t("앞선 요청 처리 중 · 천천히 돌리세요.", "Request pending. Turn more slowly.");
            case "mapnone": return t("무선 CP 화면과 연결 상태를 확인하세요.", "Check wireless CP and the active screen.");
            case "home": return t("홈 요청 전송", "Home sent");
            case "back": return t("뒤로 요청 전송", "Back sent");
            case "unbound": return t("폰이 이 키를 등록하지 않았습니다.", "Phone did not bind this key.");
            case "blocked": return t("화면과 입력 상태를 확인하세요.", "Check the active screen and input.");
            case "reconnect": return t("폰을 다시 연결하세요.", "Reconnect the phone.");
            case "unsupported": return t("이 연결에서는 지원되지 않습니다.", "Unavailable on this connection.");
            case "partial": return t("입력 일부만 전송됨", "Partial input");
            case "near": return t("충전소 조회 요청", "Station requested");
            case "select": return t("눌러서 한 곳 조회", "Press to search");
            default: return t("전송 실패", "Send failed");
        }
    }
    private static String flag(StatusModel m, String key) {
        int v = m.number(key, -1);
        return v == 1 ? t("켜짐", "On") : v == 0 ? t("꺼짐", "Off") : "—";
    }
    private static String value(StatusModel m, String key, String unit) {
        int v = m.number(key, -1);
        return v < 0 ? "—" : v + unit;
    }
    static String telemetry(StatusModel m) {
        return t("표시 ", "Indicator ") + flag(m, "ev_indicator") + t("  ·  설정 ", "  ·  Setting ") + flag(m, "ev_setting")
                + "  ·  READY " + flag(m, "ev_ready") + "  ·  P " + flag(m, "ev_gear_p")
                + "\n" + t("잔량 ", "Battery ") + value(m, "ev_soc", "%") + t("  ·  주행 가능 ", "  ·  Range ")
                + value(m, "ev_range", " km");
    }
    static String result(String s, boolean ev) {
        if (ev) return result(s);
        switch (s) {
            case "ok": case "busy": case "unsupported": case "timeout": return result(s);
            case "blocked": case "park":
                return t("정차·P단과 차량 상태를 확인하세요.", "Check Park and vehicle status.");
            default: return result("failed");
        }
    }
    static String lookup(String result, int step) {
        String label;
        switch (step) {
            case 1: label = t("EV 모듈 확인", "EV module"); break;
            case 2: label = t("연결 확인", "Session check"); break;
            case 3: case 4: label = t("차량 상태 읽기", "Vehicle status"); break;
            case 5: case 8: label = t("정차 상태 확인", "Parking check"); break;
            case 6: label = t("순정 내비 요청 전송", "Stock navigation request"); break;
            case 12: label = t("순정 내비 응답 대기", "Waiting for navigation"); break;
            case 13: label = t("관리 앱 수신 연결 확인", "Manager receiver"); break;
            case 7: label = t("응답 내용 확인", "Station information"); break;
            case 9: case 10: label = t("임시 저장", "Save selection"); break;
            default: return result(result);
        }
        return label + " · " + result(result);
    }

    static String result(String s) {
        switch (s) {
            case "idle": return t("취소할 예약이 없습니다. 전송 결과를 확인하세요.", "Nothing pending. Check the last delivery.");
            case "waiting": return t("예약 중 · 해당 폰 화면으로 전환하세요.", "Pending. Switch to the target phone screen.");
            case "sent": return t("요청을 보냈습니다. 폰에서 장소와 경로를 확인하세요.", "Request sent. Check the place and route on your phone.");
            case "unknown": return t("응답 미확인 · 다시 보내기 전에 폰을 확인하세요.", "No reply. Check the phone before retrying.");
            case "cancelled": return t("예약을 취소했습니다.", "Cancelled.");
            case "choose_dc": return t("순정 내비에서 급속 충전소를 목적지로 선택한 뒤 현재 상태를 확인하세요.", "Choose a DC destination in stock navigation, then check status.");
            case "active": return t("차량에서 이미 작동 중으로 표시합니다.", "Vehicle indicates active conditioning.");
            case "oem_owned": return t("순정 안내나 EV 설정에서 직접 종료하세요.", "Stop via stock navigation or EV settings.");
            case "opened": return t("순정 화면 열기를 요청했습니다.", "Requested stock screen.");
            case "busy": return t("다른 작업이 진행 중입니다.", "Another action is running.");
            case "unsupported": return t("지원이 확인되지 않았습니다. 차종과 연결 설정을 확인하세요.", "Unsupported. Check vehicle and connection settings.");
            case "aa_off": return t("AA 목적지 전송을 켜고 다시 시도하세요.", "Enable AA destinations and retry.");
            case "aa_enabled": return t("전송을 켰습니다. 장소를 확인한 뒤 ‘10초 뒤 AA’를 다시 누르세요.", "Enabled. Check the place and press ‘AA in 10 s’ again.");
            case "aa_reconnect": return t("이번 연결에 목적지 채널이 없습니다. 개발 모드를 켠 상태에서 AA를 다시 연결하세요.", "Destination service absent. Reconnect AA in developer mode.");
            case "aa_register": return t("차량에서 AA 목적지 채널을 등록하지 못했습니다. USB 기록을 저장하세요.", "The receiver could not register the destination service. Save USB logs.");
            case "aa_owner": return t("AA 연결이 바뀌었습니다. 새 연결에서 다시 조회하세요.", "AA session changed. Search again on the new session.");
            case "aa_classic": return t("순정 AA 1.6 모드에서는 전송할 수 없습니다.", "Unsupported on legacy AA 1.6.");
            case "aa_not_open": return t("휴대전화가 AA 목적지 채널을 열지 않았습니다. AA를 다시 연결한 뒤에도 같으면 폰과 AA 버전을 기록하세요.",
                    "The phone has not opened the AA destination channel. Reconnect and record the phone and AA versions if this continues.");
            case "cp_session": return t("무선 CarPlay 연결을 확인한 뒤 다시 시도하세요.", "Check the wireless CarPlay session and retry.");
            case "no_session": return t("해당 폰 연결을 찾지 못했습니다.", "No matching phone session.");
            case "no_station": return t("사용할 수 있는 충전소가 없습니다.", "No station found.");
            case "no_route": return t("순정 안내를 시작한 뒤 목적지를 다시 불러오세요.", "Start guidance in stock navigation and load the destination again.");
            case "expired": case "stale": return t("선택이 만료됐거나 연결이 바뀌었습니다. 다시 조회하세요.", "Selection expired or session changed. Search again.");
            case "timeout": return t("응답 시간이 초과됐습니다.", "Request timed out.");
            case "park": case "blocked": return t("정차·P단, 차량 상태와 순정 EV 설정을 확인하세요.", "Check Park, vehicle status and EV settings.");
            case "ok": return t("완료", "Done");
            default: return t("확인하지 못했습니다. 개발 모드와 차량 지원을 확인하세요.", "Unavailable. Check developer mode and vehicle support.");
        }
    }
}
