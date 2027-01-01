// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.app.Activity;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.view.View;
import com.google.android.projection.protocol.GalReceiver;
import com.google.android.projection.protocol.VendorExtensionBase;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.atomic.AtomicInteger;
import kr.danpung.dnative.AaClimateBridgeFixture;
import kr.danpung.dnative.DAaBridge;

/**
 * How long a tap and a change made in the car take in the production channel worker. The car and DCore are simulated on
 * a controllable clock (one step is one millisecond) with DCore's own rules: only what the car reported is shown, the car
 * is checked 60, 120, 200, 320 and 520 ms after a write, one write is open at a time and for at least 80 ms, and notices
 * are at least 100 ms apart. test_aa_climate_record.py checks the first rule with the real DCore. The printed times are
 * results of this simulation, not of a car.
 */
final class AaClimateResponseTest {
    private static final int TEMP = 0, FAN = 2, AC = 4, DRIVER_SEAT = 10, PASS_SEAT = 11, STEER = 17;
    private static final int[] SHOWN = {TEMP, 1, FAN, AC, DRIVER_SEAT, PASS_SEAT, STEER};
    private static final String LAYOUT = "v2:compact:TEMP_DRV,HEAT_DRV,HEAT_PASS,STEER_HEAT:TEMP_PASS,FAN_SPEED,AC";
    private static final int[] CHECKS = {60, 120, 200, 320, 520};
    /** preflight reads and the write itself, from the field logs (ev=8 to ev=16) */
    private static final int WRITE_MS = 12;
    private static final List<String> failures = new ArrayList<String>();
    private static long base = 100L * 3600000L;

    private static void check(boolean yes, String reason) {
        if (!yes) failures.add(reason);
    }

    private static final class Car implements AaClimateBridgeFixture.Daemon {
        final int[] real = {0,45,3,1,0,0,0,1,47,0,0,0,0,1,1,0,0,0xfe000,0,-1,-1,0,12,0x3f19,0,2};
        final int[] known = real.clone();
        int react = 40, callback, field = -1, goal, reads, writes, busy;
        /** DCore's confirmation stays open at least this long. A slow car read holds it longer than the usual 80 ms. */
        int slowest = 80;
        boolean ignore, readable = true, mute;
        long started = -1000L, act = -1, heard = -1, nextNotice;
        int[] told = known.clone();
        DanpungCarControl phone;

        private static int fieldOf(int op) {
            return op == 20 ? 1 : op == 21 ? 8 : op == 22 ? 2 : op >= 23 && op <= 26 ? op - 20 : op == 27 ? 13
                    : op == 32 ? 24 : op == 11 ? 9 : op == 12 ? 10 : op == 14 ? 12 : op == 16 ? 14 : -1;
        }

        public int[] reply(int op, int expected) {
            if (op == 0) {
                reads++;
                return known.clone();
            }
            int[] words = known.clone();
            int target = fieldOf(op);
            if (field >= 0) {
                busy++;
                words[0] = 3;
                words[1] = 4;
                return words;
            }
            boolean direct = op >= 20;
            if (target < 0 || known[target] != (direct ? expected >> 8 : expected)) {
                words[0] = 2;
                return words;
            }
            for (int i = 0; i < WRITE_MS; i++) step();
            writes++;
            field = target;
            goal = direct ? expected & 255 : 1 - expected;
            started = now();
            act = ignore ? -1 : started + react;
            words = known.clone();
            words[0] = 1;
            return words;
        }

        /** a knob or button in the car; DCore hears of it at this moment */
        void turn(int word, int value) {
            real[word] = known[word] = value;
        }

        void step() {
            long now = ++SystemClock.testElapsed;
            if (field >= 0) {
                if (act >= 0 && now >= act) {
                    real[field] = goal;
                    act = -1;
                    if (!readable) heard = now + callback;
                }
                if (heard >= 0 && now >= heard) {
                    known[field] = real[field];
                    heard = -1;
                }
                if (readable) for (int gap : CHECKS) if (now == started + gap) known[field] = real[field];
                if (now >= started + 2500 || now >= started + slowest && known[field] == goal) field = -1;
            }
            if (now >= nextNotice && !Arrays.equals(known, told)) {
                told = known.clone();
                nextNotice = now + 100;
                if (!mute) notice(phone, now);
            }
        }
    }

    private static final class Sent {
        final long at;
        final byte[] bytes;
        Sent(long at, byte[] bytes) {
            this.at = at;
            this.bytes = bytes;
        }
    }

    private static long now() { return SystemClock.testElapsed; }

    private static Field optional(String name) {
        try {
            Field f = DanpungCarControl.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException older) { return null; }
    }

    private static boolean following(DanpungCarControl c) throws Exception {
        synchronized(optional("lock").get(c)){
            return (((int[])optional("noticesState").get(c))[0]&1)!=0;
        }
    }

    /** Synchronous cars use the same two transitions as the actual polling thread. */
    private static void notice(DanpungCarControl c,long at) {
        try {
            if(c==null||!following(c))return;
            int[] state=(int[])optional("noticesState").get(c);
            int action=DAaBridge.projection(210,state,null,0,0);
            if(action==2)action=DAaBridge.projection(210,state,null,0,0);
            if(action==3)DAaBridge.projection(210,state,null,8,at);
        } catch(Exception impossible) {throw new AssertionError(impossible);}
    }

    private static final class Drive {
        final Car car = new Car();
        final DanpungCarControl phone;
        final List<Sent> sent = new ArrayList<Sent>();
        private final List<Object[]> taps = new ArrayList<Object[]>();
        final long start;

        Drive(Activity activity) throws Exception { this(activity, LAYOUT, SHOWN); }

        Drive(Activity activity, String layout, int... shown) throws Exception {
            base += 100000L;
            SystemClock.testElapsed = base;
            AaClimateBridgeFixture.daemon = car;
            phone = AaListenRefreshTest.session(car.real, layout, activity);
            car.phone = phone;
            AaListenRefreshTest.invoke(phone, "message", AaListenRefreshTest.request(shown));
            run(3000);
            sent.clear();
            start = now();
            car.reads = 0;
        }

        private void collect() {
            while (!phone.sent.isEmpty()) sent.add(new Sent(now(), phone.sent.remove(0)));
        }

        void tap(long after, int pair, int level) { taps.add(new Object[]{now() + after, set(pair, level)}); }

        void run(long ms) throws Exception {
            int[] timing=(int[])AaListenRefreshTest.field("timing").get(phone);
            int[] subscription=(int[])AaListenRefreshTest.field("noticesState").get(phone);
            for (long end = now() + ms; now() < end; ) {
                car.step();
                while (!taps.isEmpty() && ((Long)taps.get(0)[0]).longValue() <= now()) {
                    AaListenRefreshTest.invoke(phone, "message", (byte[])taps.remove(0)[1]);
                    collect();
                }
                if (AaListenRefreshTest.deadline(timing,0) <= now() || (subscription[0]&2)!=0) {
                    AaListenRefreshTest.invoke(phone, "car", null);
                    collect();
                }
            }
        }

        /** ms from the start of the scenario to the first or last matching message, -1 when there is none */
        long at(byte[] message, boolean last) {
            long found = -1;
            for (Sent s : sent) if (Arrays.equals(s.bytes, message) && (found < 0 || last)) found = s.at - start;
            return found;
        }

        int count(int type) {
            int n = 0;
            for (Sent s : sent) if ((s.bytes[1] & 255) == type) n++;
            return n;
        }
    }

    private static byte[] value(int pair, int level) {
        byte[] property = DanpungCcProto.property(pair, 0);
        return DanpungCcProto.changeEvent(property, 0, property.length, AaCodecProbe.kind(pair),
                AaCodecProbe.raw(pair, level), DanpungCcProto.AVAILABLE);
    }

    private static byte[] set(int pair, int level) {
        byte[] event = value(pair, level), message = Arrays.copyOf(event, event.length - 2);
        message[1] = 1;
        return message;
    }

    private static byte[] answer(int pair, int level, boolean done) {
        byte[] message = set(pair, level);
        int[] parsed = new int[DanpungCcProto.S_WORDS];
        if (!AaCodecProbe.setRequest(message, parsed)) throw new AssertionError("SET");
        return DanpungCcProto.setResponse(message, parsed, done ? DanpungCcProto.OK : DanpungCcProto.SET_FAILED);
    }

    private static void taps(Activity activity) throws Exception {
        // {pair, car reaction, callback delay (-1: DCore can read the value back)}
        int[][] cases = {{PASS_SEAT, 40, -1}, {PASS_SEAT, 150, -1}, {STEER, 3, 100}, {STEER, 41, 100}, {TEMP, 40, -1}};
        // With DCore's notice the report is read at once. Without one the reads follow DCore's checks.
        for (int mode = 0; mode < 2; mode++) for (int[] one : cases) {
            Drive d = new Drive(activity);
            d.car.mute = mode == 1;
            d.car.react = one[1];
            d.car.readable = one[2] < 0;
            d.car.callback = one[2];
            int level = one[0] == TEMP ? 48 : 2;
            d.tap(1, one[0], level);
            long told = -1, reported = -1;
            for (int i = 0; i < 3000; i++) {
                d.run(1);
                int word = one[0] == TEMP ? 1 : one[0] == STEER ? 24 : 4;
                if (reported < 0 && d.car.known[word] == level) reported = now() - d.start;
                if (told < 0) told = d.at(value(one[0], level), false);
            }
            long answered = d.at(answer(one[0], level, true), false);
            System.out.println("simulation tap pair=" + one[0] + (d.car.mute ? " no notice" : "") + " car="
                    + (one[1] + Math.max(0, one[2])) + "ms: value="
                    + (told - 1) + " answer=" + (answered - 1) + " reported by the car=" + (reported - 1));
            check(told >= 0 && answered >= told, "one tap: value, then answer");
            check(told >= reported, "a value is shown only after the car reported it, pair " + one[0]);
            check(told - reported <= (d.car.mute ? 30 : 2) && d.car.writes == 1,
                    "the report reaches the phone soon, pair " + one[0] + (d.car.mute ? " without a notice" : ""));
            check(d.count(5) == 1, "no old value in between, pair " + one[0]);
        }
    }

    private static void quickTaps(Activity activity) throws Exception {
        // How long the last value takes depends on how the taps meet the car's reports, so one spacing says little.
        long[] last = new long[31];
        int writes = 0, refused = 0;
        for (int i = 0; i < last.length; i++) {
            Drive d = new Drive(activity);
            d.car.readable = false;
            d.car.react = 40;
            d.car.callback = 100;
            int gap = 70 + 6 * i;
            for (int k = 0; k < 4; k++) d.tap(1 + gap * k, STEER, 2 - k % 2);
            d.run(4000);
            writes += d.car.writes;
            refused += d.car.busy;
            last[i] = d.at(value(STEER, 1), true) - 1 - 3 * gap;
            check(d.at(answer(STEER, 2, false), false) < 0 && d.at(answer(STEER, 1, false), false) < 0,
                    "a quick second tap waits for the car instead of being refused");
            check(d.count(2) == 4 && d.car.real[24] == 1 && d.at(value(STEER, 1), true) > 0,
                    "every tap answered, the last one wins");
        }
        Arrays.sort(last);
        System.out.println("simulation four quick taps on one button, 31 spacings from 70 to 250 ms: writes=" + writes
                + " refused=" + refused + ", last value after the last tap: least=" + last[0] + " median=" + last[15]
                + " most=" + last[30]);
        check(refused == 0, "no quick tap is refused");

        Drive d = new Drive(activity);
        d.tap(1, PASS_SEAT, 2);
        d.tap(2, DRIVER_SEAT, 2);
        d.tap(3, STEER, 2);
        d.tap(4, AC, 1);
        d.run(4000);
        System.out.println("simulation four different buttons at once: values=" + (d.at(value(PASS_SEAT, 2), false) - 1) + ","
                + (d.at(value(DRIVER_SEAT, 2), false) - 1) + "," + (d.at(value(STEER, 2), false) - 1) + ","
                + (d.at(value(AC, 1), false) - 1));
        check(d.car.writes == 4 && d.count(2) == 4 && d.count(5) == 4, "one write after another, one value each");

        d = new Drive(activity);
        for (int i = 0; i < 6; i++) d.tap(1 + 70 * i, TEMP, 46 + i);
        d.run(4000);
        System.out.println("simulation six temperature steps 70 ms apart: writes=" + d.car.writes + " final value="
                + (d.at(value(TEMP, 51), true) - 351) + " after the last tap");
        check(d.car.real[1] == 51 && d.car.busy == 0 && d.count(2) == 6 && d.at(answer(TEMP, 51, true), false) > 0,
                "the last temperature is reached without a refusal");
    }

    /** DCore answers BUSY while it still confirms the write before. It sent nothing then, so the tap has to wait, not fail. */
    private static void busy(Activity activity) throws Exception {
        for (int gap = 70; gap <= 220; gap += 5) {
            Drive d = new Drive(activity);
            d.car.slowest = 219; // measured once in the car
            d.tap(1, AC, 1);
            d.tap(1 + gap, AC, 0);
            d.run(4000);
            check(d.car.writes == 2 && d.car.real[9] == 0 && d.count(2) == 2
                    && d.at(answer(AC, 1, true), false) > 0 && d.at(answer(AC, 0, true), false) > 0,
                    "A/C on and off again reaches the car during a slow confirmation");
        }
        for (int gap = 90; gap <= 170; gap += 10) {
            Drive d = new Drive(activity);
            d.car.slowest = 219;
            for (int i = 0; i < 6; i++) d.tap(1 + gap * i, TEMP, 46 + i);
            d.run(6000);
            check(d.car.real[1] == 51 && d.count(2) == 6 && d.at(answer(TEMP, 51, true), false) > 0,
                    "the last temperature is reached during slow confirmations");
        }
        Drive d = new Drive(activity, "v2:compact:TEMP_DRV,HEAT_DRV,HEAT_PASS,STEER_HEAT:MAX_AC,FAN_SPEED,AC",
                TEMP, FAN, AC, DanpungCcProto.PAIR_MAX_AC);
        d.car.slowest = 219;
        d.tap(1, DanpungCcProto.PAIR_MAX_AC, 1);
        d.run(4000);
        check(d.car.writes == 3 && d.car.real[9] == 1 && d.car.real[12] == 1 && d.car.real[2] == 8
                && d.at(answer(DanpungCcProto.PAIR_MAX_AC, 1, true), false) > 0, "MAX A/C takes all three steps");
        d.sent.clear();
        d.car.writes = 0;
        d.tap(1, DanpungCcProto.PAIR_MAX_AC, 0);
        d.run(4000);
        check(d.car.writes == 3 && d.car.real[9] == 0 && d.car.real[12] == 0 && d.car.real[2] == 3
                && d.at(answer(DanpungCcProto.PAIR_MAX_AC, 0, true), false) > 0, "and all three back");

        // A knob turned meanwhile: DCore waits for the old goal until 2.5 s after the write.
        for (int after : new int[]{700, 1500, 2300}) {
            d = new Drive(activity);
            d.car.ignore = true;
            d.tap(1, TEMP, 50);
            d.run(100);
            d.car.turn(1, 47);
            d.run(after - 100);
            d.car.ignore = false;
            d.tap(1, AC, 1);
            d.run(4000);
            check(d.car.writes == 2 && d.car.real[9] == 1 && d.at(answer(AC, 1, true), false) > 0,
                    "a tap waits for the end of an unanswered confirmation");
        }

        // It does not wait for ever, and the next tap has the whole time again.
        d = new Drive(activity);
        for (int i = 0; i < 2; i++) {
            d.sent.clear();
            d.car.field = 4;
            d.car.goal = 99;
            d.car.started = now() + 100000L;
            long pressed = now() - d.start;
            d.tap(1, AC, 1 - i);
            d.run(4000);
            long refused = d.at(answer(AC, 1 - i, false), false) - pressed;
            check(refused > 2500 && refused < 2800 && d.car.writes == i, "BUSY without an end is a refusal, after " + refused);
            d.car.field = -1;
            d.tap(1, AC, 1 - i);
            d.run(1000);
            check(d.car.real[9] == 1 - i, "a tap after that works");
        }
    }

    private static void ignored(Activity activity) throws Exception {
        Drive d = new Drive(activity);
        d.car.ignore = true;
        d.tap(1, PASS_SEAT, 2);
        d.run(4000);
        check(d.at(value(PASS_SEAT, 2), false) < 0, "a command the car ignored is never shown as done");
        check(d.at(answer(PASS_SEAT, 2, true), false) < 0 && d.at(answer(PASS_SEAT, 2, false), false) > 0
                && d.car.writes == 1, "it fails after the limit and is not repeated");
        d.car.ignore = false;
        d.tap(1, PASS_SEAT, 2);
        d.run(1000);
        check(d.car.real[4] == 2 && d.at(answer(PASS_SEAT, 2, true), false) > 0, "the next tap works again");

        // The car passes a value in between. DCore's checks are not over yet.
        d = new Drive(activity);
        d.car.react = 260;
        d.tap(1, TEMP, 50);
        d.run(100);
        d.car.known[1] = 47;
        d.run(1000);
        check(d.at(value(TEMP, 47), false) < 0 && d.at(answer(TEMP, 50, true), false) > 0, "a value in between is not a failure");
        d = new Drive(activity);
        d.car.ignore = true;
        d.tap(1, TEMP, 50);
        d.run(100);
        d.car.turn(1, 47);
        d.run(600);
        check(d.at(value(TEMP, 47), false) > 0 && d.at(answer(TEMP, 50, false), false) > 0,
                "a knob turned meanwhile wins after the last check");
    }

    private static void carSide(Activity activity) throws Exception {
        long worst = 0, sum = 0;
        int phases = 40;
        for (int i = 0; i < phases; i++) {
            Drive d = new Drive(activity);
            d.run(1 + 25 * i);
            long pressed = now() - d.start;
            d.car.turn(2, 5);
            d.run(1500);
            long wait = d.at(value(FAN, 5), false) - pressed;
            check(wait > 0 && d.count(5) == 1, "a change made in the car is sent once");
            worst = Math.max(worst, wait);
            sum += wait;
        }
        System.out.println("simulation button in the car, DCore to phone: average=" + sum / phases + " worst=" + worst);
        check(worst <= 5, "a change made in the car does not wait for the one-second read");

        Drive d = new Drive(activity);
        for (int i = 0; i < 10; i++) {
            d.car.turn(1, 44 + i);
            d.run(50);
        }
        long last = now() - d.start - 50;
        d.run(1500);
        System.out.println("simulation knob, ten steps 50 ms apart: updates=" + d.count(5) + " final value="
                + (d.at(value(TEMP, 53), true) - last) + " after the last step");
        check(d.count(5) <= 7 && d.at(value(TEMP, 53), true) - last <= 105, "a turning knob is limited by DCore's 100 ms");

        // The one-second read stays, and nothing else is read without a change.
        d = new Drive(activity);
        d.run(10000);
        check(d.car.reads >= 9 && d.car.reads <= 11 && d.sent.isEmpty(), "quiet car: only the one-second read");
        // Switching the button group off belongs to the one-second read and its debounce.
        d.car.turn(7, 0);
        d.run(700);
        int early = d.count(7);
        d.run(2000);
        check(early == 0 && d.count(7) == 1, "a notice does not switch the button group off");
        d.car.turn(7, 1);
        d.run(1100);
        check(d.count(7) == 2, "the group returns once");

        // Not in front: the connection is given up and a change causes no read.
        check(following(d.phone), "notices are used while climate is in front");
        DanpungCarControl.paused(activity);
        AaListenRefreshTest.invoke(d.phone, "car", null);
        check(!following(d.phone), "no notices in the background");
        DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
        AaListenRefreshTest.invoke(d.phone, "car", null);
        check(following(d.phone), "notices return with the screen");
        // Power off: the reads are refused, so the connection goes too.
        SystemProperties.set("sys.danpung.accstop", "1");
        d.run(1100);
        check(!following(d.phone), "no notices while the car is parked");
        SystemProperties.set("sys.danpung.accstop", "0");
        d.run(1100);
        check(following(d.phone), "notices return with a good read");
        AaListenRefreshTest.invoke(d.phone, "closed", null);
        check(!following(d.phone), "no notices on a closed channel");
    }

    /** ms until the next one-second read */
    private static long untilRead(Drive d) throws Exception {
        return AaListenRefreshTest.deadline((int[])AaListenRefreshTest.field("timing").get(d.phone),2) - now();
    }

    /** What the phone may use while words is the state of the car. */
    private static byte[] group(DanpungCarControl c, int[] words) throws Exception {
        return DanpungCcProto.groupUpdate((int[])AaListenRefreshTest.field("layoutSpec").get(c),
                DAaBridge.nativeControlSnapshot(words[7], words, 0, AaListenRefreshTest.field("vent2StepMask").getInt(c), -1, null)
                        & AaListenRefreshTest.field("shownMask").getInt(c), 0);
    }

    /** TD-099 verifies the relative order of power, fan and fresh readings. */
    private static void permission(Activity activity) throws Exception {
        // The three rear camera views: the permission was back this long before the next one-second read. Mode 2 is driving.
        for (int[] view : new int[][]{{530, 2}, {370, 2}, {870, 1}}) {
            Drive d = new Drive(activity);
            d.car.turn(7, view[1]);
            d.run(2000);
            byte[] all = group(d.phone, d.car.known);
            d.sent.clear();
            long shut = now() - d.start;
            d.car.turn(7, 0);
            byte[] none = group(d.phone, d.car.known);
            d.run(3600);
            check(d.count(7) == 1 && d.at(none, false) - shut >= 1000, "buttons go off once, after the debounce");
            d.run((untilRead(d) - view[0] + 1000) % 1000);
            d.sent.clear();
            long back = now() - d.start;
            d.car.turn(7, view[1]);
            d.run(2500);
            System.out.println("simulation camera closed, one-second read " + view[0] + " ms later: buttons back after "
                    + (d.at(all, false) - back) + " ms");
            check(d.count(7) == 1 && d.at(all, false) >= back && d.at(all, false) - back <= 2,
                    "buttons work as soon as the permission is back");
        }

        // The recorded lengths of the short losses, at every phase of the one-second read, one or two in a row.
        Drive d = new Drive(activity);
        for (int length : new int[]{30, 100, 190, 270, 420, 500}) for (int early = 0; early < 1000; early += 45)
            for (int twice = 0; twice < 2; twice++) {
                d.run((untilRead(d) - early + 1000) % 1000);
                for (int i = 0; i <= twice; i++) {
                    d.car.turn(7, 0);
                    d.run(length);
                    d.car.turn(7, 1);
                    d.run(1000 - length);
                }
            }
        check(d.count(7) == 0, "a short loss is never shown: " + d.count(7));

        // Milliseconds from the first notice. Airflow disappears at 0 and fan at 300. The one-second read
        // comes at 820 and takes both buttons away. The car reports both at 910.
        d = new Drive(activity, "v2:compact:TEMP_DRV,AC:TEMP_PASS,FAN_SPEED,FAN_DIR", 0, 1, FAN, 3, AC);
        d.car.turn(13, 3);
        d.run(2500);
        byte[] all = group(d.phone, d.car.known);
        d.run((untilRead(d) - 820 + 1000) % 1000);
        d.sent.clear();
        long begin = now() - d.start;
        d.car.turn(13, 0);
        d.run(300);
        d.car.turn(2, -1);
        byte[] some = group(d.phone, d.car.known);
        d.run(610);
        d.car.turn(13, 3);
        d.car.turn(2, 1);
        d.run(2500);
        long off = d.at(some, false) - begin, on = d.at(all, false) - begin;
        System.out.println("simulation power on: fan and airflow off at " + off + ", back at " + on);
        check(!Arrays.equals(some, all) && off >= 819 && off <= 822, "a notice does not take single buttons away: " + off);
        check(on >= 910 && on <= 912 && d.count(7) == 2, "fan and airflow return with their values: " + on);
    }

    /** A LISTEN loop with changes in between: notices neither count as a request nor repeat a full reply. */
    private static void listenLoop(Activity activity) throws Exception {
        long[] burst = {0, 1200, 2100, 4700, 6000};
        Drive d = new Drive(activity);
        d.run(20000);
        d.sent.clear();
        long begin = now();
        for (int i = 0; i < burst.length; i++) {
            d.run(begin + burst[i] - now());
            AaListenRefreshTest.invoke(d.phone, "message", AaListenRefreshTest.request(SHOWN));
            d.collect();
            boolean armed = !SystemProperties.get(DanpungAaSide.PROP_PAUSE).isEmpty();
            check(armed == (i >= 3), "pause after four full requests, not earlier");
            d.run(300);
            d.car.turn(2, 4 + i % 2);
        }
        d.run(6000);
        // Two complete replies, one after the quiet time, five changes. No reply is repeated because of a notice.
        check(d.count(4) == 5 && d.count(5) == 3 * SHOWN.length + burst.length && d.count(7) == 0,
                "bounded LISTEN replies " + d.count(5));
        check(DanpungAaSide.takePause(now()) && !DanpungAaSide.takePause(now()), "pause armed once");
    }

    private static boolean noticeThread() {
        return Thread.getAllStackTraces().keySet().stream().anyMatch(t -> t.getName().equals("danpung-cc-evt"));
    }

    private static DanpungCarControl start(GalReceiver receiver, Activity activity) {
        SystemClock.testElapsed = base += 100000L;
        VendorExtensionBase.registered = null;
        DanpungAaSide.begin();
        DanpungCarControl.start(receiver, 1L, activity);
        return (DanpungCarControl)VendorExtensionBase.registered;
    }

    private static void until(java.util.concurrent.Callable<Boolean> done, String reason) throws Exception {
        long end = System.nanoTime() + 5000000000L;
        while (!done.call()) {
            if (System.nanoTime() > end) throw new AssertionError(reason);
            Thread.sleep(2);
        }
    }

    /** The DCore waiter can finish after a close and a new LISTEN on the
     * same service. Neither an old success nor an old error belongs to it. */
    private static void lateNotice(final Activity screen,final int oldReply) throws Exception {
        final Car car=new Car();
        final java.util.concurrent.CountDownLatch held=new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        final AtomicInteger polls=new AtomicInteger(),stops=new AtomicInteger(),reads=new AtomicInteger();
        AaClimateBridgeFixture.daemon=(op,expected)->{
            if(op==0)reads.incrementAndGet();
            return car.reply(op,expected);
        };
        AaClimateBridgeFixture.notices=new AaClimateBridgeFixture.Notices(){
            public int await(int timeoutMs) throws Exception {
                if(polls.incrementAndGet()==1){
                    held.countDown();
                    if(!release.await(6,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("late reply not released");
                    return oldReply;
                }
                Thread.sleep(12);return 0;
            }
            public void stop(){stops.incrementAndGet();}
        };
        Constructor<GalReceiver> make=GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver receiver=make.newInstance();
        final DanpungCarControl phone=start(receiver,screen);
        try{
            phone.onChannelOpened();
            phone.onMessage(AaListenRefreshTest.request(FAN));
            if(!held.await(5,java.util.concurrent.TimeUnit.SECONDS))throw new AssertionError("first wait");
            int delivered=phone.sent.size(), seen=reads.get();
            phone.onChannelClosed();
            phone.onChannelOpened();
            phone.onMessage(AaListenRefreshTest.request(FAN));
            until(()->phone.sent.size()>delivered && reads.get()>seen && following(phone),"reopened with listener");
            int before=reads.get();
            release.countDown();
            until(()->polls.get()>=2 || stops.get()>0,"old response retired");
            // A failure used to switch off the fresh connection. An old
            // success caused an unsolicited read at the frozen clock.
            check(following(phone)&&reads.get()==before,
                "expired notice="+oldReply+" newFollowing="+following(phone)+" extraReads="+(reads.get()-before));
        } finally {
            release.countDown();
            DanpungCarControl.stop(receiver);
            VendorExtensionBase.registered=null;
            until(()->!noticeThread(),"delayed notice worker exit");
            AaClimateBridgeFixture.notices=null;
        }
    }

    /** The real two threads. The clock stands still, so nothing but a notice can make the worker read. */
    private static void threads(final Activity activity) throws Exception {
        final Car car = new Car();
        final SynchronousQueue<Integer> bell = new SynchronousQueue<Integer>();
        final AtomicInteger waiting = new AtomicInteger(), stopped = new AtomicInteger();
        AaClimateBridgeFixture.daemon = car;
        AaClimateBridgeFixture.notices = new AaClimateBridgeFixture.Notices() {
            public int await(int timeoutMs) throws Exception {
                if (timeoutMs != 600) throw new AssertionError("wait " + timeoutMs);
                waiting.incrementAndGet();
                Integer seen = bell.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS);
                return seen == null ? 0 : seen;
            }
            public void stop() { stopped.incrementAndGet(); }
        };
        Constructor<GalReceiver> make = GalReceiver.class.getDeclaredConstructor();
        make.setAccessible(true);
        GalReceiver receiver = make.newInstance();
        final DanpungCarControl phone = start(receiver, activity);
        try {
            check(phone != null && waiting.get() == 0, "no connection before the phone asks for climate");
            phone.onChannelOpened();
            phone.onMessage(AaListenRefreshTest.request(FAN));
            until(() -> waiting.get() > 0, "the notice thread waits once the phone listens");
            for (int level : new int[]{5, 6, 7}) {
                car.turn(2, level);
                bell.put(1);
                until(() -> phone.sent.stream().anyMatch(m -> Arrays.equals(m, value(FAN, car.real[2]))), "notice to phone");
            }
            DanpungCarControl.paused(activity);
            until(() -> stopped.get() == 1, "the connection is closed in the background");
            int idle = waiting.get();
            Thread.sleep(150);
            check(waiting.get() == idle, "and nobody waits there");
            DanpungCarControl.resumed(activity, new SmartSeatSessionTest.Focus(), new View());
            until(() -> waiting.get() > idle, "it returns with the screen");
            bell.put(-1);
            until(() -> stopped.get() == 2, "a lost connection is given up");
            int lost = waiting.get();
            Thread.sleep(150);
            check(waiting.get() == lost, "until the next good one-second read");
        } finally {
            DanpungCarControl.stop(receiver);
            VendorExtensionBase.registered = null;
        }
        until(() -> !noticeThread(), "the thread ends with the session");
        // An older libDAA refuses the wait. The thread ends and the one-second read goes on.
        AaClimateBridgeFixture.notices = null;
        final DanpungCarControl older = start(receiver, activity);
        try {
            check(noticeThread(), "waiting for a subscription");
            older.onChannelOpened();
            older.onMessage(AaListenRefreshTest.request(FAN));
            until(() -> !noticeThread(), "no notices in an older library");
            car.turn(2, 4);
            SystemClock.testElapsed += 1000;
            until(() -> older.sent.stream().anyMatch(m -> Arrays.equals(m, value(FAN, 4))), "one-second read");
        } finally {
            DanpungCarControl.stop(receiver);
            VendorExtensionBase.registered = null;
        }
    }

    private static void lostReads(Activity activity) throws Exception {
        Drive d=new Drive(activity);
        Field cached=AaListenRefreshTest.field("values");
        check(cached.get(d.phone)!=null, "listener did not receive initial climate state");
        d.car.mute=true;
        d.car.known[0]=3;
        d.run(2500);
        check(cached.get(d.phone)!=null && d.count(5)==0,"cached state expired at or before 2500 ms");
        d.run(1);
        check(cached.get(d.phone)==null,"periodic failures retained stale AA climate state at 2501 ms");
        int removed=d.count(5);
        check(removed==SHOWN.length && d.car.writes==0,"missing withdrawal or an OEM write on read expiry");
        d.run(1000);
        check(d.count(5)==removed,"withdrawn values repeated on the next failure");
        System.out.println("lost poll at 2501 ms, withdrawn="+removed+" repeated="+(d.count(5)-removed));
        d.car.known[0]=0;
        d.run(1000);
        check(cached.get(d.phone)!=null && following(d.phone) && d.count(5)==2*removed
                && d.car.writes==0,"fresh value after failure was not recovered");
    }

    static void run(Activity activity) throws Exception {
        taps(activity);
        quickTaps(activity);
        busy(activity);
        ignored(activity);
        carSide(activity);
        lostReads(activity);
        permission(activity);
        listenLoop(activity);
        AaListenRefreshTest.field("current").set(null, null);
        for(int reply:new int[]{1,-1})lateNotice(activity,reply);
        try { threads(activity); }
        catch (AssertionError failed) { failures.add(failed.getMessage()); }
        if (!failures.isEmpty()) throw new AssertionError(failures.size() + " failed: " + new java.util.TreeSet<String>(failures));
    }
}
