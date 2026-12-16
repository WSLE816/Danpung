// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemProperties;
import com.daudio.app.phoneprojection.wireless.service.WirelessPhoneProjectionService;
import com.hkmc.power.IMicomPowerService;
import java.util.HashSet;
import java.util.Set;

/** Exercise the PP receivers with a real registration lifetime, including nested binder callbacks. */
public final class PhonePowerLifecycle {
    static final String POWER = "sys.danpung.accstop";

    public static class Registration extends Context {
        final Set<BroadcastReceiver> receivers = new HashSet<BroadcastReceiver>();
        BroadcastReceiver power;
        int registered, removed, errors;
        boolean failPower, failAsk;
        Runnable nested;

        public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, String perm, Handler handler) {
            if (Thread.holdsLock(DanpungPendingSwitch.class)) errors++;
            if (perm == null ? failPower : failAsk) throw new SecurityException("registration denied");
            if (!receivers.add(r)) errors++;
            registered++;
            if (perm == null) power = r;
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
            removed++;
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
        s.assertCount(2);
        return s;
    }

    static void handoff() {
        Registration a = attach();
        for (int i = 0; i < 64; i++) {
            DanpungPendingSwitch.attachDevices(a);
            a.assertCount(2);
            check(a.registered == 2, "duplicate owner");
            BroadcastReceiver old = a.power;
            Registration b = attach();
            a.assertCount(0);
            DanpungPendingSwitch.detachDevices(a);
            DanpungPendingSwitch.destroyed(a);
            b.assertCount(2);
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
        second.assertCount(2);
        DanpungPendingSwitch.detachDevices(first);
        sample(second, second.power, 7, "1");
        DanpungPendingSwitch.detachDevices(second);
        second.assertCount(0);
    }

    static void repair() {
        for (boolean failPower : new boolean[]{true, false}) {
            Registration s = new WirelessPhoneProjectionService();
            s.failAsk = !failPower;
            s.failPower = failPower;
            DanpungPendingSwitch.attachDevices(s);
            s.assertCount(1);
            s.failAsk = s.failPower = false;
            DanpungPendingSwitch.attachDevices(s);
            s.assertCount(2);
            check(s.registered == 2, "only retry missing registration");
            sample(s, s.power, 7, "1");
            DanpungPendingSwitch.detachDevices(s);
            s.assertCount(0);
        }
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
        else throw new AssertionError("unknown case");
        check(HandlerThread.STARTS == 1, "extra handler thread");
        System.out.println("pp power " + args[0] + " ok");
    }
}
