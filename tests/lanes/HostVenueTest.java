// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.content.res.Resources;
import android.os.SystemProperties;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.ViewGroup;

/** The 8-inch receiver has three sizes: visible view, codec buffer, and the registered touch space. */
public final class HostVenueTest {
    private static int count;
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("compact " + name);
        count++;
    }
    private static SurfaceView view(int w) {
        Resources r = new Resources();
        r.getDisplayMetrics().widthPixels = 1280;
        r.getDisplayMetrics().heightPixels = 720;
        r.getDisplayMetrics().densityDpi = 240;
        SurfaceView v = new SurfaceView();
        v.setResourcesForTest(r);
        v.setLayoutParams(new ViewGroup.LayoutParams(1200, -1));
        v.setSizeForTest(w, 720);
        return v;
    }
    private static Object begin(String target, String onebin, int climate, int guard, int dpi) {
        SystemProperties.P.clear();
        SystemProperties.S.clear();
        SystemProperties.set("ro.mobis.targetdir", target);
        SystemProperties.set("ro.mobis.onebindir", onebin);
        SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, climate);
        SystemProperties.P.put(DanpungAaSide.KEY_GUARD, guard);
        SystemProperties.P.put(DanpungAaSide.KEY_DPI, dpi);
        DanpungAaSide.begin();
        Object rx = new Object();
        DanpungAaSide.bindReceiver(rx);
        int w = DanpungAaSide.width(800, 465, 160, 129, 30, 3);
        int h = DanpungAaSide.height(800, 465, 160, 129, 30, 3);
        int d = DanpungAaSide.density(800, 465, 160, 129, 30, 3);
        DanpungAaSide.realDensity(800, 465, 160, 129, 30, 3);
        DanpungAaSide.consumeCompactFallbackReal();
        boolean hero = climate == 1 && guard == 0;
        check(w == (hero ? 1920 : 800) && h == (hero ? 1080 : 465), "advertisement");
        check(!hero || d == Math.round(dpi * 1080f / 768f), "density " + d);
        check(DanpungAaSide.compactTouchWidth(800, false) == w
                && DanpungAaSide.compactTouchHeight(465, false) == h, "digitizer");
        return rx;
    }
    private static void full() { DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 0, false); }
    private static void touch(float x, float y) {
        MotionEvent.PointerProperties[] id = {new MotionEvent.PointerProperties()};
        MotionEvent.PointerCoords[] at = {new MotionEvent.PointerCoords()};
        at[0].x = x;
        at[0].y = y;
        MotionEvent out = DanpungAaSide.scaleCompactMotion(MotionEvent.obtain(1, 2, 0, 1, id, at,
                0, 0, 1f, 1f, 4, 0, 4098, 0), 1280, 720, false, false);
        check(out != null, "mapped");
        out.getPointerCoords(0, at[0]);
        check(at[0].x == x * 1.5f && at[0].y == y * 1.5f, "visible view as denominator");
    }

    private static boolean maps() {
        MotionEvent.PointerProperties[] id = {new MotionEvent.PointerProperties()};
        MotionEvent.PointerCoords[] at = {new MotionEvent.PointerCoords()};
        at[0].x = 1200; at[0].y = 705;
        return DanpungAaSide.scaleCompactMotion(MotionEvent.obtain(1, 2, 0, 1, id, at,
                0, 0, 1f, 1f, 4, 0, 4098, 0), 1280, 720, false, false) != null;
    }

    private static void replacedAndRetired() {
        SurfaceView first = view(1280);
        DanpungAaSide.fixCompactSurfaceLayout(first, false);
        Object owner = begin("qx23_kr", "", 1, 0, 240);
        full();
        first.drainPostedForTest();
        check(maps(), "initial mapping");
        first.setSizeForTest(0, 0);
        check(maps(), "same measured surface can briefly lose layout");
        SurfaceView second = view(0);
        second.setSizeForTest(0, 0);
        DanpungAaSide.fixCompactSurfaceLayout(second, false);
        boolean premature = maps();
        second.setSizeForTest(1280, 720);
        second.drainPostedForTest();
        check(maps() && second.fixedWidth == 1920, "measured replacement");
        DanpungAaSide.releaseReceiver(owner);
        second.drainPostedForTest();
        check(second.fixedWidth == 0, "closed restore");
        full();
        second.drainPostedForTest();
        boolean after = maps();
        System.out.println("QX23 replacedBeforeMeasure=" + premature + " fixedAfterClose=" + second.fixedWidth
                + " touchAfterClose=" + after);
        check(!premature, "old dimensions borrowed by unmeasured replacement");
        check(second.fixedWidth == 0 && !after, "late video cannot revive stale buffer or touch");
        begin("qx23_kr", "", 1, 0, 240);
        full();
        second.drainPostedForTest();
        check(second.fixedWidth == 1920 && maps(), "fresh session rearmed");
    }
    private static void lateMeasurements() {
        final SurfaceView panel = view(1280);
        DanpungAaSide.fixCompactSurfaceLayout(panel,false);
        Object rx = begin("qx23_kr","",1,0,240);
        full();
        check(maps(), "maps before layout change");
        MotionEvent.readingForTest = new Runnable() {
            public void run() { panel.setSizeForTest(1200,720); }
        };
        boolean during = maps();
        panel.setSizeForTest(0,0);
        boolean measured = HostCpStandardTest.splitTouch(600,360,960,540);
        DanpungAaSide.releaseReceiver(rx);
        DanpungAaSide.compactTouchWidth(800,false);
        DanpungAaSide.compactTouchHeight(465,false);
        boolean retired = DanpungAaSide.isCompactActive() || DanpungAaSide.needsTouchMapping();
        System.out.println("QX23 cross-layout mapped="+during+" newest="+measured+" retired="+retired);
        check(!during && measured && !retired, "one live view measurement per gesture");
    }

    private static void simultaneousRebind() {
        final SurfaceView panel = view(1280);
        DanpungAaSide.fixCompactSurfaceLayout(panel,false);
        Object rx = begin("qx23_kr","",1,0,240);
        full();
        check(maps(),"live frame");
        MotionEvent.readingForTest = new Runnable() {
            public void run() {
                panel.setSizeForTest(1200,720);
                panel.setSizeForTest(1280,720);
            }
        };
        boolean crossing = maps();
        check(maps(),"fresh event after re-layout");
        panel.setSizeForTest(0,0);
        DanpungAaSide.releaseReceiver(rx);
        rx = begin("qx23_kr","",1,0,240);
        full();
        boolean unmeasured = maps();
        panel.setSizeForTest(1280,720);
        check(maps(),"same view after new measurement");
        DanpungAaSide.releaseReceiver(rx);
        System.out.println("QX23 outAndBack="+crossing+" previousLink="+unmeasured);
        check(!crossing && !unmeasured,"one gesture cannot borrow another layout or receiver");
    }

    private static void declaredDensity() {
        for (int dev : new int[]{0, 1}) {
            for (int opt : new int[]{0, 1, 2}) {
                SystemProperties.P.clear(); SystemProperties.S.clear();
                SystemProperties.P.put(DanpungAaSide.KEY_CLIMATE, 1);
                SystemProperties.P.put(DanpungAaSide.KEY_DPI, 240);
                SystemProperties.set("sys.danpung.diag", "" + dev);
                SystemProperties.set("sys.danpung.aa240", "" + opt);
                DanpungAaSide.begin();
                DanpungAaSide.bindReceiver(new Object());
                int w = DanpungAaSide.width(800, 465, 160, 129, 30, 3);
                int h = DanpungAaSide.height(800, 465, 160, 129, 30, 3);
                int d = DanpungAaSide.density(800, 465, 160, 129, 30, 3);
                int real = DanpungAaSide.realDensity(800, 465, 160, 129, 30, 3);
                System.out.println("QX23 dev=" + dev + " lab=" + opt + " video=" + w + "x" + h + " dpi=" + d);
                check(w==1920 && h==1080 && real==276, "unchanged 16:9 surface and real density");
                check(d==(dev==1 && opt==1 ? 240 : 338), "literal 240 requires both flags");
                check(DanpungAaSide.consumeCompactFallbackReal()==129, "stock fallback preserved");
                check(DanpungAaSide.compactTouchWidth(800, false)==1920 &&
                        DanpungAaSide.compactTouchHeight(465,false)==1080, "touch unchanged");
            }
        }
    }

    public static void main(String[] args) {
        declaredDensity();
        replacedAndRetired();
        lateMeasurements();
        simultaneousRebind();
        String qx = "qx23_kr";
        for (int dpi : new int[]{160, 180, 200, 216, 240}) {
            SurfaceView v = view(1280);
            DanpungAaSide.fixCompactSurfaceLayout(v, false);
            Object rx = begin("/system/onebin/qx23_kr/", qx, 1, 0, dpi);
            v.drainPostedForTest();
            check(v.requests == 0, "wait for selected codec");
            full();
            check(v.requests == 0, "wait for UI thread");
            v.drainPostedForTest();
            check(v.fixedWidth == 1920 && v.fixedHeight == 1080 && v.getWidth() == 1280
                    && v.getHeight() == 720, "native video buffer, physical panel unchanged");
            full();
            v.setSizeForTest(1280, 720);
            v.drainPostedForTest();
            check(v.requests == 1, "no resize loop");
            touch(0, 0);
            touch(640, 360);
            touch(1279, 719);
            DanpungAaSide.onCompactVideoConfig(800, 480, 0, 15, false);
            v.drainPostedForTest();
            check(v.resets == 1 && v.fixedWidth == 0, "stock video uses layout");
            full();
            v.drainPostedForTest();
            DanpungAaSide.releaseReceiver(new Object());
            v.drainPostedForTest();
            check(v.fixedWidth == 1920, "foreign close");
            DanpungAaSide.releaseReceiver(rx);
            v.drainPostedForTest();
            check(v.resets == 2 && v.fixedWidth == 0, "close");
        }
        for (String other : new String[]{"ax1_kr", "nx4_kr", "", "qx23_kr_fake", "/tmp/qx23_kr"}) {
            SurfaceView v = view(1280);
            DanpungAaSide.fixCompactSurfaceLayout(v, false);
            begin(other, "", 1, 0, 240);
            full();
            v.drainPostedForTest();
            check(v.requests == 0, "other model " + other);
        }
        SurfaceView v = view(1280);
        DanpungAaSide.fixCompactSurfaceLayout(v, false);
        begin(qx, "ax1_kr", 1, 0, 240);
        full();
        v.drainPostedForTest();
        check(v.requests == 0, "conflicting properties");
        for (int climate : new int[]{0, 1}) {
            begin(qx, "", climate, climate, 240);
            full();
            v.drainPostedForTest();
            check(v.requests == 0, "off or guarded");
        }
        begin("", qx, 1, 0, 240);
        full();
        DanpungAaSide.begin();
        v.drainPostedForTest();
        check(v.requests == 0, "stale selection after reconnect");
        begin(qx, "", 1, 0, 240);
        DanpungAaSide.onCompactVideoConfig(1920, 1080, 0, 358, false);
        v.drainPostedForTest();
        check(v.requests == 0, "margins");
        full();
        SurfaceView replacement = view(1200);
        DanpungAaSide.fixCompactSurfaceLayout(replacement, false);
        v.drainPostedForTest();
        replacement.drainPostedForTest();
        check(v.requests == 0 && replacement.requests == 0, "old view and unfinished layout");
        replacement.reject = true;
        replacement.setSizeForTest(1280, 720);
        replacement.drainPostedForTest();
        check(replacement.requests == 0, "detached holder");
        replacement.reject = false;
        replacement.setSizeForTest(1280, 720);
        replacement.drainPostedForTest();
        check(replacement.requests == 1, "measurement after selection");
        DanpungAaSide.fixCompactSurfaceLayout(null, true);
        replacement.drainPostedForTest();
        check(replacement.resets == 1, "wide takeover");
        // A detached view can be attached again before its old reset reaches the UI loop.
        SurfaceView first = view(1280);
        DanpungAaSide.fixCompactSurfaceLayout(first, false);
        begin(qx, "", 1, 0, 240);
        full();
        first.drainPostedForTest();
        check(first.fixedWidth == 1920, "first layout");
        DanpungAaSide.fixCompactSurfaceLayout(view(1280), false);
        Runnable oldRelease = first.takePostedForTest();
        DanpungAaSide.fixCompactSurfaceLayout(first, false);
        first.drainPostedForTest();
        oldRelease.run();
        check(first.fixedWidth == 1920 && first.requests == 1 && first.resets == 0, "delayed reset on a reused view");
        first.setLocationOnScreenForTest(8, 0);
        first.setSizeForTest(1280, 720);
        first.drainPostedForTest();
        check(first.fixedWidth == 0, "off-center release");
        first.setLocationOnScreenForTest(0, 0);
        first.setSizeForTest(1280, 720);
        first.drainPostedForTest();
        check(first.fixedWidth == 1920 && first.requests == 2, "recenter");
        DanpungAaSide.fixCompactSurfaceLayout(null, true);
        first.drainPostedForTest();
        check(first.fixedWidth == 0, "released after view reuse");
        for (String target : new String[]{qx + "/", "/system/onebin/" + qx + "//"}) {
            SurfaceView trailing = view(1280);
            DanpungAaSide.fixCompactSurfaceLayout(trailing, false);
            begin(target, qx, 1, 0, 240);
            full();
            trailing.drainPostedForTest();
            check(trailing.fixedWidth == 1920, "same active model as the system report");
        }
        String product = "QX23.KOR.0000.V040.001.261103";
        for (String build : new String[]{product, product + "x", "HYUNDAI.KOR.0000.V040.001.261103"}) {
            SurfaceView panel = view(1280);
            DanpungAaSide.fixCompactSurfaceLayout(panel, false);
            begin("", "", 1, 0, 240);
            SystemProperties.set("ro.build.product", build);
            full();
            panel.drainPostedForTest();
            check(panel.requests == (product.equals(build) ? 1 : 0), "unambiguous product");
        }
        SurfaceView conflict = view(1280);
        DanpungAaSide.fixCompactSurfaceLayout(conflict, false);
        begin("ax1_kr", "", 1, 0, 240);
        SystemProperties.set("ro.build.product", product);
        full();
        conflict.drainPostedForTest();
        check(conflict.requests == 0, "active conflict overrides product");
        System.out.println("Venue display checks=" + count);
    }
}
