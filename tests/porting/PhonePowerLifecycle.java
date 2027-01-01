// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.os.SystemProperties;
import android.util.Log;
import com.daudio.app.phoneprojection.wireless.service.WirelessPhoneProjectionService;
import com.hkmc.power.IMicomPowerService;
import java.util.HashSet;
import java.util.Set;

/** Exercise the PP receivers with a real registration lifetime, including nested binder callbacks. */
public final class PhonePowerLifecycle {
    static final String POWER = "sys.danpung.accstop";
    static final String GEN = "sys.danpung.accgen";
    static final String THEME = "sys.danpung.maptheme";
    static final String FIRST = "sys.danpung.mtfirst";
    static final String MAP = "kr.danpung.action.MAP_THEME";
    static final String READY = "kr.danpung.action.MAP_THEME_READY";

    public static class Registration extends Context {
        final Set<BroadcastReceiver> receivers = new HashSet<BroadcastReceiver>();
        BroadcastReceiver power, relay;
        int registered, removed, errors, ready;
        boolean failPower, failAsk, failRelay;
        Runnable nested;

        public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, String perm, Handler handler) {
            if (Thread.holdsLock(DanpungPendingSwitch.class)) errors++;
            boolean map = MAP.equals(f.action);
            if (map && (!"android.permission.WRITE_SECURE_SETTINGS".equals(perm) || handler == null)) errors++;
            if (map ? failRelay : perm == null ? failPower : failAsk) throw new SecurityException("registration denied");
            if (!receivers.add(r)) errors++;
            registered++;
            if (perm == null) power = r;
            if (map) relay = r;
            if (nested != null) {
                Runnable callback = nested;
                nested = null;
                callback.run();
            }
            return null;
        }

        public void unregisterReceiver(BroadcastReceiver r) {
            if (!receivers.remove(r) || Thread.holdsLock(DanpungPendingSwitch.class)) errors++;
            if (power == r) power = null;
            if (relay == r) relay = null;
            removed++;
        }

        public void sendBroadcast(Intent i) {
            if (!READY.equals(i.getAction())) return;
            if (relay == null || !"com.mnsoft.navi".equals(i.pkg) || (i.flags & 0x40000000) == 0) errors++;
            ready++;
        }

        void assertCount(int expected) {
            check(receivers.size() == expected && registered - removed == expected && errors == 0,
                    "active=" + receivers.size() + " register=" + registered + " remove=" + removed + " errors=" + errors);
        }
    }

    static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    static void sample(Registration owner, BroadcastReceiver receiver, int value, String expect) {
        IMicomPowerService.state = value;
        receiver.onReceive(owner, new Intent(DanpungPendingSwitch.ACTION_ACC));
        check(expect.equals(SystemProperties.get(POWER, "")), "power state " + value + " expected " + expect);
    }

    static Registration attach() {
        Registration s = new WirelessPhoneProjectionService();
        DanpungPendingSwitch.attachDevices(s);
        s.assertCount(3);
        check(s.relay != null && s.ready == 1, "protected map relay and ready notification");
        return s;
    }

    static void handoff() {
        Registration a = attach();
        for (int i = 0; i < 64; i++) {
            DanpungPendingSwitch.attachDevices(a);
            a.assertCount(3);
            check(a.registered == 3 && a.ready == 1, "duplicate owner");
            BroadcastReceiver old = a.power;
            Registration b = attach();
            a.assertCount(0);
            DanpungPendingSwitch.detachDevices(a);
            DanpungPendingSwitch.destroyed(a);
            b.assertCount(3);
            sample(b, b.power, 0, "0");
            sample(a, old, 7, "0");
            sample(b, b.power, 255, "1");
            sample(a, old, 0, "1");
            sample(b, b.power, 0, "0");
            a = b;
        }
        DanpungPendingSwitch.detachDevices(a);
        a.assertCount(0);
    }

    static void reentrant() {
        final Registration first = new WirelessPhoneProjectionService();
        final Registration second = new WirelessPhoneProjectionService();
        first.nested = new Runnable() {
            public void run() { DanpungPendingSwitch.attachDevices(second); }
        };
        DanpungPendingSwitch.attachDevices(first);
        first.assertCount(0);
        second.assertCount(3);
        DanpungPendingSwitch.detachDevices(first);
        sample(second, second.power, 7, "1");
        DanpungPendingSwitch.detachDevices(second);
        second.assertCount(0);
        // onDestroy can run in the first registerReceiver call. No later
        // receiver may be registered or announced for the retiring service.
        final Registration retiring = new WirelessPhoneProjectionService();
        retiring.nested = new Runnable() {
            public void run() { DanpungPendingSwitch.destroyed(retiring); }
        };
        DanpungPendingSwitch.attachDevices(retiring);
        retiring.assertCount(0);
        check(retiring.ready == 0 && retiring.registered == 1, "late receiver after destroy");
        DanpungPendingSwitch.attachDevices(retiring);
        retiring.assertCount(0);
        Registration replacement = attach();
        DanpungPendingSwitch.destroyed(retiring);
        replacement.assertCount(3);
        DanpungPendingSwitch.destroyed(replacement);
        replacement.assertCount(0);
    }

    static void repair() {
        for (int failed = 0; failed < 3; failed++) {
            Registration s = new WirelessPhoneProjectionService();
            s.failAsk = failed == 0;
            s.failPower = failed == 1;
            s.failRelay = failed == 2;
            DanpungPendingSwitch.attachDevices(s);
            s.assertCount(2);
            check(s.ready == (s.failRelay ? 0 : 1), "only announce a registered relay");
            s.failAsk = s.failPower = s.failRelay = false;
            DanpungPendingSwitch.attachDevices(s);
            s.assertCount(3);
            check(s.registered == 3 && s.ready == 1, "only retry missing registration");
            sample(s, s.power, 7, "1");
            DanpungPendingSwitch.detachDevices(s);
            s.assertCount(0);
        }
    }

    static Intent theme(int gen, int seq, int mode, long at) {
        return new Intent(MAP).putExtra("gen", gen).putExtra("reg", 1)
                .putExtra("seq", seq).putExtra("mode", mode)
                .putExtra("hi", (int)(at >>> 32)).putExtra("lo", (int)at)
                .putExtra("dim", seq == 0 ? -1 : 0).putExtra("illum", seq == 0 ? -1 : 1)
                .putExtra("ui", seq == 0 ? 0 : 16);
    }

    static void map() {
        SystemProperties.set(GEN, "9");
        long at = 0x1fffffff8L; // Low word is negative when read as a signed int.
        SystemClock.T = at + 10;
        Registration a = attach();
        BroadcastReceiver r = a.relay;
        r.onReceive(a, theme(9, 0, -1, 0));
        check("v1;9;1;0;-1;0;-1;-1;0".equals(SystemProperties.get(THEME, "")), "registration snapshot");
        r.onReceive(a, theme(9, 1, 1, at));
        String night = "v1;9;1;1;1;" + at + ";0;1;16";
        check(night.equals(SystemProperties.get(THEME, "")), "relay reconstructs unsigned low word");
        check(night.equals(SystemProperties.get(FIRST, "")), "first map value when Navi cannot write");
        int lines = Log.LINES.size();
        r.onReceive(a, theme(9, 1, 1, at));
        check(lines == Log.LINES.size(), "identical observation is not re-announced");
        Intent newer = theme(9, 2, 0, at + 1);
        for (String field : newer.extras.keySet()) {
            Intent missing = theme(9, 2, 0, at + 1);
            missing.extras.remove(field);
            r.onReceive(a, missing);
            check(night.equals(SystemProperties.get(THEME, "")), "missing " + field);
        }
        Intent wrongAction = new Intent(READY);
        wrongAction.extras.putAll(newer.extras);
        for (Intent bad : new Intent[]{null, wrongAction, theme(8, 2, 0, at + 1),
                theme(9, 2, 0, at - 1), theme(9, 2, 0, 0), theme(9, 2, 0, SystemClock.T + 1),
                theme(9, 2, 2, at + 1), theme(9, -1, 0, at + 1), theme(9, 0, 1, at + 1),
                theme(9, 2, 0, at + 1).putExtra("ui", 48), theme(9, 2, 0, at + 1).putExtra("dim", 4),
                theme(9, 2, 0, at + 1).putExtra("illum", 2), theme(9, 2, 0, at + 1).putExtra("reg", 0)}) {
            r.onReceive(a, bad);
            check(night.equals(SystemProperties.get(THEME, "")), "invalid map sample");
        }
        SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V041.001.261103");
        r.onReceive(a, newer);
        check(night.equals(SystemProperties.get(THEME, "")), "unverified vehicle");
        SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V040.001.261103");
        SystemProperties.DENY.add(THEME);
        r.onReceive(a, newer);
        check(night.equals(SystemProperties.get(THEME, ""))
                && Log.LINES.get(Log.LINES.size() - 1).endsWith("ev=relay side=3 gen=9 seq=2 mode=0 age=9 rc=7"),
                "denied write is diagnosed");
        SystemProperties.DENY.remove(THEME);
        SystemClock.T += 7200000L;
        Registration b = attach();
        a.assertCount(0);
        r.onReceive(a, newer);
        check(night.equals(SystemProperties.get(THEME, "")), "retired relay");
        b.relay.onReceive(b, newer);
        check(("v1;9;1;2;0;" + (at + 1) + ";0;1;16").equals(SystemProperties.get(THEME, "")),
                "late response still valid in same cycle");
        check(Log.LINES.get(Log.LINES.size() - 1).endsWith("ev=relay side=3 gen=9 seq=2 mode=0 age=7200009 rc=0"),
                "relay records receipt age, not retransmission time");
        check(night.equals(SystemProperties.get(FIRST, "")), "late replacement does not rewrite first");
        String saved=SystemProperties.get(THEME, "");
        SystemProperties.set(FIRST, "");
        b.relay.onReceive(b, theme(9, 1, 1, at).putExtra("firstOnly",1));
        check(night.equals(SystemProperties.get(FIRST, "")) && saved.equals(SystemProperties.get(THEME, "")),
                "first observation recovered without changing live source");
        b.relay.onReceive(b, theme(9, 1, 0, at+2));
        check(night.equals(SystemProperties.get(FIRST, "")), "writer restart preserves first");
        sample(b, b.power, 7, "1");
        b.relay.onReceive(b, theme(10, 1, 1, SystemClock.T));
        check(SystemProperties.get(THEME, "").isEmpty() && SystemProperties.get(FIRST, "").isEmpty(), "ACC off");
        sample(b, b.power, 0, "0");
        b.relay.onReceive(b, newer);
        check(SystemProperties.get(THEME, "").isEmpty(), "old ACC");
        b.relay.onReceive(b, theme(9, 1, 0, at+2).putExtra("firstOnly",1));
        b.relay.onReceive(b, theme(10, 2, 0, at+2).putExtra("firstOnly",1));
        check(SystemProperties.get(THEME, "").isEmpty() && SystemProperties.get(FIRST, "").isEmpty(),
                "reject prior cycle and non-initial relay");
        b.relay.onReceive(b, theme(10, 1, 1, SystemClock.T));
        check(("v1;10;1;1;1;" + SystemClock.T + ";0;1;16").equals(SystemProperties.get(THEME, "")), "resume");
        check(SystemProperties.get(THEME, "").equals(SystemProperties.get(FIRST, "")), "new first sample");
        DanpungPendingSwitch.detachDevices(b);
        b.assertCount(0);
    }

    static void stop() {
        Registration s = attach();
        String device = "synthetic";
        DanpungPendingSwitch.apWaitSet(s, device, false, false);
        sample(s, s.power, 2, "0");
        check(DanpungPendingSwitch.apWaitConsume(s, device, 7), "transitional state dropped a valid request");
        DanpungPendingSwitch.apWaitSet(s, device, false, false);
        sample(s, s.power, 7, "1");
        check(SystemProperties.getInt("sys.danpung.accgen", 0) == 1, "first OFF");
        sample(s, s.power, 255, "1");
        sample(s, s.power, 0, "0");
        check(SystemProperties.getInt("sys.danpung.accgen", 0) == 1, "one generation per OFF");
        check(!DanpungPendingSwitch.apWaitConsume(s, device, 7), "old AP request survived OFF/ON");
        DanpungPendingSwitch.apWaitSet(s, device, false, false);
        sample(s, s.power, 0, "0");
        check(DanpungPendingSwitch.apWaitConsume(s, device, 7), "new request rejected after resume");
        check(!DanpungPendingSwitch.apWaitConsume(s, device, 7), "new request replayed");
        SystemProperties.set("sys.danpung.accgen", "99999999");
        sample(s, s.power, 255, "1");
        check(SystemProperties.getInt("sys.danpung.accgen", 0) == 1, "power generation wrap");
        DanpungPendingSwitch.detachDevices(s);
    }

    static void ev6() {
        Registration s = attach();
        for (String family : new String[]{"CVEV", "ECOKMC"}) for (String variant : new String[]{"0000", "S5W_M"}) {
            String prefix = family + ".KOR." + variant + ".";
            SystemProperties.set("ro.build.product", prefix + "V040.001.261103");
            for (String model : new String[]{"", "ceev_kr", "neev_kr", "cvev_kr "}) {
                SystemProperties.set("ro.mobis.targetdir", model);
                sample(s, s.power, 7, "0");
            }
            SystemProperties.set("ro.mobis.targetdir", "/system/onebin/cvev_kr/");
            SystemProperties.set("ro.mobis.onebindir", "ceev_kr");
            sample(s, s.power, 7, "0");
            SystemProperties.set("ro.mobis.onebindir", "cvev_kr");
            sample(s, s.power, 7, "1");
            sample(s, s.power, 6, "1");
            sample(s, s.power, 0, "0");
            SystemProperties.set("ro.mobis.onebindir", "");
            for (String suffix : new String[]{"V039.001.260902", "V040.001.261104", "V041.001.270101"}) {
                SystemProperties.set("ro.build.product", prefix + suffix);
                sample(s, s.power, 255, "0");
            }
        }
        DanpungPendingSwitch.detachDevices(s);
    }

    public static void main(String[] args) {
        SystemProperties.set("ro.build.product", "NEEV.KOR.0000.V040.001.261103");
        SystemProperties.set("ro.mobis.targetdir", "neev_kr");
        IMicomPowerService.state = 0;
        if ("handoff".equals(args[0])) handoff();
        else if ("reentrant".equals(args[0])) reentrant();
        else if ("repair".equals(args[0])) repair();
        else if ("stop".equals(args[0])) stop();
        else if ("ev6".equals(args[0])) ev6();
        else if ("map".equals(args[0])) map();
        else throw new AssertionError("unknown case");
        check(HandlerThread.STARTS == 1, "extra handler thread");
        System.out.println("pp power " + args[0] + " ok");
    }
}
