// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A read-only snapshot. Equipment, observed state, vehicle access and saved AA layout have separate meanings. */
final class SeatDiagnostics extends DiagnosticReport {
    private final StatusModel sample;
    private final StatusModel settings;
    private final ClimateLayoutSpec layout;
    private final String service;
    private final boolean mixed;

    SeatDiagnostics(StatusModel sample, StatusModel settings) {
        this.sample = sample;
        this.settings = settings;
        this.layout = settings == null ? null : ClimateLayoutSpec.parseStrict(settings.get("cc_layout", ""));
        String backend = sample.get("seat.backend", "");
        mixed = "mixed".equals(backend);
        service = mixed ? t("좌석별 연결", "Per-seat sources")
                : "usm".equals(backend) ? "USM" : "bcm_vr".equals(backend) ? "BCM + VR" : "";
    }

    private String seatService(String key) {
        String source = sample.get(key + "source", "");
        if (!mixed && source.isEmpty()) return service;
        if ("usm".equals(source)) return "USM";
        if ("bcm".equals(source) || "vr".equals(source))
            return key.startsWith("seat.rear_") ? "BCM" : "BCM + VR";
        return "";
    }

    private static String unknown() { return t("미확인", "Unknown"); }

    private static String capacity(int n) {
        if (n == 0) return t("미장착", "Not fitted");
        if (n < 1 || n > 3) return unknown();
        return n + t("단", n == 1 ? " level" : " levels");
    }

    private String selected(String side) {
        if (layout == null) return unknown();
        if (layout.contains("SMART_SEAT_" + side)) {
            int limit = settings.number("aa_seat_c", -1);
            return t("스마트 시트", "Smart seat")
                    + (limit >= 0 && limit <= 35 ? " (" + limit + " °C)" : "");
        }
        boolean heat = layout.contains("HEAT_" + side), vent = layout.contains("VENT_" + side);
        if (heat && vent) return t("열선·통풍", "Heat and ventilation");
        if (heat) return t("열선", "Heat");
        if (vent) return t("통풍", "Ventilation");
        return t("버튼 없음", "No button");
    }

    private static String reason(String value) {
        switch (value) {
            case "ready": return t("차량 제어 가능", "Vehicle control available");
            case "no_equipment": return t("열선·통풍 미장착", "Heat and ventilation not fitted");
            case "unknown": return t("장착 사양 미확인", "Equipment unknown");
            case "no_state": return t("현재 단계 미수신", "Waiting for seat state");
            case "read_only": return t("차량 제어 제한", "Vehicle control restricted");
            case "disabled": return t("공조 제어 꺼짐", "Climate control off");
            case "rear_locked": return t("뒷좌석 잠금", "Rear controls locked");
            case "rear_pending": return t("뒷좌석 잠금 상태 미확인", "Rear lock unknown");
            case "no_heat": return t("열선 미장착", "No seat heating");
            case "stale": return t("이전 응답만 있음", "Outdated reading");
            case "unavailable": return t("차량 응답 없음", "No vehicle response");
            default: return t("제어 가능 여부 미확인", "Control availability unknown");
        }
    }

    private static String access(String value) {
        if ("ready".equals(value)) return t("가능", "available");
        if ("read_only".equals(value)) return t("제한", "restricted");
        return value.isEmpty() ? t("미확인", "unknown") : reason(value);
    }

    private static String state(String mode, int level) {
        if ("none".equals(mode) && level == 0) return t("꺼짐", "Off");
        if (level < 1 || level > 3) return unknown();
        if ("heat".equals(mode)) return t("열선 ", "Heat ") + level + t("단", "");
        if ("vent".equals(mode)) return t("통풍 ", "Ventilation ") + level + t("단", "");
        return unknown();
    }

    private static String age(int ms) {
        if (ms < 0) return unknown();
        if (ms < 1000) return ms + " ms";
        return (ms / 1000) + "." + ((ms % 1000) / 100) + t("초", " s");
    }

    private static final String[] SEATS = {"driver", "passenger", "rear_left", "rear_right"};
    private static final String[] SIDES = {"DRV", "PASS", "RL", "RR"};

    private void addSeat(final MainActivity app, LinearLayout row, int index, boolean stack) {
        String key = "seat." + SEATS[index] + ".";
        int heat = sample.number(key + "heat", -1), vent = sample.number(key + "vent", -1);
        String mode = sample.get(key + "mode", "");
        int level = sample.number(key + "level", -1), elapsed = sample.number(key + "age_ms", -1);
        String aa = sample.get(key + "reason", "");
        // A missing service has a common cause. Never infer permission from the other client.
        String cp = sample.get(key + "cp_reason", "ready".equals(aa) || "read_only".equals(aa) ? "" : aa);
        // Match the domain diagnostic's two- and three-step scale and its
        // five-second freshness bound. Keep a valid old reading visible.
        boolean supported = heat >= 0 && heat <= 3 && vent >= 0 && vent <= 3 && heat + vent > 0;
        boolean fits = "none".equals(mode) && level == 0
                || level > 0 && ("heat".equals(mode) && level <= heat || "vent".equals(mode) && level <= vent);
        String observed = fits ? state(mode, level) : unknown();
        String via = seatService(key);
        if (via.isEmpty() || !supported || !fits || elapsed < 0 || elapsed > 5000) {
            if ("ready".equals(aa)) aa = "";
            if ("ready".equals(cp)) cp = "";
        }
        boolean ready = "ready".equals(aa) && "ready".equals(cp);
        int accent = ready ? DanpungColors.EMERALD : DanpungColors.AMBER;
        LinearLayout tile = new LinearLayout(app);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setPadding(app.dp(10), app.dp(6), app.dp(6), app.dp(6));
        tile.setBackground(DanpungIcons.leftAccentSurface(app.density(),
                DanpungColors.CARD_SUBTLE, DanpungColors.RULE, accent, 7f));
        final String title = index == 0 ? t("운전석", "Driver") : index == 1 ? t("동승석", "Passenger")
                : index == 2 ? t("뒷좌석 왼쪽", "Rear left") : t("뒷좌석 오른쪽", "Rear right");
        String why = aa.equals(cp) ? reason(aa) : "AA " + access(aa) + "  ·  CarPlay " + access(cp);
        TextView heading = app.text(title + "  ·  " + why, 13);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(accent);
        tile.addView(heading);
        TextView text = app.text(t("열선 ", "Heat ") + capacity(heat) + t("  ·  통풍 ", "  ·  Vent ") + capacity(vent)
                + t("\n관측 상태  ", "\nObserved  ") + observed
                + t("\n응답 경과  ", "\nSample age  ") + age(elapsed)
                + (mixed ? t("\n연결 경로  ", "\nSource  ") + (via.isEmpty() ? unknown() : via) : "")
                + t("\nAA 저장 배치  ", "\nSaved AA layout  ") + selected(SIDES[index]), 12);
        text.setTextColor(DanpungColors.TEXT_SOFT);
        text.setPadding(0, app.dp(4), 0, 0);
        text.setLineSpacing(app.dp(1), 1.05f);
        tile.addView(text);
        int raw = sample.number(key + "raw", -1);
        final String details = text.getText().toString()
                + (mixed ? "" : t("\n차량 응답 경로  ", "\nVehicle source  ") + (via.isEmpty() ? unknown() : via))
                + t("\n차량 상태 코드  ", "\nVehicle status code  ") + (raw >= 2 && raw <= 8 ? Integer.toString(raw) : unknown())
                + "\n\nAndroid Auto  ·  " + reason(aa) + "\nCarPlay  ·  " + reason(cp)
                + t("\n\n확인한 시점의 상태입니다. 이 화면에서는 시트를 조작하지 않습니다.",
                    "\n\nSnapshot only. Opening this card sends no seat commands.");
        View.OnClickListener inspect = new View.OnClickListener() {
            @Override public void onClick(View ignored) {
                app.titledDialog(title).setMessage(details).setPositiveButton(t("닫기", "Close"), null).show();
            }
        };
        tile.setOnClickListener(inspect);
        heading.setOnClickListener(inspect);
        LinearLayout.LayoutParams slot = stack ? new LinearLayout.LayoutParams(-1, -2)
                : new LinearLayout.LayoutParams(0, -2, 1f);
        if ((index & 1) != 0) slot.setMargins(stack ? 0 : app.dp(5), stack ? app.dp(5) : 0, 0, 0);
        row.addView(tile, slot);
    }

    private void seats(MainActivity app, LinearLayout box, boolean stack, int first) {
        LinearLayout row = new LinearLayout(app);
        row.setOrientation(stack ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        row.setBaselineAligned(false);
        addSeat(app, row, first, stack);
        addSeat(app, row, first + 1, stack);
        box.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    private static String buttonReason(char code) {
        switch (code) {
            case 'r': return t("상태 확인", "State confirmed");
            case 'p': return t("연결 초기 응답 대기", "Waiting for initial response");
            case 'a': return t("이번 화면에 없음", "Not in this session");
            case 's': return t("스마트 시트가 다른 기능 선택", "Smart seat chose the other mode");
            case 'u': return reason("unknown");
            case 'n': return t("해당 기능 미장착", "Feature not fitted");
            case 'm': return t("현재 상태 미수신", "Waiting for current state");
            case 'b': return reason("read_only");
            case 'l': return reason("rear_locked");
            case 'q': return reason("rear_pending");
            case 't': return reason("stale");
            case 'd': return t("활성화 전송 미확인", "Enable update not observed");
            case 'v': return t("A/C와 풍량으로 확인", "Based on A/C and fan");
            default: return unknown();
        }
    }

    private static String observation(boolean aa, int bits, int slot) {
        if ((bits & (1 << slot)) == 0) return aa ? t("비활성", "Disabled") : t("미수신", "Missing");
        return aa ? t("활성", "Enabled") : t("수신", "Received");
    }

    private boolean controls(MainActivity app, LinearLayout box, boolean aa) {
        String key = aa ? "seat.aa." : "seat.cp.";
        String reasons = sample.get(key + "buttons", "");
        int first = sample.number(key + "first", -1), latest = sample.number(key + "latest", -1);
        int shown = sample.number(key + "shown", -1);
        if (!reasons.matches("[rpasunmblqtdv-]{22}") || shown < 0 || shown > CpClimateLayout.FULL
                || ((first | latest) & ~shown) != 0) return false;
        StringBuilder issues = new StringBuilder(), rest = new StringBuilder();
        int count = 0;
        for (int i = 0; i < reasons.length(); i++) {
            char status = reasons.charAt(i);
            if (status == '-') continue;
            boolean attention = status != 'r' && status != 'v' && status != 's';
            StringBuilder line = attention ? issues : rest;
            if (attention) count++;
            String name = aa && i == 13 ? t("풍향", "Air direction") : UiText.label(CpClimateLayout.LABELS[i]);
            line.append('\n').append(name).append("  ·  ").append(buttonReason(status));
            if ((shown & (1 << i)) != 0) line.append("    ").append(observation(aa, first, i))
                    .append(" → ").append(observation(aa, latest, i));
        }
        String title = aa ? "Android Auto" : "CarPlay";
        String info = aa ? t("처음 → 최근에 전송한 버튼 상태", "Button state sent, first → latest")
                : t("처음 → 최근에 차량에서 받은 상태입니다. iPhone 화면 표시는 다를 수 있습니다.",
                    "Vehicle readings, first → latest. The iPhone display may differ.");
        if (aa && "0".equals(sample.get(key + "seed", ""))) {
            info += t("\n첫 전송은 차량 응답 전의 초기값입니다.", "\nThe first update used defaults before vehicle data arrived.");
        }
        app.note(box, title + (count > 0 ? t("  ·  확인할 항목 " + count + "개", "  ·  " + count + (count == 1 ? " item to check" : " items to check"))
                : t("  ·  버튼 상태 확인", "  ·  Button status")));
        toggle(app, box, info + issues + rest, aa ? 8 : 16,
                t(title + " 버튼별 상태 보기", "Show " + title + " button details"),
                t(title + " 버튼별 상태 접기", "Hide " + title + " button details"));
        return true;
    }

    @Override void render(MainActivity app, LinearLayout box, boolean stack) {
        box.removeAllViews();
        app.subHeading(box, t("앞좌석 공조  ·  ", "Front seats  ·  ") + (service.isEmpty() ? unknown() : service));
        seats(app, box, stack, 0);
        if (!sample.get("seat.rear_left.reason", "").isEmpty() || !sample.get("seat.rear_right.reason", "").isEmpty()) {
            app.subHeading(box, t("뒷좌석 공조", "Rear seats"));
            seats(app, box, stack, 2);
        }
        app.note(box, t("좌석을 누르면 제어 조건을 확인할 수 있습니다.", "Tap a seat for control details."));
        boolean seen = controls(app, box, true);
        if (!controls(app, box, false) && !seen) {
            app.note(box, t("공조 화면 연결 기록이 있어야 버튼별 상태를 볼 수 있습니다.",
                    "Button details appear after a climate session is observed."));
        }
        if (settings != null) app.note(box, settings.ccLayoutLiveLine(true));
        app.note(box, t("조회 시점의 상태입니다. 정차 중 순정 버튼을 조작한 뒤 공조를 다시 눌러 비교하세요.",
                "Readings are from the last check. While parked, use a vehicle control and tap Climate again to compare."));
    }
}
