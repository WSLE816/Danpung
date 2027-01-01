package kr.danpung;

import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import kr.danpung.usbexisting.WirelessPolicy;
import kr.danpung.dnative.DLanesBridge;

import java.io.File;
import java.util.HashSet;

/**
 * One instance per projection process. Titles are compared in memory only.
 * Touch entry points (cpTouch/cpTouchPad/aaTouch) only store the volatile touchAt and never take the CP/AA monitor,
 * so they cannot contend with the OEM touch dispatch thread. A daemon joins and writes the latest ring snapshot
 * outside the playback monitor.
 */
public final class DanpungMediaPopup implements DanpungSnapshot.Sink {
    private static final DanpungMediaPopup CP = new DanpungMediaPopup();
    private static final DanpungMediaPopup AA = new DanpungMediaPopup();
    private static final int SNAPSHOT = 20, KEY = 21, LENGTH = 22, CLOCK = 23, REWIND = 24,
            CLASSIFY = 25, DECIDE = 26, DELIVERED = 27;
    private static final int HOOK_DECIDE = 1, HOOK_KEY = 2, HOOK_INGRESS = 3, HOOK_GATE = 4;
    private static final int RING_SLOTS = 16;
    private static final String OPTION = "persist.danpung.media.autopopup";
    private static final String RING_FILE = "danpung-media.ring";
    private static final String RING_TMP = ".danpung-media.ring.tmp";
    private static final String RING_PREV = "danpung-media.ring.prev";
    private static final Object RING_IO = new Object();
    private static final DanpungSnapshot writer =
            new DanpungSnapshot("Danpung-MediaRing", RING_IO, CP, AA);
    /** Package data root; only host file tests override it. */
    static String dataRoot = "/data/data/";

    // Header, private native predictor, then eight presentation/receipt words.
    private final int[] mediaState = new int[64];
    private final String[] ring = new String[RING_SLOTS];
    private final int[] journal = {0, 0, 0, -1};
    /** dataRoot#src keys whose pre-existing ring was already rotated to .prev in this process (RING_IO only). */
    private final HashSet<String> rotatedRoots = new HashSet<String>();
    private String title, lastNonEmptyTitle, player;
    private volatile long touchAt;

    DanpungMediaPopup() { clear(); }

    synchronized void clear() {
        title = lastNonEmptyTitle = player = null;
        touchAt = -1;
        int serial=mediaState[11]+1;
        java.util.Arrays.fill(mediaState, 0);
        mediaState[11]=serial;
    }

    private int step(int event,int facts,int source,int state,long now,long value) {
        long touch = touchAt;
        mediaState[0] = (int)(touch >>> 32);
        mediaState[1] = (int)touch;
        int status=(int)WirelessPolicy.evaluate(event,facts,source,state,mediaState,now,value);
        if (status < 0) clear();
        return status;
    }

    synchronized void key(boolean prev, long now) { step(KEY,prev?8:0,0,0,now,0); }
    void touch(long now) { touchAt = now; }
    synchronized void length(long millis, long now) { step(LENGTH,0,0,0,now,millis); }
    synchronized void clock(long millis, boolean running, long now) { step(CLOCK,bit(running),0,0,now,millis); }
    private boolean isSameTitle(String next) { return next != null && next.equals(lastNonEmptyTitle); }

    private int onTitle(int op,String next,int flags,int source,int state,long now,long length) {
        int action=step(op,flags,source,state,now,length);
        if (action < 0) return 0;
        if (mediaState[61]==1) title=lastNonEmptyTitle=next;
        else if (mediaState[61]==2) title="";
        return action;
    }

    synchronized int change(String next, long newLength, boolean confirmed, boolean active, long now) {
        return onTitle(CLASSIFY,next,WirelessPolicy.bits(next==null||next.length()==0,
                isSameTitle(next),confirmed,active),0,0,now,newLength);
    }

    static boolean enabled(int kind, boolean auto) {
        return WirelessPolicy.decide(97, kind, bit(auto)) == 1;
    }

    private static boolean option(String name) {
        try { return SystemProperties.getInt(name, 0) == 1; }
        catch (RuntimeException unavailable) { return false; }
    }

    private static int bit(boolean yes) { return yes ? 1 : 0; }

    private void replayIfTurnedOnLocked(boolean logOn) {
        if (!logOn) return;
        int span = (int) WirelessPolicy.evaluate(28, DanpungLog.generation(), 0, 0, journal, 0, 0);
        if (span < 0) return;
        for (int i = 0; i < (span & 255); i++) {
            String row = ring[((span >>> 8) + i) % RING_SLOTS];
            if (row != null) Log.i("DanpungMedia", row);
        }
    }

    private synchronized boolean playback(int op,int src,int state,long millis,String owner) {
        if (owner != null) source(owner);
        int result=step(op,0,src,state,SystemClock.elapsedRealtime(),millis);
        try {
            if (journal[2]>0) replayIfTurnedOnLocked(DanpungLog.on());
        } catch (RuntimeException unavailable) { /* Diagnostics never affect playback. */ }
        return result==1;
    }

    private static String packageFor(int src) {
        return src == 1 ? "com.google.android.projection.sink" : "com.daudio.app.dipo";
    }

    @Override public void persist(String root, int src, String payload) {
        try {
            File dir = DanpungLog.privateFolder(root + packageFor(src));
            if (dir == null) return;
            String key = root + "#" + src;
            boolean rotate = !rotatedRoots.contains(key);
            if (DanpungLog.snapshot(dir, RING_FILE, RING_TMP, rotate ? RING_PREV : null, payload, false)
                    && rotate) rotatedRoots.add(key);
        } catch (Throwable unavailable) { /* Background diagnostics only. */ }
    }

    private void report(int hook, int raw, int cause, String text, boolean active, boolean input, boolean auto) {
        try {
            boolean logOn = DanpungLog.on();
            replayIfTurnedOnLocked(logOn);
            int[] row = java.util.Arrays.copyOf(mediaState, 128);
            System.arraycopy(journal, 0, row, 64, 4);
            int n = (int) WirelessPolicy.evaluate(920, hook, raw, cause, row,
                    WirelessPolicy.bits(this == CP, active, input, auto, logOn), text == null ? 0 : text.length());
            String both = DLanesBridge.packedText(row, 6, n);
            if (both == null) return;
            int slot = row[4], split = row[5];
            String v3 = both.substring(0, split);
            if (slot >= 0) {
                System.arraycopy(row, 0, journal, 0, 4);
                ring[slot] = v3;
                writer.submit(this, dataRoot, this == CP ? 2 : 1, ring, journal[0]);
            }
            if (logOn) {
                Log.i("DanpungMedia", both.substring(split));
                Log.i("DanpungMedia", v3);
            }
        } catch (RuntimeException unavailable) { /* Diagnostics never affect cluster output. */ }
    }

    private synchronized boolean decide(int src, int raw, String next, long length, boolean manual,
                                        boolean active, int state) {
        long now=SystemClock.elapsedRealtime();
        boolean auto = option(OPTION);
        int facts=WirelessPolicy.bits(next==null||next.length()==0,isSameTitle(next),manual,active,auto);
        int action=onTitle(DECIDE,next,facts,src,state,now,length);
        boolean input = (action & 256) != 0;
        // Check the OEM focus owner only when requested by the native gate.
        if ((action & 512) != 0) {
            int ticket=mediaState[11];
            boolean near=option("persist.danpung.nav.focus") && DanpungStandard.mediaFocus(src,now);
            int done=step(DELIVERED,WirelessPolicy.bits(option(OPTION),near),0,0,
                    SystemClock.elapsedRealtime(),ticket);
            if (done==2) return false;
            input=done==1;
        }
        report(HOOK_DECIDE, raw, action & 255, next, active, input, auto);
        return input;
    }

    private synchronized void observeKey(boolean prev) {
        key(prev, SystemClock.elapsedRealtime());
        report(HOOK_KEY, 0, 0, title, true, false, option(OPTION));
    }

    public static void cpReset() { CP.clear(); }

    /** Called for each stock title entry, before power, source, display and cluster gates. */
    public static void cpIngress(int raw) {
        synchronized (CP) {
            long now = SystemClock.elapsedRealtime();
            CP.step(SNAPSHOT,0,2,raw,now,0);
            CP.report(HOOK_INGRESS, raw, 0, CP.title, false, false, option(OPTION));
        }
    }

    public static void cpPhysicalKey(boolean prev) { CP.observeKey(prev); }

    /** OEM touch thread: one volatile store, no monitor, no replay (the next media callback replays). */
    public static void cpTouch(boolean press) {
        if (!press) CP.touch(SystemClock.elapsedRealtime());
    }

    /** OEM touch-pad thread: one volatile store, no monitor, no replay. */
    public static void cpTouchPad(int state) {
        if (state == 0) CP.touch(SystemClock.elapsedRealtime());
    }

    public static void cpGate(int reason) {
        synchronized (CP) {
            long now = SystemClock.elapsedRealtime();
            CP.step(SNAPSHOT,0,0,0,now,0);
            CP.report(HOOK_GATE, -1, reason, CP.title, false, false, option(OPTION));
        }
    }

    public static void cpDuration(int millis) { CP.playback(LENGTH,0,0,millis,null); }
    public static void cpPosition(int millis) { CP.playback(CLOCK,3,0,millis,null); }
    public static boolean cpPositionRewind(int millis) { return CP.playback(REWIND,0,0,millis,null); }
    public static void cpPlaying(int state) { CP.playback(CLOCK,2,state,-1,null); }

    public static boolean cpTitle(String title, int source, boolean confirmed, boolean active, int state) {
        if (WirelessPolicy.decide(99,source)!=1) return false;
        return CP.decide(2,source,title,-1,confirmed,active,state);
    }

    public static void aaReset() { AA.clear(); }

    public static void aaKey(int keyCode, boolean down, int result) {
        int step = WirelessPolicy.decide(98, keyCode, bit(down), result);
        if (step>0) AA.observeKey(step==2);
    }

    /** InputSource.sendTouchEvent thread: one volatile store on UP/POINTER_UP, no monitor, no replay. */
    public static void aaTouch(int actionMasked) {
        if (actionMasked == 1 || actionMasked == 6) AA.touch(SystemClock.elapsedRealtime());
    }

    public static void aaPosition(int seconds) { AA.playback(CLOCK,3,0,seconds*1000L,null); }

    void source(String next) {
        int action = WirelessPolicy.decide(100, bit(next != null && !next.isEmpty()), bit(player!=null),
                bit(next!=null && next.equals(player)));
        if (action==2) clear();
        if (action>0) player=next;
    }

    public static void aaStatus(int state, String source, int seconds) {
        AA.playback(CLOCK,1,state,seconds*1000L,source);
    }

    public static boolean aaTitle(String title, int seconds, boolean manual, boolean active) {
        return AA.decide(1,1,title,seconds*1000L,manual,active,0);
    }
}
