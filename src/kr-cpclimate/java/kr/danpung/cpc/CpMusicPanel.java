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
    private static final Object LOCK = new Object();
    private static volatile int requested;
    private static volatile Thread worker;

    static boolean supported(String build) {
        // The two fields absent from the Parcel are -1 for music on these
        // revisions. A different service implementation needs its own audit.
        return build != null && (build.endsWith(".V039.001.260902") || build.endsWith(".V040.001.261103"))
                && build.contains(".KOR.");
    }

    /** Non-blocking invalidation, also safe under the VehicleState monitor. */
    static void changed() {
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

    // Reflection keeps unavailable OEM APIs out of Dalvik's class verifier.
    // No numeric Binder transaction, global hideVolumeDisplay or simulated key.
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
            if (p == null || p.getClass() != parameter
                    || !"DiPOMUSIC".equals(name.invoke(p, NONE))
                    || !Integer.valueOf(21).equals(type.invoke(p, NONE))
                    || !Integer.valueOf(20).equals(group.invoke(p, NONE))
                    || !Integer.valueOf(1).equals(channel.invoke(p, NONE))
                    || !Integer.valueOf(4).equals(volume.invoke(p, NONE)))
                throw new IllegalStateException("unexpected music parameter");
            return p;
        }
        boolean marked() { return OWNER.equals(DanpungClimate.prop(CLAIM)); }
        boolean mark(boolean value) {
            String expect = value ? OWNER : "";
            DanpungClimate.setProp(CLAIM, expect);
            return expect.equals(DanpungClimate.prop(CLAIM));
        }
        // The stock manager absorbs RemoteException. Treat a missing reply
        // after a write as indeterminate and keep the recovery marker.
        int apply(boolean hide, CpMusicPanel gate) throws Exception {
            if (!hide && !marked()) return IDLE;
            Object service = constructor.newInstance(NONE);
            Object p = current(service);
            boolean before = (Boolean)hidden.invoke(p, NONE);
            if (before == hide) {
                if (hide) return EXISTING;
                return mark(false) ? RESTORED : FAILED;
            }
            if (hide) {
                if (marked() || !gate.ready()) return FAILED;
                // Screen/focus checks may block. Discard the earlier snapshot.
                p = current(service);
                if ((Boolean)hidden.invoke(p, NONE)) return EXISTING;
                if (!gate.current()) return IDLE;
                if (!mark(true)) return FAILED;
                // A return from Binder or a property write may have crossed a
                // disconnect. Release our marker before touching the service.
                if (!gate.current()) return mark(false) ? IDLE : FAILED;
            } else if (!marked()) return IDLE;
            change.invoke(p, hide);
            write.invoke(service, STREAM, p);
            if ((Boolean)hidden.invoke(current(service), NONE) != hide) return FAILED;
            if (hide) return HIDDEN;
            return mark(false) ? RESTORED : FAILED;
        }
    }

    static final int IDLE = 0, HIDDEN = 1, RESTORED = 2, EXISTING = 3, FAILED = 4;
    private Port port;
    private Method screen;
    private static final int CHANGE = 1, LAYOUT = 2;
    private int ticket, generation;
    private boolean showingPhone;
    private int lastEvent = -1;
    // State changes only. 5 = waiting for media, 6 = S2 not confirmed,
    // 7 = no safe foreground/audio ownership, 8 = unverified stock build.
    private int waitReason;

    private void note(int event) {
        if (event != lastEvent) {
            lastEvent = event;
            DanpungClimate.log("cpvol v=1 ev=" + event + " stream=14");
        }
    }

    // A new event during an OEM call cancels a pending hide. The next pass
    // sees both the updated Java state and the Rust publication.
    boolean current() {
        return ticket != 0 && requested == ticket && DanpungClimate.healthyTicket == ticket
                && panelEvent(QUIET, generation) == 1;
    }

    boolean ready() {
        return eligible(DanpungClimate.mediaGeneration(ticket));
    }

    private boolean eligible(int delivery) {
        waitReason = 5;
        if (ticket == 0 || requested != ticket || delivery == 0 || delivery != generation) return false;
        waitReason = 6;
        if (!CpLayoutDiag.wirelessSession() || panelEvent(MATCH, generation) != 1) return false;
        waitReason = 7;
        try {
            if (screen == null) screen = Class.forName("com.ev6.cpwl.DanpungProjectionOwner")
                    .getMethod("allowMusicPanel");
            return Boolean.TRUE.equals(screen.invoke(null)) && requested == ticket
                    && DanpungClimate.healthyTicket == ticket;
        } catch (Throwable unavailable) {
            return false;
        }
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
        showingPhone = false;
        if (!OWNER.equals(DanpungClimate.prop(CLAIM))) return true;
        for (int i = 0; i < 3; i++) {
            int result = apply(false);
            note(result);
            if (result != FAILED) return true;
        }
        return false;
    }

    private void reconcile(int next) {
        int media = next == 0 ? 0 : DanpungClimate.mediaGeneration(next);
        if (ticket != next || generation != media) {
            if (!release()) return;
            ticket = next;
            generation = media;
        }
        if (!eligible(media)) {
            if (next != 0) note(waitReason);
            release();
            return;
        }
        if (showingPhone || !current()) return;
        for (int i = 0; i < 3; i++) {
            int result = apply(true);
            note(result);
            showingPhone = result == HIDDEN || result == EXISTING;
            if (showingPhone || result != FAILED || !release() || !current()) return;
        }
    }

    // One consumer across reconnects. Rust coalesces interrupting events and
    // retains a wake arriving just before WAIT. Never hold LOCK across Binder
    // or block the DiPO callback thread waiting for this worker.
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
                // A signal may have seen this worker while the bridge was
                // recovering. Leave any undelivered bits for its replacement.
                if (requested != 0 && (requested != observed
                        || (interruptedRead && panelEvent(PENDING, 0) == 1))) request(requested);
            }
        }
    }
}
