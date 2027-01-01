// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import com.ev6.cpwl.DanpungProjectionOwner;
import com.hkmc.media.MicomAudioManager;
import java.io.File;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * TD-067. The phone's music slider sets the car. The real session, channel and slider worker against a stand-in for
 * the stock audio service. The clock is simulated and the worker runs on this thread, except in onItsOwnThread().
 */
public final class VolumeLinkTest {
    private static final long MEDIA = 2317L, SYSTEM = 2306L, MUTE = 2309L;
    private static int assertions;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        assertions++;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field f = type.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static final class Phone {
        final VolumeFollowTest.Car car;
        final CpVolumeLink link = new CpVolumeLink();
        VehicleState session;
        /** What the phone's slider shows now. */
        long shows;
        boolean ownThread;

        Phone(int steps) throws Exception {
            MicomAudioManager.reset();
            DanpungProjectionOwner.gate = 0;
            VolumeFollowTest.scale = steps;
            field(CpVolumeLink.class, "worker").set(null, new Thread());
            field(CpVolumeLink.class, "slot").set(null, null);
            field(CpVolumeLink.class, "newest").set(null, null);
            field(CpVolumeLink.class, "finger").setInt(null, -1);
            car = new VolumeFollowTest.Car();
            session = car.state[0];
            shows = session.toldLevel;
        }

        private void deliver(List<VehicleState.Out> out) {
            int before = car.told.size();
            car.lanes[1].deliver(session, out);
            if (car.told.size() > before) shows = car.last();
        }

        /** One value from the finger. Returns the phone's answer code. */
        long write(long iid, Object value) {
            int reads = MicomAudioManager.reads, sets = MicomAudioManager.sets;
            List<VehicleState.Out> out = car.answer("writeRequest", VehicleState.dict(iid, value));
            check(ownThread || (MicomAudioManager.reads == reads && MicomAudioManager.sets == sets),
                    "no stock call in the answer");
            Map<Object, Object> reply = VehicleState.map(OpackCodec.decode((byte[]) VehicleState.map(
                    OpackCodec.decode(out.get(0).message)).get("pluginData")));
            if (value instanceof Long && (iid == MEDIA || iid == SYSTEM)) shows = (Long) value;
            deliver(out);
            return OpackCodec.asLong(VehicleState.map(reply.get("errors")).get(iid));
        }

        boolean moves(long percent) { return write(MEDIA, percent) == VehicleState.WRITTEN; }

        /** The worker finishes everything that is due. */
        Phone settle() {
            int before = car.told.size();
            MicomAudioManager.lock = session;
            while (link.work()) { }
            MicomAudioManager.lock = null;
            if (car.told.size() > before) shows = car.last();
            return this;
        }

        void pass(long ms) {
            long until = car.now + ms;
            while (!car.script.isEmpty() && car.script.firstKey() <= until) {
                car.now = Math.max(car.now, car.script.firstKey());
                car.script.pollFirstEntry().getValue().run();
            }
            car.now = Math.max(car.now, until);
        }

        /** Time passes and the worker takes each value when it comes. */
        Phone play(long ms) {
            for (long end = car.now + ms; car.now < end; ) {
                settle();
                pass(1);
            }
            return settle();
        }

        /** 59 values a second, as measured in a car. */
        void drag(long from, final int first, final int last) {
            int n = Math.abs(last - first);
            for (int i = 0; i <= n; i++) {
                final long value = first + (last > first ? i : -i);
                car.at(car.now - car.begun + from + 17 * i, new Runnable() {
                    public void run() { write(MEDIA, value); }
                });
            }
        }

        void sample() { deliver(CpVehicleTelemetry.refresh(session)); deliver(session.levelAgain()); }

        String line() {
            String last = null;
            synchronized (car.log) {
                for (String row : car.log) if (row.startsWith("cpvolset ")) last = row;
            }
            return last;
        }

        void refused(int why, String what) {
            check(MicomAudioManager.sets == 0 && MicomAudioManager.unmutes == 0, what + ": nothing is written");
            check(shows == VolumeFollowTest.percent(MicomAudioManager.level, MicomAudioManager.steps),
                    what + ": the phone goes back to the car's level, shows " + shows);
            check(!session.volumeBusy(), what + ": the gauge is free again");
            play(600);
            check(line() != null && line().contains(" set=0 ") && line().contains(" why=" + why + " "),
                    what + ": " + line());
        }
    }

    static void theSliderIsFortyPercentOfTheCar() throws Exception {
        field(CpVolumeLink.class, "finger").setInt(null, -1);
        for (int steps : new int[] { 45, 75 }) {
            int cap = steps == 45 ? 18 : 30;
            check(CpVolumeLink.cap(steps) == cap, "40 % of " + steps);
            for (int level = 0; level <= steps; level++) {
                int percent = CpVolumeLink.percent(level, steps);
                check(percent == (Math.min(level, cap) * 100 + cap / 2) / cap, level + " of " + steps + " reads " + percent);
                check(CpVolumeLink.step(percent, cap) == Math.min(level, cap), "and back");
            }
            for (int percent = 1; percent <= 100; percent++)
                check(CpVolumeLink.step(percent, cap) - CpVolumeLink.step(percent - 1, cap) <= 1, "no jump");
            check(CpVolumeLink.step(0, cap) == 0 && CpVolumeLink.step(100, cap) == cap, "both ends");
        }
        for (int steps = 0; steps < 256; steps++)
            check(steps == 45 || steps == 75 || CpVolumeLink.cap(steps) == 0, "no range for " + steps);
        check(CpVolumeLink.percent(15, 30) == 50 && CpVolumeLink.percent(33, 30) == 100, "another range reads as before");
    }

    static void everyValueSetsItsStepAndStays() throws Exception {
        for (int steps : new int[] { 45, 75 }) for (long item : new long[] { MEDIA, SYSTEM }) {
            Phone p = new Phone(steps);
            int cap = steps * 40 / 100, sets = 0, level = MicomAudioManager.level;
            for (int i = 0; i <= 100; i++) {
                int percent = i * 37 % 101, step = (percent * cap + 50) / 100;
                check(p.write(item, (long) percent) == VehicleState.WRITTEN, "written");
                p.settle();
                if (step != level) sets++;
                level = step;
                check(MicomAudioManager.level == step && MicomAudioManager.sets == sets, percent + " % is step " + step);
                long stays = step == 0 ? 0 : percent;
                check(p.shows == stays, "the slider stays on " + percent + ", shows " + p.shows);
                check(p.session.values.get(MEDIA).equals(p.shows) && p.session.values.get(SYSTEM).equals(p.shows)
                        && p.session.values.get(MUTE).equals(step == 0), "both items and mute");
                int told = p.car.told.size();
                p.play(700);
                p.sample();
                check(p.shows == stays && p.car.told.size() == told, "nothing moves after release");
            }
            check(MicomAudioManager.wrong == 0 && MicomAudioManager.unmutes == 0, "level only, never under the monitor");
        }
    }

    static void aboveTheEndOfTheSlider() throws Exception {
        for (int steps : new int[] { 45, 75 }) for (int level = steps * 40 / 100; level <= steps; level++) {
            int cap = steps * 40 / 100;
            Phone p = new Phone(steps);
            MicomAudioManager.level = level;
            p.sample();
            check(p.shows == 100, "the gauge stays at its end on step " + level);
            check(p.moves(100), "the end of the slider");
            p.play(600);
            check(MicomAudioManager.level == level && MicomAudioManager.sets == 0 && p.shows == 100,
                    "a slider at its end leaves the car alone");
            check(p.moves(50), "lower");
            p.settle();
            check(MicomAudioManager.level == cap / 2 && p.shows == 50, "a lower value sets its step");
            // The knob goes past the end after the phone wrote a value close to it.
            p.moves(99);
            p.settle();
            MicomAudioManager.level = level;
            p.play(600);
            p.sample();
            check(p.shows == (level == cap ? 99 : 100), "the end again");
        }
    }

    static void anotherRangeWritesNothing() throws Exception {
        for (int steps : new int[] { 0, 21, 30, 44, 46, 74, 76, 100 }) {
            Phone p = new Phone(45);
            MicomAudioManager.steps = steps;
            p.moves(60);
            p.settle();
            p.play(600);
            check(MicomAudioManager.sets == 0 && MicomAudioManager.level == 10, "range " + steps);
            check(p.line().contains(" why=" + (steps == 0 ? 6 : 9) + " step=" + steps + " "), p.line());
            if (steps > 0) check(p.shows == Math.round(10 * 100.0f / steps), "the gauge as before");
        }
        Phone p = new Phone(45);
        android.os.SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V041.001.270101");
        check(!p.moves(60) && !p.link.work() && MicomAudioManager.sets == 0, "an unregistered build");
    }

    static void theLastValueOfAFastDragWins() throws Exception {
        for (final int cost : new int[] { 0, 5, 200 }) {
            final Phone p = new Phone(75);
            MicomAudioManager.setting = new Runnable() {
                public void run() { p.pass(cost); }
            };
            p.drag(10, 40, 97);
            p.play(1200);
            check(MicomAudioManager.level == (97 * 30 + 50) / 100 && p.shows == 97, cost + " ms: the last value");
            check(cost == 200 ? MicomAudioManager.sets >= 4 && MicomAudioManager.sets <= 7 : MicomAudioManager.sets == 18,
                    cost + " ms: " + MicomAudioManager.sets + " calls");
            check(MicomAudioManager.wrong == 0, "one call at a time, not under the monitor");
            p.play(600);
            check(p.car.lines("cpvolset ") == 1 && p.line().matches("cpvolset v=1 iid=2317 n=58 set=" + MicomAudioManager.sets
                    + " ms=" + cost + " pass=" + cost + " why=0 step=75 cur=14 shared=-1 lane=1"), p.line());
            check(p.shows == 97 && MicomAudioManager.level == 29, "the end of the drag changes nothing");
        }
    }

    static void otherItemsAreRefused() throws Exception {
        Phone p = new Phone(45);
        for (long iid : new long[] { MUTE, 2311L, 2314L, 2321L }) {
            Object before = p.session.values.get(iid);
            check(p.write(iid, iid == MUTE ? (Object) true : (Object) 80L) == VehicleState.NO_VALUE, iid + " is not connected");
            check(before == null ? !p.session.values.containsKey(iid) : before.equals(p.session.values.get(iid)), "nor stored");
            p.pass(1100);
        }
        for (Object bad : new Object[] { -1L, 101L, true, "50", 50.0 })
            check(p.write(MEDIA, bad) == VehicleState.NO_VALUE, "not a level: " + bad);
        check(!p.link.work() && MicomAudioManager.sets == 0 && p.line() == null, "nothing reaches the worker");
        p.sample();
        check(p.shows == 56, "the phone goes back");

        p.car.connect(5);
        p.session = p.car.state[0];
        check(p.write(MEDIA, 80L) == VehicleState.NO_VALUE && !p.link.work(), "before the first delivered level");
        p.car.subscribe();
        check(p.moves(80), "after it");
    }

    static void onlyWhileMusicOrAPromptPlays() throws Exception {
        for (int stream : new int[] { 14, 0, 38, 1, 13, 10, 11, 12 }) {
            Phone p = new Phone(45);
            MicomAudioManager.stream = stream;
            MicomAudioManager.radio = 14;
            check(p.moves(78), "written");
            p.settle();
            check(MicomAudioManager.level == 14 && MicomAudioManager.sets == 1, "stream " + stream);
            p.play(600);
            // The radio's own group holds the same level, AUX has another one.
            int shared = stream == 38 || stream == 0 ? 1 : stream == 1 ? 0 : -1;
            check(p.line().contains(" cur=" + stream + " shared=" + shared + " "), p.line());
        }
        for (int stream : new int[] { 20, 21, 22, 23, 24, 25, 31, 33, 44, 55, 99 }) {
            Phone p = new Phone(45);
            MicomAudioManager.stream = stream;
            p.moves(80);
            p.settle().refused(CpVolumeLink.BUSY, "stream " + stream);
        }
        Phone p = new Phone(45);
        MicomAudioManager.stream = 13;
        MicomAudioManager.stack.add(33);
        p.moves(80);
        p.settle().refused(CpVolumeLink.BUSY, "a prompt while AV is off");
    }

    static void rearModesWin() throws Exception {
        Phone p = new Phone(45);
        MicomAudioManager.rear = 1;
        check(p.moves(80), "the first value is on its way");
        p.settle().refused(CpVolumeLink.QUIET, "rear quiet mode");
        MicomAudioManager.rear = 0;
        p.moves(80);
        p.settle();
        check(MicomAudioManager.level == 14 && p.shows == 80, "off again");

        p = new Phone(45);
        MicomAudioManager.stack.add(55);
        p.moves(80);
        p.settle().refused(CpVolumeLink.QUIET, "rear talk");

        // The quiet mode starts during a drag.
        p = new Phone(75);
        p.drag(1, 0, 90);
        p.play(300);
        MicomAudioManager.rear = 1;
        int level = MicomAudioManager.level, sets = MicomAudioManager.sets;
        p.play(2000);
        check(sets > 0 && MicomAudioManager.level == level && MicomAudioManager.sets == sets
                && p.shows == VolumeFollowTest.percent(level, 75), "no write after the mode started: " + sets + " "
                + MicomAudioManager.sets + " calls, step " + level + " " + MicomAudioManager.level + " shows " + p.shows);
    }

    static void onlyWithCarPlayInFront() throws Exception {
        for (int gate = 1; gate <= 9; gate++) {
            Phone p = new Phone(45);
            p.moves(80);
            // The value waits while the screen changes.
            DanpungProjectionOwner.gate = gate;
            p.settle().refused(CpVolumeLink.SCREEN + gate, "screen " + gate);
        }
        // It changes between the level and the sound.
        Phone p = new Phone(45);
        MicomAudioManager.muted = true;
        MicomAudioManager.setting = new Runnable() {
            public void run() { DanpungProjectionOwner.gate = 5; }
        };
        p.moves(80);
        p.settle();
        check(MicomAudioManager.sets == 1 && MicomAudioManager.unmutes == 0 && p.shows == 80, "no sound behind the rear camera");
    }

    static void newerZeroDuringFinalCheckSupersedesBothOperations() throws Exception {
        for (int afterSet = 1; afterSet >= 0; afterSet--) {
            final Phone p = new Phone(45);
            final int sent = afterSet;
            MicomAudioManager.muted = afterSet == 1;
            MicomAudioManager.asking = new Runnable() {
                public void run() {
                    if (MicomAudioManager.sets != sent) return;
                    MicomAudioManager.streamQuery = new Runnable() {
                        public void run() {
                            MicomAudioManager.asking = MicomAudioManager.streamQuery = null;
                            check(p.moves(0), "newer zero delivered during OEM read");
                        }
                    };
                }
            };
            check(p.moves(80), "first move admitted");
            check(p.link.work(), "first pass");
            check(MicomAudioManager.sets == sent && MicomAudioManager.unmutes == 0,
                    "superseded operation afterSet=" + sent + " writes=" + MicomAudioManager.sets
                    + " unmute=" + MicomAudioManager.unmutes);
            p.settle();
            check(MicomAudioManager.sets == sent + 1 && MicomAudioManager.level == 0
                    && MicomAudioManager.unmutes == 0, "only latest zero remains");
        }
    }

    static void screenChangesInsideLastAudioRead() throws Exception {
        for (int operation = 0; operation <= 1; operation++) {
            final Phone p = new Phone(45);
            final boolean unmute = operation == 1;
            MicomAudioManager.muted = unmute;
            MicomAudioManager.asking = new Runnable() {
                public void run() {
                    if (unmute && MicomAudioManager.sets == 0) return;
                    MicomAudioManager.streamQuery = new Runnable() {
                        public void run() { DanpungProjectionOwner.gate = 5; }
                    };
                }
            };
            check(p.moves(80), "write starts while the phone is visible");
            p.settle();
            check(MicomAudioManager.sets == operation && MicomAudioManager.unmutes == 0,
                    "camera opened during final audio read, operation=" + operation + " sets=" + MicomAudioManager.sets
                    + " unmute=" + MicomAudioManager.unmutes);
        }
    }

    static void eachStockWriteStillOwnsTheSlider() throws Exception {
        Phone bad = new Phone(45);
        MicomAudioManager.minimum = 22;
        bad.moves(80);
        bad.settle();
        int invalidRange = MicomAudioManager.sets;
        Phone switched = new Phone(45);
        MicomAudioManager.asking = new Runnable() {
            public void run() { MicomAudioManager.stream = 20; }
        };
        switched.moves(80);
        switched.settle();
        int inCall = MicomAudioManager.sets;
        final Phone gone = new Phone(45);
        MicomAudioManager.muted = true;
        MicomAudioManager.setting = new Runnable() {
            public void run() { synchronized (gone.car.state) { gone.car.state[0] = null; } }
        };
        gone.moves(80);
        gone.settle();
        check(invalidRange == 0 && inCall == 0 && MicomAudioManager.sets == 1
                && MicomAudioManager.unmutes == 0 && MicomAudioManager.muted,
                "invalid range=" + invalidRange + " stream change=" + inCall + " unmute after detach="
                + MicomAudioManager.unmutes);
        for (int changed = 0; changed < 4; changed++) {
            final int which = changed;
            Phone p = new Phone(45);
            MicomAudioManager.muted = true;
            MicomAudioManager.setting = new Runnable() {
                public void run() {
                    if (which == 0) MicomAudioManager.stream = 20;
                    if (which == 1) MicomAudioManager.rear = 1;
                    if (which == 2) MicomAudioManager.steps = 75;
                    if (which == 3) MicomAudioManager.stack.add(55);
                }
            };
            p.moves(80);
            p.settle();
            check(MicomAudioManager.sets == 1 && MicomAudioManager.unmutes == 0
                    && MicomAudioManager.muted, "unmute needs its own check " + changed);
        }
    }

    static void muteWins() throws Exception {
        final Phone p = new Phone(45);
        MicomAudioManager.muted = true;
        MicomAudioManager.unmuting = new Runnable() {
            public void run() { check(MicomAudioManager.level == 14, "the level first, then the sound"); }
        };
        p.moves(56);
        p.settle();
        check(MicomAudioManager.muted && MicomAudioManager.sets == 0, "the same step does not unmute");
        p.moves(0);
        p.settle();
        check(MicomAudioManager.muted && MicomAudioManager.level == 0, "nor does zero");
        p.moves(80);
        p.settle();
        check(!MicomAudioManager.muted && MicomAudioManager.unmutes == 1 && MicomAudioManager.level == 14, "as the knob");
        // The mute button during the same drag.
        MicomAudioManager.muted = true;
        for (long percent = 81; percent < 100; percent++) {
            p.moves(percent);
            p.play(17);
        }
        check(MicomAudioManager.muted && MicomAudioManager.level == 14 && MicomAudioManager.unmutes == 1, "the button wins");
        MicomAudioManager.unmuting = null;
        p.play(600);
        check(p.shows == 78 && p.line().contains(" why=4 "), "and the phone knows: " + p.shows + " " + p.line());
        p.moves(90);
        p.settle();
        check(!MicomAudioManager.muted && MicomAudioManager.level == 16, "the next drag works");

        final Phone late = new Phone(45);
        MicomAudioManager.setting = new Runnable() {
            public void run() { MicomAudioManager.muted = true; }
        };
        late.moves(80);
        late.settle();
        late.moves(90);
        late.settle();
        check(MicomAudioManager.muted && MicomAudioManager.sets == 1, "muted while the level was set");

        // The drag began muted, the knob brought the sound back, and then the driver presses mute.
        Phone again = new Phone(45);
        MicomAudioManager.muted = true;
        again.moves(56);
        again.settle();
        MicomAudioManager.muted = false;
        again.moves(61);
        again.settle();
        check(MicomAudioManager.level == 11 && MicomAudioManager.sets == 1, "the drag goes on");
        MicomAudioManager.muted = true;
        again.moves(80);
        again.settle();
        check(MicomAudioManager.muted && MicomAudioManager.sets == 1 && MicomAudioManager.unmutes == 0,
                "the button wins over a drag that began muted");
    }

    static void aCallThatFails() throws Exception {
        for (int kind = 0; kind < 3; kind++) {
            Phone p = new Phone(45);
            MicomAudioManager.ignore = kind == 0;
            MicomAudioManager.refuse = kind == 1;
            MicomAudioManager.broken = kind == 2;
            p.moves(80);
            p.settle();
            check(MicomAudioManager.sets == 1 && p.shows == 56 && !p.session.volumeBusy(), "the car's level at once");
            p.play(600);
            check(p.line().contains(" why=" + (kind == 2 ? 8 : 7) + " "), p.line());
            MicomAudioManager.ignore = MicomAudioManager.refuse = MicomAudioManager.broken = false;
            p.moves(80);
            p.settle();
            check(MicomAudioManager.level == 14 && p.shows == 80, "and works again");
        }
        // The service is gone, also for the reading afterwards.
        Phone p = new Phone(45);
        MicomAudioManager.setting = new Runnable() {
            public void run() {
                MicomAudioManager.level = -1;
                MicomAudioManager.ignore = true;
            }
        };
        p.moves(80);
        p.settle();
        check(!p.session.volumeBusy() && p.session.toldLevel == -1, "unknown, but not held");
        MicomAudioManager.level = 12;
        p.play(600);
        p.sample();
        check(p.shows == 67 && MicomAudioManager.level == 12, "the next reading repairs the phone");
    }

    static void aCallThatHangs() throws Exception {
        final Phone p = new Phone(45);
        final long[] during = { -1 };
        p.car.at(400, new Runnable() {
            public void run() { check(p.moves(100), "a second value waits"); }
        }).turn(1000, 5).at(3200, new Runnable() {
            public void run() {
                MicomAudioManager.lock = null;
                p.sample();
                during[0] = p.shows;
                MicomAudioManager.lock = p.session;
            }
        });
        MicomAudioManager.setting = new Runnable() {
            public void run() {
                MicomAudioManager.setting = null;
                p.pass(5000);
            }
        };
        p.moves(80);
        p.settle();
        check(during[0] == VolumeFollowTest.percent(5, 45), "the car's own level again after the hold: " + during[0]);
        check(MicomAudioManager.sets == 1 && MicomAudioManager.level == 14, "the old value is not applied");
        check(p.shows == 78 && !p.session.volumeBusy(), "the phone shows the car: " + p.shows);
        p.play(600);
        check(p.line().contains(" set=1 ms=5000 ") && p.line().contains(" why=2 "), p.line());
    }

    /** A call before setVolume hangs. The finger goes down in the meantime, lifts, and the car must not get louder. */
    static void aReadingThatHangs() throws Exception {
        final Phone p = new Phone(45);
        p.car.at(300, new Runnable() {
            public void run() { check(p.moves(10), "the finger is lower now"); }
        });
        MicomAudioManager.asking = new Runnable() {
            public void run() {
                MicomAudioManager.asking = null;
                p.pass(5000);
            }
        };
        p.moves(90);
        p.settle();
        check(MicomAudioManager.sets == 0 && MicomAudioManager.level == 10, "no late write, step " + MicomAudioManager.level);
        check(p.shows == VolumeFollowTest.percent(10, 45) && !p.session.volumeBusy(), "the phone shows the car: " + p.shows);
        p.play(600);
        check(p.line().contains(" set=0 ") && p.line().contains(" why=2 "), p.line());

        // setVolume itself hangs while the car is muted. The sound does not come back with no finger on the screen.
        final Phone late = new Phone(45);
        MicomAudioManager.muted = true;
        MicomAudioManager.setting = new Runnable() {
            public void run() {
                MicomAudioManager.setting = null;
                late.pass(5000);
            }
        };
        late.moves(80);
        late.settle();
        check(MicomAudioManager.muted && MicomAudioManager.unmutes == 0 && MicomAudioManager.level == 14, "stays muted");
        late.play(600);
        check(late.shows == 80 && late.line().contains(" set=1 ") && late.line().contains(" why=2 "), late.shows + " " + late.line());
    }

    static void anOldReadingNeverWins() throws Exception {
        final Phone p = new Phone(45);
        MicomAudioManager.during = new Runnable() {
            public void run() {
                MicomAudioManager.during = null;
                p.moves(80);
            }
        };
        p.sample();
        check(p.shows == 80, "a sample that began before the finger");
        CpVehicleTelemetry.Source prior = CpVehicleTelemetry.testSource;
        try {
            // A stale level must not reach the phone hidden inside the text
            // summary even if temperature and EV measurements are unavailable.
            final int[] ambient = {AaClimateMap.AMBIENT_UNKNOWN}, range = {-1};
            CpVehicleTelemetry.testSource = new CpVehicleTelemetry.Source() {
                public CpVehicleTelemetry.Readings read() {
                    return new CpVehicleTelemetry.Readings(ambient[0], -1, range[0], 56, 56, false);
                }
            };
            p.sample();
            check(!p.session.values.containsKey(1308L) && p.shows == 80,
                    "stale volume summary " + p.session.values.get(1308L));
            ambient[0] = 37;
            p.sample();
            check("외기 18.5°C".equals(p.session.values.get(1308L)) && p.shows == 80,
                    "keep independent ambient reading during a drag");
            range[0] = 277;
            p.sample();
            check("외기 18.5°C · 277km".equals(p.session.values.get(1308L))
                    && Long.valueOf(277).equals(p.session.values.get(1794L))
                    && Boolean.FALSE.equals(p.session.values.get(1796L)) && p.shows == 80,
                    "range, visibility and pending volume are independent");
        } finally { CpVehicleTelemetry.testSource = prior; }
        int turn = p.session.volumeTurn;
        check(p.session.musicLevel(56, turn).isEmpty(), "nor a fast reading while the value waits");
        p.settle();
        check(p.session.musicLevel(56, turn).isEmpty() && p.shows == 80 && MicomAudioManager.level == 14, "nor afterwards");

        // Asked during a drag.
        p.moves(90);
        p.deliver(p.car.answer("readRequest", Arrays.asList(MEDIA)));
        check(p.shows == 90, "a read request gets the finger's value");
        p.deliver(p.car.answer("registerRequest", Arrays.asList(MEDIA)));
        check(p.shows == 90 && p.session.mediaReady(), "and a registration");
        p.settle();
        // The knob right after the drag.
        MicomAudioManager.level = 12;
        p.sample();
        check(p.shows == 67, "the knob is live at once");
        p.play(600);
        check(p.shows == 67 && MicomAudioManager.level == 12, "the end of the drag leaves it alone");
    }

    static void theNextPhoneIsNotTouched() throws Exception {
        final Phone p = new Phone(45);
        final VehicleState first = p.session;
        MicomAudioManager.setting = new Runnable() {
            public void run() {
                MicomAudioManager.setting = null;
                try {
                    p.car.connect(78);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                p.session = p.car.state[0];
                p.car.subscribe();
                p.shows = p.car.last();
                p.car.told.clear();
            }
        };
        p.moves(80);
        p.settle();
        check(p.session != first && p.shows == 56 && p.session.mediaReady(), "the new phone gets the level in its first answer");
        check(p.car.told.isEmpty() && !p.session.volumeBusy(), "and nothing of the old drag");
        p.sample();
        check(p.shows == 80, "then the car's new level");
        p.moves(90);
        p.settle();
        check(MicomAudioManager.level == 16 && p.shows == 90, "its slider works");

        // A value that waits when the phone leaves.
        final Phone gone = new Phone(45);
        gone.moves(80);
        synchronized (gone.car.state) { gone.car.state[0] = null; }
        gone.settle().play(600);
        check(MicomAudioManager.sets == 0 && MicomAudioManager.reads <= 2 && gone.line().contains(" why=1 "), gone.line());
        check(field(CpVolumeLink.class, "newest").get(null) == null, "a phone that left is not kept");
    }

    static void theClimateSwitchesStillCount() throws Exception {
        for (String[] off : new String[][] { { DanpungClimate.PROP_ON, "0", "1" }, { "sys.danpung.accstop", "1", "" },
                { DanpungClimate.PROP_STD_GUARD, "1", "" } }) {
            Phone p = new Phone(45);
            p.moves(80);
            android.os.SystemProperties.set(off[0], off[1]);
            try {
                p.settle().play(600);
                check(MicomAudioManager.sets == 0 && p.line().contains(" why=1 "), off[0] + " during a drag");
                if (!off[0].contains("accstop")) check(!p.moves(80) && !p.link.work(), off[0] + " refuses at once");
            } finally {
                android.os.SystemProperties.set(off[0], off[2]);
            }
        }
        Phone p = new Phone(45);
        check(!((DCoreClimateClient) p.session.car).stateFresh() && p.moves(80), "without a fresh climate state");
        p.settle();
        check(MicomAudioManager.level == 14, "the slider still works");
    }

    static void aRefusedDragDoesNotFlicker() throws Exception {
        Phone p = new Phone(45);
        MicomAudioManager.stream = 20;
        p.drag(1, 60, 99);
        p.play(800);
        check(p.car.told.size() == 2 && p.car.told.get(0).level == 60 && p.car.told.get(1).level == 56,
                "one echo and one correction, " + p.car.told.size());
        p.play(600);
        check(p.car.told.size() == 3 && p.shows == 56, "the car's level once more after the drag");
        p.play(5000);
        check(p.car.told.size() == 3 && p.car.lines("cpvolset ") == 1, "then silence");

        // The call ends during the drag.
        p.drag(1, 60, 99);
        p.play(200);
        MicomAudioManager.stream = 14;
        p.play(800);
        check(MicomAudioManager.level == 18 && p.shows == 99, "the slider works again without a new drag");
    }

    /** The phone ignored the correction while the finger was down. It must not keep the finger's value afterwards. */
    static void aCorrectionTheFingerCoveredIsRepeated() throws Exception {
        Phone p = new Phone(45);
        MicomAudioManager.stream = 20;
        p.moves(90);
        p.settle();
        p.shows = 90;
        // Climate is off when the drag ends, so the car cannot be asked then.
        android.os.SystemProperties.set(DanpungClimate.PROP_ON, "0");
        p.play(600);
        android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
        p.sample();
        check(p.shows == 56, "the next reading corrects a refused value, shows " + p.shows);

        // A stock call hangs and the value is dropped as too late.
        final Phone late = new Phone(45);
        MicomAudioManager.asking = new Runnable() {
            public void run() {
                MicomAudioManager.asking = null;
                late.pass(2600);
            }
        };
        late.moves(90);
        check(late.link.work() && MicomAudioManager.sets == 0, "dropped");
        late.shows = 90;
        late.play(600);
        check(late.line().contains(" set=0 ") && late.line().contains(" why=2 "), late.line());
        check(late.shows == 56, "the end of the drag corrects a late value, shows " + late.shows);
    }

    /** The worker thread itself: started by the first value, one for all, and asleep in between. */
    static void onItsOwnThread() throws Exception {
        final Phone p = new Phone(45);
        p.ownThread = true;
        Field worker = field(CpVolumeLink.class, "worker");
        worker.set(null, null);
        final List<Thread> callers = Collections.synchronizedList(new ArrayList<Thread>());
        MicomAudioManager.setting = new Runnable() {
            public void run() { callers.add(Thread.currentThread()); }
        };
        MicomAudioManager.lock = p.session;
        for (int i = 0; i < 40; i++) {
            check(p.moves(i % 2 == 0 ? 30 : 70), "written");
            long deadline = System.nanoTime() + 20000000000L;
            while (p.session.volumeBusy() && System.nanoTime() < deadline) Thread.sleep(1);
            check(MicomAudioManager.level == (i % 2 == 0 ? 5 : 13), "applied by the worker");
        }
        Thread t = (Thread) worker.get(null);
        check(callers.size() == 40 && Collections.frequency(callers, t) == 40 && t != Thread.currentThread()
                && t.isDaemon() && t.getName().equals("danpung-cp-slider"), "one thread");
        p.car.now += 600;
        long deadline = System.nanoTime() + 20000000000L;
        while ((p.line() == null || t.getState() != Thread.State.WAITING) && System.nanoTime() < deadline) Thread.sleep(5);
        check(p.line().contains(" n=40 set=40 ") && t.getState() == Thread.State.WAITING, "it sleeps after the drag");
        check(MicomAudioManager.wrong == 0, "no stock call under the monitor");
        t.interrupt();
        t.join(20000);
        check(!t.isAlive() && worker.get(null) == null, "a dead worker is replaced by the next value");
    }

    public static void main(String[] args) throws Exception {
        VehicleState.Clock clock = VehicleState.clock;
        android.content.Context application = DanpungClimate.application;
        String rail = DanpungClimate.rail, product = android.os.SystemProperties.get("ro.build.product");
        String on = android.os.SystemProperties.get(DanpungClimate.PROP_ON);
        File flag = DanpungClimate.activeClimateFlag, file = File.createTempFile("cpclimate", ".on");
        int carplay = DanpungClimate.carplayOverride, width = DanpungClimate.projectionWidthPx;
        DanpungClimate.LogSink log = DanpungClimate.testLog;
        CpVehicleTelemetry.Source source = CpVehicleTelemetry.testSource;
        try {
            RuntimeFixture.resetTelemetry();
            DanpungClimate.rail = ClimateAuthority.DCORE;
            DanpungClimate.activeClimateFlag = file;
            DanpungClimate.carplayOverride = 1;
            DanpungClimate.projectionWidthPx = 1920;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            check(DanpungClimate.controlsOn(), "climate is on");
            if (args.length == 1 && args[0].equals("--log")) {
                Phone p = new Phone(75);
                p.drag(1, 20, 60);
                p.play(1300);
                System.out.println("ROW " + p.line());
                return;
            }
            theSliderIsFortyPercentOfTheCar();
            everyValueSetsItsStepAndStays();
            aboveTheEndOfTheSlider();
            anotherRangeWritesNothing();
            theLastValueOfAFastDragWins();
            otherItemsAreRefused();
            onlyWhileMusicOrAPromptPlays();
            rearModesWin();
            onlyWithCarPlayInFront();
            muteWins();
            eachStockWriteStillOwnsTheSlider();
            screenChangesInsideLastAudioRead();
            newerZeroDuringFinalCheckSupersedesBothOperations();
            aCallThatFails();
            aCallThatHangs();
            aReadingThatHangs();
            anOldReadingNeverWins();
            theNextPhoneIsNotTouched();
            theClimateSwitchesStillCount();
            aRefusedDragDoesNotFlicker();
            aCorrectionTheFingerCoveredIsRepeated();
            onItsOwnThread();
        } finally {
            VolumeFollowTest.scale = 45;
            VolumeFollowTest.gauge(0);
            MicomAudioManager.reset();
            MicomAudioManager.level = -1;
            field(CpVolumeLink.class, "worker").set(null, null);
            field(CpVolumeLink.class, "slot").set(null, null);
            field(CpVolumeLink.class, "finger").setInt(null, -1);
            RuntimeFixture.resetTelemetry();
            CpVehicleTelemetry.testSource = source;
            VehicleState.clock = clock;
            DanpungClimate.application = application;
            DanpungClimate.rail = rail;
            DanpungClimate.activeClimateFlag = flag;
            DanpungClimate.carplayOverride = carplay;
            DanpungClimate.projectionWidthPx = width;
            DanpungClimate.testLog = log;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, on);
            android.os.SystemProperties.set("ro.build.product", product);
            file.delete();
        }
        System.out.println("VolumeLinkTest " + assertions + " checks");
    }
}
