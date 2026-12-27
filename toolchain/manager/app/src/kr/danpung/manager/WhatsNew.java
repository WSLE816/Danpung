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
    static final String RELEASE_RANGE = "1.0.3 → 1.0.4";
    private static final String BUILD = About.VERSION + "/" + About.VERSION_CODE;
    private final MainActivity app;
    private AlertDialog window;
    private ScrollView scroll;
    int offset() { return scroll == null ? 0 : scroll.getScrollY(); }
    void restoreOffset(int value) { MainActivity.restoreScroll(scroll, value); }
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
        item(body, t("앱에서 업데이트", "Update in the app"),
                t("설치하면 차량에 남은 기록이 지워집니다. 기록 → USB 저장에서 필요한 기록을 먼저 USB에 저장하세요. USB와 앱 설치 모두 NEMESIS 1.17.4 이상이 필요합니다. 주차한 상태에서 Wi-Fi나 핫스팟을 연결한 뒤 정보 → 업데이트에서 버전을 고르세요. 설치가 끝나면 차량 화면이 다시 시작됩니다.",
                  "Installation erases logs on the car. To keep them, save them to USB first under Logs → Save to USB. USB and in-app installation both require NEMESIS 1.17.4 or later. Please stay parked, connect to Wi-Fi or a hotspot and choose a version under About → Update. The head unit will restart."));
        item(body, t("빨라진 공조 반응", "Faster climate response"),
                t("CarPlay와 Android Auto의 공조 화면이 누른 결과와 차량에서 바뀐 값을 더 빨리 보여 줍니다. 따로 설정할 것은 없습니다.",
                  "Climate on CarPlay and Android Auto shows the result of a tap and changes made in the car sooner. There is nothing to set up."));
        item(body, t("CarPlay 음악 음량", "CarPlay music volume"),
                t("무선 와이드 전체 화면에서 공조가 켜져 있으면, 차량에서 음량을 조절할 때 차량 팝업이 나오고 CarPlay의 음량 막대도 바로 따라옵니다. 막대를 움직이면 차량의 음악 음량이 바뀝니다. 막대를 끝까지 올리면 차량 음량의 40%이며, 더 크게 들으려면 차량에서 조절하세요. 후석 취침 모드와 후석 대화 모드에서는 막대로 바꿀 수 없습니다.",
                  "In wireless wide full screen with climate on, turning the car’s volume knob shows the car’s popup, and the bar in CarPlay follows at once. Dragging the bar changes the car’s music volume. A full bar is 40% of the car’s range, so use the knob to go louder. The bar does not work in rear quiet or rear talk mode."));
        item(body, t("CarPlay 첫 연결", "First CarPlay connection"),
                t("무선 와이드 전체 화면에서 시동 후 첫 연결부터 공조와 테마가 나오도록 준비를 앞당겼습니다. 연결이 최대 1초 늦어질 수 있습니다.",
                  "In wireless wide full screen, climate and themes are now prepared before the first connection after starting the car. A connection may take up to 1 second longer."));
        item(body, t("회전 안내 거리", "Turn distance"),
                t("Android Auto 길안내 필터를 쓸 때 지난 화살표에 다음 회전의 거리가 붙거나 단속 경보의 거리가 안내 거리로 나오는 일을 줄였습니다. 휴대전화의 이동식 단속 경보는 계기판과 HUD에 나오지 않으니 정차 후 휴대전화에서 확인하세요. 같은 방향 회전이 이어지면 다음 거리가 1초쯤 늦게 나올 수 있습니다.",
                  "With an Android Auto guidance filter, the old arrow is less likely to show the next turn’s distance or the distance to a camera. The phone’s mobile camera alerts do not appear on the cluster or HUD, so check your phone when parked. With two turns in the same direction, the next distance may appear about 1 second later."));
        item(body, t("추천 차선", "Recommended lane"),
                t("계기판·HUD 차선 안내에서 추천 추정을 켜면 갈림길과 고속도로 진출입에서도 차선을 표시합니다. 교차로가 가깝거나 거리를 확인하기 어려우면 추천 색이 잠시 사라질 수 있습니다. 도로 표지와 노면 표시를 우선하세요.",
                  "With Estimate lanes on, the cluster and HUD can highlight lanes at forks and motorway exits. At closely spaced junctions or when the distance is uncertain, the highlight may disappear briefly. Follow the road signs and lane markings."));
        item(body, t("단속 카메라 막대", "Camera distance bar"),
                t("순정 경고 막대 우선을 켜 두면 순정 지도의 단속 카메라가 1km 안에 들어올 때 카메라까지의 거리를 막대로 보여 줍니다. 구간 단속은 끝나기 1km 전부터 나옵니다.",
                  "With the car’s warning bar given priority, a bar counts down to a camera from the car’s own map within 1 km. For average-speed zones it starts 1 km before the end."));
        item(body, t("연결 끊김과 오류 알림", "Lost connection and error notices"),
                t("저장하지 않은 기록이 20건 쌓였을 때만 알립니다. Android Auto 연결 끊김은 앱 오류와 나눠 알리고, 분할 화면을 여러 번 접었다 펴도 오류로 보지 않습니다.",
                  "You are notified only when 20 unsaved records are there. A lost Android Auto connection is reported separately from an app error, and folding the split screen several times is not an error."));
    }
}
