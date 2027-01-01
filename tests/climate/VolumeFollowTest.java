// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import com.hkmc.media.MicomAudioManager;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * TD-069. The real DCL1 worker loop, session and channel on a simulated clock. The socket wait is the only thing
 * that lets time pass, so the results do not depend on the speed of the host. The car's level is a plain number
 * that both the stock volume group and the Android audio manager return, as on the registered builds.
 */
public final class VolumeFollowTest {
    private static final long MEDIA = 2317L;
    private static final int PHONE = 77;
    private static int assertions;

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        assertions++;
    }

    /** One 2317 value that reached the phone. */
    static final class Told {
        final long at, level;
        final Object system, muted;
        Told(long at, Map<?, ?> values) {
            this.at = at;
            level = (Long) values.get(MEDIA);
            system = values.get(2306L);
            muted = values.get(2309L);
        }
    }

    private static final class Clear extends VsChannel.Writer {
        Clear(Socket sock, OutputStream os, VehicleState session) { super(sock, os, 0, session); }
        @Override synchronized void send(byte[] p) throws java.io.IOException {
            os.write(p);
            session.noteTx();
        }
    }

    /** The car's volume range when a phone connects. */
    static int scale = 45;

    static final class Car extends DCoreClimateClient.Wire {
        final VehicleState[] state = new VehicleState[1];
        final VsChannel[] lanes = new VsChannel[2];
        final List<Told> told = Collections.synchronizedList(new ArrayList<Told>());
        // The live worker in VolumeLinkTest appends while the test polls.
        final List<String> log = Collections.synchronizedList(new ArrayList<String>());
        final TreeMap<Long, Runnable> script = new TreeMap<Long, Runnable>();
        final DCoreClimateClient client = new DCoreClimateClient(state, this);
        long now = 1000000L, begun = now, end, nextClimate = now + 400;
        int androidReads, sequence;
        boolean cut;
        Runnable beforeSend, duringSend;
        private byte[] ready;

        Car() throws Exception {
            Field writer = VsChannel.class.getDeclaredField("writer");
            writer.setAccessible(true);
            VehicleState.clock = new VehicleState.Clock() {
                public long nowMs() { return now; }
            };
            DanpungClimate.testLog = new DanpungClimate.LogSink() {
                public void log(String line) { log.add(line); }
            };
            final android.media.AudioManager audio = new android.media.AudioManager() {
                public int getStreamMaxVolume(int stream) { return 45; }
                public int getStreamVolume(int stream) {
                    androidReads++;
                    return Math.max(0, MicomAudioManager.level);
                }
            };
            DanpungClimate.application = new android.content.Context() {
                public Object getSystemService(String name) { return "audio".equals(name) ? audio : null; }
            };
            android.os.SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V040.001.261103");
            android.os.SystemProperties.set("sys.danpung.accstop", "");
            MicomAudioManager.level = 10;
            MicomAudioManager.steps = scale;
            MicomAudioManager.during = null;
            MicomAudioManager.reads = MicomAudioManager.wrong = 0;
            client.lanes = lanes;
            connect(PHONE);
            subscribe();
            told.clear();
            gauge(PHONE);
        }

        /** A phone with two open lanes. */
        void connect(int nativeSession) throws Exception {
            VehicleState session = new VehicleState(new VsChannel.Log() {
                public void log(String line) { log.add(line); }
            }, true, false, CpClimateCatalog.DEFAULT, 127, 0, nativeSession);
            session.car = client;
            session.sessionGen = VsChannel.sessionGen;
            for (int i = 0; i < 2; i++) {
                lanes[i] = new VsChannel(i, null, session.out, state, lanes);
                lanes[i].current = new Socket();
                Field writer = VsChannel.class.getDeclaredField("writer");
                writer.setAccessible(true);
                writer.set(lanes[i], new Clear(lanes[i].current, new OutputStream() {
                    public void write(int b) { throw new AssertionError(); }
                    public void write(byte[] frame) throws IOException {
                        Runnable other = beforeSend;
                        beforeSend = null;
                        if (other != null) other.run();
                        if (cut) throw new IOException("cut");
                        sent(frame);
                        other = duringSend;
                        duringSend = null;
                        if (other != null) other.run();
                    }
                }, session));
            }
            synchronized (state) { state[0] = session; }
        }

        void sent(byte[] frame) {
            Map<Object, Object> outer = VehicleState.map(OpackCodec.decode(
                    Arrays.copyOfRange(frame, VsChannel.HEADER, frame.length)));
            Map<Object, Object> values = VehicleState.map(VehicleState.map(OpackCodec.decode(
                    (byte[]) outer.get("pluginData"))).get("values"));
            if (values.containsKey(MEDIA)) told.add(new Told(now, values));
        }

        List<VehicleState.Out> answer(String command, Object values) {
            return state[0].handle(1, VehicleState.wrap(
                    VehicleState.dict("command", command, "transactionID", 5L, "values", values)));
        }

        void ask(String command, Object values) { lanes[1].deliver(state[0], answer(command, values)); }

        /** The phone closes one stream. */
        void hangUp(int lane) {
            try {
                Field writer = VsChannel.class.getDeclaredField("writer");
                writer.setAccessible(true);
                writer.set(lanes[lane], null);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            VsChannel.close(lanes[lane].current);
            lanes[lane].current = null;
            state[0].mediaClosed(lane);
        }

        void subscribe() { ask("registerRequest", Arrays.asList(1538L, 2306L, 2309L, MEDIA)); }

        Car at(long ms, Runnable event) {
            script.put(begun + ms, event);
            return this;
        }

        Car turn(long ms, final int level) {
            return at(ms, new Runnable() {
                public void run() { MicomAudioManager.level = level; }
            });
        }

        /** Runs the worker for this many simulated milliseconds. */
        Car run(long ms) {
            end = begun + ms;
            client.run();
            return this;
        }

        int open() { return 3; }
        void close(int fd) { }

        int send(int fd, byte[] frame, int timeoutMs) {
            if (frame[5] == 1) ready = frame(2, 12);
            if (frame[5] == 0x10) {
                ready = frame(0x11, 8);
                System.arraycopy(frame, 8, ready, 8, 4);
                ready[12] = (byte) AaClimateMap.ANSWERED;
            }
            return frame.length;
        }

        // Unmeasured climate words. Only the arrival of the message matters.
        private byte[] frame(int op, int head) {
            byte[] f = new byte[8 + head + 4 * AaClimateMap.REPLY_WORDS];
            f[0] = 'D'; f[1] = 'C'; f[2] = 'L'; f[3] = '1'; f[4] = 2; f[5] = (byte) op;
            f[6] = (byte) (f.length - 8);
            f[7] = (byte) (f.length - 8 >>> 8);
            Arrays.fill(f, 8 + head, f.length, (byte) -1);
            f[8] = (byte) ++sequence;
            f[9] = (byte) (sequence >>> 8);
            return f;
        }

        // The worker waits here. Climate answers keep their 400 ms rhythm.
        int recv(int fd, byte[] into, int timeoutMs) {
            long until = now + timeoutMs;
            if (ready == null) {
                boolean climate = nextClimate <= until;
                if (climate) until = nextClimate;
                while (!script.isEmpty() && script.firstKey() <= until) {
                    now = Math.max(now, script.firstKey());
                    script.pollFirstEntry().getValue().run();
                }
                now = Math.max(now, until);
                if (now >= end) {
                    lanes[0] = lanes[1] = null;
                    client.shutdown();
                    return 0;
                }
                if (!climate) return 0;
                nextClimate = now + 400;
                ready = frame(0x21, 12);
            }
            byte[] f = ready;
            ready = null;
            System.arraycopy(f, 0, into, 0, f.length);
            return f.length;
        }

        long last() { return told.isEmpty() ? -1 : told.get(told.size() - 1).level; }

        int lines(String start) {
            int n = 0;
            for (String line : log) if (line.startsWith(start)) n++;
            return n;
        }
    }

    // The panel worker owns this verdict; HostVolumeGateTest covers how it is reached. Before TD-069 there was none.
    static void gauge(int nativeSession) throws Exception {
        try {
            Field gauge = CpMusicPanel.class.getDeclaredField("gauge");
            gauge.setAccessible(true);
            gauge.setInt(null, nativeSession);
        } catch (NoSuchFieldException older) {
            // nothing to open
        }
    }

    private static Runnable gate(final int nativeSession) {
        return new Runnable() {
            public void run() {
                try {
                    gauge(nativeSession);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
        };
    }

    /** TD-067: the phone's whole gauge is 40 % of the car's range. */
    static long percent(int level, int steps) {
        int cap = steps * 40 / 100;
        return (Math.min(level, cap) * 100 + cap / 2) / cap;
    }

    static void oneStepArrivesAtAnyPhase() throws Exception {
        long worst = 0, total = 0;
        int n = 0;
        for (int phase = 0; phase < 2000; phase += 37, n++) {
            Car car = new Car().turn(4000 + phase, 11).run(8000);
            check(car.told.size() == 1 && car.last() == percent(11, 45), "one message for one step");
            Told only = car.told.get(0);
            long delay = only.at - car.begun - 4000 - phase;
            check(delay >= 0 && delay <= 200, "one step reaches the phone within 200 ms, took " + delay);
            check(only.system.equals(only.level) && only.muted == null, "both volume items move together");
            worst = Math.max(worst, delay);
            total += delay;
        }
        System.out.println("volume model (simulated clock): mean " + total / n + " ms, worst " + worst + " ms, "
                + n + " phases");
    }

    static void quickTurnKeepsOnlyTheNewestLevel() throws Exception {
        scale = 75;
        Car car = new Car();
        scale = 45;
        for (int i = 1; i <= 20; i++) car.turn(3000 + 30 * i, 10 + i);
        for (int i = 1; i <= 25; i++) car.turn(5000 + 25 * i, 30 - i);
        car.run(9000);
        long previous = percent(10, 75);
        int rising = 0;
        for (Told t : car.told) {
            if (t.at < car.begun + 5000) {
                check(t.level > previous, "never an older level while turning up");
                rising++;
            } else {
                check(t.level < previous, "never an older level while turning down");
            }
            previous = t.level;
        }
        check(rising >= 5 && rising <= 8 && car.told.size() - rising <= 9, "bounded updates during a turn");
        check(car.told.get(rising - 1).level == percent(30, 75)
                && car.told.get(rising - 1).at <= car.begun + 3600 + 200, "the last level up is sent");
        check(car.last() == percent(5, 75) && car.told.get(car.told.size() - 1).at <= car.begun + 5625 + 200,
                "the last level down is sent");
        check(car.lines("cpvoltx ") == car.told.size(), "one timing line per update");
    }

    static void unchangedLevelSendsNothing() throws Exception {
        Car car = new Car().run(10000);
        check(car.told.isEmpty() && car.lines("cpvoltx ") == 0, "nothing to say about an unchanged level");
        check(MicomAudioManager.reads <= 10 * 11 + 6 && car.androidReads == 0, "at most one short read per wait");
        // Back to the old level between two reads.
        car = new Car().turn(3010, 11).turn(3020, 10).run(5000);
        check(car.told.isEmpty(), "a level that returned before the next read");
        car = new Car().turn(3000, 0).run(5000);
        check(car.told.size() == 1 && Boolean.TRUE.equals(car.told.get(0).muted), "level 0 reads as muted");
    }

    /** Samples of a run in which the gauge is never shown: only the regular two-second reads. */
    private static int quietReads(Car car) throws Exception {
        MicomAudioManager.reads = 0;
        gauge(0);
        car.turn(4030, 11).run(10000);
        return MicomAudioManager.reads;
    }

    static void noExtraReadWithoutTheGauge() throws Exception {
        // Wired, S0, background and calls all leave the verdict at 0 (HostVolumeGateTest).
        Car car = new Car();
        check(quietReads(car) <= 6, "only the regular samples");
        check(car.told.size() == 1 && car.lines("cpvoltx ") == 0, "the regular sample still reports the level");

        car = new Car();
        car.connect(PHONE);
        MicomAudioManager.reads = 0;
        car.turn(4030, 11).run(10000);
        check(MicomAudioManager.reads <= 6 && car.told.isEmpty(), "no subscription, no extra read");

        car = new Car();
        MicomAudioManager.reads = 0;
        car.at(1, new Runnable() {
            public void run() { android.os.SystemProperties.set("sys.danpung.accstop", "1"); }
        }).turn(4000, 11).run(8000);
        check(MicomAudioManager.reads <= 2 && car.told.isEmpty(), "parked");
        android.os.SystemProperties.set("sys.danpung.accstop", "");

        // Leaving the screen stops the reads, coming back resumes them.
        car = new Car();
        final int[] seen = new int[2];
        car.at(2000, gate(0)).at(2001, new Runnable() {
            public void run() { seen[0] = MicomAudioManager.reads; }
        }).at(7999, new Runnable() {
            public void run() { seen[1] = MicomAudioManager.reads; }
        }).at(8000, gate(PHONE)).turn(9000, 12).run(10000);
        check(seen[1] - seen[0] <= 4, "background, call or camera");
        check(car.last() == percent(12, 45) && car.told.get(0).at <= car.begun + 9200, "back on the screen");
    }

    static void disconnectAndNextPhone() throws Exception {
        final Car car = new Car();
        final int[] seen = new int[3];
        car.at(3000, new Runnable() {
            public void run() {
                synchronized (car.state) { car.state[0] = null; }
                seen[0] = MicomAudioManager.reads;
            }
        }).turn(3500, 20).at(5000, new Runnable() {
            public void run() {
                seen[1] = MicomAudioManager.reads;
                try {
                    car.connect(PHONE + 1);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                car.subscribe();
                car.told.clear();
                seen[2] = MicomAudioManager.reads;
            }
        }).turn(6010, 21).run(6900);
        check(seen[1] == seen[0], "nothing is read after a disconnect");
        // The verdict still names the previous phone, so the new one gets the regular sample only.
        check(MicomAudioManager.reads - seen[2] <= 2 && car.lines("cpvoltx ") == 0,
                "another phone never inherits the gauge");

        final Car cut = new Car();
        cut.at(3000, new Runnable() {
            public void run() { cut.cut = true; }
        }).turn(3010, 20).at(3300, new Runnable() {
            public void run() { seen[0] = MicomAudioManager.reads; }
        }).run(9000);
        check(cut.told.isEmpty() && MicomAudioManager.reads - seen[0] <= 4, "a failed delivery ends the fast reads");

        // The screen changes while the service call is still running.
        final Car late = new Car();
        late.at(3000, new Runnable() {
            public void run() {
                MicomAudioManager.level = 20;
                MicomAudioManager.during = gate(0);
            }
        }).run(3900);
        check(late.told.isEmpty(), "a reading that outlived the gauge is not sent early");
    }

    static void failedReadKeepsTheOldBehaviour() throws Exception {
        Car car = new Car();
        final Car lost = car;
        final int[] seen = new int[2];
        final int[] real = { 10 };
        // The service disappears, but the Android value is still there.
        DanpungClimate.application = new android.content.Context() {
            public Object getSystemService(String name) {
                return new android.media.AudioManager() {
                    public int getStreamMaxVolume(int stream) { return 45; }
                    public int getStreamVolume(int stream) { lost.androidReads++; return real[0]; }
                };
            }
        };
        car.at(3000, new Runnable() {
            public void run() { MicomAudioManager.level = -1; }
        }).at(3200, new Runnable() {
            public void run() { seen[0] = MicomAudioManager.reads; }
        }).at(3300, new Runnable() {
            public void run() { real[0] = 15; }
        }).at(9900, new Runnable() {
            public void run() { seen[1] = MicomAudioManager.reads; }
        }).run(10000);
        check(seen[1] == seen[0], "a missing service is not polled");
        check(car.androidReads > 0 && car.told.size() == 1 && car.last() == percent(15, 45)
                && car.told.get(0).at <= car.begun + 3300 + 2100, "the regular sample takes over");
        check(car.lines("cpvoltx ") == 0, "and is not reported as a fast update");

        // An unregistered build keeps the Android route from the start.
        car = new Car();
        android.os.SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V041.001.270101");
        RuntimeFixture.resetTelemetry();
        car.turn(4000, 11).run(8000);
        check(car.androidReads > 0 && car.told.size() == 2 && car.told.get(0).level == 22 && car.last() == 24
                && car.lines("cpvoltx ") == 0, "unknown build: the whole range, as before");
    }

    static void nothingIsSwallowed() throws Exception {
        // The phone reads the battery level just after a step. The answer refreshes every stored value.
        final Car car = new Car();
        car.turn(4005, 14).at(4006, new Runnable() {
            public void run() { car.ask("readRequest", Arrays.asList(1538L)); }
        }).run(9000);
        check(car.told.size() == 1 && car.last() == percent(14, 45) && car.told.get(0).at <= car.begun + 4205,
                "a level stored by another request is still sent");

        // The phone's own value wins for its usual time, then the car's level returns.
        final Field holds = VehicleState.class.getDeclaredField("heldSince");
        holds.setAccessible(true);
        final Car held = new Car();
        held.at(4000, new Runnable() {
            @SuppressWarnings("unchecked")
            public void run() {
                VehicleState session = held.state[0];
                held.lanes[1].deliver(session, session.fromCar(Collections.<Long, Object>singletonMap(MEDIA, 90L)));
                try {
                    ((Map<Long, Long>) holds.get(session)).put(MEDIA, held.now);
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            }
        }).run(9000);
        long back = held.told.get(held.told.size() - 1).at - held.begun - 4000;
        check(held.told.size() == 2 && held.told.get(0).level == 90 && held.last() == percent(10, 45)
                && back >= VehicleState.HOLD_MS && back <= VehicleState.HOLD_MS + 200, "the hold time is unchanged");
    }

    /** The answer was built before the step and reaches the phone after the newer notification. */
    static void lateAnswerIsCorrected() throws Exception {
        for (final String command : new String[] { "readRequest", "registerRequest" }) {
            final Car car = new Car();
            final List<VehicleState.Out> answer = new ArrayList<VehicleState.Out>();
            car.at(4000, new Runnable() {
                public void run() { answer.addAll(car.answer(command, Arrays.asList(MEDIA))); }
            }).turn(4005, 14).at(4255, new Runnable() {
                public void run() { car.lanes[1].deliver(car.state[0], answer); }
            }).run(9000);
            check(car.told.size() >= 2 && car.told.get(0).level == percent(14, 45)
                    && car.told.get(1).level == percent(10, 45) && car.told.get(1).at == car.begun + 4255,
                    command + ": the old level arrives last");
            check(car.told.size() == 3 && car.last() == percent(14, 45) && car.told.get(2).at <= car.begun + 4455,
                    command + ": the phone ends on the car's level, last told " + car.last());
        }
    }

    /** Two threads send at the same time. The older level goes out second, before the first sender has noted its own. */
    static void crossedAnswersAreCorrected() throws Exception {
        final Car car = new Car();
        final List<VehicleState.Out> answer = new ArrayList<VehicleState.Out>();
        car.at(4000, new Runnable() {
            public void run() { answer.addAll(car.answer("readRequest", Arrays.asList(MEDIA))); }
        }).at(4005, new Runnable() {
            public void run() {
                MicomAudioManager.level = 14;
                car.duringSend = new Runnable() {
                    public void run() { car.lanes[1].deliver(car.state[0], answer); }
                };
            }
        }).run(9000);
        check(car.told.size() == 3 && car.told.get(0).level == percent(14, 45) && car.told.get(1).level == percent(10, 45)
                && car.last() == percent(14, 45) && car.told.get(2).at <= car.told.get(1).at + 200,
                "crossed answers end on the car's level, last told " + car.last());
    }

    /** Lane 0 starts to answer first, the newer level leaves on lane 1 before it, and lane 0 also finishes first. */
    static void overlappingLanesAreCorrected() throws Exception {
        final Car car = new Car();
        final CountDownLatch started = new CountDownLatch(1), newer = new CountDownLatch(1);
        final Thread[] lane0 = new Thread[1];
        car.at(4000, new Runnable() {
            public void run() {
                final VehicleState session = car.state[0];
                final List<VehicleState.Out> answer = session.handle(0, VehicleState.wrap(VehicleState.dict(
                        "command", "readRequest", "transactionID", 5L, "values", Arrays.asList(MEDIA))));
                MicomAudioManager.level = 14;
                car.beforeSend = new Runnable() {
                    public void run() {
                        started.countDown();
                        await(newer);
                    }
                };
                car.duringSend = new Runnable() {
                    public void run() {
                        newer.countDown();
                        try {
                            lane0[0].join(20000);
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                };
                lane0[0] = new Thread() {
                    public void run() { car.lanes[0].deliver(session, answer); }
                };
                lane0[0].setDaemon(true);
                lane0[0].start();
                await(started);
            }
        }).run(9000);
        check(!lane0[0].isAlive() && car.told.size() >= 2 && car.told.get(0).level == percent(14, 45)
                && car.told.get(1).level == percent(10, 45), "the older level leaves last");
        check(car.told.size() == 3 && car.last() == percent(14, 45) && car.told.get(2).at <= car.told.get(1).at + 200,
                "overlapping lanes end on the car's level after one correction, last told " + car.last()
                + " in " + car.told.size() + " messages");
    }

    /** A level that reached neither lane was not told, and that send is over. */
    static void aFailedSendIsOver() throws Exception {
        Car car = new Car();
        VehicleState session = car.state[0];
        car.cut = true;
        car.ask("readRequest", Arrays.asList(MEDIA));
        check(car.told.isEmpty() && session.toldLevel == percent(10, 45), "a failed send tells nothing");
        session.levelSending();
        session.levelSending();
        session.levelSent(31, true);
        session.levelSent(22, true);
        check(session.toldLevel == -1, "only the two later sends overlapped, and both have ended");
        session.levelSending();
        session.levelSent(31, true);
        check(session.toldLevel == 31, "a send alone is known again");
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(20, TimeUnit.SECONDS), "the other lane answers");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** The fast reads are off, as on another screen. The regular sample repeats a level that the phone may have missed. */
    static void aMissedLevelIsRepeatedOnAnyScreen() throws Exception {
        final Car car = new Car();
        gauge(0);
        final List<VehicleState.Out> answer = new ArrayList<VehicleState.Out>();
        car.at(2500, new Runnable() {
            public void run() { answer.addAll(car.answer("readRequest", Arrays.asList(MEDIA))); }
        }).turn(2505, 14).at(5000, new Runnable() {
            public void run() { car.lanes[1].deliver(car.state[0], answer); }
        }).run(16000);
        check(car.told.size() == 3 && car.told.get(0).level == percent(14, 45) && car.told.get(1).level == percent(10, 45)
                && car.last() == percent(14, 45) && car.told.get(2).at <= car.begun + 5000 + 2100,
                "the car's level again after at most one regular sample, and only once: " + car.told.size());
        check(car.told.get(2).system.equals(car.told.get(2).level) && Boolean.FALSE.equals(car.told.get(2).muted),
                "all followed volume items together");
    }

    /** The stream that carried the level closes. The next sample tells it on the other one, without a turn of the knob. */
    static void oneClosedLaneMovesTheGauge() throws Exception {
        final Car car = new Car();
        car.at(3000, new Runnable() {
            public void run() { car.hangUp(1); }
        }).turn(9000, 11).run(12000);
        check(car.told.size() == 2 && car.told.get(0).level == percent(10, 45) && car.told.get(0).at <= car.begun + 5100
                && car.last() == percent(11, 45) && car.told.get(1).at <= car.begun + 9200,
                "the other lane carries the gauge");
        check(car.lines("VS no stream left") == 0, "an open lane is used");

        final Car gone = new Car();
        gone.at(3000, new Runnable() {
            public void run() {
                gone.hangUp(1);
                gone.hangUp(0);
            }
        }).run(20000);
        check(gone.told.isEmpty() && gone.lines("VS no stream left") == 0, "nothing to send to and nothing to log");
    }

    /** With tests/core/test_volume_follow.py's stand-in for the screen worker. A screen event was lost. */
    static void aLostScreenEventIsRepaired() throws Exception {
        final Field front = CpMusicPanel.class.getDeclaredField("front"), asked = CpMusicPanel.class.getDeclaredField("asked");
        final Car car = new Car();
        gauge(0);
        front.setBoolean(null, false);
        asked.setInt(null, 0);
        final int[] seen = new int[2];
        car.turn(3000, 11).turn(5010, 12).at(7900, new Runnable() {
            public void run() {
                try {
                    seen[0] = asked.getInt(null);
                    front.setBoolean(null, true);
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
            }
        }).at(11990, new Runnable() {
            public void run() {
                try { seen[1] = asked.getInt(null); } catch (IllegalAccessException e) { throw new AssertionError(e); }
            }
        }).turn(12000, 13).turn(15000, 14).run(20000);
        check(seen[0] == 2, "one question per changed sample on another screen: " + seen[0]);
        check(seen[1] == 2, "no question while the level stands");
        check(asked.getInt(null) == 3 && car.told.size() == 4, "the next turn asks once more and opens the gauge");
        check(car.told.get(2).at <= car.begun + 14100 && car.told.get(3).at <= car.begun + 15200, "live again");
        System.out.println("REPAIRED");
    }

    static void seventyFiveStepCar() throws Exception {
        Car car = new Car();
        MicomAudioManager.steps = 75;
        MicomAudioManager.level = 15;
        car.run(3000);
        check(car.last() == 50, "the car's own scale");
        car = new Car();
        MicomAudioManager.steps = 75;
        car.turn(3000, 24).turn(5000, 30).turn(7000, 60).turn(9000, 31).run(12000);
        int n = car.told.size();
        check(car.told.get(n - 2).level == 80 && car.last() == 100 && car.told.get(n - 1).at <= car.begun + 5200,
                "the gauge reaches its end at 40 % and stays there");
        for (int i = 1; i < n; i++) check(car.told.get(i).level > car.told.get(i - 1).level, "no flicker between two scales");
    }

    static void timingLineHoldsNumbersOnly() throws Exception {
        Car car = new Car().turn(3010, 11).run(4000);
        check(car.lines("cpvoltx ") == 1 && car.lines("VS car set volume") == 0 && car.lines("VS car set mute") == 0,
                "timing instead of the level");
        for (String line : car.log) if (line.startsWith("cpvoltx "))
            check(line.matches("cpvoltx v=1 gap=\\d{1,3} read=\\d+ tx=\\d+ lane=1"), line);
    }

    public static void main(String[] args) throws Exception {
        VehicleState.Clock clock = VehicleState.clock;
        android.content.Context application = DanpungClimate.application;
        String rail = DanpungClimate.rail, product = android.os.SystemProperties.get("ro.build.product");
        File control = DanpungClimate.activeControl, boot = DanpungClimate.activeBootId;
        int override = DanpungClimate.climateOverride;
        DanpungClimate.LogSink log = DanpungClimate.testLog;
        CpVehicleTelemetry.Source source = CpVehicleTelemetry.testSource;
        try {
            RuntimeFixture.resetTelemetry();
            DanpungClimate.rail = ClimateAuthority.DCORE;
            DanpungClimate.activeControl = DanpungClimate.activeBootId = new File("no-such-control");
            DanpungClimate.climateOverride = 1;
            if (args.length == 1 && args[0].equals("--log")) {
                scale = 75;
                Car car = new Car();
                scale = 45;
                for (int i = 1; i <= 10; i++) car.turn(3000 + 60 * i, 10 + i);
                for (String line : car.run(5000).log) if (line.startsWith("cpvoltx ")) System.out.println("ROW " + line);
                return;
            }
            if (args.length == 1 && args[0].equals("--repair")) {
                aLostScreenEventIsRepaired();
                return;
            }
            oneStepArrivesAtAnyPhase();
            quickTurnKeepsOnlyTheNewestLevel();
            unchangedLevelSendsNothing();
            noExtraReadWithoutTheGauge();
            disconnectAndNextPhone();
            failedReadKeepsTheOldBehaviour();
            nothingIsSwallowed();
            lateAnswerIsCorrected();
            crossedAnswersAreCorrected();
            overlappingLanesAreCorrected();
            aFailedSendIsOver();
            aMissedLevelIsRepeatedOnAnyScreen();
            oneClosedLaneMovesTheGauge();
            seventyFiveStepCar();
            timingLineHoldsNumbersOnly();
            check(MicomAudioManager.wrong == 0, "only the level and range of music group 4");
        } finally {
            gauge(0);
            MicomAudioManager.level = -1;
            MicomAudioManager.during = null;
            RuntimeFixture.resetTelemetry();
            CpVehicleTelemetry.testSource = source;
            VehicleState.clock = clock;
            DanpungClimate.application = application;
            DanpungClimate.rail = rail;
            DanpungClimate.activeControl = control;
            DanpungClimate.activeBootId = boot;
            DanpungClimate.climateOverride = override;
            DanpungClimate.testLog = log;
            android.os.SystemProperties.set("ro.build.product", product);
        }
        System.out.println("VolumeFollowTest " + assertions + " checks");
    }
}
