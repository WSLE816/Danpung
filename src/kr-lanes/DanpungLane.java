package kr.danpung;

import kr.danpung.dnative.NativeFiles;
import kr.danpung.dnative.DLanesBridge;
import kr.danpung.dnative.DLanesCodec;

import android.os.Process;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;

import java.io.File;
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
    static final int MAX_LANES = 8;
    static final int ARROW_HIGHLIGHT = 0x100;

    static final int CP_INFO = 0x10000;

    static final int CP_INVALID = 0x20000;
    static final long GENERATION_BYTES = 512L * 1024L;
    /** Package data root; only the host file test changes it. */
    static String root = "/data/data/";

    private static final HashMap<String, String> LAST = new HashMap<String, String>();
    private static final HashMap<String, int[]> REPEATS = new HashMap<String, int[]>();
    /** Sources with a session header in the current log generation; a listed file that vanished was collected. */
    private static final HashSet<String> HEADER_WRITTEN = new HashSet<String>();
    private static int logGeneration;
    private static boolean fileWarned;
    private static final byte[] NO_HEADER = new byte[0];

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
            DanpungGuide.endPhoneOutput(p, cluster);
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
        int[] tag = new int[1];
        int n = DLanesBridge.guidance(155,tag,f == null ? 0 : f.length,0);
        if (n <= 0) return null;
        byte[] w = new byte[n];
        w[0] = (byte)tag[0];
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
        int plan;
        try {
            int n = lanes(frame);
            // Both probes mutate ownership, so preserve their short-circuit order.
            boolean aa = p == DanpungGuide.AA;
            boolean retired = n == 0 && DanpungGuide.phoneSuperseded(p);
            boolean offered = !retired && aa && DanpungStockLanes.yieldToStock(frame);
            plan = DLanesBridge.guidance(190, new int[] {
                    aa ? 1 : 0, retired ? 1 : 0, offered ? 1 : 0, p.shown() ? 1 : 0 }, n, 0);
            if (plan == 1 || plan == 2) out = null;
            else if (plan == 3) out = clearFrame(frame);
            else if (plan != 0 && plan != 4) return null;
            if (out == null) {
                DanpungGuide.skipped(p, cluster);
            } else if (!aa && plan != 4) {
                delivered(p,cluster,out);
            }
        } catch (Throwable t) {
            out = frame;
            plan = -1;

            try { DanpungResend.forget(p); } catch (Throwable ignored) { }
        }
        if (DanpungLog.on()) decision(p.role,2,plan,lanes(frame),0,0,0,0,"");
        return out;
    }

    static void delivered(DanpungGuide.Pub role,Object cluster,byte[] frame) {
        DanpungGuide.recordLaneOutput(role,cluster,lanes(frame));
        try { DanpungResend.lane(role,cluster,frame); } catch(Throwable ignored) { }
    }

    static synchronized void cpDelivered(Object cluster,byte[] frame) {
        if (lanes(frame)>0) delivered(DanpungGuide.CP,cluster,frame);
    }

    public static byte[] naviDataGate(Object cluster, byte[] frame, boolean proj) {
        return naviGate("e.a.sendClusterData/0x17ef", cluster, frame, proj);
    }

    public static byte[] naviParserGate(Object cluster, byte[] frame, boolean proj) {
        return naviGate("NativeCall.sendClusterParser/0x17ef", cluster, frame, proj);
    }

    /** Reached after updateLaneInfo on both stock send paths. */
    public static synchronized void naviDelivered(Object cluster, byte[] frame) {
        try { DanpungStockLanes.returned(cluster, frame); }
        catch (Throwable ignored) { }
    }

    // Rust owns the last strip, watch and callback sequence under this monitor.
    private static final int[] NAVI = new int[3];

    static void projectedStockShown() { DLanesBridge.guidance(204, NAVI, 0, 2); }

    private static java.lang.reflect.Method projM;
    /** Host/DEX tests: projectionRoute() answer (null = reflection). */
    static Boolean projForTest;
    private static long laneBroken;
    private static java.lang.ref.WeakReference<Object> laneBrokenCluster;

    private static int session(int n, boolean projection) {
        int plan = DLanesBridge.guidance(204, NAVI, n, projection ? 1 : 0);
        if (plan == 1) DLanesBridge.sessionStart();
        if (plan == 1 || plan == 2) DLanesBridge.sessionHealthy();
        if (plan == 3) DLanesBridge.sessionEnd();
        return NAVI[2];
    }

    /** 순정 지도에서 전화로 넘어갈 때 남은 순정 그림만 한 번 지운다.
     * AA의 순정 차선/거리 옵션은 DanpungStockLanes가 독립적으로 관리한다. */
    static synchronized byte[] naviGate(String caller, Object cluster, byte[] frame, boolean projection) {
        byte[] out = frame;
        int plan = -2;
        String raw = "-";
        try {
            int n = lanes(frame), serial = session(n, projection);
            if (projection) try { DanpungStockCluster.projectionSeen(); } catch (Throwable ignored) { }
            boolean offered = DanpungStockLanes.frame(cluster, frame, projection);
            if (projection) {
                int[] hint = null;
                try {
                    long time = DanpungGuide.now();
                    String aa = SystemProperties.get(DanpungGuide.KEY_AA, "");
                    String cp = SystemProperties.get(DanpungGuide.KEY_CP, "");
                    hint = DanpungGuide.phones(aa, cp, time);
                    if (hint != null) raw = hint[9] == 1 ? aa : cp;
                } catch (Throwable unavailable) { }
                plan = DLanesBridge.guidance(191, NAVI, n, ((long)serial << 32)
                        | (offered ? 1 : 0) | (hint != null && hint[10] > 0 ? 2 : 0));
                if (plan == 1) out = DanpungStockLanes.present(frame);
                else if (plan == 4) out = clearFrame(frame);
                else if (plan != 3) out = null;
            }
        } catch (Throwable ignored) {
            out = frame;
            plan = -3;
            session(lanes(frame), false);
        }
        if (DanpungLog.on()) {
            capture("stocknavi", caller, -1, frame, out != frame ? out : null, out == null ? " gate=block" : "");
            decision("stocknavi",3,plan,out==null?1:0,0,0,0,0," P=" + raw);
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
        if (cluster == null || f == null) return false;
        long t = DanpungGuide.now();
        Object broken = laneBrokenCluster == null ? null : laneBrokenCluster.get();
        int send=DLanesBridge.guidance(180,new int[]{force?1:0,broken==cluster?1:0},t,laneBroken);
        if (send<=0) return false;
        if (send==2) {
            laneBroken=0;
            laneBrokenCluster=null;
        }
        try {
            DanpungStandard.writeList(cluster,f,false);
            laneBroken = 0;
            laneBrokenCluster = null;
            return true;
        } catch (Throwable e) {
            laneBroken = t == 0 ? 1 : t;
            laneBrokenCluster = new java.lang.ref.WeakReference<Object>(cluster);
            note("stocknavi", "lane resend disabled 60 s: " + e);
            return false;
        }
    }

    // Reused only while holding the lane monitor. Detail text is excluded
    // from the deduplication key, including the AA generation.
    private static final int[] observation = new int[128];
    static synchronized void decision(String source,int kind,int a,int b,int c,int d,long epoch,long seq,String extra) {
        try {
            if (!DanpungLog.on()) return;
            syncLogState(source);
            observation[0]=a; observation[1]=b; observation[2]=c; observation[3]=d;
            String line=DLanesBridge.line(165,observation,0,kind);
            if (line==null || line.equals(GATE_LAST.get(source))) return;
            if (kind==4) extra=DLanesBridge.line(216,observation,epoch,seq);
            if (extra==null) return;
            GATE_LAST.put(source,line);
            note(source,line+extra);
        } catch (Throwable ignored) { }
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
                int[] history = REPEATS.remove(key);
                if (history != null && history[3] == 0) flush(source, key.substring(prefix.length()), history[0]);
                LAST.remove(key);
            }
        } catch (Throwable t) {
            // diagnostics only
        }
    }

    /**
     * CarPlay, end of u.laneOne: preserve the union of its separately supplied normal
     * and highlight angles. A highlight need not occur in the normal-angle list.
     * Result carries the legacy status byte; CP_INFO carries the factual item-1 status
     * and ARROW_HIGHLIGHT carries only explicit directional recommendations. The
     * original frame writer strips these metadata bits; packCarPlayLanes() consumes the full arrays.
     * A fourth distinct arrow, invalid angle, empty lane or excessive input list gets
     * CP_INVALID, so no truncated lane is presented as a complete phone lane.
     */
    public static int[] cpLane(int[] result, int[] angles, int[] highlights, int status) {
        return DLanesBridge.cpAngles(result, status, angles, highlights);
    }

    /** CarPlay: u.applyLanes, frame complete, before updateLaneInfo. */
    public static void packCarPlayLanes(byte[] frame, int[] status, int[] arrow0, int[] arrow1, int[] arrow2) {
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
        byte[] out = frame.clone();
        int reason = DLanesBridge.cpFrame(out, status, arrow0, arrow1, arrow2);
        if (reason < 0) return null;
        if (reason > 0) {
            try { if (reason != 9) DanpungLog.cpStop(8, reason); }
            catch (Throwable ignored) { }
            return clearFrame(frame);
        }
        return java.util.Arrays.equals(frame, out) ? null : out;
    }


    /**
     * Logs a decoded frame to logcat and the rolling file. Identical frames are counted, not repeated. The raw bytes
     * only serve that comparison: USB export withholds any row with a run of 40 letters or digits.
     */
    public static void capture(String source, String caller, int mode, byte[] frame) {
        capture(source, caller, mode, frame, null, "");
    }

    private static void flush(String source, String caller, int repeats) {
        if (repeats > 0)
            write(source, stamp() + " src=" + source + " caller=" + caller + " repeat=" + repeats + " same-frame");
    }

    public static synchronized void capture(String source, String caller, int mode, byte[] frame, byte[] after,
                                            String extra) {
        try {
            if (!DanpungLog.on()) {
                return;
            }
            syncLogState(source);
            String key = source + "|" + caller;
            String value = extra == null ? "" : extra;
            int[] history = REPEATS.get(key);
            // Seven receipt words, then two bounded frame prefixes and lengths.
            if (history == null) REPEATS.put(key, history = new int[137]);
            history[5]=mode;
            history[6]=value.equals(LAST.get(key))?1:0;
            int plan = DLanesBridge.capture(frame,after,history);
            if (plan < 0) return;
            flush(source, caller, history[2]);
            if (plan == 0) return;
            LAST.put(key, value);
            history[3] = 1;
            StringBuilder line = new StringBuilder();
            line.append(stamp()).append(" src=").append(source).append(" caller=").append(caller)
                    .append(" mode=").append(mode).append(' ').append(decode(frame));
            if (after != null) line.append(' ').append(decodeOut(after));
            if (extra != null) {
                line.append(extra);
            }
            String text = line.toString();
            if (plan == 1) Log.i(TAG, text);
            if (write(source, text)) history[3] = 0;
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

    static String decode(byte[] f) { return DLanesCodec.describe(6, f); }
    static String decodeOut(byte[] f) { return DLanesCodec.describe(7, f); }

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

    /**
     * Short boot id: wall time can be wrong after boot, so it ties a file to one boot. Empty if unreadable.
     * boot_id= in seg.meta starts with the same digits, and build= there names the release. No release label
     * belongs in this class: it would change every porter rule file of three apps with each version.
     */
    private static String bootField() {
        try {
            byte[] id=NativeFiles.prefix(new File("/proc/sys/kernel/random/boot_id"),8);
            return id.length==8 ? " boot="+new String(id,"US-ASCII") : "";
        } catch(Throwable unavailable){return "";}
    }

    private static byte[] sessionHeader(String source) throws java.io.IOException {
        return (stamp() + " session pid=" + Process.myPid() + " uid=" + Process.myUid()
                + " src=" + source + bootField() + "\n").getBytes("UTF-8");
    }

    private static synchronized boolean write(String source, String line) {
        if (!DanpungLog.on()) return false;
        synchronized (DanpungLog.WRITER) {
            return append(source, line);
        }
    }

    /** All handles in this method are closed before the generation watcher can ACK. */
    private static boolean append(String source, String line) {
        try {
            DanpungLog.prepareFile();
            if (!DanpungLog.on()) {
                return false;
            }
            File dir = new File(root + packageFor(source) + "/files");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                DanpungLog.fileClosed(false);
                warn("cannot create " + dir);
                return false;
            }
            File file = logFile(source);
            boolean known = HEADER_WRITTEN.contains(source);
            // Every new file starts with a header: first write of a process or generation, rotation, collect.
            byte[] head = !known || !file.exists() ? sessionHeader(source) : NO_HEADER;
            byte[] body = (line + "\n").getBytes("UTF-8");
            int rotation = DLanesBridge.guidance(173,new int[]{head.length,body.length},
                    file.length(),file.exists() ? 1 : 0);
            if (rotation < 0) { DanpungLog.fileClosed(false); return false; }
            if (rotation != 0) {
                File old = new File(dir, file.getName() + ".1");
                if ((!old.exists() || old.isFile()) && file.renameTo(old)) {
                    if (head.length == 0) head = sessionHeader(source);
                } else {
                    warn("cannot rotate " + file);
                    // Keep appending within a fixed budget and retry rotation on
                    // the next write. Detailed logcat continues even at this cap.
                    if (rotation == 2) { DanpungLog.fileClosed(false); return false; }
                }
            }
            byte[] text = body;
            if (head.length > 0) {
                text = new byte[head.length + body.length];
                System.arraycopy(head, 0, text, 0, head.length);
                System.arraycopy(body, 0, text, head.length, body.length);
            }
            NativeFiles.Store.stream(file, text, text.length, true, false);
            DanpungLog.fileClosed(true);
            HEADER_WRITTEN.add(source);
            return true;
        } catch (Throwable t) {
            DanpungLog.fileClosed(false);
            warn(String.valueOf(t));
            return false;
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
