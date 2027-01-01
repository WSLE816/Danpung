// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import kr.danpung.dnative.DCarPlayBridge;

/** TD-067. The music slider that CarPlay draws sets the car's real music volume with one stock call, as the knob does.
 * The phone's channel thread only leaves the newest value in SLOT. One worker makes the stock calls without holding a
 * lock of ours, reads the level back and tells the phone what the car has. Speed and step size are not limited. */
final class CpVolumeLink implements Runnable {
    // Rust returns a terminal status or requests one more stock operation.
    private static final int READ = 100, SET = 101, UNMUTE = 102, REPLACED = 103;
    private static final int STEPS = 0, MIN = 1, CURRENT = 2, TYPE = 3, MUTE = 4, GOAL = 5;
    private static final int STREAM = 14; // DiPOMUSIC. Its level is shared by all car media.
    private static final int GROUP = 4, LEVEL = 3, MINIMUM = 6, MAXIMUM = 7;
    private static final int POPUP = 1;   // As the knob: the car's popup stays visible.
    private static final int AV_OFF = 33, REAR_TALK = 55;
    private static int waitLeft(Drag drag,long now) {
        return DCarPlayBridge.vehicle(113,0,0,0,null,now,drag.arrived);
    }
    // From BUSY on the car refuses. SCREEN + n is DanpungProjectionOwner.volumeGate(), SCREEN alone means no answer.
    static final int OK = 0, GONE = 1, LATE = 2, BUSY = 3, MUTED = 4, QUIET = 5, UNREADABLE = 6, IGNORED = 7,
            FAILED = 8, UNKNOWN_RANGE = 9, SCREEN = 10;

    private static final class Drag {
        final VehicleState session;
        // Under SLOT.
        long iid, arrived;
        int phone;
        // Worker only.
        final int[] io = {0, 0, -1, 0, 0, -1, 0, 0, 0, 0, 0};
        int stream = -1;
        long sure;
        Drag(VehicleState session) { this.session = session; }
    }

    private static final class Want {
        final Drag drag;
        final int percent, turn;
        final long at;
        Want(Drag drag, int percent, int turn, long at) {
            this.drag = drag;
            this.percent = percent;
            this.turn = turn;
            this.at = at;
        }
    }

    private static final Object SLOT = new Object();
    private static Want slot;
    private static Drag newest;
    private static Thread worker;
    private static volatile int finger = -1;
    private Drag open;

    static boolean slider(long iid) { return DCarPlayBridge.vehicle(23, 0, 0, 0, null, iid, 0) == 1; }
    static boolean item(long iid) { return DCarPlayBridge.vehicle(23, 0, 0, 0, null, iid, 0) > 0; }
    static int cap(int steps) { return DCarPlayBridge.vehicle(20, steps, 0, 0, null, 0, 0); }
    static int step(int percent, int cap) { return DCarPlayBridge.vehicle(21, percent, cap, 0, null, 0, 0); }
    static int percent(int level, int steps) { return DCarPlayBridge.vehicle(22, level, steps, finger, null, 0, 0); }
    static int fingerPosition() { return finger; }

    static boolean offer(VehicleState session, long iid, int percent, int turn) {
        // The stock calls were read on these builds only.
        if (!CpMusicPanel.supported(DanpungClimate.prop("ro.build.product"))) return false;
        synchronized (SLOT) {
            if (worker == null) {
                try {
                    Thread t = new Thread(new CpVolumeLink(), "danpung-cp-slider");
                    t.setDaemon(true);
                    t.start();
                    worker = t;
                } catch (Throwable unavailable) {
                    return false;
                }
            }
            long now = VehicleState.monoMs();
            if (newest == null || newest.session != session || waitLeft(newest,now)<=0) newest = new Drag(session);
            newest.iid = iid;
            newest.arrived = now;
            newest.phone++;
            slot = new Want(newest, percent, turn, now);
            finger = percent;
            SLOT.notifyAll();
            return true;
        }
    }

    @Override public void run() {
        try {
            for (;;) {
                while (work()) { }
                synchronized (SLOT) {
                    if (slot != null) continue;
                    if (open == null) {
                        SLOT.wait();
                    } else {
                        int left = waitLeft(open,VehicleState.monoMs());
                        if (left > 0) SLOT.wait(left);
                    }
                }
            }
        } catch (Throwable stopped) {
            // The next value from the phone starts another worker.
        } finally {
            synchronized (SLOT) { worker = null; }
        }
    }

    /** One value or the end of one drag. False when neither is due. */
    boolean work() {
        Want next;
        synchronized (SLOT) {
            next = slot;
            slot = null;
            if (next == null && (open == null || waitLeft(open,VehicleState.monoMs())>0)) return false;
        }
        Drag before = open;
        open = next == null ? null : next.drag;
        if (before != null && before != open) end(before);
        if (next != null) pass(next);
        return true;
    }

    private static void pass(Want w) {
        Drag d = w.drag;
        long begin = VehicleState.monoMs();
        int why;
        try {
            why = apply(w, d);
        } catch (Throwable broken) {
            why = FAILED;
            d.io[CURRENT] = -1;
            try { d.io[CURRENT] = new Stock().member(GROUP, LEVEL); } catch (Throwable again) { /* the regular sample tells it */ }
        }
        int plan = DCarPlayBridge.vehicle(124,1,why,0,d.io,VehicleState.monoMs(),begin);
        if (plan > 0) tell(d, d.session.volumeSettled(w.turn,
                (plan & 2) != 0 ? -1 : shown(d), (plan & 4) != 0));
    }

    private static int sample(Stock car) throws Exception {
        return (car.muted() ? 1 : 0) | (car.stacked(AV_OFF) ? 2 : 0);
    }

    private static int authorize(Stock car, Want w, int action) throws Exception {
        Drag d = w.drag;
        int facts = car.quiet() || car.stacked(REAR_TALK) ? 4 : 0;
        int gate = CpMusicPanel.askGate();
        if (car.member(GROUP, MAXIMUM) == d.io[STEPS] && car.member(GROUP, MINIMUM) == d.io[MIN]) facts |= 16;
        facts |= sample(car);
        if (car.stream() == d.stream) facts |= 8;
        // The last OEM query may run while a camera or a call takes the screen.
        // A late grant must never override an earlier veto.
        if (gate == 0) gate = CpMusicPanel.askGate();
        if (serves(d.session)) facts |= 32;
        long age = VehicleState.monoMs() - w.at;
        // Serialize the last decision with offer(). Never hold SLOT over a Binder call.
        synchronized (SLOT) {
            if (slot != null || newest != d) facts |= 64;
            return DCarPlayBridge.vehicle(26, action, facts, gate, d.io, age, 0);
        }
    }

    private static int apply(Want w, Drag d) throws Exception {
        if (!serves(d.session)) return GONE;
        Stock car = new Stock();
        int[] io = d.io;
        long now = VehicleState.monoMs();
        int action = DCarPlayBridge.vehicle(24, w.percent, 0, 0, io, now - w.at, d.sure == 0 ? -1 : now - d.sure);
        if (action == OK) return OK;
        if (action == LATE) {
            if (io[STEPS] <= 0) io[STEPS] = car.member(GROUP, MAXIMUM);
            io[CURRENT] = car.member(GROUP, LEVEL);
            return LATE;
        }
        if (action != READ) return FAILED;
        if (io[STEPS] <= 0) {
            io[STEPS] = car.member(GROUP, MAXIMUM);
            io[MIN] = car.member(GROUP, MINIMUM);
            io[MUTE] = car.muted() ? 1 : 0;
        }
        int stream = car.stream();
        if (stream != d.stream || io[TYPE] == 0) {
            io[TYPE] = car.type(stream);
            d.stream = stream;
        }
        io[CURRENT] = car.member(GROUP, LEVEL);
        action = DCarPlayBridge.vehicle(25, w.percent, sample(car), 0, io, VehicleState.monoMs() - w.at, 0);
        if (action == SET) {
            action = authorize(car, w, action);
            if (action != SET) return action < 0 ? FAILED : action;
            long call = VehicleState.monoMs();
            car.set(io[GOAL]);
            DCarPlayBridge.vehicle(124,0,0,0,d.io,VehicleState.monoMs(),call);
            d.sure = 0;
            io[CURRENT] = car.member(GROUP, LEVEL);
            action = DCarPlayBridge.vehicle(27, 0, 0, 0, io, 0, 0);
            if (action == UNMUTE) {
                action = authorize(car, w, action);
                if (action == UNMUTE) { car.unmute(); action = OK; }
            }
        }
        if (action == OK) d.sure = VehicleState.monoMs();
        return action < 0 ? FAILED : action;
    }

    private static void end(Drag d) {
        int shared = -1;
        int action = DCarPlayBridge.vehicle(124,2,0,d.stream,d.io,0,0);
        boolean again = action > 0 && (action & 1) != 0;
        try {
            if (serves(d.session)) {
                Stock car = new Stock();
                if (again) d.io[CURRENT] = car.member(GROUP, LEVEL);
                // Does the source that plays now have the same stored level? Depends on the car's audio revision.
                if (action > 0 && (action & 4) != 0)
                    shared = car.member(car.group(d.stream), LEVEL) == d.io[CURRENT] ? 1 : 0;
            } else {
                d.io[CURRENT] = -1;
            }
        } catch (Throwable unavailable) {
            d.io[CURRENT] = -1;
        }
        // A phone may ignore a correction while the finger is down. A drag with a value that the car did not take ends
        // with the car's level, or with the next regular reading if the car cannot be asked now.
        if (again) tell(d, d.session.volumeEnd(shown(d), (action & 2) != 0));
        int phone;
        long iid;
        synchronized (SLOT) {
            phone = d.phone;
            iid = d.iid;
            if (newest == d) newest = null; // Keep no phone that has left.
        }
        String report = DCarPlayBridge.vehicleReport(7, new int[] { (int)iid, phone, d.io[7],
                d.io[8], d.io[9], d.io[10], d.io[STEPS], d.stream, shared, d.session.mediaLane });
        if (report != null) DanpungClimate.log(report);
    }

    private static int shown(Drag d) { return d.io[CURRENT] < 0 || d.io[STEPS] <= 0 ? -1 : percent(d.io[CURRENT], d.io[STEPS]); }

    private static boolean serves(VehicleState session) {
        VehicleState.Car car = session.car;
        return car instanceof DCoreClimateClient && ((DCoreClimateClient)car).serves(session);
    }

    private static void tell(Drag d, List<VehicleState.Out> news) {
        VehicleState.Car car = d.session.car;
        if (!news.isEmpty() && car instanceof DCoreClimateClient) ((DCoreClimateClient)car).tell(d.session, news);
    }

    /** The public calls of the stock audio manager, the same on both registered firmwares. The service behind it can be
     * replaced, so there is one manager per pass. A missing service answers -1, 0 or false, never an exception. */
    private static final class Stock {
        private static final Object[] NONE = new Object[0];
        private static Constructor<?> create;
        private static Method member, stream, parameter, type, group, muted, quiet, stacked, set, mute;
        private final Object manager;

        Stock() throws Exception {
            if (create == null) {
                Class<?> m = Class.forName("com.hkmc.media.MicomAudioManager");
                Class<?> p = Class.forName("com.hkmc.media.StreamTypeParameter");
                member = m.getMethod("getVolumeGroupInfoMember", Integer.TYPE, Integer.TYPE);
                stream = m.getMethod("getCurrentStreamType");
                parameter = m.getMethod("getStreamTypeParameter", Integer.TYPE);
                type = p.getMethod("getType");
                group = p.getMethod("getVolumeGroup");
                muted = m.getMethod("getUserMuteState");
                quiet = m.getMethod("getRearSleepMode");
                stacked = m.getMethod("hasStreamTypeInAudioStack", Integer.TYPE);
                set = m.getMethod("setVolume", Integer.TYPE, Integer.TYPE, Integer.TYPE);
                mute = m.getMethod("setMuteStreams", Integer.TYPE, Integer.TYPE);
                create = m.getConstructor();
            }
            manager = create.newInstance(NONE);
        }
        int member(int group, int member) throws Exception {
            return (Integer)Stock.member.invoke(manager, group, member);
        }
        int stream() throws Exception { return (Integer)stream.invoke(manager, NONE); }
        /** 0 for a stream without parameters. No stock type is 0. */
        int type(int id) throws Exception {
            Object p = parameter.invoke(manager, id);
            return p == null ? 0 : (Integer)type.invoke(p, NONE);
        }
        int group(int id) throws Exception { return (Integer)group.invoke(parameter.invoke(manager, id), NONE); }
        boolean muted() throws Exception { return (Boolean)muted.invoke(manager, NONE); }
        boolean quiet() throws Exception { return (Integer)quiet.invoke(manager, NONE) == 1; }
        boolean stacked(int id) throws Exception { return (Boolean)stacked.invoke(manager, id); }
        void set(int level) throws Exception { set.invoke(manager, STREAM, level, POPUP); }
        void unmute() throws Exception { mute.invoke(manager, 0, 1); }
    }
}
