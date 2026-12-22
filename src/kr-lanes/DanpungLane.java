package kr.danpung;

import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.DLanesCodec;

import android.os.Process;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.TimeZone;

public final class DanpungLane {
    static final String TAG = "DanpungLane";
    // 전달 로그에서 기존 도형 규칙을 나타내는 고정값이다.
    private static final int CP_MODE = 6;
    static final int FAM_S = 1;
    static final int FAM_R = 2;
    static final int FAM_L = 3;
    static final int FAM_U = 4;
    /** Session header label; keep in step with the release label. */
    static final String BUILD = "danpung-1.0.3-r4 lanes-v35";
    static final int MAX_LANES = 8;
    static final int ARROW_HIGHLIGHT = 0x100;

    static final int CP_INFO = 0x10000;

    static final int CP_INVALID = 0x20000;
    private static final int CP_REASON_SHIFT = 18;
    /** Bounded work for each already-decoded CP angle list; not a wire-size claim. */
    static final int CP_MAX_ANGLES = 64;
    static final long GENERATION_BYTES = 512L * 1024L;
    private static final long ROTATION_FALLBACK_BYTES = 2 * GENERATION_BYTES;
    static final int REPEAT_FLUSH = 200;
    /** Package data root; only the host file test changes it. */
    static String root = "/data/data/";

    private static final HashMap<String, String> LAST = new HashMap<String, String>();
    private static final HashMap<String, Integer> REPEATS = new HashMap<String, Integer>();
    /** Sources with a session header in the current log generation; a listed file that vanished was collected. */
    private static final HashSet<String> HEADER_WRITTEN = new HashSet<String>();
    private static int logGeneration;
    private static boolean fileWarned;

    private DanpungLane() {
    }

    /** Android Auto: GpmNaviTBTManager.clearHudExtras empty lane frame. Capture only. */
    public static void aaClear(byte[] frame) {
        cleared("aa", "GpmNaviTBTManager.clearHudExtras", frame);
    }

    /** CarPlay: u.clearHudExtras empty lane frame. Capture only. */
    public static void cpClear(byte[] frame) {
        cleared("cp", "u.clearHudExtras", frame);
    }

    public static void aaClear(Object cluster, byte[] frame) {
        DanpungAaLink.endAll();
        aaClear(frame);
        endPhone(DanpungGuide.AA, cluster);
    }

    public static void cpClear(Object cluster, byte[] frame) {
        cpClear(frame);
        endPhone(DanpungGuide.CP, cluster);
    }

    /** Outer DiPO blank authorization only; an allowed check never clears or ends guidance. */
    public static boolean cpCanClear(Object cluster) {
        try {
            synchronized (DanpungLane.class) {
                if (DanpungGuide.clearSuperseded(DanpungGuide.CP)) {
                    endPhone(DanpungGuide.CP, cluster);
                    return false;
                }
                return true;
            }
        } catch (Throwable ignored) { return true; }
    }

    /** DiPO clearHudExtras: authorize again, then run the existing inner cleanup once. */
    public static boolean cpClearBegin(Object cluster) {
        try {
            synchronized (DanpungLane.class) {
                if (!cpCanClear(cluster)) return false;
                cpClear(cluster, clearFrame(null));
                return true;
            }
        } catch (Throwable ignored) { return true; }
    }

    static void endPhone(DanpungGuide.Pub p, Object cluster) {
        try {
            DanpungGuide.end(p, cluster);
            synchronized (DanpungLane.class) {
                GATE_LAST.remove(p.role);
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    static int lanes(byte[] f) {
        return f == null || f.length < 2 ? 0 : f[1] & 0xff;
    }

    /** Empty lane frame (stock clear form: [0]=0xF1, rest 0) of the same length. */
    static byte[] clearFrame(byte[] f) {
        byte[] w = new byte[f == null || f.length < 43 ? 81 : f.length];
        w[0] = (byte) 0xf1;
        return w;
    }

    private static final HashMap<String, String> GATE_LAST = new HashMap<String, String>();

    public static byte[] aaGate(Object cluster, byte[] frame) {
        return phoneGate(DanpungGuide.AA, cluster, frame);
    }

    public static byte[] cpGate(Object cluster, byte[] frame) {
        return phoneGate(DanpungGuide.CP, cluster, frame);
    }

    /** 전화가 기본 소유자다. AA에 실제 추천이 없을 때만 순정 차선 표시를 허용한다. */
    static synchronized byte[] phoneGate(DanpungGuide.Pub p, Object cluster, byte[] frame) {
        byte[] out = frame;
        String act = "send";
        try {
            int n = lanes(frame);
            if (n == 0 && DanpungGuide.phoneSuperseded(p)) {
                out = null;
                act = "skip-superseded";
            } else if (p == DanpungGuide.AA && DanpungStockLanes.yieldToStock(frame)) {
                // A first blank retires our resend/label ownership. Do not keep erasing the OEM strip.
                out = p.shown ? clearFrame(frame) : null;
                act = "stock-slot";
            }
            if (out == null) {
                DanpungGuide.skipped(p, cluster);
            } else {
                DanpungGuide.sent(p, cluster, lanes(out), p == DanpungGuide.CP ? cpFam(out) : 0);
                try { DanpungResend.lane(p, cluster, out); }
                catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            out = frame;
            act = "error";

            try { DanpungResend.forget(p); } catch (Throwable ignored) { }
        }
        if (DanpungLog.on()) decision(p.role, "gate=" + act + " src=phone n=" + lanes(frame), "");
        return out;
    }

    public static byte[] naviDataGate(Object cluster, byte[] frame, boolean proj) {
        return naviGate("e.a.sendClusterData/0x17ef", cluster, frame, proj);
    }

    public static byte[] naviParserGate(Object cluster, byte[] frame, boolean proj) {
        return naviGate("NativeCall.sendClusterParser/0x17ef", cluster, frame, proj);
    }

    /** Last 0x17ef bytes navi delivered had lanes (stock strip up as far as navi knows). */
    private static boolean naviShown;
    // A timer rejoining AA can replace the idle strip without passing naviGate.
    static void projectedStockShown() { naviShown = false; }
    private static boolean naviSession;
    private static java.lang.reflect.Method laneM;
    private static Class<?> laneClass;
    private static java.lang.reflect.Method projM;
    /** Host/DEX tests: projectionRoute() answer (null = reflection). */
    static Boolean projForTest;
    private static long laneBroken;
    private static java.lang.ref.WeakReference<Object> laneBrokenCluster;
    static final long LANE_RETRY_MS = 60000L;

    static boolean stockFrame(byte[] f) {
        int n = lanes(f);
        return f != null && f.length >= 67 && (f[0] & 255) == 0xf1 && n > 0 && n <= 16;
    }

    private static void endNaviSession() {
        if (!naviSession) return;
        naviSession = false;
        DLanesBridge.sessionEnd();
    }

    /** 순정 지도에서 전화로 넘어갈 때 남은 순정 그림만 한 번 지운다.
     * AA의 순정 차선/거리 옵션은 DanpungStockLanes가 독립적으로 관리한다. */
    static synchronized byte[] naviGate(String caller, Object cluster, byte[] frame, boolean projection) {
        byte[] out = frame;
        String action = "pass", why = "noproj", raw = "-";
        try {
            int n = lanes(frame);
            if (!projection) {
                DanpungStockLanes.frame(cluster, frame, false);
                naviShown = n > 0;
                endNaviSession();
            } else {
                try { DanpungStockCluster.projectionSeen(); } catch (Throwable ignored) { }
                if (n > 0 && !naviSession) {
                    naviSession = true;
                    DLanesBridge.sessionStart();
                }
                if (naviSession) DLanesBridge.sessionHealthy();
                DanpungGuide.Hint hint = DanpungGuide.phone();
                if (hint != null) raw = hint.raw;
                boolean phoneShows = hint != null && hint.n > 0;
                if (DanpungStockLanes.frame(cluster, frame, true)) {
                    out = DanpungStockLanes.present(frame);
                    if (out == null) action = "block";
                    why = "aa-stock";
                } else {
                    why = "phone";
                    if (naviShown && !phoneShows) {
                        out = n == 0 ? frame : clearFrame(frame);
                        action = "clear";
                    } else {
                        out = null;
                        action = "block";
                    }
                    if (out != null || phoneShows) naviShown = false;
                }
            }
        } catch (Throwable ignored) {
            out = frame;
            action = "pass";
            why = "error";
            endNaviSession();
            if (frame != null) naviShown = lanes(frame) > 0;
        }
        if (DanpungLog.on()) {
            capture("stocknavi", caller, -1, frame, out != frame ? out : null, out == null ? " gate=block" : "");
            decision("stocknavi", "src=phone act=" + action + " k=-1 why=" + why + " M=- ad=-1 ep=-1/0", " P=" + raw);
        }
        return out;
    }

    /** V039 stock navigation owner of the patched projectionRoute(), and its V040 home (NaviConfig). */
    static final String NAVI_ROUTE_V039 = "com.mnsoft.navi.b.i", NAVI_ROUTE_V040 = "com.mnsoft.navi.util.NaviConfig";

    /**
     * The public static projectionRoute() of the running navigation build. V039 keeps it in b.i; only when that class
     * does not exist at all (V040) is NaviConfig asked. A present b.i without the method stays an error, never a fallback.
     */
    static java.lang.reflect.Method naviProjectionRoute() throws Exception {
        Class<?> owner;
        try {
            owner = Class.forName(NAVI_ROUTE_V039);
        } catch (ClassNotFoundException v040) {
            owner = Class.forName(NAVI_ROUTE_V040);
        }
        return owner.getMethod("projectionRoute");
    }

    /** projectionRoute() by reflection (navi process only; b.i on V039, NaviConfig on V040); any error: false. */
    static boolean proj() {
        try {
            if (projForTest != null) return projForTest.booleanValue();
            if (projM == null) projM = naviProjectionRoute();
            Object v = projM.invoke(null);
            return Boolean.TRUE.equals(v);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * NavigationCluster.updateLaneInfo([B) by cached reflection; disabled 60 s after a failure, except for a
     * forced stock restore (restoreStock()).
     */
    static boolean sendLane(Object cluster, byte[] f, boolean force) {
        if (cluster == null) return false;
        long t = DanpungGuide.now();
        Object broken = laneBrokenCluster == null ? null : laneBrokenCluster.get();
        if (broken != cluster) {
            laneBroken = 0;
            laneBrokenCluster = null;
        } else if (!force && laneBroken != 0 && t >= laneBroken && t - laneBroken < LANE_RETRY_MS) {
            return false;
        }
        try {
            if (laneM == null || laneClass != cluster.getClass()) {
                laneM = cluster.getClass().getMethod("updateLaneInfo", byte[].class);
                laneClass = cluster.getClass();
            }
            laneM.invoke(cluster, new Object[] {f});
            laneBroken = 0;
            laneBrokenCluster = null;
            return true;
        } catch (Throwable e) {
            laneBroken = t == 0 ? 1 : t;
            laneBrokenCluster = new java.lang.ref.WeakReference<Object>(cluster);
            laneM = null;
            note("stocknavi", "lane resend disabled 60 s: " + e);
            return false;
        }
    }

    /** Host tests: navi gate state back to the start. */
    static synchronized void resetNaviForTest() {
        DanpungStockLanes.reset();
        naviShown = false;
        endNaviSession();
        laneM = null;
        laneClass = null;
        projM = null;
        laneBroken = 0;
        laneBrokenCluster = null;
    }

    static int fam(int a) {
        return DLanesCodec.family(a);
    }

    static int cpFam(byte[] f) {
        if (f == null || f.length < 19 || (f[0] & 255) != 0xf1) return 0;
        int n = f[1] & 255;
        if (n > 16 || f.length < 19 + n * 3) return 0;
        int m = 0;
        for (int k = 0; k < n; k++) {
            int st = f[3 + k] & 255;
            for (int j = 0; j < 3; j++) {
                int code = f[19 + k * 3 + j] & 255;
                if (code == 0) continue;
                int color = (st >>> (2 * j)) & 3;
                int fm = color == 2 ? fam(code) : 0;
                if (fm != 0) m |= 1 << fm;
            }
        }
        return m;
    }

    static int colour(byte[] f, int m, int dim, boolean hl, byte[] w) {
        return DLanesBridge.recolourFrame(f, m, dim, hl, w);
    }

    static synchronized void decision(String source, String line, String extra) {
        try {
            if (!DanpungLog.on()) return;
            syncLogState(source);
            if (line.equals(GATE_LAST.get(source))) return;
            GATE_LAST.put(source, line);
            note(source, line + extra);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Typed numeric events use the kernel timestamp in the recent window.
     * Keep file logging, flush generations and the unrestricted note path separate. */
    static void metric(String source, String line) {
        try {
            if (DanpungLog.on()) note(source, line);
            else if (DanpungLog.metrics()) {
                String prefix = line.startsWith("aacompact ") ? stamp() : "dp";
                Log.i(TAG, prefix + " src=" + source + " " + line);
            }
        } catch (Throwable ignored) { }
    }

    static void note(String source, String line) {
        try {
            if (!DanpungLog.on()) return;
            syncLogState(source);
            String text = stamp() + " src=" + source + " " + line;
            Log.i(TAG, text);
            write(source, text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /**
     * Logs a clear frame, then forgets the last frame of every other caller of the same source,
     * so a lane set that comes back after the clear is logged again instead of counted as a repeat.
     */
    static synchronized void cleared(String source, String caller, byte[] frame) {
        capture(source, caller, -1, frame);
        try {
            String own = source + "|" + caller;
            String prefix = source + "|";
            Object[] keys = LAST.keySet().toArray();
            for (int i = 0; i < keys.length; i++) {
                String key = (String) keys[i];
                if (!key.startsWith(prefix) || key.equals(own)) {
                    continue;
                }
                Integer repeats = REPEATS.remove(key);
                if (repeats != null && repeats.intValue() > 0) {
                    write(source, stamp() + " src=" + source + " caller=" + key.substring(prefix.length())
                            + " repeat=" + repeats + " same-frame");
                }
                LAST.remove(key);
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /** Stock navigation: com.mnsoft.navi.e.a.sendClusterData type 0x17ef. Capture only. */
    public static void naviData(byte[] frame) {
        capture("stocknavi", "e.a.sendClusterData/0x17ef", -1, frame);
    }

    /** Stock navigation: NativeCall.sendClusterParser type 0x17ef. Capture only. */
    public static void naviParser(byte[] frame) {
        capture("stocknavi", "NativeCall.sendClusterParser/0x17ef", -1, frame);
    }

    public static int[] cpLane(int[] result, int[] angles, int[] highlights) {
        return cpLane(result, angles, highlights, -1);
    }

    /**
     * CarPlay, end of u.laneOne: preserve the union of its separately supplied normal
     * and highlight angles. A highlight need not occur in the normal-angle list.
     * Result carries the legacy status byte; CP_INFO carries the factual item-1 status
     * and ARROW_HIGHLIGHT carries only explicit directional recommendations. The
     * original frame writer strips these metadata bits; cp() consumes the full arrays.
     * A fourth distinct arrow, invalid angle, empty lane or excessive input list gets
     * CP_INVALID, so no truncated lane is presented as a complete phone lane.
     */
    public static int[] cpLane(int[] result, int[] angles, int[] highlights, int status) {
        try {
            if (result == null || result.length < 4) {
                return result;
            }
            int[] lane = new int[4];
            int raw = status >= 0 && status <= 254 ? status + 1 : 0;
            lane[0] = (result[0] & 0xff) | CP_INFO | (raw << 8);
            if ((angles != null && angles.length > CP_MAX_ANGLES)
                    || (highlights != null && highlights.length > CP_MAX_ANGLES)) {
                return cpInvalid(lane[0], 4);
            }
            int size = 0;
            for (int pass = 0; pass < 2; pass++) {
                int[] values = pass == 0 ? angles : highlights;
                if (values == null) continue;
                for (int i = 0; i < values.length; i++) {
                    int angle = values[i];
                    // Apple lane angles use -180..180. Keep the existing adapter's
                    // common 0..360 wrapped form as a bounded compatibility input.
                    if (angle < -180 || angle > 360) return cpInvalid(lane[0], 1);
                    int code = icon(angle);
                    int at = 1;
                    while (at <= size && (lane[at] & 0xff) != code) at++;
                    if (at > size) {
                        if (size == 3) return cpInvalid(lane[0], 2);
                        lane[++size] = code;
                    }
                    if (pass == 1) lane[at] |= ARROW_HIGHLIGHT;
                }
            }
            return size == 0 ? cpInvalid(lane[0], 3) : lane;
        } catch (Throwable t) {
            return result;
        }
    }

    private static int[] cpInvalid(int status, int reason) {
        return new int[] {status | CP_INVALID | (reason << CP_REASON_SHIFT), 0, 0, 0};
    }

    /** CarPlay: u.applyLanes, frame complete, before updateLaneInfo. */
    public static void cp(byte[] frame, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        byte[] before = null, after = null;
        try {
            // encodeCp는 원본에 쓰지 않는다. 확정된 결과만 원본에 한 번 반영한다.
            after = encodeCp(frame, status, arrow0, arrow1, arrow2);
            if (after != null) {
                if (DanpungLog.on()) before = frame.clone();
                System.arraycopy(after, 0, frame, 0, frame.length);
            }
        } catch (Throwable ignored) {
            after = null;
        }
        capture("cp", "u.applyLanes", CP_MODE, before != null ? before : frame, after, "");
    }

    static final int CP_HINT_SHIFT = 24;

    static byte[] encodeCp(byte[] frame, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
        if (frame == null || frame.length < 43 || (frame[0] & 255) != 0xf1) return null;
        int n = frame[1] & 255;
        if (n < 1 || n > MAX_LANES) return null;
        long metadata = 0L;
        for (int k = 0; k < n; k++) {
            int item = status != null && k < status.length ? status[k] : 0;
            if ((item & (CP_INFO | CP_INVALID)) == (CP_INFO | CP_INVALID)) {
                int reason = (item >>> CP_REASON_SHIFT) & 7;
                try {
                    DanpungLog.cpStop(8, reason >= 1 && reason <= 4 ? reason : 8);
                } catch (Throwable ignored) { } // A diagnostic failure must not prevent clearing.
                return clearFrame(frame);
            }
            // 하위 바이트부터 한 차선씩. 원래 슬롯이 비어 있으면 해당 강조는 인코더에서 버린다.
            int raw = (item & CP_INFO) == 0 ? 0 : (item >>> 8) & 255;
            int marks = mark(arrow0, k, 1) | mark(arrow1, k, 2) | mark(arrow2, k, 4);
            int info = marks | (raw <= 3 ? raw << 3 : 0);
            metadata |= (long) info << (8 * k);
        }
        int hint = status == null || status.length == 0 ? 0 : (status[0] >>> CP_HINT_SHIFT) & 15;
        byte[] out = DLanesBridge.cpFrame(frame, metadata, hint);
        if (out == null) return clearFrame(frame);
        return java.util.Arrays.equals(frame, out) ? null : out;
    }

    private static int mark(int[] arrow, int k, int bit) {
        return arrow != null && k < arrow.length && (arrow[k] & ARROW_HIGHLIGHT) != 0 ? bit : 0;
    }

    static int icon(int angle) {
        if (angle > 180) {
            angle -= 360;
        } else if (angle < -180) {
            angle += 360;
        }
        if (angle >= 0) {
            if (angle <= 22) return 1;
            if (angle <= 67) return 2;
            if (angle <= 112) return 3;
            if (angle <= 157) return 4;
            return 5;
        }
        angle = -angle;
        if (angle <= 22) return 1;
        if (angle <= 67) return 8;
        if (angle <= 112) return 7;
        if (angle <= 157) return 6;
        return 5;
    }

    /** Hex-logs a frame to logcat and the rolling file. Identical frames are counted, not repeated. */
    public static void capture(String source, String caller, int mode, byte[] frame) {
        capture(source, caller, mode, frame, null, "");
    }

    public static synchronized void capture(String source, String caller, int mode, byte[] frame, byte[] after,
                                            String extra) {
        try {
            if (!DanpungLog.on()) {
                return;
            }
            syncLogState(source);
            String hex = hex(frame);
            String key = source + "|" + caller;
            String value = after == null ? hex : hex + "/" + hex(after);
            String last = LAST.get(key);
            if (value.equals(last)) {
                Integer repeats = REPEATS.get(key);
                int count = repeats == null ? 1 : repeats.intValue() + 1;
                if (count >= REPEAT_FLUSH) {
                    write(source, stamp() + " src=" + source + " caller=" + caller + " repeat=" + count + " same-frame");
                    count = 0;
                }
                REPEATS.put(key, Integer.valueOf(count));
                return;
            }
            Integer repeats = REPEATS.get(key);
            if (repeats != null && repeats.intValue() > 0) {
                write(source, stamp() + " src=" + source + " caller=" + caller + " repeat=" + repeats + " same-frame");
            }
            REPEATS.put(key, Integer.valueOf(0));
            LAST.put(key, value);
            StringBuilder line = new StringBuilder();
            line.append(stamp()).append(" src=").append(source).append(" caller=").append(caller)
                    .append(" mode=").append(mode).append(' ').append(decode(frame)).append(" hex=").append(hex);
            if (after != null) {
                line.append(" after=").append(hex(after)).append(' ').append(decodeOut(after));
            }
            if (extra != null) {
                line.append(extra);
            }
            String text = line.toString();
            Log.i(TAG, text);
            write(source, text);
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    // SimpleDateFormat is mutable. Each logging thread owns its instance and
    // still observes changes to the vehicle's time zone on the very next line.
    private static final ThreadLocal<SimpleDateFormat> WALL_CLOCK = new ThreadLocal<SimpleDateFormat>();

    static String stamp() {
        long now = System.currentTimeMillis();
        SimpleDateFormat format = WALL_CLOCK.get();
        if (format == null) {
            format = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
            WALL_CLOCK.set(format);
        } else {
            format.setTimeZone(TimeZone.getDefault());
        }
        String wall = format.format(new Date(now));
        return wall + " t=" + now + " up=" + SystemClock.elapsedRealtime();
    }

    static String hex(byte[] f) {
        if (f == null) {
            return "null";
        }
        int length = Math.min(f.length, 256);
        StringBuilder out = new StringBuilder(length * 2);
        for (int i = 0; i < length; i++) {
            int b = f[i] & 0xff;
            out.append(Character.forDigit(b >> 4, 16)).append(Character.forDigit(b & 15, 16));
        }
        if (length < f.length) {
            out.append("...");
        }
        return out.toString();
    }

    static String decode(byte[] f) {
        if (f == null) {
            return "len=0";
        }
        StringBuilder out = new StringBuilder();
        out.append("len=").append(f.length);
        if (f.length < 2) {
            return out.toString();
        }
        out.append(" b0=").append(Integer.toHexString(f[0] & 0xff));
        int n = f[1] & 0xff;
        out.append(" n=").append(n);
        int lanes = Math.min(n, MAX_LANES);
        if (f.length >= 43) {
            out.append(" st=");
            for (int k = 0; k < lanes; k++) {
                if (k > 0) out.append(',');
                out.append(Integer.toHexString(f[3 + k] & 0xff));
            }
            out.append(" ar=");
            for (int k = 0; k < lanes; k++) {
                if (k > 0) out.append(',');
                for (int j = 0; j < 3; j++) {
                    if (j > 0) out.append('.');
                    out.append(Integer.toHexString(f[19 + 3 * k + j] & 0xff));
                }
            }
        }
        out.append(" other=");
        boolean any = false;
        for (int i = 2; i < f.length && i < 256; i++) {
            boolean known = (i >= 3 && i < 3 + lanes) || (i >= 19 && i < 19 + 3 * lanes);
            if (!known && f[i] != 0) {
                if (any) out.append(',');
                out.append(i).append(':').append(Integer.toHexString(f[i] & 0xff));
                any = true;
            }
        }
        if (!any) out.append('-');
        return out.toString();
    }

    /** Short decode of a sent frame: out.st, out.b2 (pocket byte, hex), out.ar. */
    static String decodeOut(byte[] f) {
        StringBuilder out = new StringBuilder();
        int lanes = Math.min(f[1] & 0xff, MAX_LANES);
        out.append("out.st=");
        for (int k = 0; k < lanes; k++) {
            if (k > 0) out.append(',');
            out.append(Integer.toHexString(f[3 + k] & 0xff));
        }
        out.append(" out.b2=").append(Integer.toHexString(f[2] & 0xff)).append(" out.ar=");
        for (int k = 0; k < lanes; k++) {
            if (k > 0) out.append(',');
            for (int j = 0; j < 3; j++) {
                if (j > 0) out.append('.');
                out.append(Integer.toHexString(f[19 + 3 * k + j] & 0xff));
            }
        }
        return out.toString();
    }

    static String packageFor(String source) {
        if ("aa".equals(source)) return "com.google.android.projection.sink";
        if ("cp".equals(source)) return "com.daudio.app.dipo";
        return "com.mnsoft.navi";
    }

    private static File logFile(String source) {
        return new File(root + packageFor(source) + "/files/" + DanpungLog.fileName());
    }

    /**
     * Drops the change-only log state when logging came back on or a collect moved the own file away,
     * so the current state is logged again in the new file. Call only after DanpungLog.on() returned
     * true. This state is read by log lines alone, never by a guidance decision.
     */
    private static synchronized void syncLogState(String source) {
        int current = DanpungLog.generation();
        if (current == logGeneration && (!HEADER_WRITTEN.contains(source) || logFile(source).exists())) {
            return;
        }
        logGeneration = current;
        GATE_LAST.clear();
        LAST.clear();
        REPEATS.clear();
        HEADER_WRITTEN.clear();
    }

    /** Short boot id: wall time can be wrong after boot, so it ties a file to one boot. Empty if unreadable. */
    private static String bootField() {
        FileInputStream in = null;
        try {
            in = new FileInputStream("/proc/sys/kernel/random/boot_id");
            byte[] id = new byte[8];
            int count = in.read(id);
            return count == 8 ? " boot=" + new String(id, "US-ASCII") : "";
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                    // nothing else to do
                }
            }
        }
    }

    private static byte[] sessionHeader(String source) throws java.io.IOException {
        return (stamp() + " session pid=" + Process.myPid() + " uid=" + Process.myUid()
                + " src=" + source + " build=" + BUILD + bootField() + "\n").getBytes("UTF-8");
    }

    private static synchronized void write(String source, String line) {
        if (!DanpungLog.on()) return;
        synchronized (DanpungLog.WRITER) {
            append(source, line);
        }
    }

    /** All handles in this method are closed before the generation watcher can ACK. */
    private static void append(String source, String line) {
        try {
            DanpungLog.prepareFile();
            if (!DanpungLog.on()) {
                return;
            }
            File dir = new File(root + packageFor(source) + "/files");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                DanpungLog.fileClosed(false);
                warn("cannot create " + dir);
                return;
            }
            File file = logFile(source);
            boolean known = HEADER_WRITTEN.contains(source);
            // Every new file starts with a header: first write of a process or generation, rotation, collect.
            byte[] head = !known || !file.exists() ? sessionHeader(source) : new byte[0];
            byte[] body = (line + "\n").getBytes("UTF-8");
            long required = file.length() + head.length + body.length;
            if (required > GENERATION_BYTES && file.exists()) {
                File old = new File(dir, file.getName() + ".1");
                if ((!old.exists() || old.isFile()) && file.renameTo(old)) {
                    if (head.length == 0) head = sessionHeader(source);
                } else {
                    warn("cannot rotate " + file);
                    // Keep appending within a fixed budget and retry rotation on
                    // the next write. Detailed logcat continues even at this cap.
                    if (required > ROTATION_FALLBACK_BYTES) return;
                }
            }
            byte[] text = new byte[head.length + body.length];
            System.arraycopy(head, 0, text, 0, head.length);
            System.arraycopy(body, 0, text, head.length, body.length);
            FileOutputStream out = new FileOutputStream(file, true);
            try {
                out.write(text);
            } finally {
                out.close();
            }
            DanpungLog.fileClosed(true);
            HEADER_WRITTEN.add(source);
        } catch (Throwable t) {
            DanpungLog.fileClosed(false);
            warn(String.valueOf(t));
        }
    }

    private static void warn(String message) {
        if (!fileWarned) {
            fileWarned = true;
            try {
                Log.w(TAG, "lane file log: " + message);
            } catch (Throwable ignored) {
                // nothing else to do
            }
        }
    }
}
