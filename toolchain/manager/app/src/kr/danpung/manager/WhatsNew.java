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
    static final String RELEASE_RANGE = "1.0.2 → 1.0.3";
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
        examples = new GuidanceExamples(app, null, height < 400 ? 110 : 138,
                new int[]{GuidanceDiagram.SMART, GuidanceDiagram.FOCUS, GuidanceDiagram.SPLIT});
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
    // Each note names the menu and the starting state. Diagnostics and
    // developer-only options stay in the change log.
    private void releaseNotes(LinearLayout body) {
        item(body, t("AA와 CarPlay 공조 통합", "Shared climate switch"),
                t("공통 설정 → 공조에서 AA 공조와 CarPlay 공조·테마(S2)를 함께 켜거나 끕니다. 처음에는 켜져 있으며 배치는 그대로 유지됩니다. 바꾼 뒤 휴대전화를 다시 연결하세요.",
                  "General → Climate turns AA climate and CarPlay climate and themes (S2) on or off together. It starts on and keeps your layouts. Reconnect your phone after a change."));
        item(body, t("CarPlay 독과 음량 표시", "CarPlay dock and volume"),
                t("무선 와이드 전체 화면에서 공조·테마를 쓰면 하단과 겹치지 않도록 독을 왼쪽에 둡니다. 하단 온도 바가 보이지 않을 수 있습니다. CarPlay 음악 음량을 조절할 때는 차량의 음악 음량 팝업을 숨깁니다. 통화·안내음 음량은 그대로 표시합니다.",
                  "With climate and themes in wireless wide full screen, the dock moves to the left so it does not overlap the bottom controls. The bottom temperature bar may be hidden. The car’s music volume popup stays hidden while you adjust CarPlay music. Call and guidance volume still show."));
        item(body, t("무선 연결 보강", "Wireless connection"),
                t("무선 AA가 응답 없이 끊길 때 뒤늦게 시작된 소리를 먼저 정리해 AA 앱 오류 가능성을 줄였습니다. 무선 CarPlay 연결 안정화는 1.0.2와 같이 지원 차량에서 항상 켜져 있습니다. 따로 설정할 것은 없습니다.",
                  "If wireless AA stops responding, audio that started late is closed first, which lowers the chance of an AA app error. Wireless CarPlay stabilization stays on in supported cars, as in 1.0.2. There is nothing to set up."));
        item(body, t("AA 분할 화면 공조", "AA split-screen climate"),
                t("와이드 화면을 분할해도 AA 공조 버튼을 쓸 수 있습니다. Android Auto → 분할 화면 공조 강제 요청을 켜고 다시 연결하세요. 처음에는 꺼져 있습니다. 분할 전용 배치와 DPI를 따로 저장하며, 휴대전화에 따라 버튼이 보이지 않을 수 있습니다.",
                  "Use AA climate controls in split screen on wide displays. Turn on Android Auto → Force split-screen climate request and reconnect. It starts off. Split screen keeps its own layout and DPI, and some phones may hide the controls."));
        item(body, t("스마트 공조 버튼", "Smart climate controls"),
                t("AA와 CarPlay 배치에 스마트 시트와 스마트 핸들을 넣으면 외기 온도에 따라 열선 또는 통풍, 핸들 열선 또는 MAX A/C 버튼을 보여 줍니다. 전환 온도는 공통 설정에서 바꾸며 기본은 18°C입니다. 버튼을 눌러야 작동합니다.",
                  "Add smart seats or the smart wheel to an AA or CarPlay layout. Outside temperature decides between seat heat and ventilation, or wheel heat and MAX A/C. Change the 18°C default in General. Nothing starts until you tap a button."));
        item(body, t("내 차에 맞는 공조 배치", "Climate for your car"),
                t("공조 편집기에서 ‘내 차량에 맞게 구성’을 누르면 확인된 장비로 배치 초안을 만듭니다. Android Auto에서는 ‘자동 맞춤’이 넘치는 버튼의 위치와 DPI도 제안합니다. 적용하기 전에는 지금 배치가 바뀌지 않습니다.",
                  "In a climate editor, Match my car drafts a layout from detected equipment. For Android Auto, Auto fit also suggests positions and DPI when controls overflow. Your current layout stays until you apply the draft."));
        item(body, t("AA 추천 차선", "AA lane suggestions"),
                t("Android Auto → 계기판·HUD 차선 안내에서 추천 추정을 고르면 적용됩니다. 회전과 순정 차선의 거리 차이가 50m 이내이면 회전할 방향을 파란색으로, 회전이 더 멀면 앞 교차로의 직진 방향을 흰색으로 표시합니다. 처음에는 꺼져 있습니다.",
                  "Choose Estimate lanes under Android Auto → Cluster and HUD lanes. When turn and factory lane distances are within 50 m, the turn direction appears in blue. For a later turn, straight lanes at the nearer junction appear in white. It starts off."));
        item(body, t("AA 안내 거리", "AA guidance distance"),
                t("공통 설정 → 안내 보정의 필터가 먼 도로명 변경을 거르는 동안 화살표, 거리 막대와 추천 차선이 같은 회전을 유지합니다. 목적지 바로 앞 마지막 회전에서 거리 갱신이 멈추면 저속 주행 중에만 차속으로 잠시 보완합니다.",
                  "While a filter in General → Guidance adjustments holds back a distant road name change, the arrow, distance bar and lane suggestions stay on the same turn. If updates stop at the last turn before your destination, vehicle speed briefly fills the gap at low speed."));
        item(body, t("길안내 집중 모드", "Navigation focus"),
                t("자동 곡 전환 팝업을 켜 두었다면 공통 설정 → 미디어 · 오디오에서 함께 켜 보세요. 회전 직전과 경고 중에는 자동 팝업을 잠시 숨기고, 직접 넘긴 곡은 표시합니다. 두 설정 모두 처음에는 꺼져 있습니다.",
                  "If you use automatic track popups, turn this on in General → Media and audio. It hides them just before turns and during alerts. Tracks you skip yourself still show. Both settings start off."));
        item(body, t("USB로 설정 옮기기", "Transfer your settings"),
                t("주차 중 USB를 연결하고 설정 관리 → 내 설정 백업에서 저장하세요. 복원하기 전에 바뀔 항목을 비교할 수 있고, 직전 복원은 한 번 되돌릴 수 있습니다.",
                  "Park, connect a USB drive and use Settings → Settings backup. Compare changes before restoring. You can undo the last restore once."));
        item(body, t("CarPlay 차량 앱 데모", "CarPlay Vehicle app demo"),
                t("정차 중에 체험하는 아이오닉 5 테크 데모입니다. CarPlay에서 켜고 무선 와이드 전체 화면으로 다시 연결하세요. 처음에는 꺼져 있으며 iPhone에 따라 표시가 다를 수 있습니다.",
                  "An IONIQ 5 tech demo to try while parked. Turn it on under CarPlay and reconnect in wireless wide full screen. It starts off, and rendering depends on the iPhone."));
    }
}
