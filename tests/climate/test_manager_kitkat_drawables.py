#!/usr/bin/env python3
"""Host regression suite for Android 4.4.2 KitKat (API 19) DanpungManager Drawable contract.

Directly exercises the exact stock KitKat framework sequence that crashed 0.9.6-r1 at launch:
  StateListDrawable.addState(new int[0], layer) -> DrawableContainer.selectDrawable()
  -> layer.mutate() -> LayerDrawable$LayerState.<init>()
  -> child.getConstantState().newDrawable() -> NullPointerException.

Verifies:
  1. Zero LayerDrawable imports/usages in source AND runtime across the full MainActivity tree.
  2. Non-null Drawable.ConstantState (newDrawable(), newDrawable(Resources), getChangingConfigurations()==0)
     on ALL 6 custom Drawable classes (VectorGlyphDrawable, NavIconDrawable, DotDrawable,
     SurfaceDrawable, IconSurfaceDrawable, SwitchDrawable).
  3. Negative control proving the KitKat harness throws NullPointerException on a Drawable without ConstantState.
  4. Full live MainActivity view-tree walk across 1920x720, 1280x720 and 800x480, all 8 tabs,
     dev_mode=1, and expanded CarPlay + AA climate editors.
  5. CenteredIconButton constructor guard & zero setPadding-in-onMeasure, MapleSliderView shader caching,
     zero "미지원" strings, and API 18 android.jar compilation (when available).
"""
from __future__ import annotations

import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
TOOLS_DIR = ROOT / "tools"
MANAGER_APP = ROOT / "toolchain" / "manager" / "app"
MANAGER_SRC = MANAGER_APP / "src" / "kr" / "danpung" / "manager"

if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

from build import compile_java, jdk  # noqa: E402


KITKAT_STUBS: dict[str, str] = {
    "android/R.java": """package android;
public final class R {
    public static final class id {
        public static final int message = 16908299, content = 16908290;
    }
    public static final class style {
        public static final int Theme_Holo_Light_NoActionBar_Fullscreen = 16974065;
        public static final int Theme_Holo_NoActionBar_Fullscreen = 16973933;
    }
    public static final class attr {
        public static final int state_enabled = 16842910;
        public static final int state_pressed = 16842919;
        public static final int state_focused = 16842908;
    }
}
""",
    "android/util/DisplayMetrics.java": """package android.util;
public class DisplayMetrics {
    public float density = 1.5f;
    public int widthPixels = 1920;
    public int heightPixels = 720;
}
""",
    "android/content/pm/ApplicationInfo.java": """package android.content.pm;
public class ApplicationInfo {
    public int icon = 1;
}
""",
    "android/content/res/Configuration.java": """package android.content.res;
public class Configuration {
    public static final int UI_MODE_NIGHT_MASK = 48, UI_MODE_NIGHT_YES = 32, UI_MODE_NIGHT_NO = 16;
    public int uiMode;
    public java.util.Locale locale = java.util.Locale.KOREAN;
}
""",
    "android/content/res/ColorStateList.java": """package android.content.res;
import android.graphics.drawable.StateListDrawable;
public class ColorStateList {
    private final int[][] states;
    private final int[] colors;
    public ColorStateList(int[][] states, int[] colors) { this.states = states; this.colors = colors; }
    public static ColorStateList valueOf(int color) { return new ColorStateList(new int[][] {{}}, new int[] {color}); }
    public int getColorForState(int[] state, int fallback) {
        for (int i = 0; i < states.length; i++) if (StateListDrawable.stateSetMatches(states[i], state)) return colors[i];
        return fallback;
    }
}
""",
    "android/content/res/Resources.java": """package android.content.res;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.util.DisplayMetrics;
public class Resources {
    public final DisplayMetrics dm = new DisplayMetrics();
    public final Configuration config = new Configuration();
    public Configuration getConfiguration() { return config; }
    public DisplayMetrics getDisplayMetrics() { return dm; }
    public Drawable getDrawable(int id) { return new GradientDrawable(); }
}
""",
    "android/content/Intent.java": """package android.content;
public class Intent {
    public String action;
    public String getAction() { return action; }
    public String getStringExtra(String key) {
        if (key.equals("poi") || key.equals("com.hkmc.telematics.gis.extra.NAME")) return "시험";
        if (key.equals("address") || key.equals("com.hkmc.telematics.gis.extra.ADDR")) return "A";
        throw new AssertionError(key);
    }
    public int getIntExtra(String key, int fallback) { return "has_dest".equals(key) ? 1 : key.endsWith(".REMAIN_DISTANCE_UNIT") ? 2 : fallback; }
    public float getFloatExtra(String key, float fallback) { return key.endsWith(".REMAIN_DISTANCE") ? 17.5f : fallback; }
}
""",
    "android/content/BroadcastReceiver.java": """package android.content;
public abstract class BroadcastReceiver {
    public boolean sticky;
    public boolean isInitialStickyBroadcast() { return sticky; }
    public abstract void onReceive(Context context, Intent intent);
}
""",
    "android/content/IntentFilter.java": """package android.content;
public class IntentFilter {
    public final String action;
    public IntentFilter(String action) { this.action = action; }
}
""",
    "android/net/Credentials.java": """package android.net;
public class Credentials {
    public int getUid() { return LocalSocket.uid; }
}
""",
    "android/net/LocalSocketAddress.java": """package android.net;
public class LocalSocketAddress {
    public enum Namespace { ABSTRACT }
    public String name;
    public LocalSocketAddress(String name, Namespace ns) {
        if (ns != Namespace.ABSTRACT) throw new AssertionError();
        this.name = name;
    }
}
""",
    "android/net/LocalSocket.java": """package android.net;
public class LocalSocket {
    public static int uid;
    public static String socketName;
    public static java.io.ByteArrayOutputStream data;
    public static volatile boolean closed;
    public void connect(LocalSocketAddress address) {
        socketName = address.name;
        data = new java.io.ByteArrayOutputStream();
    }
    public Credentials getPeerCredentials() { return new Credentials(); }
    public java.io.OutputStream getOutputStream() { return data; }
    public void close() { closed = true; }
}
""",
    "android/content/DialogInterface.java": """package android.content;
public interface DialogInterface {
    int BUTTON_POSITIVE = -1, BUTTON_NEGATIVE = -2, BUTTON_NEUTRAL = -3;
    interface OnDismissListener { void onDismiss(DialogInterface dialog); }
    interface OnClickListener {
        void onClick(DialogInterface dialog, int which);
    }
}
""",
    "android/content/SharedPreferences.java": """package android.content;
public interface SharedPreferences {
    String getString(String key, String fallback);
    Editor edit();
    interface Editor {
        Editor putString(String key, String value);
        boolean commit();
        void apply();
    }
}
""",
    "android/content/MemoryPrefs.java": """package android.content;
public class MemoryPrefs implements SharedPreferences {
    private final java.util.Map<String, String> map = new java.util.HashMap<>();
    public String getString(String key, String fallback) { return map.containsKey(key) ? map.get(key) : fallback; }
    public boolean failCommit;
    public Editor edit() { return new Editor(); }
    public class Editor implements SharedPreferences.Editor {
        public Editor putString(String key, String value) { map.put(key, value); return this; }
        public boolean commit() { return !failCommit; }
        public void apply() {}
    }
}
""",
    "android/content/pm/PackageInfo.java": """package android.content.pm;
public class PackageInfo {
    public String versionName;
}
""",
    "android/content/pm/PackageManager.java": """package android.content.pm;
public class PackageManager {
    public static class NameNotFoundException extends Exception {}
    public final java.util.Map<String, String> versions = new java.util.HashMap<>();
    public PackageInfo getPackageInfo(String name, int flags) throws NameNotFoundException {
        if (!versions.containsKey(name)) throw new NameNotFoundException();
        PackageInfo info = new PackageInfo();
        info.versionName = versions.get(name);
        return info;
    }
}
""",
    "android/net/NetworkInfo.java": """package android.net;
public class NetworkInfo {
    private final int type;
    private final boolean connected;
    public NetworkInfo(int type, boolean connected) { this.type = type; this.connected = connected; }
    public int getType() { return type; }
    public boolean isConnected() { return connected; }
}
""",
    "android/net/ConnectivityManager.java": """package android.net;
public class ConnectivityManager {
    // 시험 화면은 따로 정하지 않으면 연결이 없는 차량이다.
    public volatile NetworkInfo active;
    public NetworkInfo getActiveNetworkInfo() { return active; }
}
""",
    "android/content/Context.java": """package android.content;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.net.ConnectivityManager;
public class Context {
    public static int receivers;
    public Context getApplicationContext() { return this; }
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, String perm, android.os.Handler handler) {
        if (handler != null || !"android.permission.WRITE_SECURE_SETTINGS".equals(perm) ||
              (!"com.hkmc.telematics.gis.action.RESPONSE_NEAREST_CHARGING_STATION".equals(filter.action)
                  && !"com.hkmc.intent.action.Response_Info_Destination".equals(filter.action)))
            throw new AssertionError("unprotected response");
        receivers++;
        return null;
    }
    public void unregisterReceiver(BroadcastReceiver receiver) { receivers--; }
    public static final int MODE_PRIVATE = 0;
    public static final String CONNECTIVITY_SERVICE = "connectivity";
    public final ConnectivityManager testNetwork = new ConnectivityManager();
    public final PackageManager testPackages = new PackageManager();
    public java.io.File testFiles = new java.io.File("no-app-files");
    public Object getSystemService(String name) { return CONNECTIVITY_SERVICE.equals(name) ? testNetwork : null; }
    public PackageManager getPackageManager() { return testPackages; }
    public java.io.File getFilesDir() { return testFiles; }
    public MemoryPrefs prefs = new MemoryPrefs();
    public String getPackageName() { return "kr.danpung.manager"; }
    public void setTheme(int theme) {}
    public SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
    public final Resources testResources = new Resources();
    public final ApplicationInfo testAppInfo = new ApplicationInfo();
    public Resources getResources() { return testResources; }
    public ApplicationInfo getApplicationInfo() { return testAppInfo; }
}
""",
    "android/os/Bundle.java": """package android.os;
public class Bundle {}
""",
    "android/os/Looper.java": """package android.os;
public class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
""",
    "android/os/Handler.java": """package android.os;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
public class Handler {
    private static final LinkedBlockingQueue<Runnable> ready = new LinkedBlockingQueue<>();
    public static int patience = 4;
    public static final class Scheduled {
        public final Runnable task;
        public final long delay;
        Scheduled(Runnable task, long delay) { this.task = task; this.delay = delay; }
    }
    public static final List<Scheduled> delayed = new ArrayList<>();
    public Handler() {}
    public void removeCallbacksAndMessages(Object value) {}
    public Handler(Looper looper) {}
    public boolean post(Runnable r) { return ready.add(r); }
    public boolean postDelayed(Runnable r, long delayMillis) {
        return delayed.add(new Scheduled(r, delayMillis));
    }
    public void removeCallbacks(Runnable r) { delayed.removeIf(entry -> entry.task == r); }
    public static void deliverReply() throws Exception {
        Runnable next = ready.poll(patience, TimeUnit.SECONDS);
        if (next == null) throw new AssertionError("Bridge 응답 대기 시간 초과");
        next.run();
    }
}
""",
    "android/os/SystemClock.java": """package android.os;
public class SystemClock {
    public static long uptimeMillis() { return elapsedRealtime(); }
    public static long elapsedRealtime() { return 1000L; }
}
""",
    "android/graphics/PixelFormat.java": """package android.graphics;
public class PixelFormat {
    public static final int TRANSLUCENT = -3;
}
""",
    "android/graphics/ColorFilter.java": """package android.graphics;
public class ColorFilter {}
""",
    "android/graphics/Shader.java": """package android.graphics;
public class Shader {
    public enum TileMode { CLAMP, REPEAT, MIRROR }
}
""",
    "android/graphics/LinearGradient.java": """package android.graphics;
public class LinearGradient extends Shader {
    public static int allocCount = 0;
    public LinearGradient(float x0, float y0, float x1, float y1, int c0, int c1, TileMode t) {
        allocCount++;
    }
    public LinearGradient(float x0, float y0, float x1, float y1, int[] c, float[] p, TileMode t) {
        allocCount++;
    }
}
""",
    "android/graphics/Typeface.java": """package android.graphics;
public class Typeface {
    public static Typeface create(String name, int style) { return DEFAULT; }
    public static final int NORMAL = 0;
    public static final int BOLD = 1;
    public static final Typeface DEFAULT = new Typeface();
    public static final Typeface DEFAULT_BOLD = new Typeface();
    public static final Typeface MONOSPACE = new Typeface();
}
""",
    "android/graphics/Rect.java": """package android.graphics;
public class Rect {
    public int left, top, right, bottom;
    public Rect() {}
    public Rect(int l, int t, int r, int b) { left = l; top = t; right = r; bottom = b; }
    public int width() { return right - left; }
    public int height() { return bottom - top; }
}
""",
    "android/graphics/RectF.java": """package android.graphics;
public class RectF {
    public float left, top, right, bottom;
    public void set(float l, float t, float r, float b) { left = l; top = t; right = r; bottom = b; }
    public float width() { return right - left; }
    public float height() { return bottom - top; }
    public float centerX() { return (left + right) * 0.5f; }
    public float centerY() { return (top + bottom) * 0.5f; }
}
""",
    "android/graphics/Path.java": """package android.graphics;
public class Path {
    public void reset() {}
    public void moveTo(float x, float y) {}
    public void lineTo(float x, float y) {}
    public void quadTo(float x1, float y1, float x2, float y2) {}
    public void cubicTo(float x1, float y1, float x2, float y2, float x3, float y3) {}
    public void close() {}
}
""",
    "android/graphics/Paint.java": """package android.graphics;
public class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    public enum Style { FILL, STROKE, FILL_AND_STROKE }
    public enum Cap { BUTT, ROUND, SQUARE }
    public enum Join { MITER, ROUND, BEVEL }
    public enum Align { LEFT, CENTER, RIGHT }
    private float textSize = 12f;
    public int lastColor;
    Style style = Style.FILL;
    Align align = Align.LEFT;
    Shader shader;
    public Paint() {}
    public Paint(int flags) {}
    public void setStyle(Style s) { style = s; }
    public void setStrokeCap(Cap c) {}
    public void setStrokeJoin(Join j) {}
    public void setStrokeWidth(float w) {}
    public void setColor(int c) { lastColor = c; }
    public ColorFilter setColorFilter(ColorFilter cf) { return null; }
    public Shader setShader(Shader s) { return shader = s; }
    public Typeface setTypeface(Typeface tf) { return null; }
    public void setTextSize(float sz) { textSize = sz; }
    public float getTextSize() { return textSize; }
    public void setTextAlign(Align a) { align = a; }
    public float measureText(String s) { return s == null ? 0f : s.length() * textSize * 0.6f; }
    public float measureText(String s, int start, int end) { return Math.max(0, end - start) * textSize * 0.6f; }
    public float measureText(CharSequence s, int start, int end) { return Math.max(0, end - start) * textSize * 0.6f; }
}
""",
    "android/graphics/Canvas.java": """package android.graphics;
public class Canvas {
    public int drawOps;
    public int circles, rounded;
    public float radius;
    public int saveCount;
    public float lastTranslateX;
    public final java.util.List<String> labels = new java.util.ArrayList<String>();
    /** 그리기 전의 바탕색. 0이면 바탕을 묻지 않는다. */
    public int under;
    /** labels와 같은 차례의 {글자색, 그 자리의 바탕색}. */
    public final java.util.List<int[]> inks = new java.util.ArrayList<int[]>();
    private final java.util.List<float[]> faces = new java.util.ArrayList<float[]>();
    private final java.util.List<Integer> colors = new java.util.ArrayList<Integer>();
    private final java.util.List<float[]> origins = new java.util.ArrayList<float[]>();
    private float dx, dy;
    /** 먼저 칠한 면부터 겹친 색. */
    public int colorAt(float x, float y) {
        int color = under;
        for (int i = 0; i < faces.size(); i++) {
            float[] f = faces.get(i);
            if (x >= f[0] && x <= f[2] && y >= f[1] && y <= f[3]) color = over(colors.get(i), color);
        }
        return color;
    }
    public static int over(int top, int below) {
        int a = top >>> 24, mixed = 0xff000000;
        for (int bits = 0; bits < 24; bits += 8)
            mixed |= (((top >> bits & 255) * a + (below >> bits & 255) * (255 - a) + 127) / 255) << bits;
        return mixed;
    }
    public void face(float l, float t, float r, float b, int color) {
        faces.add(new float[] {l + dx, t + dy, r + dx, b + dy});
        colors.add(color);
    }
    private void face(float l, float t, float r, float b, Paint p) {
        drawOps++;
        if (p.style != Paint.Style.STROKE && p.shader == null) face(l, t, r, b, p.lastColor);
    }
    public int save() { origins.add(new float[] {dx, dy}); return ++saveCount; }
    public void translate(float dx, float dy) { lastTranslateX = dx; this.dx += dx; this.dy += dy; }
    public void restore() {
        if (saveCount == 0) return;
        float[] origin = origins.remove(--saveCount);
        dx = origin[0];
        dy = origin[1];
    }
    public void drawLine(float x0, float y0, float x1, float y1, Paint p) { drawOps++; }
    public void drawCircle(float cx, float cy, float r, Paint p) { circles++; radius = r; face(cx - r, cy - r, cx + r, cy + r, p); }
    public void drawRect(float l, float t, float r, float b, Paint p) { face(l, t, r, b, p); }
    public void drawRoundRect(RectF rect, float rx, float ry, Paint p) { rounded++; radius = Math.min(rx, ry); face(rect.left, rect.top, rect.right, rect.bottom, p); }
    public void drawArc(RectF oval, float start, float sweep, boolean useCenter, Paint p) { drawOps++; }
    public void drawPath(Path path, Paint p) { drawOps++; }
    public void drawText(String text, float x, float y, Paint p) {
        drawOps++;
        labels.add(text);
        int face = colorAt(x + dx + (p.align == Paint.Align.LEFT ? 1 : p.align == Paint.Align.RIGHT ? -1 : 0), y + dy - p.getTextSize() * 0.35f);
        inks.add(new int[] {over(p.lastColor, face), face});
    }
}
""",
    "android/graphics/drawable/Drawable.java": """package android.graphics.drawable;
import android.content.res.Resources;
import android.graphics.*;
public abstract class Drawable {
    public static abstract class ConstantState {
        public abstract Drawable newDrawable();
        public Drawable newDrawable(Resources res) { return newDrawable(); }
        public abstract int getChangingConfigurations();
    }
    private Rect bounds = new Rect();
    private int[] stateSet = new int[0];
    public abstract void draw(Canvas canvas);
    public abstract void setAlpha(int alpha);
    public abstract void setColorFilter(ColorFilter cf);
    public abstract int getOpacity();
    public int getIntrinsicWidth() { return -1; }
    public int getIntrinsicHeight() { return -1; }
    public boolean isStateful() { return false; }
    protected boolean onStateChange(int[] state) { return false; }
    public boolean setState(int[] stateSet) {
        this.stateSet = stateSet != null ? stateSet : new int[0];
        return onStateChange(this.stateSet);
    }
    public int[] getState() { return stateSet; }
    public void setBounds(int l, int t, int r, int b) { bounds = new Rect(l, t, r, b); }
    public void setBounds(Rect r) { bounds = new Rect(r.left, r.top, r.right, r.bottom); }
    public Rect getBounds() { return bounds; }
    public void invalidateSelf() {}
    public ConstantState getConstantState() { return null; }
    public Drawable mutate() { return this; }
}
""",
    "android/graphics/drawable/GradientDrawable.java": """package android.graphics.drawable;
import android.content.res.Resources;
import android.graphics.*;
public class GradientDrawable extends Drawable {
    public static final int RECTANGLE = 0;
    public static final int OVAL = 1;
    public enum Orientation { LEFT_RIGHT, TOP_BOTTOM }
    private final State state = new State();
    private int right;
    public GradientDrawable() {}
    public GradientDrawable(Orientation orientation, int[] colors) { fillColor = colors[0]; right = colors[colors.length - 1]; }
    public void setShape(int shape) {}
    public int fillColor;
    public void setColor(int argb) { fillColor = argb; }
    public void setCornerRadius(float radius) {}
    public void setStroke(int width, int color) {}
    public void setSize(int width, int height) {}
    @Override public void draw(Canvas canvas) {
        canvas.drawOps++;
        Rect at = getBounds();
        canvas.face(at.left, at.top, at.right, at.bottom, fillColor);
        if (right != 0) canvas.face((at.left + at.right) / 2f, at.top, at.right, at.bottom, right);
    }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter cf) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public ConstantState getConstantState() { return state; }
    private static final class State extends ConstantState {
        @Override public Drawable newDrawable() { return new GradientDrawable(); }
        @Override public Drawable newDrawable(Resources res) { return new GradientDrawable(); }
        @Override public int getChangingConfigurations() { return 0; }
    }
}
""",
    "android/graphics/drawable/ColorDrawable.java": """package android.graphics.drawable;
public class ColorDrawable extends GradientDrawable {
    public ColorDrawable(int color) { setColor(color); }
}
""",
    "android/graphics/drawable/LayerDrawable.java": """package android.graphics.drawable;
import android.content.res.Resources;
import android.graphics.*;
/** Exact Android 4.4.2 KitKat (API 19) LayerDrawable.mutate() -> LayerState.<init> NPE contract. */
public class LayerDrawable extends Drawable {
    public static int totalCreated = 0;
    private static final class ChildDrawable {
        Drawable mDrawable;
        int mInsetL, mInsetT, mInsetR, mInsetB;
    }
    private static final class LayerState extends ConstantState {
        int mNum;
        ChildDrawable[] mChildren;
        LayerState(LayerState orig, LayerDrawable owner, Resources res) {
            if (orig != null) {
                ChildDrawable[] origChild = orig.mChildren;
                int N = orig.mNum;
                mNum = N;
                mChildren = new ChildDrawable[N];
                for (int i = 0; i < N; i++) {
                    ChildDrawable r = mChildren[i] = new ChildDrawable();
                    ChildDrawable or = origChild[i];
                    // Exact KitKat LayerDrawable.java:671: throws NullPointerException if getConstantState() is null!
                    r.mDrawable = res != null
                            ? or.mDrawable.getConstantState().newDrawable(res)
                            : or.mDrawable.getConstantState().newDrawable();
                    r.mInsetL = or.mInsetL;
                    r.mInsetT = or.mInsetT;
                    r.mInsetR = or.mInsetR;
                    r.mInsetB = or.mInsetB;
                }
            }
        }
        @Override public Drawable newDrawable() { return new LayerDrawable(this, null); }
        @Override public Drawable newDrawable(Resources res) { return new LayerDrawable(this, res); }
        @Override public int getChangingConfigurations() { return 0; }
    }
    private LayerState mLayerState;
    private boolean mMutated;
    public LayerDrawable(Drawable[] layers) {
        totalCreated++;
        mLayerState = new LayerState(null, this, null);
        mLayerState.mNum = layers.length;
        mLayerState.mChildren = new ChildDrawable[layers.length];
        for (int i = 0; i < layers.length; i++) {
            ChildDrawable r = mLayerState.mChildren[i] = new ChildDrawable();
            r.mDrawable = layers[i];
        }
    }
    private LayerDrawable(LayerState state, Resources res) {
        mLayerState = new LayerState(state, this, res);
    }
    public void setLayerInset(int index, int l, int t, int r, int b) {
        ChildDrawable c = mLayerState.mChildren[index];
        c.mInsetL = l; c.mInsetT = t; c.mInsetR = r; c.mInsetB = b;
    }
    @Override public Drawable mutate() {
        if (!mMutated && super.mutate() == this) {
            mLayerState = new LayerState(mLayerState, this, null);
            for (int i = 0; i < mLayerState.mNum; i++) {
                mLayerState.mChildren[i].mDrawable.mutate();
            }
            mMutated = true;
        }
        return this;
    }
    @Override public void draw(Canvas canvas) {
        for (int i = 0; i < mLayerState.mNum; i++) mLayerState.mChildren[i].mDrawable.draw(canvas);
    }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter cf) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public ConstantState getConstantState() { return mLayerState; }
}
""",
    "android/graphics/drawable/StateListDrawable.java": """package android.graphics.drawable;
import android.graphics.*;
import java.util.ArrayList;
import java.util.List;
/** Exact Android 4.4.2 KitKat StateListDrawable.addState -> DrawableContainer.selectDrawable -> d.mutate(). */
public class StateListDrawable extends Drawable {
    public final List<int[]> stateSpecs = new ArrayList<int[]>();
    public final List<Drawable> drawables = new ArrayList<Drawable>();
    private int curIndex = -1;
    private Drawable curDrawable;
    private boolean mutated;

    public void addState(int[] stateSet, Drawable drawable) {
        if (drawable != null) {
            stateSpecs.add(stateSet != null ? stateSet : new int[0]);
            drawables.add(drawable);
            onStateChange(getState());
        }
    }
    @Override public boolean isStateful() { return true; }
    @Override protected boolean onStateChange(int[] stateSet) {
        int idx = indexOfStateSet(stateSet);
        if (idx < 0) idx = indexOfStateSet(new int[0]);
        return selectDrawable(idx);
    }
    private int indexOfStateSet(int[] stateSet) {
        for (int i = 0; i < stateSpecs.size(); i++) {
            if (stateSetMatches(stateSpecs.get(i), stateSet)) return i;
        }
        return -1;
    }
    public static boolean stateSetMatches(int[] spec, int[] stateSet) {
        if (spec == null || spec.length == 0) return true;
        for (int i = 0; i < spec.length; i++) {
            int req = spec[i];
            boolean mustMatch = req > 0;
            int attr = Math.abs(req);
            boolean found = false;
            if (stateSet != null) {
                for (int j = 0; j < stateSet.length; j++) {
                    if (stateSet[j] == attr) { found = true; break; }
                }
            }
            if (mustMatch != found) return false;
        }
        return true;
    }
    public boolean selectDrawable(int idx) {
        if (idx == curIndex) return false;
        if (idx >= 0 && idx < drawables.size()) {
            Drawable d = drawables.get(idx);
            curDrawable = d;
            curIndex = idx;
            if (d != null) {
                // Exact Android 4.4.2 KitKat DrawableContainer.java:354: unconditionally calls d.mutate()!
                d.mutate();
            }
            return true;
        }
        curDrawable = null;
        curIndex = -1;
        return false;
    }
    @Override public Drawable mutate() {
        if (!mutated && super.mutate() == this) {
            for (int i = 0; i < drawables.size(); i++) {
                Drawable d = drawables.get(i);
                if (d != null) d.mutate();
            }
            mutated = true;
        }
        return this;
    }
    @Override public void draw(Canvas canvas) {
        if (curDrawable != null) {
            curDrawable.setBounds(getBounds());
            curDrawable.draw(canvas);
        }
    }
    @Override public void setAlpha(int alpha) {}
    @Override public void setColorFilter(ColorFilter cf) {}
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
""",
    "android/text/Spanned.java": """package android.text;
public interface Spanned extends CharSequence {
    int SPAN_EXCLUSIVE_EXCLUSIVE = 33;
}
""",
    "android/text/TextPaint.java": """package android.text;
public class TextPaint extends android.graphics.Paint {}
""",
    "android/text/Editable.java": """package android.text;
public interface Editable extends CharSequence {}
""",
    "android/text/TextWatcher.java": """package android.text;
public interface TextWatcher {
    void beforeTextChanged(CharSequence s, int start, int count, int after);
    void onTextChanged(CharSequence s, int start, int before, int count);
    void afterTextChanged(Editable s);
}
""",
    "android/text/SpannableStringBuilder.java": """package android.text;
public class SpannableStringBuilder implements Spanned, Editable {
    private final StringBuilder sb = new StringBuilder();
    public final java.util.List<Object> spans = new java.util.ArrayList<Object>();
    public SpannableStringBuilder() {}
    public SpannableStringBuilder(CharSequence text) { if (text != null) sb.append(text); }
    public SpannableStringBuilder append(CharSequence text) { if (text != null) sb.append(text); return this; }
    public void setSpan(Object what, int start, int end, int flags) { spans.add(what); }
    @Override public int length() { return sb.length(); }
    @Override public char charAt(int index) { return sb.charAt(index); }
    @Override public CharSequence subSequence(int start, int end) { return sb.subSequence(start, end); }
    @Override public String toString() { return sb.toString(); }
}
""",
    "android/text/TextUtils.java": """package android.text;
import java.util.Iterator;
public class TextUtils {
    public enum TruncateAt { START, MIDDLE, END, MARQUEE }
    public static String join(CharSequence delimiter, Iterable tokens) {
        StringBuilder sb = new StringBuilder();
        Iterator it = tokens.iterator();
        boolean first = true;
        while (it.hasNext()) {
            if (!first) sb.append(delimiter);
            first = false;
            sb.append(it.next());
        }
        return sb.toString();
    }
}
""",
    "android/text/style/AbsoluteSizeSpan.java": """package android.text.style;
public class AbsoluteSizeSpan {
    public AbsoluteSizeSpan(int size, boolean dip) {}
}
""",
    "android/text/style/ForegroundColorSpan.java": """package android.text.style;
public class ForegroundColorSpan {
    public final int color;
    public ForegroundColorSpan(int color) { this.color = color; }
}
""",
    "android/text/style/RelativeSizeSpan.java": """package android.text.style;
public class RelativeSizeSpan {
    public RelativeSizeSpan(float proportion) {}
}
""",
    "android/text/style/StyleSpan.java": """package android.text.style;
public class StyleSpan {
    public StyleSpan(int style) {}
}
""",
    "android/view/Gravity.java": """package android.view;
public class Gravity {
    public static final int CENTER = 17;
    public static final int CENTER_VERTICAL = 16;
    public static final int LEFT = 3;
    public static final int RIGHT = 5;
}
""",
    "android/view/ViewParent.java": """package android.view;
public interface ViewParent {
    void requestDisallowInterceptTouchEvent(boolean disallowIntercept);
}
""",
    "android/view/MotionEvent.java": """package android.view;
public class MotionEvent {
    public static final int ACTION_MASK = 0xff;
    public static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3;
    private final int action;
    private final float x;
    public MotionEvent(int action, float x) { this.action = action; this.x = x; }
    public int getAction() { return action; }
    public int getActionIndex() { return 0; }
    public int getActionMasked() { return action & 255; }
    public int getPointerId(int index) { return 0; }
    public int findPointerIndex(int id) { return 0; }
    public float getX(int index) { return x; }
    public float getX() { return x; }
}
""",
    "android/view/Display.java": """package android.view;
import android.util.DisplayMetrics;
public class Display {
    private final DisplayMetrics real;
    public Display(DisplayMetrics real) { this.real = real; }
    public void getRealMetrics(DisplayMetrics outMetrics) {
        outMetrics.density = real.density;
        outMetrics.widthPixels = real.widthPixels;
        outMetrics.heightPixels = real.heightPixels;
    }
}
""",
    "android/view/WindowManager.java": """package android.view;
public interface WindowManager {
    Display getDefaultDisplay();
}
""",
    "android/view/View.java": """package android.view;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
public class View {
    public static final int VISIBLE = 0, INVISIBLE = 4, GONE = 8;
    public static class MeasureSpec {
        public static final int UNSPECIFIED = 0, EXACTLY = 1 << 30, AT_MOST = 2 << 30;
        public static int makeMeasureSpec(int size, int mode) { return (size & ~(3 << 30)) | (mode & (3 << 30)); }
        public static int getMode(int spec) { return spec & (3 << 30); }
        public static int getSize(int spec) { return spec & ~(3 << 30); }
    }
    public interface OnClickListener { void onClick(View v); }
    public interface OnLayoutChangeListener {
        void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob);
    }
    private final Context context;
    private Drawable background;
    private int visibility = VISIBLE;
    private boolean enabled = true;
    private int padL, padT, padR, padB;
    private int width, height;
    private Object tag;
    private CharSequence contentDesc;
    private ViewGroup.LayoutParams layoutParams;
    public OnClickListener clickListener;
    public ViewParent parent;
    private boolean inMeasure;

    public View(Context context) {
        this.context = context;
        // Simulate KitKat View.<init> virtual dispatch before subclass fields are initialized!
        setBackground(null);
    }
    public Context getContext() { return context; }
    public void setBackground(Drawable bg) { this.background = bg; }
    public Drawable getBackground() { return background; }
    public void setBackgroundColor(int color) { setBackground(new android.graphics.drawable.ColorDrawable(color)); }
    public void setVisibility(int v) { this.visibility = v; }
    public int getVisibility() { return visibility; }
    public void setEnabled(boolean e) { this.enabled = e; }
    public boolean isEnabled() { return enabled; }
    public void setSelected(boolean s) {}
    public void setClickable(boolean c) {}
    public void setFocusable(boolean f) {}
    private boolean focused;
    public boolean requestFocus() { return focused = enabled && visibility == VISIBLE; }
    public boolean isFocused() { return focused; }
    public void setMinimumWidth(int w) {}
    public void setMinimumHeight(int h) {}
    public void setPadding(int l, int t, int r, int b) {
        if (inMeasure) {
            throw new AssertionError("setPadding() called inside onMeasure() on " + getClass().getName());
        }
        padL = l; padT = t; padR = r; padB = b;
    }
    public int getPaddingLeft() { return padL; }
    public int getPaddingTop() { return padT; }
    public int getPaddingRight() { return padR; }
    public int getPaddingBottom() { return padB; }
    public void setContentDescription(CharSequence desc) { contentDesc = desc; }
    public CharSequence getContentDescription() { return contentDesc; }
    public void setTag(Object t) { tag = t; }
    public Object getTag() { return tag; }
    public void setLayoutParams(ViewGroup.LayoutParams lp) { layoutParams = lp; }
    public ViewGroup.LayoutParams getLayoutParams() { return layoutParams; }
    public void setOnClickListener(OnClickListener l) { clickListener = l; }
    public boolean performClick() {
        if (clickListener == null) return false;
        clickListener.onClick(this);
        return true;
    }
    public int getScrollY() { return 0; }
    public void postOnAnimation(Runnable task) { post(task); }
    public boolean removeCallbacks(Runnable task) { return false; }
    public void addOnLayoutChangeListener(OnLayoutChangeListener l) {}
    public boolean post(Runnable r) { return true; }
    public void requestLayout() {}
    public void invalidate() {}
    public int getWidth() { return width; }
    public int getHeight() { return height; }
    public ViewParent getParent() { return parent; }
    protected int getSuggestedMinimumWidth() { return 0; }
    protected int getSuggestedMinimumHeight() { return 0; }
    public final void measure(int widthMeasureSpec, int heightMeasureSpec) {
        inMeasure = true;
        try {
            onMeasure(widthMeasureSpec, heightMeasureSpec);
        } finally {
            inMeasure = false;
        }
    }
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(resolveSize(100, wSpec), resolveSize(40, hSpec));
    }
    public final void layoutSize(int w, int h) {
        int oldW = width, oldH = height;
        width = w;
        height = h;
        onSizeChanged(w, h, oldW, oldH);
    }
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {}
    public final void renderTo(Canvas c) { onDraw(c); }
    protected void onDraw(Canvas c) {}
    public boolean onTouchEvent(MotionEvent e) { return false; }
    protected void setMeasuredDimension(int w, int h) { width = w; height = h; }
    public static int resolveSize(int size, int measureSpec) {
        int mode = MeasureSpec.getMode(measureSpec);
        int specSize = MeasureSpec.getSize(measureSpec);
        if (mode == MeasureSpec.EXACTLY) return specSize;
        if (mode == MeasureSpec.AT_MOST) return Math.min(size, specSize);
        return size;
    }
}
""",
    "android/view/ViewGroup.java": """package android.view;
import android.content.Context;
import android.graphics.Rect;
import java.util.ArrayList;
import java.util.List;
public class ViewGroup extends View implements ViewParent {
    public static class LayoutParams {
        public static final int MATCH_PARENT = -1, WRAP_CONTENT = -2;
        public int width, height;
        public LayoutParams(int w, int h) { width = w; height = h; }
    }
    public static class MarginLayoutParams extends LayoutParams {
        public int leftMargin, topMargin, rightMargin, bottomMargin;
        public MarginLayoutParams(int w, int h) { super(w, h); }
        public void setMargins(int l, int t, int r, int b) {
            leftMargin = l; topMargin = t; rightMargin = r; bottomMargin = b;
        }
    }
    private final List<View> children = new ArrayList<View>();
    public ViewGroup(Context context) { super(context); }
    public void addView(View child) {
        child.parent = this;
        children.add(child);
    }
    public void addView(View child, LayoutParams params) {
        child.setLayoutParams(params);
        addView(child);
    }
    public void removeAllViews() { children.clear(); }
    public int getChildCount() { return children.size(); }
    public View getChildAt(int idx) { return idx < 0 || idx >= children.size() ? null : children.get(idx); }
    public boolean requestChildRectangleOnScreen(View child, Rect rectangle, boolean immediate) { return false; }
    @Override public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {}
}
""",
    "android/widget/LinearLayout.java": """package android.widget;
import android.content.Context;
import android.view.ViewGroup;
public class LinearLayout extends ViewGroup {
    public static final int HORIZONTAL = 0, VERTICAL = 1;
    public static class LayoutParams extends MarginLayoutParams {
        public float weight;
        public LayoutParams(int w, int h) { super(w, h); }
        public LayoutParams(int w, int h, float weight) { super(w, h); this.weight = weight; }
    }
    public LinearLayout(Context context) { super(context); }
    public void setOrientation(int orientation) {}
    public void setGravity(int gravity) {}
    public void setBaselineAligned(boolean aligned) {}
}
""",
    "android/widget/ScrollView.java": """package android.widget;
import android.content.Context;
import android.view.ViewGroup;
public class ScrollView extends ViewGroup {
    public ScrollView(Context context) { super(context); }
    public int offsetY;
    public int getScrollY() { return offsetY; }
    public void scrollTo(int x, int y) { offsetY = y; }
}
""",
    "android/widget/EditText.java": """package android.widget;
import android.content.Context;
public class EditText extends TextView {
    @Override public android.text.Editable getText() {
        return new android.text.SpannableStringBuilder(super.getText());
    }
    public EditText(Context context) { super(context); }
    public void setInputType(int type) {}
}
""",
    "android/text/InputType.java": """package android.text;
public final class InputType {
    public static final int TYPE_CLASS_NUMBER = 2, TYPE_NUMBER_FLAG_SIGNED = 4096;
}
""",
    "android/widget/TextView.java": """package android.widget;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.View;
import java.util.ArrayList;
import java.util.List;
public class TextView extends View {
    public enum BufferType { NORMAL, SPANNABLE, EDITABLE }
    private final android.text.TextPaint paint = new android.text.TextPaint();
    private CharSequence text = "";
    private final Drawable[] compounds = new Drawable[4];
    private int compoundPadding;
    private final List<TextWatcher> watchers = new ArrayList<TextWatcher>();

    public TextView(Context context) {
        super(context);
        // Simulate KitKat TextView.<init> virtual calls before subclass constructor body!
        setText("", BufferType.NORMAL);
        setTypeface(Typeface.DEFAULT);
    }
    public void setAllCaps(boolean value) {}
    public void setSingleLine() { setSingleLine(true); }
    public void setIncludeFontPadding(boolean value) {}
    public void setInputType(int value) {}
    public android.text.TextPaint getPaint() { return paint; }
    public final void setText(CharSequence text) { setText(text, BufferType.NORMAL); }
    public void setText(CharSequence text, BufferType type) {
        this.text = text != null ? text : "";
        Editable ed = new SpannableStringBuilder(this.text);
        for (int i = 0; i < watchers.size(); i++) watchers.get(i).afterTextChanged(ed);
    }
    public CharSequence getText() { return text; }
    public void setTextSize(float size) { setTextSize(2, size); }
    public void setTextSize(int unit, float size) { paint.setTextSize(size); }
    /** 앱이 정하지 않은 글자색. 차량의 프레임워크가 정하므로 어떤 색인지 알 수 없다. */
    public static final int UNSET = 0xff808080;
    private ColorStateList colors = ColorStateList.valueOf(UNSET);
    public void setTextColor(int color) { colors = ColorStateList.valueOf(color); }
    public void setTextColor(ColorStateList colors) { this.colors = colors; }
    public ColorStateList getTextColors() { return colors; }
    public int getCurrentTextColor() {
        return colors.getColorForState(isEnabled() ? new int[] {android.R.attr.state_enabled} : new int[0], 0);
    }
    public void setTypeface(Typeface tf) {}
    public void setTypeface(Typeface tf, int style) {}
    public void setGravity(int gravity) {}
    private int maxLines = Integer.MAX_VALUE;
    private TextUtils.TruncateAt ellipsize;
    public void setSingleLine(boolean singleLine) { maxLines = singleLine ? 1 : Integer.MAX_VALUE; }
    public void setMaxLines(int maxLines) { this.maxLines = maxLines; }
    public int getMaxLines() { return maxLines; }
    public void setEllipsize(TextUtils.TruncateAt where) { ellipsize = where; }
    public TextUtils.TruncateAt getEllipsize() { return ellipsize; }
    public void setMinWidth(int min) {}
    public void setMinHeight(int min) {}
    public void setMaxWidth(int max) {}
    public void setLineSpacing(float add, float mult) {}
    public void setTextIsSelectable(boolean selectable) {}
    public void setCompoundDrawablesWithIntrinsicBounds(Drawable l, Drawable t, Drawable r, Drawable b) {
        compounds[0] = l; compounds[1] = t; compounds[2] = r; compounds[3] = b;
    }
    public Drawable[] getCompoundDrawables() { return compounds; }
    public void setCompoundDrawablePadding(int pad) { compoundPadding = pad; }
    public int getCompoundDrawablePadding() { return compoundPadding; }
    public void addTextChangedListener(TextWatcher watcher) { watchers.add(watcher); }
    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (compounds[0] != null) {
            compounds[0].setBounds(0, 0, Math.max(1, compounds[0].getIntrinsicWidth()), Math.max(1, compounds[0].getIntrinsicHeight()));
            compounds[0].draw(canvas);
        }
        canvas.drawText(text.toString(), 0f, 0f, paint);
    }
}
""",
    "android/widget/Button.java": """package android.widget;
import android.content.Context;
public class Button extends TextView {
    public Button(Context context) { super(context); }
}
""",
    "android/widget/Adapter.java": """package android.widget;
import android.view.View;
import android.view.ViewGroup;
public interface Adapter {
    int getCount();
    Object getItem(int position);
    View getView(int position, View used, ViewGroup list);
}
""",
    "android/widget/ListAdapter.java": """package android.widget;
public interface ListAdapter extends Adapter {}
""",
    "android/widget/BaseAdapter.java": """package android.widget;
public abstract class BaseAdapter implements ListAdapter {}
""",
    "android/widget/ArrayAdapter.java": """package android.widget;
import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
public class ArrayAdapter<T> extends BaseAdapter {
    private final Context context;
    private final T[] items;
    public ArrayAdapter(Context context, int resource, T[] items) { this.context = context; this.items = items; }
    @Override public int getCount() { return items.length; }
    @Override public T getItem(int position) { return items[position]; }
    @Override public View getView(int position, View used, ViewGroup list) {
        TextView row = new TextView(context);
        row.setText(String.valueOf(items[position]));
        return row;
    }
}
""",
    "android/widget/AbsListView.java": """package android.widget;
public abstract class AbsListView extends android.view.ViewGroup {
    protected AbsListView(android.content.Context context) { super(context); }
    public abstract void setSelector(android.graphics.drawable.Drawable selector);
    public abstract void invalidateViews();
}
""",
    "android/widget/ListView.java": """package android.widget;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;
import android.view.ViewGroup;
public class ListView extends AbsListView {
    private ListAdapter adapter;
    public Drawable selector, divider;
    public ListView(Context context) { super(context); }
    public void setAdapter(ListAdapter adapter) { this.adapter = adapter; invalidateViews(); }
    public void setSelector(Drawable selector) { this.selector = selector; }
    public void setDivider(Drawable divider) { this.divider = divider; }
    public void setDividerHeight(int height) {}
    /** 보이는 줄을 같은 뷰로 다시 채운다. */
    public void invalidateViews() {
        View[] used = new View[adapter.getCount()];
        for (int i = 0; i < getChildCount(); i++) used[i] = getChildAt(i);
        removeAllViews();
        for (int i = 0; i < used.length; i++) addView(adapter.getView(i, used[i], this));
    }
}
""",
    "android/app/Dialog.java": """package android.app;
public abstract class Dialog implements android.content.DialogInterface {
    public abstract boolean isShowing();
    public abstract void setCanceledOnTouchOutside(boolean value);
    public abstract android.view.View findViewById(int id);
    public abstract void dismiss();
    public abstract void setOnDismissListener(android.content.DialogInterface.OnDismissListener listener);
}
""",
    "android/app/AlertDialog.java": """package android.app;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.drawable.ColorDrawable;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
public class AlertDialog extends Dialog {
    public static final int THEME_HOLO_LIGHT = 3, THEME_HOLO_DARK = 2;
    public int theme;
    public static int shown;
    public static AlertDialog last;
    public boolean dismissed;
    public boolean isShowing() { return !dismissed; }
    public android.view.View content;
    public CharSequence[] items;
    public DialogInterface.OnClickListener select;
    public CharSequence title, message;
    public DialogInterface.OnClickListener neutral, positive, negative;
    public CharSequence positiveText, negativeText, neutralText;
    public void setMessage(CharSequence value) { message = value; body.setText(value); }
    public android.widget.TextView body;
    public LinearLayout frame;
    public ListView list;
    private Button yes, no, other;
    /** 구성이 다른 창. 쓰지 않는 버튼은 null이고 내용 뷰는 outer가 바꾼다. KitKat은 쓰지 않는 버튼도 숨긴 채 돌려준다. */
    public static boolean fewer;
    public static java.util.function.UnaryOperator<View> outer = frame -> frame;
    // KitKat은 내용이 없는 창에서 이 뷰를 뺀다.
    public View findViewById(int id) {
        return id == android.R.id.content ? outer.apply(frame) : id == android.R.id.message && message != null ? body : null;
    }
    public ListView getListView() { return list; }
    public Button getButton(int which) {
        Button button = which == DialogInterface.BUTTON_POSITIVE ? yes : which == DialogInterface.BUTTON_NEGATIVE ? no : other;
        return fewer && button.getVisibility() == View.GONE ? null : button;
    }
    /** KitKat의 alert_dialog_holo. 창은 투명하고 이름 없는 판이 저마다 배경을 가진다. */
    private void build(Context ctx, View heading, android.widget.ListAdapter rows) {
        LinearLayout panels = new LinearLayout(ctx);
        frame = new LinearLayout(ctx);
        frame.addView(panels);
        if (heading != null) panel(panels, ctx).addView(heading);
        if (rows != null) {
            list = new ListView(ctx);
            list.setAdapter(rows);
            panel(panels, ctx).addView(list);
        } else if (message != null) {
            body.setText(message);
            panel(panels, ctx).addView(body);
        }
        if (content != null) panel(panels, ctx).addView(content);
        LinearLayout foot = panel(panels, ctx);
        no = button(foot, ctx, negativeText);
        other = button(foot, ctx, neutralText);
        yes = button(foot, ctx, positiveText);
    }
    private LinearLayout panel(LinearLayout panels, Context ctx) {
        LinearLayout panel = new LinearLayout(ctx);
        panel.setBackground(new ColorDrawable(theme == THEME_HOLO_LIGHT ? 0xfff3f3f3 : 0xff282828));
        panels.addView(panel);
        return panel;
    }
    private static Button button(LinearLayout foot, Context ctx, CharSequence label) {
        Button button = new Button(ctx);
        button.setText(label);
        button.setVisibility(label == null ? View.GONE : View.VISIBLE);
        foot.addView(button);
        return button;
    }
    private DialogInterface.OnDismissListener dismissListener;
    public boolean outside = true;
    public void setCanceledOnTouchOutside(boolean value) { outside = value; }
    public void setOnDismissListener(DialogInterface.OnDismissListener l) { dismissListener = l; }
    public void dismiss() {
        if (dismissed) return;
        dismissed = true;
        if (dismissListener != null) dismissListener.onDismiss(null);
    }
    public static class Builder {
        final AlertDialog dialog = new AlertDialog();
        private final Context ctx;
        private View heading;
        private android.widget.ListAdapter rows;
        public Builder(Context ctx) { this.ctx = ctx; dialog.body = new android.widget.TextView(ctx); }
        public Builder(Context ctx, int theme) { this(ctx); dialog.theme = theme; }
        public Builder setTitle(CharSequence title) { dialog.title = title; return this; }
        public Builder setCustomTitle(android.view.View title) {
            dialog.title = ((android.widget.TextView) title).getText();
            heading = title;
            return this;
        }
        public Builder setMessage(CharSequence msg) { dialog.message = msg; return this; }
        public Builder setItems(CharSequence[] items, DialogInterface.OnClickListener l) {
            return setAdapter(new android.widget.ArrayAdapter<CharSequence>(ctx, 0, items), l);
        }
        public Builder setAdapter(android.widget.ListAdapter adapter, DialogInterface.OnClickListener l) {
            dialog.items = new CharSequence[adapter.getCount()];
            for (int i = 0; i < dialog.items.length; i++) dialog.items[i] = (CharSequence) adapter.getItem(i);
            rows = adapter;
            dialog.select = l;
            return this;
        }
        public Builder setView(android.view.View v) { dialog.content = v; return this; }
        public Builder setNegativeButton(CharSequence text, DialogInterface.OnClickListener l) {
            dialog.negativeText = text; dialog.negative = l; return this;
        }
        public Builder setPositiveButton(CharSequence text, DialogInterface.OnClickListener l) {
            dialog.positiveText = text; dialog.positive = l; return this;
        }
        public Builder setNeutralButton(CharSequence text, DialogInterface.OnClickListener l) {
            dialog.neutralText = text; dialog.neutral = l; return this;
        }
        public AlertDialog show() { shown++; last = dialog; dialog.build(ctx, heading, rows); return dialog; }
    }
}
""",
    "android/app/Activity.java": """package android.app;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
public class Activity extends Context {
    public int selectedTheme;
    public void setTheme(int theme) { selectedTheme = theme; }
    public View rootView;
    private Intent intent;
    private final WindowManager wm = new WindowManager() {
        @Override public Display getDefaultDisplay() {
            return new Display(testResources.dm);
        }
    };
    protected void onCreate(Bundle savedInstanceState) {}
    public void onConfigurationChanged(Configuration newConfig) {}
    public void onBackPressed() {}
    protected void onNewIntent(Intent intent) {}
    protected void onResume() {}
    protected void onPause() {}
    protected void onDestroy() {}
    public void setIntent(Intent newIntent) { intent = newIntent; }
    public boolean moveTaskToBack(boolean nonRoot) { return true; }
    public boolean isFinishing() { return false; }
    public WindowManager getWindowManager() { return wm; }
    public void setContentView(View view) { this.rootView = view; }
}
""",
}

KITKAT_DRIVER = r'''package kr.danpung.manager;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Handler;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class KitKatDrawableHarnessTest {
    private static final int[] STATE_ENABLED = {android.R.attr.state_enabled};
    private static final int[] STATE_DISABLED = {};
    private static final int[] STATE_PRESSED = {android.R.attr.state_enabled, android.R.attr.state_pressed};

    private static int checks = 0;

    private static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError("FAIL: " + name);
        checks++;
    }

    private static final class BrokenNoConstantStateDrawable extends Drawable {
        @Override public void draw(Canvas canvas) {}
        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter cf) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static void verifyCustomDrawable(Drawable d, Resources res, Set<String> seenCustomClasses) {
        if (d == null) return;
        check("Zero LayerDrawable instances in Manager runtime (" + d.getClass().getName() + ")",
                !(d instanceof LayerDrawable));
        if (d instanceof StateListDrawable) {
            StateListDrawable sld = (StateListDrawable) d;
            for (int i = 0; i < sld.drawables.size(); i++) {
                Drawable child = sld.drawables.get(i);
                // Exercise exact KitKat DrawableContainer.selectDrawable(i) -> child.mutate()
                sld.selectDrawable(i);
                verifyCustomDrawable(child, res, seenCustomClasses);
            }
            sld.mutate();
            return;
        }
        String cls = d.getClass().getName();
        if (!cls.startsWith("kr.danpung.manager.")) return;
        seenCustomClasses.add(cls);

        Drawable.ConstantState cs = d.getConstantState();
        check(cls + ".getConstantState() non-null", cs != null);
        check(cls + ".getChangingConfigurations() == 0", cs.getChangingConfigurations() == 0);
        Drawable c1 = cs.newDrawable();
        Drawable c2 = cs.newDrawable(res);
        check(cls + ".newDrawable() returns distinct valid instance", c1 != null && c1 != d && c1.getClass() == d.getClass());
        check(cls + ".newDrawable(Resources) returns distinct valid instance", c2 != null && c2 != d && c2.getClass() == d.getClass());
        check(cls + ".mutate() survives cleanly", d.mutate() != null && c1.mutate() != null);

        Canvas canvas = new Canvas();
        int[][] states = {STATE_ENABLED, STATE_DISABLED, STATE_PRESSED};
        for (int i = 0; i < states.length; i++) {
            c1.setState(states[i]);
            c1.setBounds(0, 0, 36, 36);
            c1.draw(canvas);
        }
        check(cls + " draws cleanly across enabled/disabled/pressed", canvas.drawOps > 0);
    }

    private static void walkViews(View v, Resources res, Set<String> seenCustomClasses,
                                  int[] viewCount, int[] sliderCount, int[] centeredCount) throws Exception {
        if (v == null) return;
        viewCount[0]++;
        verifyCustomDrawable(v.getBackground(), res, seenCustomClasses);
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            CharSequence txt = tv.getText();
            if (txt != null) {
                check("Zero '미지원' in live UI text: " + txt, !txt.toString().contains("미지원"));
            }
            CharSequence cd = tv.getContentDescription();
            if (cd != null) {
                check("Zero '미지원' in live UI contentDescription: " + cd, !cd.toString().contains("미지원"));
            }
            Drawable[] cds = tv.getCompoundDrawables();
            if (cds != null) {
                for (int i = 0; i < cds.length; i++) {
                    verifyCustomDrawable(cds[i], res, seenCustomClasses);
                }
            }
        }
        if (v instanceof MapleSliderView) {
            sliderCount[0]++;
            MapleSliderView slider = (MapleSliderView) v;
            Field heatF = MapleSliderView.class.getDeclaredField("heatIcon");
            Field coolF = MapleSliderView.class.getDeclaredField("coolIcon");
            heatF.setAccessible(true);
            coolF.setAccessible(true);
            verifyCustomDrawable((Drawable) heatF.get(slider), res, seenCustomClasses);
            verifyCustomDrawable((Drawable) coolF.get(slider), res, seenCustomClasses);

            // Verify shader cache: repeated draws at same bounds/value allocate 0 new LinearGradients,
            // and onSizeChanged invalidates cleanly.
            slider.measure(
                    View.MeasureSpec.makeMeasureSpec(260, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(36, View.MeasureSpec.EXACTLY));
            slider.layoutSize(260, 36);
            Canvas c = new Canvas();
            int beforeFirst = LinearGradient.allocCount;
            slider.renderTo(c);
            int afterFirst = LinearGradient.allocCount;
            check("MapleSliderView allocates initial shader(s) on first draw", afterFirst > beforeFirst);
            slider.renderTo(c);
            slider.renderTo(c);
            check("MapleSliderView allocates 0 shaders on repeated redraws at same bounds/value",
                    LinearGradient.allocCount == afterFirst);
            slider.layoutSize(320, 36);
            slider.renderTo(c);
            check("MapleSliderView rebuilds cached shader after onSizeChanged",
                    LinearGradient.allocCount > afterFirst);
        }
        if (v.getClass().getName().endsWith("$CenteredIconButton")) {
            centeredCount[0]++;
            // Must never call setPadding inside onMeasure (View.setPadding asserts !inMeasure).
            v.measure(
                    View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(36, View.MeasureSpec.EXACTLY));
            v.layoutSize(200, 36);
            Canvas c = new Canvas();
            v.renderTo(c);
            check("CenteredIconButton draws cleanly with optical centering", c.drawOps > 0 && c.saveCount == 0);
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                walkViews(vg.getChildAt(i), res, seenCustomClasses, viewCount, sliderCount, centeredCount);
            }
        }
    }

    private static TextView findTextContaining(View v, String needle) {
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.toString().contains(needle)) return (TextView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findTextContaining(vg.getChildAt(i), needle);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Button findButtonContaining(View v, String needle) {
        if (v instanceof Button) {
            CharSequence t = ((Button) v).getText();
            if (t != null && t.toString().contains(needle)) return (Button) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                Button found = findButtonContaining(vg.getChildAt(i), needle);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void checkAbout() {
        boolean livi = false, authors = false, combined = false;
        for (String paragraph : About.paragraphs()) {
            livi |= paragraph.contains("Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)");
            authors |= paragraph.contains("shilapi의 xcertplay")
                    && paragraph.contains("shihabal3amri 및 기여자의 DiPlay");
            combined |= paragraph.contains("libDCarPlay.so") && paragraph.contains("설치 USB ZIP")
                    && paragraph.contains("GPL-3.0-only");
        }
        check("정보 화면에 LIVI 고지 표시", livi);
        check("정보 화면에 xcertplay 및 DiPlay 저작자 표시", authors);
        check("정보 화면에 결합 라이브러리 및 설치 ZIP 실효 배포 조건 표시", combined);
    }

    private static Process response(String text) {
        return response(text, 0);
    }

    private static Process response(String text, int code) {
        java.io.InputStream stream = new java.io.ByteArrayInputStream(
                text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return new Process() {
            public java.io.InputStream getInputStream() { return stream; }
            public java.io.OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
            public java.io.InputStream getErrorStream() { return new java.io.ByteArrayInputStream(new byte[0]); }
            public int waitFor() { return code; }
            public int exitValue() { return code; }
            public void destroy() {}
        };
    }

    private static void checkDongle(int width, int height, float density, boolean dev) throws Exception {
        int dialogs = android.app.AlertDialog.shown;
        MainActivity act = new MainActivity();
        // Exercise the dongle modal in isolation after acknowledging the
        // independent, local APK notice. Its lifecycle has its own fixture.
        act.prefs.edit().putString("ack/app", About.VERSION + "/" + About.VERSION_CODE).commit();
        act.testResources.dm.widthPixels = width;
        act.testResources.dm.heightPixels = height;
        act.testResources.dm.density = density;
        act.onCreate(null);
        List<String> requests = new ArrayList<>();
        String[] reply = {"out=권장 사양 미달 · 2×2 이상 필요\nout=RTL8821CU 계열 · wlan0\n"
                + "out=USB 0BDA:C811 · 드라이버 8821cu\nout=\nout=사양 확인 필요 · 무선 정보 부족\n"
                + "out=USB Wi-Fi · wlan1\nout=드라이버 정보 없음\n"};
        int[] code = {0};
        Bridge bridge = new Bridge(action -> {
            requests.add(action);
            if ("ui-state".equals(action)) return response("build=danpung-1.0.4-r0\njob=none\ndev_mode=" + (dev ? 1 : 0));
            if ("diag conn".equals(action)) return response("out=이전 연결 결과");
            if ("diag wifi".equals(action)) return response(reply[0], code[0]);
            throw new AssertionError(action);
        }, 5000);
        Field field = MainActivity.class.getDeclaredField("bridge");
        field.setAccessible(true);
        field.set(act, bridge);
        Method show = MainActivity.class.getDeclaredMethod("show", int.class);
        show.setAccessible(true);
        Field buttons = MainActivity.class.getDeclaredField("diagTabButtons");
        buttons.setAccessible(true);
        Field out = MainActivity.class.getDeclaredField("diagOutput");
        out.setAccessible(true);
        Field scroll = MainActivity.class.getDeclaredField("pageScroll");
        scroll.setAccessible(true);
        act.onResume();
        Handler.deliverReply();
        show.invoke(act, StatusModel.TAB_DIAG);
        Button[] tabs = (Button[])buttons.get(act);
        String[] names = {"차선", "연결", "동글", "공조", "상태", "무결성", "LivePatch"};
        check("진단 항목 일곱 개", tabs.length == names.length);
        for (int i = 0; i < names.length; i++) {
            check("진단 버튼 순서·접근성 " + names[i], names[i].contentEquals(tabs[i].getText())
                    && tabs[i].isEnabled() && tabs[i].getVisibility() == View.VISIBLE);
        }
        check("좁은 폭은 두 줄", (tabs[0].getParent() == tabs[4].getParent()) == (width / density >= 800));
        TextView output = (TextView)out.get(act);
        android.widget.ScrollView page = (android.widget.ScrollView)scroll.get(act);
        check("긴 동글 결과를 잘라내지 않음", output.getLayoutParams().height == -2
                && output.getMaxLines() == Integer.MAX_VALUE && output.getEllipsize() == null);
        tabs[1].performClick();
        Handler.deliverReply();
        Button raw = findButtonContaining(act.rootView, "진단 원문 보기");
        TextView connection = findTextContaining(act.rootView, "이전 연결 결과");
        check("연결 원문은 접힌 상태로 시작", raw != null && connection != null && connection.getVisibility() == View.GONE);
        raw.performClick();
        check("연결 결과 표시", connection.getVisibility() == View.VISIBLE);
        page.scrollTo(0, 36);
        tabs[2].performClick();
        check("새 조회는 이전 결과를 즉시 지움", output.getText().toString().contains("확인 중")
                && findTextContaining(act.rootView, "이전 연결 결과") == null && page.offsetY == 0
                && !tabs[2].isEnabled());
        Handler.deliverReply();
        check("복수 동글의 등급·드라이버·빈 줄 유지", output.getText().toString().trim().equals(
                reply[0].replace("out=", "").trim()) && tabs[2].isEnabled());
        reply[0] = "out=USB Wi-Fi 동글이 감지되지 않았습니다.";
        tabs[2].performClick();
        Handler.deliverReply();
        check("분리 후 재조회", output.getText().toString().trim().equals("USB Wi-Fi 동글이 감지되지 않았습니다."));
        code[0] = 1;
        reply[0] = "out=장치 정보를 읽지 못했습니다.";
        tabs[2].performClick();
        Handler.deliverReply();
        check("오류 안내와 원래 이유 표시", output.getText().toString().contains("동글")
                && output.getText().toString().contains("장치 정보를 읽지 못했습니다."));
        reply[0] = "";
        code[0] = 0;
        tabs[2].performClick();
        Handler.deliverReply();
        check("빈 결과는 응답 없음", output.getText().toString().contains("응답이 없습니다"));
        reply[0] = "out=늦은 응답";
        tabs[2].performClick();
        show.invoke(act, StatusModel.TAB_RECORD);
        Handler.deliverReply();
        show.invoke(act, StatusModel.TAB_DIAG);
        check("이동 중 끝난 조회를 새 장치로 표시하지 않음", !output.getText().toString().contains("늦은 응답")
                && !output.getText().toString().contains("확인 중") && tabs[2].isEnabled());
        reply[0] = "out=AP 사용 불가";
        tabs[2].performClick();
        Handler.deliverReply();
        check("AP 상태 표시", output.getText().toString().contains("AP 사용 불가"));
        check("매번 독립 조회", requests.equals(Arrays.asList("ui-state", "diag conn", "diag wifi",
                "diag wifi", "diag wifi", "diag wifi", "diag wifi", "diag wifi")));
        check("동글 상세 결과만으로 설치 경고를 띄우지 않음", android.app.AlertDialog.shown == dialogs);
        Method statusReply = MainActivity.class.getDeclaredMethod("handle", String.class, int.class, StatusModel.class);
        statusReply.setAccessible(true);
        StatusModel next = StatusModel.parse("aa_climate=on\naa_climate_state=active\naa_pause_next=1\n");
        StatusModel paused = StatusModel.parse("aa_climate=on\naa_dpi=160\naa_climate_state=paused\n");
        check("AA temporary retry", next.aaClimateStateLine().contains("3분") && next.aaClimateStateLine().contains("반복")
                && paused.on("aa_climate") && paused.aaDpi() == 160 && !paused.hasLiveAaClimateSession()
                && paused.aaClimateStateLine().contains("이번 연결만") && paused.ccLayoutLiveLine(true).contains("다음 연결"));
        StatusModel missing = StatusModel.parse("build=danpung-1.0.4-r0\njob=none\nwifi_notice=missing\n");
        statusReply.invoke(act, "ui-state", 0, missing);
        statusReply.invoke(act, "ui-state", 0, missing);
        android.app.AlertDialog notice = android.app.AlertDialog.last;
        check("미인식 안내 한 번과 주소", android.app.AlertDialog.shown == dialogs + 1
                && notice.title.toString().contains("Wi-Fi") && findTextContaining(notice.content, "jmk-wifi") != null
                && findTextContaining(notice.content, "https://github.com/JMK-labs/jmk-gen5w") != null
                && findTextContaining(notice.content, "안전 모드 전환 (순정 부팅)") != null
                && findTextContaining(notice.content, "패치 해제 확인") != null
                && findTextContaining(notice.content, "HMG-API") != null);
        ViewGroup body = (ViewGroup)((ViewGroup)notice.content).getChildAt(0);
        View qr = body.getChildAt(0);
        int side = qr.getLayoutParams().width;
        check("QR dimensions", qr instanceof JmkQr && side >= 123 && side % 41 == 0 && side <= width / 4
                && side == qr.getLayoutParams().height && side + 140 * density <= height);
        qr.layoutSize(side, side);
        Canvas canvas = new Canvas();
        qr.renderTo(canvas);
        check("QR modules", canvas.drawOps > 400 && canvas.drawOps < 750);
        reply[0] = "out=순정 관리 AP · 수신 정책\nout=AA 예외 적용 · CP 기본 허용 (IPv6)\n";
        notice.positive.onClick(null, 0);
        Handler.deliverReply();
        check("안내에서 최신 수신 정책 조회", output.getText().toString().contains("AA 예외 적용 · CP 기본 허용"));
        statusReply.invoke(act, "ui-state", 0, StatusModel.parse("build=danpung-1.0.4-r0\njob=none\n"));
        check("장치 복귀 후 알림 제거", notice.dismissed);
        act.onPause();
        statusReply.invoke(act, "ui-state", 0, missing);
        check("다른 화면 위에 설치 안내를 띄우지 않음", android.app.AlertDialog.shown == dialogs + 1);
        check("복귀 시 수신 정책 결과 초기화", !output.getText().toString().contains("AA 예외 적용"));
        check("복귀 시 연결이 바뀔 수 있으므로 결과 초기화", !output.getText().toString().contains("AP 사용 불가"));
        act.onDestroy();
    }

    private static void expectPoll(long delay) {
        check("job-status 단일 예약 " + delay + "ms", Handler.delayed.size() == 1
                && Handler.delayed.get(0).delay == delay);
    }

    private static void checkPolling() throws Exception {
        MainActivity activity = new MainActivity();
        activity.onCreate(null);
        String[] job = {"running"};
        java.util.List<String> requests = new java.util.ArrayList<>();
        Bridge bridge = new Bridge(action -> {
            requests.add(action);
            if ("ui-state".equals(action)) return response("build=0.9.7-r4\njob=" + job[0]);
            if ("job-status".equals(action)) return response("kind=collect\njob=" + job[0]);
            if ("collect".equals(action)) return response("job=started");
            throw new AssertionError(action);
        }, 5000);
        Field field = MainActivity.class.getDeclaredField("bridge");
        field.setAccessible(true);
        field.set(activity, bridge);
        Method schedule = MainActivity.class.getDeclaredMethod("schedule");
        schedule.setAccessible(true);
        Method call = MainActivity.class.getDeclaredMethod("call", String.class);
        call.setAccessible(true);

        activity.onResume();
        Handler.deliverReply();
        for (long delay : new long[]{150, 300, 500, 1000, 1000}) {
            schedule.invoke(activity);
            expectPoll(delay);
            Handler.delayed.remove(0).task.run();
            Handler.deliverReply();
            check("예약된 작업은 job-status 조회", "job-status".equals(requests.get(requests.size() - 1)));
        }
        expectPoll(1000);
        activity.onPause();
        schedule.invoke(activity);
        check("일시정지 시 예약 해제", Handler.delayed.isEmpty());
        activity.onResume();
        Handler.deliverReply();
        expectPoll(150);

        Handler.delayed.remove(0).task.run();
        Handler.deliverReply();
        expectPoll(300);
        job[0] = "done";
        Handler.delayed.remove(0).task.run();
        Handler.deliverReply(); // job-status
        Handler.deliverReply(); // ui-state
        check("작업 완료 시 폴링 종료", Handler.delayed.isEmpty());

        job[0] = "running";
        call.invoke(activity, "collect");
        Handler.deliverReply();
        Handler.deliverReply();
        expectPoll(150);
        Handler.delayed.remove(0).task.run();
        Handler.deliverReply();
        expectPoll(300);
        // 활성 작업 중 중복 저장 요청은 응답을 만들거나 다음 폴링을 앞당기지 않는다.
        int before = requests.size();
        call.invoke(activity, "collect");
        check("활성 작업 중 중복 저장 차단", requests.size() == before);
        expectPoll(300);
        activity.onDestroy();
        check("화면 종료 시 예약 해제", Handler.delayed.isEmpty());
    }

    private static void checkEnglish(View v) {
        if (v instanceof TextView) {
            String label = String.valueOf(((TextView) v).getText());
            check("EN label " + label, !label.matches("(?s).*[가-힣].*"));
        }
        String desc = String.valueOf(v.getContentDescription());
        check("EN description " + desc, !desc.matches("(?s).*[가-힣].*"));
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)v;
            for (int i = 0; i < group.getChildCount(); i++) checkEnglish(group.getChildAt(i));
        }
    }

    private static void checkLanguage(int width, int height, float density) throws Exception {
        MainActivity a = new MainActivity();
        a.testResources.dm.widthPixels = width;
        a.testResources.dm.heightPixels = height;
        a.testResources.dm.density = density;
        a.testResources.config.locale = java.util.Locale.US;
        a.onCreate(null);
        checkEnglish(a.rootView);
        a.testResources.config.locale = java.util.Locale.KOREA;
        a.onConfigurationChanged(a.testResources.config);
        check("Korean by locale", findTextContaining(a.rootView, "진단") != null);
        Method statusReply = MainActivity.class.getDeclaredMethod("handle", String.class, int.class, StatusModel.class);
        statusReply.setAccessible(true);
        statusReply.invoke(a, "ui-state", 0, StatusModel.parse("build=danpung-1.0.4-r0\njob=none\n"
                + "dev_mode=1\naa_version=6.1\naa_climate=on\naa_dpi=216\ncp_climate=on\ncp_theme=on\n"
                + "cp_stability=on\naa_climate_state=active\ncpcc_detected=255\n"));
        Button ko = findButtonContaining(a.rootView, "KO");
        ko.performClick();
        android.app.AlertDialog picker = android.app.AlertDialog.last;
        check("language picker", Arrays.equals(picker.items, new String[] {"KO", "EN"}));
        picker.select.onClick(null, 1);
        checkEnglish(a.rootView);
        String diag = StatusModel.parse("out=권장 사양 미달 · 2×2 이상 필요\nout=순정 관리 AP · 수신 정책\n"
                + "out=AA 예외 적용 · 요청 감지 · CP 기본 허용 (IPv6)\nout=USB 0BDA:B831 · 드라이버 rtl8851bu\n").text();
        check("adapter details", diag.contains("Below target") && diag.contains("rtl8851bu")
                && diag.contains("Request seen") && !diag.matches("(?s).*[가-힣].*"));
        check("recording result", StatusModel.parse("out=저장 완료. DANPUNG-LOG-1.zip. 이제 USB를 빼도 됩니다.\n")
                .jobText().contains("DANPUNG-LOG-1.zip. You can remove"));
        String[] modes = Scenarios.modes(true), nonEv = Scenarios.modes(false);
        check("English scenarios", modes.length == 9 && nonEv.length == 8
                && "Tests off · Use General settings".equals(modes[0])
                && modes[2].contains("Focus") && modes[2].endsWith("Legacy")
                && modes[3].contains("Station lookup")
                && modes[7].contains("Wireless CP") && modes[7].contains("Home") && modes[8].contains("Wireless CP") && modes[8].contains("Map zoom"));
        for (int row=3; row<modes.length; ++row)
            check("Inactive candidate " + row, modes[row].endsWith("Inactive"));
        int[] expectedModes = {0,1,3,5,6,7,9,10};
        for (int row=0; row<nonEv.length; ++row) {
            int expected = expectedModes[row];
            check("non-EV mode map " + row, Scenarios.modeAt(false,row)==expected
                    && Scenarios.modeName(expected).equals(nonEv[row]) && !nonEv[row].contains("Station lookup")
                    && (nonEv[row].contains("Map zoom") == (expected == 10)) && (row < 3 || !nonEv[row].contains("AA")));
        }
        check("Scenario input", Scenarios.event("cp,243,up,45,near").contains("Press")
                && "EV".equals(Scenarios.station("4556")) && Scenarios.station("xyz").isEmpty());
        check("Station results", Scenarios.result("sent").contains("phone")
                && Scenarios.result("stale").contains("expired") && Scenarios.result("blocked").contains("Park"));
        check("localized all tabs", findTextContaining(a.rootView, "Diagnostics") != null
                && findTextContaining(a.rootView, "Cluster and HUD lanes") != null
                && findTextContaining(a.rootView, "Use vehicle speed for distance") != null
                && findTextContaining(a.rootView, "Waiting for confirmed settings.") != null
                && findTextContaining(a.rootView, "up to a minute while moving") != null
                && findTextContaining(a.rootView, "A 3-second stop within 10 m also counts as arrival") != null);
        a.onConfigurationChanged(a.testResources.config);
        checkEnglish(a.rootView);
        MainActivity b = new MainActivity();
        b.prefs = a.prefs;
        b.onCreate(null);
        checkEnglish(b.rootView);
        findButtonContaining(b.rootView, "JMK QR").performClick();
        checkEnglish(android.app.AlertDialog.last.content);
        findButtonContaining(b.rootView, "EN").performClick();
        android.app.AlertDialog.last.select.onClick(null, 0);
        check("manual KO", findTextContaining(b.rootView, "공통 설정") != null);
        b.onDestroy();
        a.onDestroy();
    }

    public static void main(String[] args) throws Exception {
        checkLanguage(1920, 720, 1.5f);
        checkLanguage(1280, 720, 1.5f);
        checkLanguage(1024, 768, 1f);
        checkLanguage(800, 480, 1.5f);
        checkAbout();
        checkPolling();
        for (boolean dev : new boolean[]{false,true}) {
            checkDongle(1920, 720, 1.5f, dev);
            checkDongle(800, 480, 1f, dev);
            checkDongle(800, 480, 1.5f, dev);
        }
        // 1. Negative control: prove our KitKat harness reproduces the exact 0.9.6-r1 NPE!
        boolean caughtNpe = false;
        try {
            LayerDrawable badLayer = new LayerDrawable(new Drawable[] { new BrokenNoConstantStateDrawable() });
            StateListDrawable sld = new StateListDrawable();
            sld.addState(new int[0], badLayer);
        } catch (NullPointerException expected) {
            caughtNpe = true;
        }
        check("KitKat negative control throws NullPointerException on missing ConstantState in LayerDrawable", caughtNpe);

        // 2. Direct defense-in-depth LayerDrawable+StateListDrawable survival test on ALL 6 custom Drawable classes
        Resources res = new Resources();
        Drawable[] allSix = {
            DanpungIcons.icon(DanpungIcons.ICON_CLOSE, 18, DanpungColors.TEXT_SOFT),
            DanpungIcons.navIcon(0, 1.5f, false, true),
            DanpungIcons.dot(10, DanpungColors.EMERALD, true),
            DanpungIcons.cardSurface(1.5f, DanpungColors.CARD, DanpungColors.RULE, 8f, true),
            DanpungIcons.iconSurface(1.5f, DanpungColors.HEADER, DanpungColors.RULE, 8f, true,
                    DanpungIcons.ICON_CLOSE, 18, DanpungColors.TEXT_SOFT),
            new SwitchDrawable(40, 22, 2)
        };
        Set<String> directClasses = new HashSet<String>();
        for (int i = 0; i < allSix.length; i++) {
            verifyCustomDrawable(allSix[i], res, directClasses);
            LayerDrawable wrapped = new LayerDrawable(new Drawable[] { allSix[i] });
            StateListDrawable sld = new StateListDrawable();
            sld.addState(new int[0], wrapped);
            sld.mutate();
        }
        check("Direct LayerDrawable defense-in-depth covers all 6 distinct custom Drawable classes",
                directClasses.size() == 6);

        // 3. Full MainActivity instantiation & walk across 1920x720, 1280x720 and 800x480
        int[][] viewports = {
            {1920, 720, 150}, // 1920x720 @ 240dpi (density 1.5)
            {1280, 720, 150}, // 1280x720 @ 240dpi
            {800, 480, 100},  // 800x480  @ 160dpi (density 1.0)
        };
        String uiStatePayload =
                "job=none\n"
                + "build=danpung-0.9.7-r4\n"
                + "dev_mode=1\n"
                + "pattern_tools=1\n"
                + "recording=1\n"
                + "unsaved=1\n"
                + "free_mib=256\n"
                + "ar_speed=on\n"
                + "ar_dist_m=350\n"
                + "ar_low_kmh=30\n"
                + "ar_low_m=300\n"
                + "ar_high_kmh=80\n"
                + "ar_high_m=1000\n"
                + "aa_version=6.1\n"
                + "aa_climate=on\n"
                + "aa_dpi=180\n"
                + "aa_buffer=normal\n"
                + "aa_seat_c=18\n"
                + "cc_layout=6\n"
                + "cp_climate=on\n"
                + "cp_climate_state=active\n"
                + "cp_theme_state=ready\n"
                + "cp_appearance=dark\n"
                + "cp_appearance_live=v1;2;0;1;2;3\n"
                + "cp_scale=100\n"
                + "cp_dock=left\n"
                + "cp_fps=60\n"
                + "cp_nav_db=6\n"
                + "cpcc_layout=v1:131071\n"
                + "cpcc_detected=16\n"
                + "cpcc_caps=4194303\n"
                + "lp_wrapper=1\n"
                + "lp_mounted_ok=5\n"
                + "lp_mounted_total=5\n"
                + "lp_farmed_ok=7\n"
                + "lp_farmed_total=7\n"
                + "lp_unmounted=0\n";

        Method handleMethod = MainActivity.class.getDeclaredMethod("handle", String.class, int.class, StatusModel.class);
        handleMethod.setAccessible(true);
        Method showMethod = MainActivity.class.getDeclaredMethod("show", int.class);
        showMethod.setAccessible(true);

        for (int v = 0; v < viewports.length; v++) {
            int w = viewports[v][0], h = viewports[v][1];
            float d = viewports[v][2] / 100f;
            LayerDrawable.totalCreated = 0;

            MainActivity act = new MainActivity();
            act.testResources.dm.widthPixels = w;
            act.testResources.dm.heightPixels = h;
            act.testResources.dm.density = d;
            act.onCreate(null);
            handleMethod.invoke(act, "ui-state", 0, StatusModel.parse(uiStatePayload));

            // 구형 셸의 상태에는 D 모듈 키가 없고 보호 해제 속성도 선택 사항이다.
            showMethod.invoke(act, StatusModel.TAB_DIAG);
            Field dGroup = MainActivity.class.getDeclaredField("dModuleGroup");
            dGroup.setAccessible(true);
            check("이전 셸에서는 D 진단 카드를 숨김", ((View)dGroup.get(act)).getVisibility() == View.GONE);
            StatusModel dState = StatusModel.parse(uiStatePayload + "d_off=DCore,DAA\nd_fused=none\ndoff_cleared=1\n");
            handleMethod.invoke(act, "ui-state", 0, dState);
            check("W1b 모듈 및 해제 상태 표시", ((View)dGroup.get(act)).getVisibility() == View.VISIBLE
                    && findTextContaining(act.rootView, "꺼진 모듈  DCore, DAA\n충돌로 차단된 모듈  없음\n이전 D 모듈 차단을 해제했습니다.") != null);
            StatusModel partialDState = StatusModel.parse("d_fused=DHealth\n");
            check("선택 키가 하나뿐이면 제공된 상태만 표시",
                    "충돌로 차단된 모듈  DHealth".equals(partialDState.dModuleSummary("")));
            String[][] states = {{"ready", "준비됨"}, {"absent", "대기(재부팅 필요)"},
                    {"off", "꺼짐"}, {"fused", "자동 차단"}};
            for (String[] state : states) {
                handleMethod.invoke(act, "ui-state", 0, StatusModel.parse(uiStatePayload
                        + "d_state=DLanes:" + state[0] + "\nd_off=none\nd_fused=none\n"));
                check("W2 차선 모듈 상태 " + state[0], ((View)dGroup.get(act)).getVisibility() == View.VISIBLE
                        && findTextContaining(act.rootView, "DLanes  " + state[1] + "\n꺼진 모듈") != null);
            }
            check("여러 모듈과 잘못된 토큰이 섞인 상태",
                    "DLanes  준비됨\nDClimate  꺼짐".equals(StatusModel.parse(
                            "d_state=broken,DLanes:ready,:fused,DNew:unknown,DClimate:off").dModuleSummary("")));
            handleMethod.invoke(act, "ui-state", 0, StatusModel.parse(uiStatePayload));
            check("구형 상태로 돌아오면 W1b 카드 제거", ((View)dGroup.get(act)).getVisibility() == View.GONE);

            // Walk all 8 tabs
            for (int tab = 0; tab < 8; tab++) {
                showMethod.invoke(act, tab);
            }

            // CP is a wide-only editor. AA remains usable on all three panels.
            Button cpToggle = findButtonContaining(act.rootView, "CarPlay 공조 요소 편집");
            check("CarPlay editor availability (" + w + "x" + h + ")", (cpToggle != null) == (w == 1920));
            if (cpToggle != null) cpToggle.performClick();
            Button aaToggle = findButtonContaining(act.rootView, "공조 레일 배치 · 미리보기 편집");
            check("AA editor toggle button exists (" + w + "x" + h + ")", aaToggle != null);
            aaToggle.performClick();

            if (w == 1920) {
                // Verify 2-state climate labels rendered in expanded CarPlay editor
                check("CarPlay editor renders '기본' (" + w + "x" + h + ")",
                        findButtonContaining(act.rootView, "기본") != null);
                check("CarPlay editor renders '탐지됨' (" + w + "x" + h + ")",
                        findButtonContaining(act.rootView, "탐지됨") != null);
                check("CarPlay editor renders '미탐지' (" + w + "x" + h + ")",
                        findButtonContaining(act.rootView, "미탐지") != null);
            } else {
                check("Stock-only CarPlay note (" + w + "x" + h + ")",
                        findTextContaining(act.rootView, "1920×720 와이드 전체 화면") != null);
            }

            // AA POWER is state only. Keep a fixed guidance note. A legacy
            // POWER token never produces the overflow warning by itself.
            Method useDraftMethod = MainActivity.class.getDeclaredMethod("useClimateDraft", ClimateLayoutSpec.class);
            useDraftMethod.setAccessible(true);
            boolean noPowerField = false;
            try { MainActivity.class.getDeclaredField("ccPowerFirst"); } catch (NoSuchFieldException e) { noPowerField = true; }
            check("ccPowerFirst is gone (" + w + "x" + h + ")",
                    noPowerField && findButtonContaining(act.rootView, "전원을 첫 칸") == null);
            check("POWER guidance note is shown (" + w + "x" + h + ")",
                    findTextContaining(act.rootView, "풍량을 0단으로 내리면 공조가 꺼집니다") != null
                    && findTextContaining(act.rootView, "풍량+AUTO") == null);
            Field ccLeftWarnF = MainActivity.class.getDeclaredField("ccLeftWarnLine");
            ccLeftWarnF.setAccessible(true);
            Field previewDpiF = MainActivity.class.getDeclaredField("ccPreviewDpiOverride");
            previewDpiF.setAccessible(true);
            TextView leftWarnView = (TextView) ccLeftWarnF.get(act);
            previewDpiF.setInt(act, 216);
            useDraftMethod.invoke(act, ClimateLayoutSpec.parseStrict(
                    "v2:compact:SMART_SEAT_DRV,STEER_HEAT,FAN_SPEED,RECIRC,FRONT_DEF:SMART_SEAT_PASS,FAN_DIR,DUAL,HEAT_RL,POWER"));
            check("s000039 5+5 @ 216 DPI keeps ccLeftWarnLine GONE (" + w + "x" + h + ")",
                    leftWarnView.getVisibility() == View.GONE);
            useDraftMethod.invoke(act, ClimateLayoutSpec.parseStrict("v2:stepper:TEMP_DRV:TEMP_PASS,AC,DUAL,POWER"));
            check("a trailing POWER alone never raises the overflow warning (" + w + "x" + h + ")",
                    leftWarnView.getVisibility() == View.GONE);
            previewDpiF.setInt(act, 0);
            useDraftMethod.invoke(act, ClimateLayoutSpec.preset(6));
            check("Preset 6 @ 180 DPI warns about the left rail without naming POWER (" + w + "x" + h + ")",
                    leftWarnView.getVisibility() == View.VISIBLE
                    && !leftWarnView.getText().toString().contains("전원"));

            Field previewF = MainActivity.class.getDeclaredField("ccPreview");
            previewF.setAccessible(true);
            ClimatePreviewView preview = (ClimatePreviewView) previewF.get(act);
            preview.layoutSize(760, 340);
            Canvas compactCanvas = new Canvas();
            preview.renderTo(compactCanvas);
            check("compact fan preview includes AUTO without a separate widget (" + w + "x" + h + ")",
                    compactCanvas.labels.containsAll(Arrays.asList("+", "−", "풍 4", "스마트"))
                    && compactCanvas.labels.contains("AUTO") && !compactCanvas.labels.contains("전원"));
            ClimateLayoutSpec stepper = ClimateLayoutSpec.preset(6);
            stepper.setCompactFan(false);
            useDraftMethod.invoke(act, stepper);
            Canvas stepperCanvas = new Canvas();
            preview.renderTo(stepperCanvas);
            check("stepper fan has no AUTO label",
                    stepperCanvas.labels.contains("풍 4") && !stepperCanvas.labels.contains("AUTO"));
            useDraftMethod.invoke(act, ClimateLayoutSpec.preset(6));

            Field draftF = MainActivity.class.getDeclaredField("draftLayout");
            draftF.setAccessible(true);
            Field editorPanelF = MainActivity.class.getDeclaredField("ccEditorPanel");
            editorPanelF.setAccessible(true);
            View editorPanel = (View) editorPanelF.get(act);
            String emptyState = uiStatePayload.replace("cc_layout=6", "cc_layout=v2:stepper:AUTO:-")
                    + "cc_preset_1=v2:compact:AUTO:POWER\n";
            handleMethod.invoke(act, "ui-state", 0, StatusModel.parse(emptyState));
            check("active migrated empty layout is not replaced by preset 1 (" + w + "x" + h + ")",
                    "v3:stepper:-:-".equals(((ClimateLayoutSpec) draftF.get(act)).toWireSpec())
                    && findTextContaining(editorPanel, "공조 항목 없음 · 보관함에서 항목을 추가하세요") != null);
            Button emptySlot = findButtonContaining(editorPanel, "내 프리셋 1");
            check("empty saved slot remains selectable (" + w + "x" + h + ")",
                    emptySlot != null && emptySlot.isEnabled()
                    && emptySlot.getText().toString().contains("공조 항목 없음"));
            emptySlot.performClick();
            check("loading the slot removes both legacy status tokens (" + w + "x" + h + ")",
                    "v3:compact:-:-".equals(((ClimateLayoutSpec) draftF.get(act)).toWireSpec()));
            Field stepperFanF = MainActivity.class.getDeclaredField("ccFanStepperBtn");
            Field compactFanF = MainActivity.class.getDeclaredField("ccFanCompactBtn");
            stepperFanF.setAccessible(true);
            compactFanF.setAccessible(true);
            Button stepperFan = (Button) stepperFanF.get(act);
            Button compactFan = (Button) compactFanF.get(act);
            check("both fan mode buttons remain available (" + w + "x" + h + ")",
                    "풍량 스텝퍼".contentEquals(stepperFan.getText()) && stepperFan.isEnabled()
                    && "풍량 컴팩트".contentEquals(compactFan.getText()) && compactFan.isEnabled());
            stepperFan.performClick();
            check("stepper choice preserves the explicit empty layout",
                    "v3:stepper:-:-".equals(((ClimateLayoutSpec) draftF.get(act)).toWireSpec()));
            compactFan.performClick();
            check("compact choice preserves the explicit empty layout",
                    "v3:compact:-:-".equals(((ClimateLayoutSpec) draftF.get(act)).toWireSpec()));
            Field poolF = MainActivity.class.getDeclaredField("ccPoolList");
            poolF.setAccessible(true);
            ViewGroup pool = (ViewGroup) poolF.get(act);
            check("pool excludes separate AUTO and POWER widgets",
                    findTextContaining(pool, "공조 전원") == null && findTextContaining(pool, "자동 공조") == null);
            Button addLeft = findButtonContaining(pool, "+좌");
            check("migrated empty layout has an enabled add control (" + w + "x" + h + ")",
                    addLeft != null && addLeft.isEnabled());
            addLeft.performClick();
            check("adding one visible item returns to a savable v2 layout",
                    "v2:compact:TEMP_DRV:-".equals(((ClimateLayoutSpec) draftF.get(act)).toWireSpec()));

            check("CarPlay status is a signal, not an assertion about phone colours (" + w + "x" + h + ")",
                    findTextContaining(act.rootView, "CarPlay 최근 신호 야간 · 차량 입력 주간") != null
                    && findButtonContaining(act.rootView, "다크 고정") == null
                    && findTextContaining(act.rootView, "S2 지도에 적용됩니다") == null);

            // CarPlay settings (cp_scale, cp_dock, cp_fps, cp_nav_db): UI buttons, status lines, reflection.
            check("CarPlay setting buttons exist (" + w + "x" + h + ")",
                    findButtonContaining(act.rootView, "작게 85%") != null
                    && findButtonContaining(act.rootView, "약간 작게 92%") != null
                    && findButtonContaining(act.rootView, "표준 100%") != null
                    && findButtonContaining(act.rootView, "약간 크게 108%") != null
                    && findButtonContaining(act.rootView, "크게 115%") != null
                    && findButtonContaining(act.rootView, "자동") != null
                    && findButtonContaining(act.rootView, "하단 독") != null
                    && findButtonContaining(act.rootView, "좌측 독") != null
                    && findButtonContaining(act.rootView, "60 FPS") != null
                    && findButtonContaining(act.rootView, "30 FPS") != null
                    && findButtonContaining(act.rootView, "0 dB") != null
                    && findButtonContaining(act.rootView, "-3 dB") != null
                    && findButtonContaining(act.rootView, "-6 dB") != null
                    && findButtonContaining(act.rootView, "-9 dB") != null
                    && findButtonContaining(act.rootView, "-12 dB") != null
                    && findButtonContaining(act.rootView, "실시간 차량 상태") == null);
            check("CarPlay setting status lines & guidance exist (" + w + "x" + h + ")",
                    findTextContaining(act.rootView, "화면 UI 배율: 표준 100% (기본)") != null
                    && findTextContaining(act.rootView, "좌측 독 (세로 지도 확장 · 하단 온도 바 미표시)") != null
                    && findTextContaining(act.rootView, "하단 온도 바 미표시") != null
                    && findTextContaining(act.rootView, "S2는 좌측 독으로 고정됩니다") != null
                    && findTextContaining(act.rootView, "최대 프레임레이트: 60 FPS") != null
                    && findTextContaining(act.rootView, "안내음 상한 -6 dB") != null
                    && findTextContaining(act.rootView, "마지막 안내 음량은 이 차량에 저장되며 재연결·재시동 후에도 상한 안에서 유지됩니다") != null
                    && findTextContaining(act.rootView, "차량 상태 연동: 켜짐") == null);

            Field choiceButtonsF = MainActivity.class.getDeclaredField("choiceButtons");
            choiceButtonsF.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<Button, String[]> choiceMap = (Map<Button, String[]>) choiceButtonsF.get(act);
            Map<String, List<String>> choicesByKey = new LinkedHashMap<String, List<String>>();
            for (Map.Entry<Button, String[]> entry : choiceMap.entrySet()) {
                String[] kv = entry.getValue();
                List<String> vals = choicesByKey.get(kv[0]);
                if (vals == null) {
                    vals = new ArrayList<String>();
                    choicesByKey.put(kv[0], vals);
                }
                vals.add(kv[1]);
            }
            check("choiceButtons registers cp_scale values (" + w + "x" + h + ")",
                    Arrays.asList("85", "92", "100", "108", "115").equals(choicesByKey.get("cp_scale")));
            check("choiceButtons registers cp_dock values (" + w + "x" + h + ")",
                    Arrays.asList("auto", "bottom", "left").equals(choicesByKey.get("cp_dock")));
            check("choiceButtons registers cp_fps values (" + w + "x" + h + ")",
                    Arrays.asList("60", "30").equals(choicesByKey.get("cp_fps")));
            check("choiceButtons registers cp_nav_db values (" + w + "x" + h + ")",
                    Arrays.asList("0", "3", "6", "9", "12").equals(choicesByKey.get("cp_nav_db")));

            Field toggleKeysF = MainActivity.class.getDeclaredField("toggleKeys");
            toggleKeysF.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<String> tKeys = (List<String>) toggleKeysF.get(act);
            for (String name : Arrays.asList("cp_vehicle", "cp_climate_theme", "cp_climate", "cp_theme",
                "cp_keepbt", "cp_stability", "aa_version", "aa_climate"))
            check("no internal setting " + name + " (" + w + "x" + h + ")",
                    !tKeys.contains(name) && !choicesByKey.containsKey(name));

        Set<String> seenCustom = new HashSet<String>();
            int[] viewCount = {0};
            int[] sliderCount = {0};
            int[] centeredCount = {0};
            walkViews(act.rootView, act.getResources(), seenCustom, viewCount, sliderCount, centeredCount);

            check("Zero LayerDrawables created during MainActivity lifecycle (" + w + "x" + h + ")",
                    LayerDrawable.totalCreated == 0);
            check("All 6 custom Drawable classes walked in live MainActivity (" + w + "x" + h + "): " + seenCustom,
                    seenCustom.size() == 6);
            check("Walked live MapleSliderView instances (" + w + "x" + h + ")", sliderCount[0] >= 2);
            check("Walked live CenteredIconButton instances (" + w + "x" + h + ")", centeredCount[0] >= 6);
            check("Walked substantial view tree (" + w + "x" + h + ")", viewCount[0] > 100);
        }

        System.out.println("KitKatDrawableHarnessTest passed=" + checks);
    }
}
'''


class ManagerKitKatDrawablesTest(unittest.TestCase):
    def test_build_rejects_stale_version_before_signing(self) -> None:
        build = runpy.run_path(str(MANAGER_APP.parent / "build.py"))
        check = build["check_version"]
        release = build["RELEASE"]
        check(MANAGER_APP, release)
        with tempfile.TemporaryDirectory() as directory:
            app = Path(directory)
            (app / "res/values").mkdir(parents=True)
            for name in ("AndroidManifest.xml", "res/values/strings.xml"):
                (app / name).write_bytes((MANAGER_APP / name).read_bytes())
            for name in ("AndroidManifest.xml", "res/values/strings.xml"):
                for key in ("versionCode", "versionName"):
                    with self.subTest(name=name, key=key):
                        current = str(release[key])
                        old = "0" if key == "versionCode" else "old"
                        delimiter = '"' if name == "AndroidManifest.xml" else ">"
                        original = (MANAGER_APP / name).read_bytes()
                        target = (delimiter + current).encode("utf-8")
                        self.assertEqual(original.count(target), 1)
                        (app / name).write_bytes(original.replace(target, (delimiter + old).encode("utf-8")))
                        with self.assertRaisesRegex(ValueError, key):
                            check(app, release)
                        (app / name).write_bytes(original)

    def test_mode_switches_and_active_job_controls(self) -> None:
        subprocess.run([sys.executable, "-B", str(MANAGER_APP.parent / "test_ui.py")], check=True)

    def test_source_contracts_and_zero_layer_drawable(self) -> None:
        java_files = sorted(MANAGER_SRC.glob("*.java"))
        self.assertGreaterEqual(len(java_files), 15)
        res_id_re = re.compile(r"\b0x7f[0-9a-fA-F]{6}\b")
        for path in java_files:
            raw = path.read_bytes()
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"BOM in {path.name}")
            self.assertNotIn(b"\r", raw, f"CRLF in {path.name}")
            text = raw.decode("utf-8")
            self.assertNotIn("LayerDrawable", text, f"Forbidden LayerDrawable in {path.name}")
            self.assertNotIn("미지원", text, f"Forbidden '미지원' in {path.name}")
            self.assertIsNone(res_id_re.search(text), f"Forbidden 0x7f...... constant in {path.name}")

        for pure in ("StatusModel.java", "CpClimateLayout.java", "DanpungColors.java",
                     "ClimateLayoutSpec.java", "Scenarios.java"):
            self.assertNotIn("import android.", (MANAGER_SRC / pure).read_text(encoding="utf-8"),
                             f"{pure} must have zero android.* imports")

        main_txt = (MANAGER_SRC / "MainActivity.java").read_text(encoding="utf-8")
        centered_block = main_txt.split("class CenteredIconButton extends Button {", 1)[1].split(
            "private Button centeredIconButton(", 1)[0]
        self.assertIn("private boolean initialized;", centered_block)
        self.assertNotIn("onMeasure(", centered_block)

    def test_kitkat_drawable_contract_and_main_activity_walk(self) -> None:
        with tempfile.TemporaryDirectory(prefix="danpung-kitkat-drawables-") as td:
            tmp = Path(td)
            src_dir = tmp / "src"
            classes = tmp / "classes"
            inputs: list[Path] = []
            for rel, content in KITKAT_STUBS.items():
                p = src_dir / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(content, encoding="utf-8", newline="\n")
                inputs.append(p)
            driver = src_dir / "kr" / "danpung" / "manager" / "KitKatDrawableHarnessTest.java"
            driver.parent.mkdir(parents=True, exist_ok=True)
            driver.write_text(KITKAT_DRIVER, encoding="utf-8", newline="\n")
            inputs.append(driver)
            inputs.extend(sorted(MANAGER_SRC.glob("*.java")))

            compile_java(inputs, classes)
            res = subprocess.run(
                [
                    jdk("java"),
                    "-Dfile.encoding=UTF-8",
                    "-Dstdout.encoding=UTF-8",
                    "-Dstderr.encoding=UTF-8",
                    "-cp",
                    str(classes),
                    "kr.danpung.manager.KitKatDrawableHarnessTest",
                ],
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
            )
            self.assertEqual(res.returncode, 0, f"stdout:\n{res.stdout}\nstderr:\n{res.stderr}")
            self.assertIn("KitKatDrawableHarnessTest passed=", res.stdout)

    def test_compile_against_api18_android_jar_if_present(self) -> None:
        candidates = []
        env_jar = os.environ.get("DANPUNG_ANDROID_JAR")
        if env_jar:
            candidates.append(Path(env_jar))
        android_home = os.environ.get("ANDROID_HOME")
        if android_home:
            candidates.append(Path(android_home) / "platforms" / "android-18" / "android.jar")
        candidates.append(Path.home() / ".cache" / "danpung" / "android" / "android.jar")
        jar = next((p for p in candidates if p.is_file()), None)
        if jar is None:
            return
        with tempfile.TemporaryDirectory(prefix="danpung-api18-compile-") as td:
            classes = Path(td) / "classes"
            compile_java(sorted(MANAGER_SRC.glob("*.java")), classes, [jar])
            self.assertTrue((classes / "kr" / "danpung" / "manager" / "MainActivity.class").is_file())
            self.assertTrue((classes / "kr" / "danpung" / "manager" / "DanpungIcons$IconSurfaceDrawable$State.class").is_file())
            self.assertTrue((classes / "kr" / "danpung" / "manager" / "SwitchDrawable$State.class").is_file())


if __name__ == "__main__":
    unittest.main()
