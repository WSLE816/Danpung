// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import static kr.danpung.manager.UiText.t;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** The confirmation belongs to the installed APK. The notes compare product releases. */
final class WhatsNew {
    static final String RELEASE_RANGE = "1.0.0 → 1.0.1";
    private static final String BUILD = About.VERSION + "/" + About.VERSION_CODE;
    private final MainActivity app;
    private AlertDialog window;
    private ScrollView scroll;
    private GuidanceExamples examples;
    int offset() { return scroll == null ? 0 : scroll.getScrollY(); }
    void restoreOffset(int value) { MainActivity.restoreScroll(scroll, value); }
    void update(StatusModel status) {
        if (showing() && examples != null) examples.update(status);
    }
    int selected() { return examples == null ? 0 : examples.selected(); }
    void select(int scene) { if (examples != null) examples.select(scene); }
    private boolean pending = true;
    private boolean openedManually;

    WhatsNew(MainActivity app) { this.app = app; }

    static String channel(StatusModel status) {
        if (!("danpung-" + About.VERSION).equals(status.get("build", ""))) return "";
        String tier = status.get("build_tier", "");
        if ("official-release".equals(tier)) return "official";
        if ("fast-test".equals(tier)) return "test";
        return "";
    }

    // releases.xml is private to the installed APK. A release note identifier
    // never acknowledges a build. Only the explicit confirmation advances
    // the persisted version, and a downgrade must not move it backwards.
    private static final String LOCAL = "app";

    private static int[] version(String value) {
        if (value == null || value.length() > 60
                || !value.matches("[0-9]{1,8}\\.[0-9]{1,8}\\.[0-9]{1,8}-r[0-9]{1,8}(/[0-9]{1,10})?")) return null;
        String[] fields = value.split("\\.|-r|/");
        int[] numbers = new int[5];
        try {
            for (int i = 0; i < fields.length; i++) numbers[i] = Integer.parseInt(fields[i]);
            return numbers;
        } catch (NumberFormatException bad) { return null; }
    }

    static boolean newer(String current, String saved) {
        int[] a = version(current), b = version(saved);
        if (a == null) return false;
        if (b == null) return true;
        for (int i = 0; i < a.length; ++i) {
            if (a[i] != b[i]) return a[i] > b[i];
        }
        return false;
    }

    private static String read(SharedPreferences store, String channel) {
        try { return store.getString("ack/" + channel, ""); }
        catch (ClassCastException legacy) { return ""; }
    }

    private static String latest(SharedPreferences store, String channel) {
        String saved = read(store, LOCAL);
        if (!"official".equals(channel)) {
            String test = read(store, "test");
            if (newer(test, saved)) saved = test;
        }
        if (!"test".equals(channel)) {
            String official = read(store, "official");
            if (newer(official, saved)) saved = official;
        }
        return saved;
    }

    String acknowledgement() {
        String saved = latest(app.getSharedPreferences("releases", Context.MODE_PRIVATE), app.releaseChannel());
        int[] parts = version(saved);
        if (parts == null) return t("새 기능 확인 기록 없음", "No updates acknowledged");
        return t("새 기능 확인 버전  ·  ", "Last acknowledged  ·  ")
                + parts[0] + "." + parts[1] + "." + parts[2] + "-r" + parts[3];
    }

    private static boolean acknowledge(SharedPreferences store, String channel) {
        if (!newer(BUILD, latest(store, channel))) return true;
        String previous = read(store, channel);
        String key = "ack/" + channel;
        if (store.edit().putString(key, BUILD).commit()) return true;
        // KitKat may already have updated the process cache on I/O failure.
        store.edit().putString(key, previous).apply();
        return false;
    }

    void launch() { pending = !showing(); }
    boolean showing() { return window != null && window.isShowing(); }
    boolean manual() { return openedManually; }

    void dismiss() {
        if (window != null) window.dismiss();
        window = null;
        examples = null;
        scroll = null;
    }

    void show(StatusModel status, boolean manual, int height) {
        if (showing() || (!manual && !pending)) return;
        String tier = channel(status);
        final String channel = tier.isEmpty() ? LOCAL : tier;
        final SharedPreferences store = app.getSharedPreferences("releases", Context.MODE_PRIVATE);
        final boolean seen = !newer(BUILD, latest(store, channel));
        pending = false;
        if (!manual && seen) return;
        openedManually = manual;
        LinearLayout card = new LinearLayout(app);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(DanpungColors.PANE);
        int pad = app.dp(12);
        card.setPadding(pad, app.dp(6), pad, app.dp(9));
        LinearLayout header = new LinearLayout(app);
        header.setOrientation(LinearLayout.HORIZONTAL);
        TextView title = app.text(t("단풍 새 기능", "What’s new in Danpung") + "  ·  " + RELEASE_RANGE, 17);
        title.setTextColor(DanpungColors.AMBER);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(0, app.dp(8), 0, app.dp(9));
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView hint = app.text(t("아래로 스크롤  ↓", "Scroll down  ↓"), 13);
        hint.setTextColor(DanpungColors.TEXT_SOFT);
        header.addView(hint, new LinearLayout.LayoutParams(-2, -2));
        card.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout body = new LinearLayout(app);
        body.setOrientation(LinearLayout.VERTICAL);
        examples = new GuidanceExamples(app, null, height < 400 ? 110 : 138);
        examples.update(status);
        body.addView(examples);
        releaseNotes(body);
        scroll = new ScrollView(app);
        scroll.addView(body);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, app.dp(Math.max(76, Math.min(355, height - 172)))));
        // Keep both actions visible when the content scrolls. Only the
        // secondary action can advance the stored version.
        LinearLayout actions = new LinearLayout(app);
        actions.setBaselineAligned(false);
        actions.setPadding(0, app.dp(7), 0, 0);
        if (!seen) {
            final Button confirm = action(t("다시 열지 않기", "Don’t show again"), false, null);
            confirm.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    String live = app.releaseChannel();
                    String destination = LOCAL.equals(channel) && !live.isEmpty() ? live : channel;
                    if (acknowledge(store, destination)) {
                        app.refreshAcknowledgement();
                        dismiss();
                        return;
                    }
                    confirm.setText(t("저장 실패 · 다시 시도", "Could not save · Try again"));
                }
            });
            LinearLayout.LayoutParams secondary = new LinearLayout.LayoutParams(0, -2, 1f);
            secondary.setMargins(0, 0, app.dp(10), 0);
            actions.addView(confirm, secondary);
        }
        Button close = action(t("닫기", "Close"), true, new View.OnClickListener() {
            @Override public void onClick(View view) { dismiss(); }
        });
        actions.addView(close, new LinearLayout.LayoutParams(0, -2, 1f));
        card.addView(actions, new LinearLayout.LayoutParams(-1, -2));
        window = app.dialogBuilder().setView(card).show();
        window.setCanceledOnTouchOutside(false);
        // Rotary/keyboard activation should defer the notice. Leave touch
        // mode alone so the first tap still works on either button.
        close.requestFocus();
    }

    private Button action(String label, boolean primary, View.OnClickListener click) {
        Button button = app.plainButton(label, click);
        int color = primary ? DanpungColors.AMBER : DanpungColors.CARD;
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_pressed},
                surface(primary ? (DanpungColors.light ? DanpungColors.MAPLE_DEEP : DanpungColors.PARK) : DanpungColors.CARD_PRESSED, false));
        states.addState(new int[] {android.R.attr.state_focused}, surface(color, true));
        states.addState(new int[0], surface(color, false));
        button.setBackground(states);
        button.setTextColor(primary ? DanpungColors.BG : DanpungColors.TEXT_SOFT);
        if (primary) button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setMinHeight(app.dp(48));
        button.setMinimumHeight(app.dp(48));
        return button;
    }

    private GradientDrawable surface(int color, boolean focused) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(app.dp(8));
        if (focused) background.setStroke(app.dp(2), DanpungColors.TEXT);
        return background;
    }

    private void item(LinearLayout body, String title, String detail) {
        TextView label = app.text(title, 15);
        label.setTextColor(DanpungColors.SKY);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setPadding(0, app.dp(9), 0, app.dp(3));
        body.addView(label);
        TextView text = app.text(detail, 13);
        text.setTextColor(DanpungColors.TEXT_SOFT);
        text.setPadding(0, 0, 0, app.dp(7));
        body.addView(text);
    }

    // This is one release comparison. Trial numbers only decide when the
    // window opens. The product changes are the same for every upgrade path.
    private void releaseNotes(LinearLayout body) {
        item(body, t("터널 보정 · AA와 CarPlay", "Tunnel correction · AA and CarPlay"),
                t("공통 설정 → 안내 보정에서 켤 수 있습니다. 순정 내비가 터널 진입을 알리면 차속에 맞춰 거리를 보완하고, 정차하면 거리를 유지합니다. 출구 신호에서 자동 계산을 멈춥니다.",
                  "Enable this in General → Guidance adjustments. In a tunnel, distance follows vehicle speed and pauses in traffic. The factory map signals when to start and stop correction."));
        item(body, t("목적지 앞에서 안내가 끝날 때", "When guidance ends near your destination"),
                t("‘도착 안내 유지’를 켜면 차속과 남은 거리로 도착을 추정합니다. 안내 종료 후 10m 안에서 3초간 정차해도 도착 기호가 3초간 보입니다. 근처에서 직접 취소해도 표시될 수 있습니다.",
                  "Keep guidance until arrival uses speed and distance. After guidance ends, a 3-second stop within 10 m also shows the arrival icon for 3 seconds. Cancelling nearby can trigger it too."));
        item(body, t("교차로 추천 차선", "Lane recommendations"),
                t("Android Auto → 계기판·HUD 차선 안내에서 기존 순정 차선 외에 ‘추천 추정’을 선택할 수 있습니다. AA가 추천을 보내지 않으면 앞 교차로의 직진은 흰색, 회전할 차선은 파란색으로 표시합니다. 판단이 어려우면 순정 표시를 유지합니다.",
                  "In Android Auto → Cluster and HUD lanes, choose Estimate lanes to add highlights to factory lanes when AA sends none. White marks through lanes and blue marks the turn. Uncertain matches keep the factory markings."));
        item(body, t("AA 회전 안내와 필터", "AA turns and filters"),
                t("공통 설정에서 프리셋 1은 회전 유지를, 2는 최소 보정을 우선합니다. 직접 만든 필터도 USB로 옮길 수 있습니다. Android Auto 탭에서는 회전교차로 방향을 자동 또는 수동으로 정합니다.",
                  "In General, preset 1 prioritizes turns and preset 2 makes minimal corrections. Transfer custom filters by USB. In Android Auto, select the roundabout direction or leave it on Auto."));
        item(body, t("순정 경고 막대 우선", "Factory warning priority"),
                t("순정 카메라 거리로 막대를 표시하고 경고가 끝나면 유효한 회전 막대로 돌아옵니다. 공통 설정에서 우선순위를 바꿀 수 있습니다.",
                  "The gauge uses the factory camera distance. After the warning, it returns to the current turn if still valid. Change priority in General."));
        item(body, t("차량별 공조 온도", "Vehicle temperature limits"),
                t("AA와 CarPlay에서 차량 사양에 맞춰 온도 범위를 정합니다. 사양 확인이 늦으면 다시 연결할 때 반영됩니다.",
                  "AA and CarPlay use the temperature range reported by your car. If detection finishes late, reconnect to refresh the range."));
        item(body, t("주야간 테마와 안내 예시", "Day and night themes and guidance examples"),
                t("단풍 앱은 차량 시스템에 맞춰 밝거나 어둡게 바뀝니다. 지도 테마는 따로 정합니다. 이 창과 설정 화면의 예시도 선택에 따라 바뀝니다.",
                  "The manager follows system day and night mode. Map appearance is a separate setting. The illustrations here and in settings reflect your selections."));
        item(body, t("시동 안내 자동 확인", "Automatic startup confirmation"),
                t("처음에는 꺼져 있습니다. 공통 설정에서 켜면 P단 정차와 순정 안내창을 확인한 뒤에만 동작합니다. 다른 패키지가 처리하면 건너뜁니다.",
                  "Off by default. When enabled in General, it checks that the car is stopped in Park and the factory notice is visible. It skips notices handled by another package."));
        item(body, t("자동 오류 기록", "Automatic error logs"),
                t("일반 기록을 꺼도 최근 1분의 진단 기록을 메모리에 둡니다. 반복적인 화면 재시작 등 이상 징후를 감지하면 차량에 최대 10건을 보관하고 오래된 순서로 교체합니다.",
                  "Even with recording off, the last minute of diagnostics stays in memory. When a fault such as repeated screen restarts is detected, the vehicle keeps up to 10 logs, replacing the oldest first."));
        item(body, t("정차 후 USB에 저장", "Save to USB when parked"),
                t("미저장 오류가 있으면 AA·CarPlay를 시작할 때 알려 드립니다. 기록 탭에서 USB에 저장하세요. 자동 전송은 없습니다. 미저장 기록을 지우면 일반 기록과 오류 기록이 함께 지워집니다.",
                  "AA and CarPlay remind you about unsaved errors. Use Logs to save them to USB. Nothing is sent automatically. Deleting unsaved logs clears both regular and error logs."));
    }
}
