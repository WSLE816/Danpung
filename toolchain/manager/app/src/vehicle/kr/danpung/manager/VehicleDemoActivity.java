// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Parked local GL viewer opened by a single explicit Vehicle action.
 * No URL, external content, activity launch or CarPlay mode changes.
 */
public final class VehicleDemoActivity extends Activity {
    private static final int BG = 0xff091624;
    private static final int MINT = 0xff86eff0;
    private static final int INK = 0xffedf6ff;
    private static final int SECONDARY = 0xffa2bbcf;
    private final DemoPermit permit = new DemoPermit();
    private final Handler clock = new Handler();
    private final Bridge guard = new Bridge(DemoPermit.MAX_AGE);
    private boolean active, closed, focused, english, movingBack;
    private long requestedAt;
    private FrameLayout root;
    private IoniqView model;
    private float scale;

    private boolean trustedIntent() {
        Intent i = getIntent();
        if (i == null || i.getData() != null || i.getSelector() != null || i.getClipData() != null
                || !DemoPermit.ACTION.equals(i.getAction())
                || (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return false;
        try {
            // Inspect only. Never send or forward the origin receipt.
            Object token = i.getParcelableExtra("origin");
            if (!(token instanceof PendingIntent)) return false;
            PendingIntent origin = (PendingIntent)token;
            int uid = getPackageManager().getApplicationInfo(DemoPermit.DIPO, 0).uid;
            return DemoPermit.origin(i.getAction(), origin.getCreatorPackage(), origin.getCreatorUid(), uid);
        } catch (PackageManager.NameNotFoundException missing) {
            return false;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null || !trustedIntent()) { leave(1); return; }
        setIntent(new Intent());
        String lang = getSharedPreferences("ui", MODE_PRIVATE).getString("language", "");
        english = "en".equals(lang) || (!"ko".equals(lang)
                && !"ko".equals(getResources().getConfiguration().locale.getLanguage()));
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        setContentView(root);
        root.post(new Runnable() {
            @Override public void run() {
                if (!closed && active && root.getWidth() > 0 && root.getHeight() > 0) {
                    scale = Math.min(root.getHeight() / 720f, root.getWidth() / 1280f);
                    root.addView(text(local("주차 상태 확인 중", "Checking parking status"), 26, SECONDARY, false),
                            new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
                    check.run();
                } else leave(2);
            }
        });
        clock.postDelayed(expire, DemoPermit.MAX_AGE);
    }

    private final Runnable expire = new Runnable() {
        @Override public void run() { leave(3); }
    };
    private final Runnable check = new Runnable() {
        @Override public void run() {
            if (!active || closed) return;
            requestedAt = SystemClock.elapsedRealtime();
            if (!guard.run("demo-guard", new Bridge.Listener() {
                @Override public void finished(String action, int result, String output) {
                    if (closed || !active) return;
                    long elapsed = SystemClock.elapsedRealtime() - requestedAt;
                    if (!permit.accept(result, output, elapsed)) { leave(4); return; }
                    clock.removeCallbacks(expire);
                    clock.postDelayed(expire, DemoPermit.MAX_AGE - elapsed);
                    if (model == null) {
                        try {
                            showModel();
                        } catch (RuntimeException unavailable) {
                            leave(5);
                            return;
                        } catch (LinkageError missingGL) {
                            leave(5);
                            return;
                        }
                    }
                    if (!closed) clock.postDelayed(check, Math.max(100L, 750L - elapsed));
                }
            })) leave(3);
        }
    };

    private String local(String ko, String en) { return english ? en : ko; }
    private int px(int v) { return Math.max(1, Math.round(v * scale)); }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(label);
        v.setTextColor(color);
        v.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        v.setTypeface(Typeface.create("sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        v.setIncludeFontPadding(false);
        v.setSingleLine();
        return v;
    }

    private Button control(String label, boolean main, final int id) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(25));
        button.setTextColor(main ? BG : INK);
        button.setTypeface(Typeface.DEFAULT_BOLD);
        button.setGravity(Gravity.CENTER);
        button.setPadding(0, 0, 0, 0);
        android.graphics.drawable.StateListDrawable bg = new android.graphics.drawable.StateListDrawable();
        for (int state : new int[]{android.R.attr.state_pressed, android.R.attr.state_focused, 0}) {
            GradientDrawable shape = new GradientDrawable();
            shape.setCornerRadius(px(16));
            shape.setColor(state == 0 ? (main ? MINT : 0xff213c55) : (main ? 0xff58c8d4 : 0xff365e79));
            bg.addState(state == 0 ? new int[0] : new int[]{state}, shape);
        }
        button.setBackground(bg);
        button.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!active) return;
                if (id == 0) { leave(0); return; }
                if (closed || model == null) return;
                if (SystemClock.elapsedRealtime() - requestedAt >= DemoPermit.MAX_AGE) { leave(3); return; }
                if (id == 1) model.spin(true);
                else model.resetAngle();
            }
        });
        return button;
    }

    private void row(LinearLayout panel, View v, int height, int gap) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, px(height));
        p.topMargin = gap == 0 ? 0 : px(gap);
        panel.addView(v, p);
    }

    private void showModel() {
        int width = root.getWidth(), height = root.getHeight();
        int controls = Math.max(px(380), Math.round(width * 0.28f));
        int area = width - controls;
        root.removeAllViews();
        model = new IoniqView(this, new Runnable() {
            @Override public void run() { leave(5); }
        });
        if (closed) return;
        root.addView(model, new FrameLayout.LayoutParams(area, height, Gravity.LEFT));
        model.onResume();
        TextView header = text("DANPUNG    /    " + local("테크데모입니다.", "TECH DEMO"), 21, MINT, true);
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        top.leftMargin = px(46);
        top.topMargin = px(33);
        root.addView(header, top);
        TextView hint = text(local("차량을 좌우로 끌어 돌려 보세요", "Drag left or right to rotate"), 22, INK, false);
        hint.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams bottom = new FrameLayout.LayoutParams(area, px(42), Gravity.BOTTOM | Gravity.LEFT);
        bottom.bottomMargin = px(10);
        root.addView(hint, bottom);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setBackgroundColor(0xff11273a);
        panel.setPadding(px(34), 0, px(34), 0);
        row(panel, text(local("P   ·   정차 전용", "P   ·   PARKED ONLY"), 20, MINT, true), 35, 0);
        row(panel, text("IONIQ 5", 58, INK, true), 84, 16);
        row(panel, text("2022   /   Long Range RWD", 21, SECONDARY, false), 39, 0);
        row(panel, control(local("한 바퀴", "Rotate 360°"), false, 1), 82, 58);
        row(panel, control(local("처음 각도", "Reset view"), false, 2), 82, 14);
        row(panel, control(local("닫고 CarPlay로", "Return to CarPlay"), true, 0), 86, 42);
        root.addView(panel, new FrameLayout.LayoutParams(controls, -1, Gravity.RIGHT));
        Log.i("DanpungClimate", "cpvehicle v=1 ev=8 lane=0 kind=6 flags=0");
    }

    private void leave(int reason) {
        if (!closed) {
            closed = true;
            permit.close();
            clock.removeCallbacksAndMessages(null);
            if (model != null) model.setVisibility(View.INVISIBLE);
            if (root != null) Log.i("DanpungClimate", "cpvehicle v=1 ev=8 lane=0 kind=7 flags=" + reason);
        }
        // Losing focus can be the start of a camera or phone transition. Only
        // the foreground viewer should initiate a task move. A closed viewer
        // resurfacing after a transient overlay gets one try on focus regain.
        if (active && !movingBack && reason != 6) dismissTask();
    }

    private void dismissTask() {
        // V040 can reject Activity.finish in the task controller (GET_TASKS).
        // DiPO gives this noHistory viewer its own task. Only move a root task,
        // never a caller's task when an untrusted intent is embedded elsewhere.
        movingBack = true;
        try {
            if (moveTaskToBack(false)) return;
        } catch (RuntimeException unavailable) {
            // Keep the permit revoked even when the system rejects the move.
        }
        movingBack = false;
        if (root != null) {
            root.removeAllViews();
            root.addView(control(local("닫기", "Close"), true, 0),
                    new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        }
    }

    @Override protected void onResume() {
        super.onResume();
        active = true;
        movingBack = false;
        if (closed) dismissTask();
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus && focused) leave(6);
        if (hasFocus && focused && closed && active && !movingBack) dismissTask();
        if (hasFocus) focused = true;
    }
    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        leave(7);
    }
    @Override protected void onPause() {
        active = false;
        leave(6);
        if (model != null) model.onPause();
        super.onPause();
    }
    @Override public void onBackPressed() { leave(0); }
}
