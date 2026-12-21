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
    static final String RELEASE_RANGE = "1.0.1 → 1.0.2";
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
                new int[]{GuidanceDiagram.CRAWL, GuidanceDiagram.TUNNEL, GuidanceDiagram.SPLIT});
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
        item(body, t("목적지까지 천천히 이동할 때", "Approaching your destination slowly"),
                t("AA와 CarPlay에서 ‘도착 안내 유지’를 켜면 내비 안내가 먼저 끝나도 이동이 확인되는 동안 최대 1분까지 남은 거리를 계산합니다. 목적지 근처에서 직접 취소해도 도착으로 추정할 수 있습니다.",
                  "With arrival hold on, AA and CarPlay can keep estimating distance for up to one minute after guidance ends if movement continues. Cancelling nearby can also trigger an arrival."));
        item(body, t("터널 출구 신호 재확인", "Checking the tunnel exit again"),
                t("순정 내비의 출구 신호를 한 번 놓쳐도 다시 전달합니다. 도착과 터널 보정은 공통 설정 → 안내 보정에서 따로 켤 수 있습니다.",
                  "The factory map’s exit signal is relayed again in case the first update was missed. Enable arrival and tunnel correction separately in General → Guidance adjustments."));
        item(body, t("와이드 화면에서 순정 분할 사용", "Factory split screen on wide displays"),
                t("분할 설정을 바꾼 뒤에는 다시 연결하세요. CarPlay는 분할 중 순정 모드(S0)를 쓰고 전체 화면으로 다시 연결하면 저장한 배치를 불러옵니다. 일부 휴대전화에서는 AA 공조 버튼이 숨겨집니다.",
                  "Reconnect after changing split screen. CarPlay uses stock S0 in split screen and restores your saved layout on the next full-screen connection. Some phones may hide AA climate controls."));
        item(body, t("간소해진 연결 설정", "Simpler connection settings"),
            t("AA는 6.1과 공조를 자동으로 요청합니다. CarPlay 공조·테마는 무선 연결과 1920×720 전체 화면이 필요합니다. 무선 연결 안정화는 기본으로 켜지고 블루투스는 차량이 관리합니다.",
              "Android Auto requests 6.1 and climate controls automatically. CarPlay climate and themes require wireless projection and a full 1920×720 display. Wireless connection stabilization is on by default. The car manages Bluetooth."));
        item(body, t("같은 휴대전화로 돌아올 때", "Returning with the same phone"),
                t("무선 연결이 잠시 끊기면 이전 화면으로 복귀를 시도합니다. 통화와 카메라가 우선입니다. 진단 → 연결에서 최근 연결 단계와 화면을 열지 못한 이유를 확인하세요.",
                  "After a short wireless drop, Danpung tries to reopen AA or CarPlay. Calls and cameras take priority. Diagnostics → Link shows the last attempt and any reason the screen was held."));
        item(body, t("열선·통풍 버튼이 비활성일 때", "When a seat control is unavailable"),
                t("정차 중 진단 → 공조에서 좌석을 누르면 장착 여부와 제어 조건이 보입니다. 버튼별 상태 보기에서 연결 직후와 최근 상태를 비교하세요.",
                  "While parked, tap a seat in Diagnostics → Climate to check equipment and control availability. Open button details to compare the initial and latest readings."));
        item(body, t("적용을 확인하지 못한 파일", "When a patch is unconfirmed"),
                t("진단 → 무결성에서 패치 적용 수와 실제 파일을 비교합니다. 순정 파일 대조 보기에서 구성품별 차이를 확인할 수 있습니다. 다시 빌드한 뒤에도 적용 상태를 확인합니다.",
                  "Diagnostics → Integrity compares reported patches with the files in use. Open original file matches to check each component. The app checks the result again after a rebuild."));
        item(body, t("오류 발생 후의 변화", "What happened after an error"),
                t("오류 직전 1분의 기록과 함께 감지 직후의 상태 변화도 남깁니다. 정차 후 기록 → USB 저장으로 내보내세요. 외부로 자동 전송하지 않습니다.",
                  "Error logs include the preceding minute and a summary of changes after detection. While parked, use Logs → Save to USB. Nothing is sent automatically."));
        item(body, t("설치한 버전과 현재 모드", "Installed build and current mode"),
                t("상단에 정식판·시험판과 일반·개발 모드를 구분해 표시합니다. 일반 모드로 전환할 때 바뀌는 CarPlay 설정도 미리 알려 드립니다.",
                  "The header separates official and test builds from standard and developer modes. Review any CarPlay changes before switching to standard mode."));
    }
}
