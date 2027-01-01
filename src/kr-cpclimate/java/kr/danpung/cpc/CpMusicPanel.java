// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.lang.reflect.Method;
import static kr.danpung.dnative.DCarPlayBridge.*;

/** Owns only the stock DiPOMUSIC panel while the phone has a live S2 gauge.
 * The service replaces the entire parameter object. Always fetch it anew,
 * including during rollback. Never touch global volume, routing or mute. */
class CpMusicPanel implements Runnable {
    private static final String CLAIM = "sys.danpung.cpvol";
    private static final String OWNER = "v1-14";
    private static final int STREAM = 14;
    // TD-069: off until the car test compares both gauges. Turn on to hide the
    // car's popup again. While off, only a marker that is still set is restored.
    private static final boolean HIDE_POPUP = false;
    private static final Object LOCK = new Object();
    private static volatile int requested;
    // Native session whose music gauge the phone shows now, 0 for none.
    private static volatile int gauge;
    // TD-069: a popup that closes is still the car's top task when CarPlay comes back, and no event tells when it is
    // gone. So the question is repeated 0.2, 0.4 ... 12.8 s after the last event, then never. Android's idle limit is 10 s.
    private static volatile boolean behind;
    private static final int[] retry = new int[4];
    private static volatile Thread worker;

    static boolean supported(String build) {
        // The two fields absent from the Parcel are -1 for music on these
        // revisions. A different service implementation needs its own audit.
        if (build == null || build.length() > 91) return false;
        int[] fields = new int[build.length()];
        for (int i=0; i<fields.length; i++) fields[i] = build.charAt(i);
        return vehicle(122,0,0,0,fields,0,0) == 1;
    }

    /** Non-blocking invalidation, also safe under the VehicleState monitor. */
    static void changed() {
        synchronized (retry) { retry[0] = 1; }
        int active = requested;
        if (active == 0 || panelEvent(SIGNAL, 0) < 0 || worker != null) return;
        // The session callback can precede a usable native bridge. Only a
        // subsequent real event may restart that reader, never a retry loop.
        synchronized (LOCK) {
            if (requested == active && worker == null) request(active);
        }
    }

    /** May run inside a service callback. No Binder call or worker join here. */
    static void request(int ticket) {
        synchronized (LOCK) {
            if (requested != ticket) {
                gauge = 0;
                behind = false;
                synchronized (retry) { retry[0] = 1; }
            }
            requested = ticket;
            if (worker != null) {
                panelEvent(SIGNAL, 0);
                return;
            }
            if (ticket == 0 && !OWNER.equals(DanpungClimate.prop(CLAIM))) return;
            try {
                worker = new Thread(new CpMusicPanel(), "danpung-cp-volume");
                worker.setDaemon(true);
                worker.start();
            } catch (Throwable unavailable) {
                worker = null;
            }
        }
    }

    /** The worker's latest verdict on screen and audio ownership. No lock,
     * property or Binder call, so the volume reader may ask on every pass. */
    static boolean gaugeShown(int nativeSession) {
        return nativeSession != 0 && gauge == nativeSession;
    }

    /** The reader and callback share only retry words. No signal, property
     * read or Binder transaction happens under that monitor. */
    static void again(long now) {
        synchronized (retry) {
            if (vehicle(114,behind?1:0,0,0,retry,now,0) != 1) return;
        }
        panelEvent(SIGNAL,0);
    }

    private void publish(int gate, int media) {
        synchronized (LOCK) {
            int action=vehicle(117,panel[0],requested,DanpungClimate.healthyTicket,null,gate,0);
            gauge = action == 1 ? media : 0;
            behind = action == 2;
        }
    }

    /** Reflection adapter for the stock stream parameter. */
    static final class Port {
        // The Binder handle may be replaced. Cache only the immutable API
        // descriptors and instantiate the manager for each transaction.
        private static final Object[] NONE = new Object[0];
        private final java.lang.reflect.Constructor<?> constructor;
        private final Class<?> parameter;
        private final Method read, write, hidden, change;
        private final Method name, type, group, channel, volume;

        Port() throws Exception {
            Class<?> manager = Class.forName("com.hkmc.media.MicomAudioManager");
            parameter = Class.forName("com.hkmc.media.StreamTypeParameter");
            constructor = manager.getConstructor();
            read = manager.getMethod("getStreamTypeParameter", Integer.TYPE);
            write = manager.getMethod("setStreamTypeParameter", Integer.TYPE, parameter);
            hidden = parameter.getMethod("isNotShowVolume");
            change = parameter.getMethod("setNotShowVolume", Boolean.TYPE);
            name = parameter.getMethod("getName");
            type = parameter.getMethod("getType");
            group = parameter.getMethod("getTypeGroup");
            channel = parameter.getMethod("getChannel");
            volume = parameter.getMethod("getVolumeGroup");
        }

        private Object current(Object service) throws Exception {
            Object p = read.invoke(service, STREAM);
            if (p == null || p.getClass() != parameter || vehicle(123,0,0,0,new int[] {
                    "DiPOMUSIC".equals(name.invoke(p, NONE)) ? 1 : 0, (Integer)type.invoke(p, NONE),
                    (Integer)group.invoke(p, NONE), (Integer)channel.invoke(p, NONE),
                    (Integer)volume.invoke(p, NONE) },0,0) != 1)
                throw new IllegalStateException("unexpected music parameter");
            return p;
        }
        boolean marked() { return OWNER.equals(DanpungClimate.prop(CLAIM)); }
        boolean mark(boolean value) {
            String expect = value ? OWNER : "";
            DanpungClimate.setProp(CLAIM, expect);
            return expect.equals(DanpungClimate.prop(CLAIM));
        }
        private static final int INITIAL=5, OWNER_CHECK=6, READY=7, CONFIRM=8, CLAIM_HIDE=9,
                FRESH=10, WRITE=11, CLEAR=12, CANCEL=13, FOREIGN=14;
        int apply(boolean hide, CpMusicPanel gate) throws Exception {
            int stage=0, value=marked()?1:0;
            Object service=null, p=null;
            for (;;) {
                stage=vehicle(149,stage,hide?1:0,value,null,0,0);
                if (stage<=FAILED) return stage<0?FAILED:stage;
                switch (stage) {
                case INITIAL: case CONFIRM: case FRESH:
                    if (service==null) service=constructor.newInstance(NONE);
                    p=current(service);
                    value=(Boolean)hidden.invoke(p,NONE)?1:0;
                    if (stage==FRESH && marked()) value|=4;
                    if (stage!=INITIAL && hide && gate.current()) value|=2;
                    break;
                case OWNER_CHECK: value=marked()?1:0; break;
                case READY: value=gate.ready()?1:0; break;
                case CLAIM_HIDE: case CLEAR: case CANCEL: case FOREIGN:
                    value=mark(stage==CLAIM_HIDE)?1:0;
                    break;
                case WRITE:
                    change.invoke(p,hide);
                    write.invoke(service,STREAM,p);
                    // A missing reply leaves the marker for the next restoration.
                    value=(Boolean)hidden.invoke(current(service),NONE)?1:0;
                    break;
                default: return FAILED;
                }
            }
        }
    }

    static final int IDLE = 0, HIDDEN = 1, RESTORED = 2, EXISTING = 3, FAILED = 4;
    private Port port;
    private static Class<?> owner;
    private static final int CHANGE = 1, LAYOUT = 2;
    private final int[] panel = new int[4]; // ticket, native media, visible state, attempts
    private int step(int event, int reply, int next, int media) {
        return vehicle(143, event, reply, HIDE_POPUP ? 1 : 0, panel, next, media);
    }
    private int lastEvent = -1;
    // State changes only. 5 = waiting for media, 6 = S2 not confirmed,
    // 7 = no safe foreground/audio ownership, 8 = unverified stock build.
    private int waitReason;
    // Why the volume reader may not follow the car now. 0 = it may, 5 and 6 as
    // above, 10 = no answer, 10 + n = DanpungProjectionOwner.volumeGate().
    private int lastGate = -1;
    // Every condition holds but HIDE_POPUP is off. The recorder accepts only
    // ev 0..8, so this state has a line of its own.
    private static final int SHOWN = 9;

    private void note(int event) {
        if (event != lastEvent) {
            lastEvent = event;
            DanpungClimate.log(event == SHOWN ? "cpvolshow v=1 hide=0 stream=14"
                    : "cpvol v=1 ev=" + event + " stream=14");
        }
    }

    // A new event during an OEM call cancels a pending hide. The next pass
    // sees both the updated Java state and the Rust publication.
    boolean current() {
        return panel[0] != 0 && requested == panel[0] && DanpungClimate.healthyTicket == panel[0]
                && panelEvent(QUIET, panel[1]) == 1;
    }

    boolean ready() {
        return eligible(DanpungClimate.mediaGeneration(panel[0]));
    }

    private boolean eligible(int delivery) {
        if (!delivered(delivery)) return false;
        boolean allowed = Boolean.TRUE.equals(ask("allowMusicPanel"));
        // Foreground lookup calls into the stock service. Re-read both owners.
        return delivered(DanpungClimate.mediaGeneration(panel[0])) && allowed;
    }
    private boolean delivered(int delivery) {
        waitReason = 5;
        if (vehicle(115,panel[0],requested,DanpungClimate.healthyTicket,null,delivery,panel[1])!=7)
            return false;
        waitReason = 6;
        if (!CpLayoutDiag.wirelessSession() || panelEvent(MATCH,panel[1])!=1) return false;
        waitReason = 7;
        return true;
    }

    private static Object ask(String verdict) {
        try {
            if (owner == null) owner = Class.forName("com.ev6.cpwl.DanpungProjectionOwner");
            return owner.getMethod(verdict).invoke(null);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    /** TD-069. The phone's gauge is on the screen, whoever plays the music. Only the popup needs the music as well. */
    private int gate() {
        if (waitReason != 7) return waitReason;
        int why = askGate();
        return delivered(DanpungClimate.mediaGeneration(panel[0])) ? why : waitReason;
    }

    /** 0, 10 without an answer or 10 + n. Asks the car's services, so never from a callback or under a lock. */
    static int askGate() {
        Object why = ask("volumeGate");
        return vehicle(116,why instanceof Integer ? (Integer)why : -1,0,0,null,0,0);
    }

    private int apply(boolean hide) {
        try {
            if (port == null) port = new Port();
            return port.apply(hide, this);
        } catch (Throwable unavailable) {
            return FAILED;
        }
    }

    // Retry only an actual failed transaction. An indeterminate write keeps
    // the boot marker for the next event or attach. No periodic recovery.
    private boolean release() {
        if (!OWNER.equals(DanpungClimate.prop(CLAIM))) return true;
        for (int i = 0; step(5, i, 0, 0) == 1; i++) {
            int result = apply(false);
            note(result);
            if (result != FAILED) return true;
        }
        return false;
    }

    private void reconcile(int next) {
        int media = next == 0 ? 0 : DanpungClimate.mediaGeneration(next);
        int action = step(0, 0, next, media);
        while (action > 0) {
            switch (action) {
            case 1: case 6:
                action = step(action == 1 ? 1 : 4, release() ? 1 : 0, next, media);
                break;
            case 2:
                boolean phone = eligible(media);
                int gate = phone ? 0 : gate();
                publish(gate, media);
                if (gate != lastGate) {
                    lastGate = gate;
                    DanpungClimate.log("cpvolgate v=1 why=" + gate);
                }
                action = step(2, phone ? 1 : 0, next, media);
                break;
            case 3:
                release();
                note(SHOWN);
                return;
            case 4:
                if (next != 0) note(waitReason);
                release();
                return;
            case 5:
                if (!current()) return;
                int result = apply(true);
                note(result);
                action = step(3, result, next, media);
                break;
            default: return;
            }
        }
    }

    @Override public void run() {
        int observed = requested;
        boolean supported = false;
        boolean interruptedRead = false;
        try {
            supported = supported(DanpungClimate.prop("ro.build.product"));
            if (!supported) note(8);
            int events = panelEvent(DRAIN, 0) | CHANGE;
            for (;;) {
                observed = requested;
                if (observed == 0 || events < 0) {
                    interruptedRead = events < 0;
                    if (supported) release();
                    return;
                }
                if (supported && (events & CHANGE) != 0) reconcile(observed);
                if ((events & LAYOUT) != 0) CpLayoutDiag.recheck();
                events = panelEvent(WAIT, 0);
            }
        } catch (Throwable unavailable) {
            note(FAILED);
            if (supported) release();
        } finally {
            synchronized (LOCK) {
                worker = null;
                gauge = 0;
                behind = false;
                // A signal may have seen this worker while the bridge was
                // recovering. Leave any undelivered bits for its replacement.
                if (requested != 0 && (requested != observed
                        || (interruptedRead && panelEvent(PENDING, 0) == 1))) request(requested);
            }
        }
    }
}
