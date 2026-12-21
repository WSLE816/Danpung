// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.graphics.Typeface;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A current-boot observation of one attempt, independent of the ordinary log segments. */
final class ReturnDiagnostics extends DiagnosticReport {
    private final String raw;
    private final String[] fields;

    ReturnDiagnostics(StatusModel sample, String raw) {
        this.raw = raw;
        String data = sample.get("return_trace", "");
        fields = data.length() <= 128 ? data.split(",", -1) : new String[0];
    }

    private boolean readable() {
        if (fields.length != 11 || !fields[0].matches("[23]") || !fields[1].matches("[012]")
                || !fields[2].matches("[01]") || !fields[3].matches("[01]")
                || !fields[4].matches("0|[3-8]|1[1-3]") || !fields[5].matches("[0-4]")
                || !fields[6].matches("[01]")) return false;
        for (int i = 7; i < fields.length; i++)
            if (!fields[i].matches("x|0|[1-9][0-9]{0,9}")) return false;
        if ("2".equals(fields[1]) && !("0".equals(fields[2]) && "0".equals(fields[6]))) return false;
        return !"x".equals(fields[7]) || ("1".equals(fields[6]) && "0".equals(fields[1])
                && "x".equals(fields[8]) && "x".equals(fields[9]) && "x".equals(fields[10]));
    }

    private String when(int index) {
        return "x".equals(fields[index]) ? t("미확인", "Not observed") : "+" + fields[index] + " ms";
    }

    private String reason() {
        switch (fields[4]) {
            case "3": return t("화면 자동 열기 꺼짐", "Automatic opening is off");
            case "4": return t("통화로 화면 전환 보류", "Screen held during a call");
            case "5": return t("후방 카메라 사용 중 보류", "Screen held for the rear camera");
            case "6": return t("전원 또는 화면 상태로 보류", "Held by power or display state");
            case "7": return t("음성 또는 긴급 기능 사용 중", "Voice or emergency service active");
            case "8": return t("기존 화면 유지", "Previous screen retained");
            case "11": return t("연결 종료 요청 확인", "Disconnect requested");
            case "12": return t("화면 열기 요청 실패", "Could not request the screen");
            case "13": return t("화면 준비 대기", "Waiting for the screen");
            default:
                if (!"x".equals(fields[10])) return t("전면 표시 확인", "Foreground confirmed");
                if ("1".equals(fields[3])) return t("세션 종료", "Session ended");
                if (!"x".equals(fields[9])) return t("화면 열기 요청까지 확인", "Screen requested");
                if (!"x".equals(fields[7])) return t("세션 연결 확인", "Session established");
                return t("블루투스 통신 확인", "Bluetooth activity observed");
        }
    }

    @Override void render(MainActivity app, LinearLayout box, boolean compact) {
        box.removeAllViews();
        if (!readable()) {
            app.note(box, t("이번 시동의 연결 기록이 아직 없습니다.", "No connection recorded this ignition cycle."));
        } else {
            boolean cable = "2".equals(fields[1]), radio = "1".equals(fields[1]);
            String name = "2".equals(fields[0]) ? "Android Auto" : "CarPlay";
            if (cable) name += t("  ·  유선", "  ·  USB");
            if (radio) name += "1".equals(fields[2]) ? t("  ·  같은 휴대전화 복귀", "  ·  Returning phone")
                    : t("  ·  무선", "  ·  Wireless");
            String ended = "1".equals(fields[3]) && !"x".equals(fields[10]) && !"11".equals(fields[4])
                    ? t("  ·  이후 종료", "  ·  Ended later") : "";
            TextView top = app.text(name + "    " + reason() + ended, compact ? 12 : 14);
            top.setTypeface(Typeface.DEFAULT_BOLD);
            top.setTextColor(DanpungColors.LINK);
            box.addView(top);
            if (!cable) {
                line(app, box, t("블루투스 통신", "Bluetooth link"),
                        "1".equals(fields[6]) ? t("첫 관측", "First observation") : t("미확인", "Not observed"));
                String wifi = "3".equals(fields[5]) ? t("USB Wi-Fi", "USB Wi-Fi")
                        : "1".equals(fields[5]) ? t("내장 Wi-Fi", "Built-in Wi-Fi") : "Wi-Fi";
                line(app, box, wifi, radio ? t("무선 세션에서 확인", "Confirmed by session") : t("미확인", "Not observed"));
            }
            line(app, box, t("세션 시작", "Session started"), when(7));
            line(app, box, t("영상 활성", "Video enabled"), when(8));
            line(app, box, t("화면 열기 요청", "Open request"), when(9));
            line(app, box, t("전면 표시 확인", "Foreground observed"), when(10));
            app.note(box, t("이번 시동의 최근 한 건입니다. 시간은 첫 관측부터 계산합니다. 미확인만으로 오류를 판단할 수 없습니다.",
                    "Latest attempt this ignition cycle. Times start at the first observation. Missing steps do not prove a failure."));
        }
        if (!raw.isEmpty()) toggle(app, box, raw, RAW);
    }
}
