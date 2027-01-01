// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import android.os.Handler;
import android.os.SystemClock;
import android.os.SystemProperties;
import com.daudio.app.dipo.service.DipoService;
import com.ev6.cpwl.AttachPeer;
import com.ev6.cpwl.Bridge;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The phone reaches the head unit before stock has created a receiver. The projection owner, the theme worker, its
 * published files and the iAP2 gate are the product's; the clock, the Bluetooth peer and the climate listeners are not.
 */
public final class FirstAttachOrder {
    static final String A = AttachPeer.A, B = AttachPeer.B;
    /** From BT_ATTACHED to the capability question of the iAP2 process in the field logs of two reboots. */
    static final long GATE_AFTER_ATTACH_MS = 70L;
    static File root, dir, themeFlag, climateFlag;
    static DanpungTheme.Worker worker;
    static DipoService service;
    static final List<Boolean> gates = new ArrayList<Boolean>();
    static int seenSent;
    static int checks;

    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason + " sent=" + Bridge.sent + " gates=" + gates + " state="
                + (worker == null ? "-" : worker.lastState + "/" + worker.lastWhy) + " now=" + Handler.nowMs);
        checks++;
    }

    /** One reboot up to the moment CarPlayService.onCreate returns. */
    static void boot(long at, long prepareMs, boolean split) throws Exception {
        clock(at);
        gates.clear();
        seenSent = 0;
        AttachPeer.reset();
        accessPoint(false, null, "10.9.0.1");
        SystemProperties.reset();
        CpLayoutDiag.reset();
        CpLayoutDiag.testNow = at;
        DanpungTheme.reset();
        for (File old : dir.listFiles()) check(old.delete(), "clean files");
        Files.write(new File(dir, DanpungTheme.IDENTITY).toPath(), ("deviceID=02:00:00:00:00:01\n"
                + "pi=00112233-4455-6677-8899-aabbccddeeff\nsourceVersion=1.2.3\n").getBytes("UTF-8"));
        for (File flag : new File[] { themeFlag, climateFlag }) Files.write(flag.toPath(), new byte[] { '1', '\n' });
        SystemProperties.set(DanpungTheme.PROP, "1");
        SystemProperties.set(DanpungClimate.PROP_ON, "1");
        SystemProperties.set("sys.danpung.d.carplay", "1");
        DipoService.reset();
        DipoService.at.split = split;
        DipoService.at.full = !split;
        DipoService.broken = false;
        service = DipoService.at;
        DanpungClimate.boot(dir, climateFlag, themeFlag, prepareMs);
        AttachPeer.attach(dir, new Wifi());
        DanpungTheme.reset();
        worker = new DanpungTheme.Worker(AttachPeer.context(), dir, themeFlag, climateFlag);
        Field live = DanpungTheme.class.getDeclaredField("worker");
        live.setAccessible(true);
        live.set(null, worker);
        pass(worker, 42L);
    }

    public static final class Wifi {
        public Object getWifiApConfiguration() { return new Config(); }
        public int getWifiApMode() { return 2; }
    }

    public static final class Config {
        public String SSID = "\"Fixture_AP\"", preSharedKey = "\"Fixture42Key\"";
        public String ConnectivitySSID = "Fixture_AP", ConnectivityPSK = "Fixture42Key";
        public Object vendorSpecific = new Object();
        public int apMode = 2, channel = 149;
    }

    /** The worker's own loop, on the shared virtual clock. */
    static void pass(final DanpungTheme.Worker w, long delay) {
        Bridge.sHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (w != worker) return;
                w.refresh();
                pass(w, DanpungTheme.FAST_MS);
            }
        }, delay);
    }

    static void clock(long now) {
        Handler.nowMs = SystemClock.nowMs = SystemClock.T = now;
        CpLayoutDiag.testNow = now;
        AttachPeer.mono(now * 1000000L);
    }

    static void until(long at) throws Exception {
        while (Handler.nowMs < at) {
            long next = Handler.nowMs + 1L;
            SystemClock.nowMs = SystemClock.T = CpLayoutDiag.testNow = next;
            AttachPeer.mono(next * 1000000L);
            Bridge.sHandler.advance(1L);
            while (seenSent < Bridge.sent.size()) {
                seenSent++;
                Bridge.sHandler.postDelayed(new Runnable() {
                    @Override public void run() { gates.add(gate()); }
                }, GATE_AFTER_ATTACH_MS);
            }
        }
    }

    static boolean gate() {
        try {
            Method gate = Class.forName("kr.danpung.DanpungThemeGate").getDeclaredMethod(
                    "supported", File.class, File.class, File.class);
            gate.setAccessible(true);
            return (Boolean) gate.invoke(null, themeFlag, dir, new File("/proc"));
        } catch (Exception broken) {
            throw new AssertionError(broken);
        }
    }

    static boolean offered() {
        return new File(dir, DanpungTheme.READY).isFile() || new File(dir, DanpungTheme.REPLY).isFile();
    }

    static long delay(long sppUp) {
        return Bridge.sentAt.get(0) - sppUp;
    }

    /** Two reboots of the same car in which the first connection stayed on the standard screen. */
    static void phoneFirst() throws Exception {
        wakeAfterSettings();
        wakeBeforeSleep();

        long[][] boots = { { 37772L, 38326L, 41176L }, { 38826L, 39177L, 41000L } };
        for (long[] b : boots) {
            for (long prepare : new long[] { 110L, 330L, 550L }) {
                boot(b[0], prepare, false);
                until(b[1]);
                Bridge.onSppUp(A);
                until(b[2]);
                check(gates.equals(Collections.singletonList(true)), "first connection without the theme, prepare=" + prepare);
                check(Bridge.sent.size() == 1 && delay(b[1]) >= 0L && delay(b[1]) <= 1000L, "attach within one second");
                DanpungTheme.projectionSelected(1920);
                until(b[2] + 2000L);
                check(offered() && worker.lastState == 3, "the created receiver keeps the reply");
            }
        }
        // Already ready: the attach goes out at once.
        boot(30000L, 330L, false);
        until(90476L);
        Bridge.onSppUp(A);
        until(90600L);
        check(delay(90476L) == 0L && gates.equals(Collections.singletonList(true)), "a ready theme never waits");
    }

    static void wakeAfterSettings() throws Exception {
        // The worker saw feature flags off on its first pass and entered
        // the one-second sleep. At the first SPP offer both are now enabled.
        boot(37772L,330L,false);
        DanpungClimate.publishScreenWidth(worker.context);
        worker.selectExpected(DanpungClimate.expectedWidth());
        Files.delete(themeFlag.toPath());
        worker.setDaemon(true);
        worker.start();
        try {
            long end=System.nanoTime()+3000000000L;
            while (System.nanoTime()<end && worker.getState()!=Thread.State.TIMED_WAITING)
                Thread.sleep(1);
            synchronized (worker) {
                check(worker.getState()==Thread.State.TIMED_WAITING && worker.lastState==0,"initial disabled pass");
                clock(38326L);
                Files.write(themeFlag.toPath(),new byte[]{'1','\n'});
                check(DanpungTheme.attachMayWait(),"wide eligible offer");
                check(worker.armed==38326L,"wake eligible first offer immediately, armed="+worker.armed);
            }
        } finally {
            DanpungTheme.attachHeld(0L,false,0);
            worker.close();
            worker.join(2000L);
        }
    }

    /** The first SPP offer can arrive between a disabled pass and its wait.
     * Hold that exact interval open from the diagnostic callback. */
    static void wakeBeforeSleep() throws Exception {
        boot(37772L,330L,false);
        DanpungClimate.publishScreenWidth(worker.context);
        worker.selectExpected(DanpungClimate.expectedWidth());
        Files.delete(themeFlag.toPath());
        final java.util.concurrent.CountDownLatch seen = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        CpLayoutDiag.Sink prior = CpLayoutDiag.sink;
        CpLayoutDiag.sink = new CpLayoutDiag.Sink() {
            public void prop(String k,String v) {}
            public void line(String text) {
                if (!text.startsWith("cptheme v=2 ") || !text.contains(" st=0 ")) return;
                seen.countDown();
                try { release.await(); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            }
        };
        worker.setDaemon(true);
        worker.start();
        try {
            check(seen.await(3, java.util.concurrent.TimeUnit.SECONDS), "disabled pass not observed");
            clock(38326L);
            Files.write(themeFlag.toPath(),new byte[]{'1','\n'});
            check(DanpungTheme.attachMayWait(),"eligible before timed wait");
            check(worker.armed == 38326L, "offer lost before sleep, armed=" + worker.armed);
            release.countDown();
            long end = System.nanoTime()+800000000L;
            while (worker.lastState==0 && System.nanoTime()<end) Thread.sleep(2L);
            check(worker.lastState!=0,"waiting a full second after an eligible offer");
        } finally {
            release.countDown();
            worker.close();
            worker.join(2000L);
            CpLayoutDiag.sink = prior;
            DanpungTheme.attachHeld(0L,false,0);
        }
    }

    static void sent(String reason, long spp, boolean theme) throws Exception {
        until(spp + 1200L);
        check(Bridge.sent.size() == 1 && delay(spp) == 0L, reason + ": sent at once");
        check(gates.equals(Collections.singletonList(theme)), reason + ": theme offer " + theme);
    }

    static void noWait() throws Exception {
        boot(37772L, 330L, true);
        until(38000L);
        Bridge.onSppUp(A);
        sent("split at boot", 38000L, false);
        DanpungTheme.projectionSelected(1280);
        until(42000L);
        check(!offered() && !DanpungTheme.enabled(climateFlag, themeFlag), "split receiver after a split boot");

        boot(37772L, 330L, false);
        SystemProperties.set(DanpungTheme.PROP, "0");
        until(37900L);
        Bridge.onSppUp(A);
        sent("wide with the theme off", 37900L, false);

        boot(37772L, 330L, false);
        SystemProperties.set(DanpungTheme.PROP_GUARD, "1");
        until(37900L);
        Bridge.onSppUp(A);
        sent("guard active", 37900L, false);

        boot(37772L, 330L, false);
        check(new File(dir, DanpungTheme.IDENTITY).delete(), "identity");
        until(37900L);
        Bridge.onSppUp(A);
        sent("first use, receiver identity unknown", 37900L, false);

        boot(37772L, 330L, false);
        until(37900L);
        Bridge.onSppUp("AA:BB:CC:DD:EE:99");
        until(39500L);
        check(Bridge.sent.isEmpty() && !Bridge.sSession, "a phone that is not paired is neither sent nor held");
    }

    /** The hotspot gets its address this long after the first request to start it. The tether broadcast wakes the worker. */
    static void hotspotAfter(final long requestToAddress, final boolean external) {
        accessPoint(external, null, external ? new String[] { "10.9.0.1" } : new String[0]);
        Bridge.sHandler.postDelayed(new Runnable() {
            @Override public void run() {
                if (Bridge.hotspotAt.isEmpty() || Handler.nowMs < Bridge.hotspotAt.get(0) + requestToAddress) {
                    Bridge.sHandler.postDelayed(this, 1L);
                    return;
                }
                if (external) accessPoint(true, new ExternalLease());
                else accessPoint(false, null, "10.9.0.1");
                worker.onWakeBroadcast(DanpungTheme.ACTION_TETHER);
                worker.refresh();
            }
        }, 1L);
    }

    /** The attach itself is what starts the hotspot. Field logs need 0.30 to 1.13 s from the request to the address. */
    static void hotspotLate() throws Exception {
        for (int external = 0; external < 2; external++) {
            for (long late : new long[] { 300L, 800L }) {
                // The service started 0.1 s or a whole minute before the phone came.
                for (long arrival : new long[] { 37900L, 97772L }) {
                    boot(37772L, 110L, false);
                    hotspotAfter(late, external == 1);
                    until(arrival);
                    Bridge.onSppUp(A);
                    until(arrival + 2000L);
                    String kind = (external == 1 ? "external" : "own") + " hotspot after " + late + " ms, arrival " + arrival;
                    check(gates.equals(Collections.singletonList(true)), kind + ": theme offered");
                    check(Bridge.sent.size() == 1 && delay(arrival) >= late && delay(arrival) < 1000L, kind + ": sent when ready");
                    check(Bridge.hotspotAt.equals(Arrays.asList(arrival, Bridge.sentAt.get(0))),
                            kind + ": hotspot requested at the first look and at the send " + Bridge.hotspotAt);
                }
            }
        }
        // It needs longer than the phone may wait: the stock screen, and the next connection is not held for it.
        boot(37772L, 110L, false);
        hotspotAfter(1500L, false);
        until(37900L);
        Bridge.onSppUp(A);
        until(39100L);
        check(Bridge.sent.size() == 1 && delay(37900L) >= 900L && delay(37900L) <= 1000L && !gates.get(0), "one second at most");
        Bridge.onSppDown(A);
        Bridge.onSppUp(A);
        until(39200L);
        check(Bridge.sent.size() == 2 && Bridge.sentAt.get(1) == 39100L, "the same wait is not made twice");
        Bridge.onSppDown(A);
        until(40000L);
        Bridge.onSppUp(A);
        until(40200L);
        check(Bridge.sentAt.get(2) == 40000L && gates.get(2), "ready for the connection after that");
        // It goes away and comes back during the wait.
        hold();
        accessPoint(false, null);
        until(38200L);
        check(Bridge.sent.isEmpty() && Bridge.hotspotAt.size() == 1, "the wait goes on without a second request");
        accessPoint(false, null, "10.9.0.1");
        until(39100L);
        check(Bridge.sent.size() == 1 && gates.equals(Collections.singletonList(true)), "back in time");
    }

    /** Stock's service, its LCD size or the panel cannot be read when CarPlayService starts (two reports of 1.0.3-r4). */
    static void widthLate() throws Exception {
        for (int kind = 0; kind < 3; kind++) {
            for (long readable : new long[] { 38326L, 38726L }) {
                boot(37772L, 110L, false);
                unreadable(kind, true);
                worker.selectExpected(0);
                check("pending".equals(DanpungClimate.viewport()), "no width at the service start, kind=" + kind);
                until(38326L);
                if (readable == 38326L) unreadable(kind, false);
                Bridge.onSppUp(A);
                until(readable);
                unreadable(kind, false);
                until(40000L);
                check(gates.equals(Collections.singletonList(true)) && delay(38326L) < 1000L,
                        "width readable at " + readable + ", kind=" + kind);
            }
        }
        // Stock filled its LCD size as split before the user's setting was loaded. The setting says full screen since.
        boot(37772L, 110L, true);
        until(38000L);
        DipoService.at.split = false;
        until(38326L);
        Bridge.onSppUp(A);
        until(39700L);
        check(gates.equals(Collections.singletonList(true)) && delay(38326L) < 1000L, "full setting with a split LCD size");
        // It stays unreadable: one second once, and then the stock screen without any wait.
        boot(37772L, 110L, false);
        unreadable(0, true);
        worker.selectExpected(0);
        until(38326L);
        Bridge.onSppUp(A);
        until(39500L);
        check(delay(38326L) >= 900L && delay(38326L) <= 1000L && !gates.get(0), "unreadable for the whole second");
        Bridge.onSppDown(A);
        until(41000L);
        Bridge.onSppUp(A);
        until(41100L);
        check(Bridge.sentAt.get(1) == 41000L, "held only once for the same reason");
    }

    static void unreadable(int kind, boolean now) {
        if (kind == 0) DipoService.at = now ? null : service;
        else if (kind == 1) DipoService.broken = now;
        else {
            // Once the panel can be read again, only the product's own second read brings the width back.
            DanpungClimate.panel = now ? 0 : 1920;
            if (now) DanpungClimate.screenWidthPx = 0;
        }
    }

    static void limitFromArrival() throws Exception {
        // The thread was busy when the phone came: only the rest of the second is left.
        boot(37772L, 9000000L, false);
        Bridge.queueDelay = 700L;
        until(38000L);
        Bridge.onSppUp(A);
        until(41000L);
        check(Bridge.sent.size() == 1 && delay(38000L) >= 900L && delay(38000L) <= 1000L, "counted from the first look");
        check(CpLayoutDiag.SENT.get()[9] == 2, "recorded as one second used up");
        // The first look comes too late to wait at all. Nothing was held, so the next connection may still be.
        for (long late : new long[] { 950L, 1400L }) {
            boot(37772L, 5700L, false);
            Bridge.queueDelay = late;
            until(38000L);
            Bridge.onSppUp(A);
            until(41000L);
            check(Bridge.sent.size() == 1 && delay(38000L) == late && !gates.get(0), "a late first look does not wait at all");
            int[] row = CpLayoutDiag.SENT.get();
            check(row[8] == late && row[9] == 0, "recorded as not held, late=" + late + " end=" + row[9]);
            Bridge.onSppDown(A);
            Bridge.queueDelay = 0L;
            until(43000L);
            Bridge.onSppUp(A);
            until(44500L);
            check(gates.equals(Arrays.asList(false, true)) && Bridge.sentAt.get(1) > 43000L && Bridge.sentAt.get(1) <= 44000L,
                    "the next connection waits for the theme, late=" + late + " sentAt=" + Bridge.sentAt);
        }
        // A session took the place before the first look: one step, then the attach is dropped, never sent.
        for (int kind = 0; kind < 3; kind++) {
            boot(37772L, 700L, false);
            until(37990L);
            Bridge.onSppUp(A);
            place(kind);
            until(42000L);
            check(Bridge.sent.isEmpty() && !Bridge.sSession, "place taken before the first look kind=" + kind);
        }
        // The queue refuses the second look: the attach goes out in this very run, once.
        boot(37772L, 700L, false);
        until(37990L);
        Bridge.sHandler.rejectDelayed = true;
        Bridge.onSppUp(A);
        until(37991L);
        Bridge.sHandler.rejectDelayed = false;
        check(Bridge.sent.size() == 1 && delay(37990L) <= 1L, "a refused look sends");
        until(42000L);
        check(Bridge.sent.size() == 1, "sent once");
    }

    static void place(int kind) {
        if (kind == 0) Bridge.sUsb = true;
        else if (kind == 1) Bridge.sCpClient = true;
        else Bridge.sCpWireless = true;
    }

    public static final class ExternalLease {
        public String ssid = "Fixture_External", psk = "ExternalFixtureKey", iface = "wlan72", ipv4 = "10.9.2.1";
        public int channel, frequency;
    }

    static void accessPoint(boolean externalOwned, Object lease, String... wlan0) {
        StartSession.testExternalOwned = externalOwned;
        StartSession.testExternalLease = lease;
        StartSession.testBuiltInAddresses = Arrays.asList(wlan0);
    }

    /** The preparation never ends, for example because the climate side is down. */
    static void neverReady() throws Exception {
        boot(37772L, 9000000L, false);
        until(38000L);
        Bridge.onSppUp(A);
        until(41000L);
        check(Bridge.sent.size() == 1 && delay(38000L) >= 900L && delay(38000L) <= 1000L && !gates.get(0), "one second at most, then as before");
        Bridge.onSppDown(A);
        until(42000L);
        Bridge.onSppUp(A);
        until(43500L);
        check(Bridge.sent.size() == 2 && Bridge.sentAt.get(1) == 42000L, "the next connection is not held again");
    }

    static void splitAfterOffer() throws Exception {
        // Chosen before the phone attaches; stock has not created a receiver yet.
        boot(37772L, 110L, false);
        until(38900L);
        check(offered(), "offer is out before the phone");
        DipoService.at.split = true;
        Bridge.onSppUp(A);
        sent("split chosen before the attach", 38900L, false);
        check(!offered(), "offer withdrawn at the attach");
        // Chosen after the phone has already read the offer.
        boot(37772L, 110L, false);
        until(38900L);
        Bridge.onSppUp(A);
        sent("wide so far", 38900L, true);
        DipoService.at.split = true;
        DipoService.at.full = false;
        DanpungTheme.projectionSelected(1280);
        check(!offered() && !DanpungTheme.enabled(climateFlag, themeFlag), "split receiver withdraws at once");
        until(60000L);
        check(!offered() && !gate() && CpLayoutDiag.currentGuardStrikes() == 0 && !DanpungTheme.healthGuarded(),
                "the theme stays off and no failure is counted");
    }

    static void changedWhileHeld() throws Exception {
        // The phone leaves during the wait.
        hold();
        Bridge.onSppDown(A);
        until(42000L);
        check(Bridge.sent.isEmpty() && !Bridge.sSession && Bridge.sAddr == null, "a phone that left was still announced");
        // It leaves and comes back: only the second attach counts.
        hold();
        Bridge.onSppDown(A);
        until(38200L);
        Bridge.onSppUp(A);
        until(42000L);
        check(Bridge.sent.size() == 1 && Bridge.sentAt.get(0) >= 38200L && Bridge.sentAt.get(0) <= 39200L && Bridge.sSession,
                "one attach for the second connection");
        // Another phone takes the place.
        hold();
        Bridge.onSppDown(A);
        Bridge.onSppUp(B);
        until(42000L);
        check(Bridge.sent.equals(Collections.singletonList(B)), "only the phone that is still there");
        // A cable, or a session that reached the receiver on its own.
        for (int kind = 0; kind < 3; kind++) {
            hold();
            place(kind);
            until(42000L);
            check(Bridge.sent.isEmpty() && !Bridge.sSession, "place taken during the wait kind=" + kind);
        }
        // The user taps the very phone that is waiting: the selection must not lose its attach.
        hold();
        AttachPeer.choose(A);
        until(42000L);
        check(Bridge.sent.equals(Collections.singletonList(A)) && Bridge.sSession, "the selected phone lost its attach");
        // A late end of the session before renews the queue identity too.
        hold();
        AttachPeer.lateEnd();
        until(42000L);
        check(Bridge.sent.equals(Collections.singletonList(A)) && Bridge.sSession, "a late end dropped the new attach");
        // The user taps the other phone: the waiting one must not be announced and must not block it.
        hold();
        Bridge.sBtcm.sppUp.add(B);
        AttachPeer.choose(B);
        until(38200L);
        check(Bridge.sent.isEmpty() && !Bridge.sSession, "the unselected phone gives the place up");
        until(45000L);
        check(Bridge.sent.equals(Collections.singletonList(B)), "the selected phone is announced");
        // Split is chosen during the wait: the offer is withdrawn and the attach goes out at the next look.
        hold();
        DipoService.at.split = true;
        until(38200L);
        check(Bridge.sent.size() == 1 && delay(37990L) <= 200L && !offered(), "split ends the wait");
        // Stock creates a receiver during the wait, full or split.
        for (int width : new int[] { 1920, 1280 }) {
            hold();
            DanpungTheme.projectionSelected(width);
            until(39500L);
            check(Bridge.sent.size() == 1 && gates.get(0) == (width == 1920)
                    && (width == 1920 || delay(37990L) <= 200L), "receiver of " + width + " during the wait");
        }
        // The theme is switched off, or its guard trips, during the wait.
        for (String key : new String[] { DanpungTheme.PROP, DanpungTheme.PROP_GUARD }) {
            hold();
            SystemProperties.set(key, key == DanpungTheme.PROP ? "0" : "1");
            until(38200L);
            check(Bridge.sent.size() == 1 && delay(37990L) <= 200L, "switched off during the wait");
        }
        // The owner ends.
        hold();
        AttachPeer.stop();
        until(42000L);
        check(Bridge.sent.isEmpty(), "a stopped service announces nobody");
    }

    /** An attach that is waiting at 38,000 ms. */
    static void hold() throws Exception {
        boot(37772L, 700L, false);
        until(37990L);
        Bridge.sBtcm.sppUp.add(A);
        Bridge.onSppUp(A);
        until(38000L);
        check(Bridge.sent.isEmpty() && Bridge.sSession, "waiting for the theme");
    }

    public static void main(String[] args) throws Exception {
        root = new File(args[1]);
        dir = new File(root, "files");
        themeFlag = new File(root, "cptheme.on");
        climateFlag = new File(root, "cpclimate.on");
        check(dir.mkdir(), "files");
        FirstAttachOrder.class.getDeclaredMethod(args[0]).invoke(null);
        System.out.println(args[0] + " checks=" + checks);
    }
}
