package kr.danpung.dnative;

import java.io.File;
import java.io.IOException;

/** 네 앱이 같은 JNI ABI를 쓰되 적재 및 세션 실패 기록은 앱별로 격리한다. */
public final class DLanesBridge {
    private DLanesBridge() {}

    private static native int nativeAbiVersion();
    private static native int nativeFrames(int op,byte[] src,byte[] dst,int[] words,int a,int b,int c,int d);
    private static native int nativeTiming(int kind,int op,byte[] src,int[] words,int value,long now,long other);
    private static native int nativeEncodeCpFrame(byte[] frame, int[] status, int[] a, int[] b, int[] c);
    private static native int nativeCpJunction(int[] request, int[] set);
    private static native boolean nativeCpAngles(int old, int status, int[] normal, int[] marks, int[] row);
    private static native int nativeGuidance(int operation, int[] state, long now, long aux);

    // 같은 프로세스 내 스레드 간 FileChannel.lock() 중첩(OverlappingFileLockException)을 직렬화한다.
    private static final Object FILE_LOCK = new Object();
    private static Platform platform = new Platform();
    private static String boot;
    private static String state = "new";
    private static boolean loaded;
    private static boolean broken;
    private static boolean resetEstimate = true;
    private static boolean checked;
    private static long lastCheckMs;
    private static boolean session;
    private static final NativeFiles.Health HEALTH = new NativeFiles.Health(DLanesBridge.class, FILE_LOCK);

    // Android Context 없이 사용하는 경로와 호스트 시험의 주입 지점.
    static class Platform extends NativeFiles {
        File data = new File("/data/data");

        Platform() { super("d_lanes."); }

        void report(String key, String value) throws Exception {
            Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                    .invoke(null, key, value);
        }

        @Override void loading(){changeState("loading");}

        boolean libraryPresent() {
            return new File("/system/lib/libDLanes.so").isFile();
        }

        int loadAbi() {
            System.load("/system/lib/libDLanes.so");
            return nativeAbiVersion();
        }
    }

    private static String role(String pkg) {
        if ("com.google.android.projection.sink".equals(pkg)) return "gpm";
        if ("com.daudio.app.dipo".equals(pkg)) return "dipo";
        if ("com.tcc.iap2server".equals(pkg)) return "iap2";
        return "com.mnsoft.navi".equals(pkg) ? "navi" : null;
    }

    private static String packageName() throws IOException {
        String pkg = platform.processName();
        int colon = pkg.indexOf(':');
        return colon >= 0 ? pkg.substring(0, colon) : pkg;
    }

    // Last observed state for this boot. Never use the diagnostic to admit a load.
    private static void changeState(String next) {
        if (state.equals(next)) return;
        state = next;
        try {
            String id = role(packageName());
            if (id != null) platform.report("sys.danpung.d.lanes." + id, next);
        } catch (Throwable ignored) { /* diagnostics must not affect the fuse */ }
    }

    private static boolean appDirectory() throws IOException {
        String pkg = packageName();
        if (role(pkg) == null) return false;
        String id = platform.identify(platform.data, pkg);
        if (id == null) return false;
        boot = id;
        return true;
    }

    private static boolean disabled() {
        return platform.switchedOff("DLanes.off");
    }

    private static void initialize() throws IOException {
        if (!platform.libraryPresent() || !appDirectory()) {
            changeState("absent");
            return;
        }
        int result=platform.load(FILE_LOCK,boot,false,false,false);
        if(result==NativeFiles.FUSED){changeState("fused");return;}
        loaded=result==NativeFiles.READY;
        broken=!loaded;
        changeState(loaded?"on":"absent");
    }

    private static synchronized boolean enabled(boolean hotPath) {
        if (broken) return false;
        long nowMono = platform.monoMs();
        if (hotPath && checked && NativeFiles.recent(nowMono, lastCheckMs)) {
            return loaded && "on".equals(state);
        }
        lastCheckMs = nowMono;
        checked = true;
        if (disabled()) {
            changeState("off");
            return false;
        }
        if (hotPath && loaded && "on".equals(state)) return true;
        if (loaded) {
            try {
                changeState(!platform.mayLoad(boot,true,true) ? "fused" : "on");
            } catch (Throwable ignored) {
                // 일시적 파일 경합/I/O 오류는 이미 적재된 브리지를 absent로 강등하지 않는다.
            }
            return "on".equals(state);
        }
        try {
            initialize();
        } catch (Throwable failure) {
            changeState("absent");
        }
        return "on".equals(state);
    }

    static synchronized String state() {
        enabled(false);
        return state;
    }

    private static synchronized void nativeFailed() {
        broken = true;
        changeState("absent");
    }

    private static final int HINT=3, AA=4, DIRECTIONS=5, EXITS=7, CP=8, INFO=9, DATA=10, CAPTURE=11;

    static int frame(int op,byte[] src,byte[] dst,int[] words,int a,int b,int c,int d) {
        if (enabled(true)) {
            try { return nativeFrames(op,src,dst,words,a,b,c,d); }
            catch (Throwable failure) { nativeFailed(); }
        }
        if (op == DATA) return -9;
        return op == EXITS || op == HINT || op == DIRECTIONS ? 0 : -1;
    }

    private static int timed(int kind,int op,byte[] src,int[] words,int value,long x,long y) {
        if (enabled(true)) {
            try { return nativeTiming(kind,op,src,words,value,x,y); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return kind == 3 ? -2 : -1;
    }

    public static int tunnelMotion(int[] frame, int op, int value, long at, long now) {
        return timed(3,op,null,frame,value,at,now);
    }

    public static boolean cpJunction(int[] request, int[] set) {
        if (request != null && request != set && enabled(true)) {
            try { return nativeCpJunction(request, set) == 1; }
            catch (Throwable failure) { nativeFailed(); }
        }
        return false;
    }

    /** Zero indicates unavailable or incomplete geometry. */
    public static int cpLaneRecord(byte[] blob, int[] scratch) {
        return blob==null || scratch==null ? -1 : frame(CP,blob,null,scratch,0,0,0,0);
    }

    public static int stockState(int op, byte[] frame, int meters, long now) {
        return timed(1,op,frame,null,meters,now,0);
    }

    public static synchronized int laneEstimate(int op, byte[] frame, int[] sample, long now, long stockAt) {
        int result=timed(2,op|(resetEstimate?256:0),frame,sample,0,now,stockAt);
        resetEstimate=result<0;
        return result;
    }

    public static int[] property(String value, int prefix) {
        if (value == null || value.length() > 91 || prefix < 0 || prefix > 128 - value.length()) return null;
        int[] data = new int[prefix + value.length()];
        copyProperty(value, data, prefix);
        return data;
    }

    public static int copyProperty(String value, int[] data, int prefix) {
        if (value == null || value.length() > 91) return 0;
        for (int i = 0; i < value.length(); i++) data[prefix + i] = value.charAt(i);
        return value.length();
    }

    /** One journal per lane producer, owned by the calling VM monitor. */
    public static int capture(byte[] before, byte[] after, int[] history) {
        return frame(CAPTURE,before,after,history,0,0,0,0);
    }

    public static int guidance(int op, int[] words, long now, long aux) {
        if (enabled(true)) {
            try { return nativeGuidance(op, words, now, aux); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    /** The 30-word header belongs to the caller. The remaining 98 words
     * carry a bounded US-ASCII reply, four octets per little-endian word. */
    public static String line(int op, int[] words, long now, long aux) {
        // An optional per-app trace journal starts after the transfer window.
        if (words == null || (words.length != 128 && !(op==91 && words.length==1028)
                && !(op==126 && words.length==308))) return null;
        int n = guidance(op, words, now, aux);
        return n <= 392 ? packedText(words, 30, n) : null;
    }

    public static String packedText(int[] words, int start, int n) {
        if (n <= 0 || start < 0 || start > words.length || n > (words.length - start) * 4L) return null;
        byte[] text = new byte[n];
        for (int i = 0; i < n; ++i) text[i] = (byte)(words[start + (i >>> 2)] >>> ((i & 3) << 3));
        try { return new String(text, "US-ASCII"); }
        catch (java.io.UnsupportedEncodingException invalid) { return null; }
    }

    public static int laneInfo(byte[] layout, byte[] shown, int[] rows) {
        return layout==null || shown==null ? -1 : frame(INFO,layout,shown,rows,0,0,0,0);
    }

    public static int stockDirections(byte[] frame) {
        return frame==null || frame.length<67 ? 0 : frame(DIRECTIONS,frame,null,null,0,0,0,0);
    }

    public static byte[] aaFrame(int[] words, int kind, int pool, int end, int span) {
        byte[] result = new byte[81];
        return frame(AA,null,result,words,kind,pool,end,span)==1 ? result : null;
    }

    /** Only validated process, pid and start-time fields leave this adapter. */
    public static String[] writer(byte[] cmdline,byte[] stat)throws IOException {
        int n=laneData(8,1,cmdline,null);
        if(n<=0)return null;
        int span=laneData(8,2,stat,null);
        return span<=0?null:new String[]{new String(cmdline,0,n,"US-ASCII"),
                new String(stat,0,span>>>16,"US-ASCII"),new String(stat,span&1023,(span>>>10)&63,"US-ASCII")};
    }

    static int laneData(int op, int value, byte[] src, byte[] dst) {
        return frame(DATA,src,dst,null,op,value,0,0);
    }

    public static int[] cpAngles(int[] source, int status, int[] normal, int[] marks) {
        if (source != null && source.length >= 4 && enabled(true)) {
            int[] result = new int[4];
            try { if (nativeCpAngles(source[0], status, normal, marks, result)) return result; }
            catch (Throwable failure) { nativeFailed(); }
        }
        return source;
    }

    public static int cpFrame(byte[] copy, int[] status, int[] a, int[] b, int[] c) {
        if (enabled(true)) {
            try { return nativeEncodeCpFrame(copy, status, a, b, c); }
            catch (Throwable failure) { nativeFailed(); }
        }
        return -1;
    }

    public static synchronized void sessionStart() {
        if (session || !enabled(false)) return;
        try {
            if (!platform.armSession(boot,FILE_LOCK)) {
                changeState("fused");
                return;
            }
            session=true;
            HEALTH.watch(platform, "DLanes-health");
        } catch (Throwable ignored) {
            // 적재된 상태에서 가드 파일 I/O 실패로 nativeFailed()를 호출하지 않는다.
        }
    }

    public static synchronized void sessionHealthy() {
        try { if (session) platform.confirm(FILE_LOCK); } catch (Throwable ignored) { }
    }

    public static synchronized void sessionEnd() {
        if (session) platform.endSession(FILE_LOCK);
        session=false;
        DLanesBridge.class.notifyAll();
    }
}
