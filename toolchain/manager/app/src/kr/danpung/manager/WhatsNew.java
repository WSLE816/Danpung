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
    static final String RELEASE_RANGE = "1.0.4 → 1.0.5";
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
        TextView title = app.text(t("새 기능과 수정 사항", "What’s new and fixed") + "  ·  " + RELEASE_RANGE, 17);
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

    private void heading(LinearLayout body, String title) {
        TextView heading = app.text(title, 16);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(DanpungColors.AMBER);
        heading.setPadding(0, app.dp(14), 0, app.dp(4));
        body.addView(heading);
    }

    private void item(LinearLayout body, int change, String title, String detail) {
        TextView label = app.text(title, 15);
        label.setTextColor(DanpungColors.SKY);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setPadding(0, app.dp(9), 0, app.dp(3));
        if (change != 0) app.markChange(label, change, null);
        body.addView(label);
        TextView text = app.text(detail, 13);
        text.setTextColor(DanpungColors.TEXT_SOFT);
        text.setPadding(0, 0, 0, app.dp(7));
        body.addView(text);
    }

    // This is one release comparison. Trial numbers only decide when the
    // window opens. The product changes are the same for every upgrade path.
    // Keep installation advice outside the release groups. Only stable,
    // owner-facing changes belong here. Lab controls are marked in Scenarios.
    static String guidanceTitle() {
        return t("안내·경보 첫 소리 보정", "Navigation prompts and alerts");
    }

    static String guidanceNote() {
        return t("Android Auto와 CarPlay에서 안내나 경보의 첫 소리가 잘리는 현상을 줄이기 위해 짧은 버퍼를 자동으로 적용합니다. 이어지는 안내와 음악에 섞인 소리에는 적용하지 않습니다.",
                "Android Auto and CarPlay use a short buffer to help preserve the start of navigation prompts and alerts. It is skipped for continuous audio and sounds mixed into music.");
    }

    static String videoSyncNote() {
        return t("정차·P단에서 휴대전화의 동기화 요청이 있을 때만 소리보다 앞선 영상을 자동으로 늦춥니다. 소리 대기량에 따라 영상 속도를 맞추며, 한 프레임에 최대 100ms씩 기다립니다. 휴대전화가 허용한 범위를 넘는 차이는 남을 수 있습니다. 동기화 요청이 없으면 순정 재생을 유지합니다. 영상 지원 여부는 휴대전화와 앱에 따라 다릅니다.",
                "When parked in P, video that runs ahead of audio is delayed only if the phone requests sync. The player uses the audio queue to pace video, waiting up to 100 ms per frame. Skew beyond the phone’s allowance can remain. Without a sync request, factory playback continues. Video support depends on the phone and app.");
    }

    private void releaseNotes(LinearLayout body) {
        item(body, 0, t("설치 전 확인", "Before you install"),
                t("설치하면 차량에 남은 기록이 지워집니다. 기록 → USB 저장에서 필요한 기록을 먼저 USB에 저장하세요. USB와 앱 설치 모두 NEMESIS 1.17.4 이상이 필요합니다. 주차한 상태에서 Wi-Fi나 핫스팟을 연결한 뒤 정보 → 업데이트에서 버전을 고르세요. 설치가 끝나면 차량 화면이 다시 시작됩니다.",
                  "Installation erases logs on the car. To keep them, save them to USB first under Logs → Save to USB. USB and in-app installation both require NEMESIS 1.17.4 or later. Please stay parked, connect to Wi-Fi or a hotspot and choose a version under About → Update. The head unit will restart."));

        heading(body, t("새 기능", "New features"));
        item(body, MainActivity.NEW, t("지도 노브로 포커스 이동·선택", "Map knob navigation"),
                t("공통 설정에서 켜고 휴대전화를 다시 연결하세요. Android Auto와 무선 CarPlay에서 순정 지도 확대·축소 조작부로 항목을 옮기고 짧게 눌러 선택합니다. 기본은 꺼짐입니다.",
                  "Turn this on in General and reconnect the phone. In Android Auto and wireless CarPlay, move focus with the factory map zoom control. Press briefly to select. Off by default."));
        item(body, MainActivity.NEW, t("Android Auto 주차 중 영상 싱크", "Parked video sync in Android Auto"),
                videoSyncNote());
        item(body, MainActivity.NEW, guidanceTitle(), guidanceNote());
        item(body, MainActivity.NEW, t("다른 패키지 정비 안내", "Other packages"),
                t("진단 → LivePatch에서 JMK Wi-Fi를 설치하거나 HMG-API를 제거할 때의 작업 순서와 안전 모드 확인 방법을 볼 수 있습니다.",
                  "Open Diagnostics → LivePatch to see how to check Safe Mode before installing JMK Wi-Fi or removing HMG-API."));
        item(body, MainActivity.NEW, t("메뉴의 변경 표시", "Menu badges"),
                t("빨간 N 또는 NEW는 새 기능, 파란 M 또는 MOD는 수정된 기능입니다. 탭에 두 종류가 함께 있으면 새 기능을 먼저 표시합니다.",
                  "Red N or NEW marks a new feature. Blue M or MOD marks a change to an existing feature. A tab with both shows the new feature badge."));

        heading(body, t("수정 사항", "Changes and fixes"));
        item(body, MainActivity.MOD, t("화면 테마", "Display theme"),
                t("시동 후 순정 지도의 첫 주야간 정보가 일부만 저장됐다면 다시 받은 값으로 보완합니다. 내비 앱만 다시 시작할 때는 이미 저장된 정상 값을 유지합니다.",
                  "If the first day or night reading from the factory map after startup is incomplete, Danpung replaces it with a valid reading. Restarting the navigation app preserves a valid first reading."));
        item(body, MainActivity.MOD, t("CarPlay 내비 안내음", "CarPlay navigation audio"),
                t("무선 CarPlay 전체 화면의 차량 앱에서 안내 음량을 조절하면 마지막 값이 이 차량에 저장됩니다. 휴대전화를 바꾸거나 재시동해도 단풍의 안내음 상한 안에서 복원합니다. 음악과 섞여 들어오는 안내음에는 따로 적용할 수 없습니다.",
                  "The Vehicle app in full-screen wireless CarPlay now saves the last guidance volume for this car. It stays within the limit set in Danpung after a restart or a change of phone. Guidance mixed into music cannot be adjusted separately."));
        item(body, MainActivity.MOD, t("Android Auto 공조 버튼 배치", "Android Auto climate controls"),
                t("오른쪽에 둔 버튼이 왼쪽으로 넘어가던 문제를 고쳤습니다. 같은 좌석의 열선과 통풍을 모두 고정하면 편집 화면에서도 한 쌍으로 이동합니다. 두 버튼의 순서는 Android Auto가 정합니다.",
                  "Right-side buttons now keep their side. When heating and ventilation for one seat are both pinned, they move together in the editor. Android Auto sets their order."));
        item(body, MainActivity.MOD, t("계기판 추천 차선", "Recommended lanes in the cluster"),
                t("Android Auto에서 직진과 갈림길 화살표가 함께 있을 때 일부 추천 차선이 빠지던 문제를 줄였습니다. CarPlay에서는 끝난 경로의 추천이 남지 않도록 새 차선 정보를 기다립니다. 추천 색이 잠시 사라질 수 있습니다.",
                  "Android Auto now handles more lane combinations with both straight and fork arrows. CarPlay waits for fresh lane data to avoid showing a previous route. The highlight may disappear briefly."));
        item(body, MainActivity.MOD, t("니로 회전교차로 출구", "Roundabout exits on Niro"),
                t("일부 니로에서 CarPlay로 회전교차로에 접근할 때 계기판에 원만 남던 문제를 고쳤습니다. 가까워져도 원래 출구 그림을 유지합니다.",
                  "On affected Niro models, the cluster keeps the original exit symbol as you approach a roundabout in CarPlay instead of showing just the circle."));
        item(body, MainActivity.MOD, t("무선 연결과 기기 전환", "Wireless connections and switching phones"),
                t("이전 휴대전화의 종료 신호가 늦게 도착해도 새 연결을 유지하도록 바꿨습니다. 외장 Wi-Fi 어댑터가 직접 연 액세스 포인트도 연결 조건을 확인한 뒤 사용합니다.",
                  "Late disconnects from a previous phone no longer cancel a new connection. The system can also use a verified access point managed by an external Wi-Fi adapter."));
        item(body, MainActivity.MOD, t("설치 파일 확인", "Installed file checks"),
                t("NEMESIS 1.18이 변경 없는 CarPlayUtils를 건너뛰면 원본과 대조합니다. 일치할 때만 ‘순정 유지’로 표시합니다.",
                  "When NEMESIS 1.18 skips an unchanged CarPlayUtils file, Danpung checks it against the factory version. Only matching files are shown as kept."));
    }
}
