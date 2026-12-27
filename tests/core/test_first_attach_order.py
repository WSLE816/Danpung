# SPDX-License-Identifier: GPL-3.0-or-later
"""부팅 직후 폰이 CarPlay 화면 생성보다 먼저 붙는 순서를 제품의 소유자·테마 작업자·iAP2 관문으로 재생한다."""
from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from tools.build import ensure_wireless_host, javac, jdk

from . import test_cp_bootstrap_guard as theme
from . import test_dipo_owner as owner

ROOT = Path(__file__).resolve().parents[2]
CLIMATE = (ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/DanpungClimate.java").read_text(encoding="utf-8")


def product_method(signature: str, fallback: str) -> str:
    """화면 판정은 제품 소스의 본문을 그대로 쓴다. 이 순서에 필요 없는 공조 서버와 소켓만 대역으로 바꾼다."""
    found = re.search(r"    static " + re.escape(signature) + r" \{\n.*?\n    \}\n", CLIMATE, re.S)
    return found[0] if found else fallback


CLIMATE_JAVA = """\
package kr.danpung.cpc;
import android.content.Context;
import android.os.Handler;
import java.io.File;
public final class DanpungClimate {
    static final String READY = "danpung-cpc.ready";
    static final String FLAG = "/data/nemesis/danpung-control/cpclimate.on";
    static final String PROP_ON = "persist.danpung.cp.climate";
    static volatile boolean themeGuarded, up;
    static volatile int screenWidthPx, projectionWidthPx, expectedWidthPx, widthWhy;
    /** what the window service answers, 0 before it can */
    static int panel;
    static File dir, climateFlag, themeFlag;
    static long prepareMs, listenAt;
""" + product_method("int expectedWidth()", "    static int expectedWidth() { return 0; }\n") + product_method(
    "String viewport()", "") + """
    static void boot(File files, File climate, File theme, long prepare) {
        dir = files; climateFlag = climate; themeFlag = theme; prepareMs = prepare; listenAt = -1L;
        themeGuarded = up = false; projectionWidthPx = expectedWidthPx = 0; panel = 1920;
    }
    static void reportViewport() { setProp("sys.danpung.cpview", viewport()); }
    static String prop(String key) { return android.os.SystemProperties.get(key); }
    static void setProp(String key, String value) { android.os.SystemProperties.set(key, value); }
    static boolean isThemeGuarded() { return themeGuarded || "1".equals(prop("sys.danpung.cptheme.guard")); }
    static boolean controlsOn(File flag) { return "wide".equals(viewport()) && flag.isFile() && "1".equals(prop(PROP_ON)); }
    static File activeControl, activeBootId;
    static final String PROP_GUARD = "sys.danpung.cpc.guard";
    static int climateLink() { return 0; }
    static int guardCount(long now) { return 0; }
    static boolean isStdGuarded() { return false; }
    static void guardTick() { }
    static void guardBusy() { }
    static boolean pairAllowed(File climate, File theme) {
        return climate.isFile() && "1".equals(prop(PROP_ON)) && theme.isFile() && "1".equals(prop(DanpungTheme.PROP));
    }
    static boolean pairRequested(File climate, File theme) {
        return "wide".equals(viewport()) && pairAllowed(climate, theme);
    }
    public static int publishScreenWidth(Context ctx) {
        if (panel > 0) screenWidthPx = panel;
        return panel;
    }
    public static void attach(Context ctx) {
        publishScreenWidth(ctx);
        expectedWidthPx = expectedWidth();
        reportViewport();
        evaluate("attach", climateFlag, themeFlag);
    }
    /** The two climate listeners and the car report need prepareMs once the full width is known. */
    static void evaluate(String why, File climate, File theme) {
        if (!controlsOn(climate)) return;
        if (listenAt < 0L) listenAt = Handler.nowMs + prepareMs;
        if (Handler.nowMs < listenAt) return;
        up = true;
        try {
            java.nio.file.Files.write(new File(dir, READY).toPath(), "1\\n".getBytes("UTF-8"));
        } catch (java.io.IOException failed) { throw new AssertionError(failed); }
    }
    static void clearIfAllOff(File climate, File theme) {
        if (controlsOn(climate)) evaluate("setting", climate, theme);
        else new File(dir, READY).delete();
    }
    static boolean crashGuardTripped(File files) { return false; }
    static void detach(Context context, boolean completed) { }
    public static void panelChanged() { }
    static void started(int transport) { }
    public static void finalized(int transport) { }
}
"""

BRIDGE_JAVA = """\
package com.ev6.cpwl;
import android.content.Context;
import android.os.Handler;
import com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager;
import java.util.ArrayList;
import java.util.List;
/** The order of the wireless bridge that the owner stage hooks: SPP up, one queued attach, SPP down. */
public final class Bridge {
    public static Handler sHandler = new Handler();
    public static com.tcc.iap2.IIap2Service sIap2;
    public static HfDeviceBTCMManager sBtcm = new HfDeviceBTCMManager();
    public static boolean sUsb, sSession, sCpClient, sCpWireless, sCpConnected;
    public static String sAddr;
    public static final List<String> sent = new ArrayList<String>();
    public static final List<Long> sentAt = new ArrayList<Long>();
    /** Every request to start the hotspot. Stock makes one in the run that sends, just before BT_ATTACHED. */
    public static final List<Long> hotspotAt = new ArrayList<Long>();
    /** How late the worker thread reaches a newly queued attach. */
    public static long queueDelay;
    static Context context() { return AttachPeer.context(); }
    static void ensureHotspot(Context ctx) {
        if (ctx == null) throw new AssertionError("hotspot without a context");
        hotspotAt.add(Handler.nowMs);
    }
    public static Handler handler() { return sHandler; }
    public static void onSppUp(String addr) {
        if (!DanpungProjectionOwner.allowAuto(addr) || addr == null || sSession) return;
        DanpungProjectionOwner.bootstrap(addr);
        sAddr = addr;
        if (sCpClient || sCpWireless || sUsb) return;
        sSession = true;
        DanpungProjectionOwner.onSppUpAttached();
        if (queueDelay == 0L) handler().post(new Attach(addr));
        else handler().postDelayed(new Attach(addr), queueDelay);
    }
    public static void onSppDown(String addr) {
        sBtcm.sppUp.remove(addr);
        DanpungProjectionOwner.onSppDownDetach(addr);
        if (addr == null || !addr.equals(sAddr)) return;
        if (sCpWireless) { sSession = false; return; }
        sAddr = null;
        sSession = false;
    }
    static final class Attach implements Runnable {
        final String addr;
        final Object token = DanpungProjectionOwner.queueToken();
        Attach(String addr) { this.addr = addr; }
        @Override public void run() {
            if (!DanpungProjectionOwner.allowQueued(addr, token, 4)) return;
            try {
                // Absent before the hook existed: the attach then goes out in this very run.
                if (Boolean.TRUE.equals(DanpungProjectionOwner.class.getMethod("holdAttach", Runnable.class, String.class,
                        Object.class).invoke(null, this, addr, token))) return;
            } catch (NoSuchMethodException before) {
            } catch (Exception broken) { throw new AssertionError(broken); }
            ensureHotspot(context());
            sent.add(addr);
            sentAt.add(Handler.nowMs);
        }
    }
    public static void scheduleSppConnect(String addr) { }
    public static void onCpSessionFinalized(int transport) { sCpWireless = sCpClient = sCpConnected = false; }
    public static void reset() {
        sHandler = new Handler();
        sBtcm = new HfDeviceBTCMManager();
        sUsb = sSession = sCpClient = sCpWireless = sCpConnected = false;
        sAddr = null;
        queueDelay = 0L;
        sent.clear();
        sentAt.clear();
        hotspotAt.clear();
    }
}
"""

PEER_JAVA = """\
package com.ev6.cpwl;
import android.bluetooth.BluetoothAdapter;
import android.content.Context;
import android.dipo.DiPOManager;
import android.os.FakeBinder;
import android.os.ServiceManager;
import android.phoneprojection.IPPManager;
import android.phoneprojection.WLDeviceInfo;
import com.daudio.app.dipo.telechips.CarPlayService;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
/** Two registered phones and the projection service, without any session of their own. */
public final class AttachPeer {
    public static final String A = "AA:BB:CC:DD:EE:01", B = "AA:BB:CC:DD:EE:02";
    private static CarPlayService cp;
    public static void reset() {
        ServiceManager.reset();
        IPPManager.Stub.reset();
        BluetoothAdapter.instance.reset();
        BluetoothAdapter.instance.getRemoteDevice("AA:BB:CC:DD:EE:99").bondState = 10;
        Bridge.reset();
        com.hkmc.Feature.profiles = true;
        com.hkmc.userprofile.UserProfileManager.type = 0;
        DanpungProjectionOwner.current = null;
        DanpungProjectionOwner.aaStatusOverride = 0;
        DanpungProjectionOwner.btAttachPending = false;
        DanpungProjectionOwner.Actions actions = DanpungProjectionOwner.actions;
        actions.manager = null;
        actions.boundBinder = null;
        actions.bindGen = 0L;
        actions.bindState = DanpungProjectionOwner.BIND_NONE;
        actions.inFlightThread = null;
        actions.deathRecipient = null;
        actions.attempted = actions.registered = false;
        FakeBinder binder = new FakeBinder();
        ServiceManager.setService("phoneprojection", binder);
        IPPManager.Stub.map.put(binder, manager(binder));
    }
    private static String serial(String address) { return "SERIAL-" + address.charAt(16); }
    private static IPPManager manager(final FakeBinder binder) {
        return (IPPManager) Proxy.newProxyInstance(IPPManager.class.getClassLoader(), new Class<?>[] { IPPManager.class },
            new InvocationHandler() {
                @Override public Object invoke(Object self, Method method, Object[] args) {
                    String name = method.getName();
                    if ("asBinder".equals(name)) return binder;
                    if ("getWLDeviceInfo".equals(name)) return new WLDeviceInfo((String) args[0], "phone",
                            "02:00:00:00:00:01", serial((String) args[0]), 0, 1, 1, false, true, true);
                    if (method.getReturnType() == String.class) return "";
                    if (method.getReturnType() == boolean.class) return true;
                    return method.getReturnType() == int.class ? (Object) 1 : null;
                }
            });
    }
    public static void attach(java.io.File files, Object wifi) {
        cp = new CarPlayService();
        cp.dipoService = new DiPOManager();
        cp.filesDir = files;
        cp.wifiService = wifi;
        DanpungProjectionOwner.attach(cp);
        Bridge.sHandler.drainDue();
    }
    public static Context context() { return cp; }
    public static void mono(long ns) { DanpungProjectionOwner.testMonoNs = ns; }
    public static void choose(String address) { DanpungProjectionOwner.actions.connectPP(1, address, serial(address), 1); }
    public static void lateEnd() { DanpungProjectionOwner.finalized(cp, 1); }
    public static void stop() { DanpungProjectionOwner.current.stop(); }
}
"""


def stubs() -> dict[str, str]:
    files = dict(owner.STUBS)
    files.update({name: text for name, text in theme.STUBS.items() if name not in files})
    for name in ("kr/danpung/cpc/DanpungTheme.java", "com/ev6/cpwl/DeleteTestHelper.java"):
        del files[name]

    def patch(name: str, before: str, after: str) -> None:
        assert files[name].count(before) == 1, (name, before)
        files[name] = files[name].replace(before, after)

    context = "android/content/Context.java"
    patch(context, "    public Object dipoService;\n",
          "    public static final String WINDOW_SERVICE = \"window\";\n    public Object dipoService, wifiService;\n"
          "    public File filesDir;\n"
          "    public android.content.res.Resources getResources() { return new android.content.res.Resources(); }\n")
    patch(context, "        return null;\n", "        return \"wifi\".equals(name) ? wifiService : null;\n")
    patch(context, "return new File(System.getProperty(\"java.io.tmpdir\"));", "return filesDir;")
    patch("android/content/IntentFilter.java", "    public final String action;\n",
          "    public String action;\n    public IntentFilter() { }\n    public void addAction(String action) { }\n")
    patch("android/os/SystemClock.java", "    public static long T=123456L;\n",
          "    public static long T=123456L;\n    public static volatile long nowMs;\n")
    patch("android/os/SystemProperties.java", "    public static void reset()", """\
    public static String get(String key, String fallback) { String v = get(key); return v.length() == 0 ? fallback : v; }
    public static int getInt(String key, int fallback) {
        try { return Integer.parseInt(get(key)); } catch (NumberFormatException e) { return fallback; }
    }
    public static void reset()""")
    patch("kr/danpung/cpc/CarPlayPolicy.java", "    public static int edges;\n",
          "    public static int edges;\n    static final int S0 = 0, S1 = 1, S2 = 2;\n    static void forget() { }\n")
    patch("com/daudio/app/dipo/service/DipoService.java", "    public boolean jo;\n", """\
    public boolean jo;
    public boolean split, full = true;
    /** The user's profile is not loaded yet. */
    public static boolean broken;
    public static DipoService bC() { return at; }
    public final boolean fx() { return full; }
    public final boolean fy() {
        if (broken) throw new IllegalStateException();
        return split;
    }
""")
    files["kr/danpung/cpc/DanpungClimate.java"] = CLIMATE_JAVA
    files["com/ev6/cpwl/Bridge.java"] = BRIDGE_JAVA
    files["com/ev6/cpwl/AttachPeer.java"] = PEER_JAVA
    return files


class AttachHook(unittest.TestCase):
    def test_every_repost_is_checked_again_before_the_attach(self):
        """Bridge$2는 다시 게시될 때마다 allowQueued부터 지나야 한다. 훅의 이름과 인자는 소유자의 메서드와 같아야 한다."""
        stage = (ROOT / "toolchain/chain/dex_stages.py").read_text(encoding="utf-8")
        start = stage.index('edit("com/ev6/cpwl/Bridge$2.smali", "run()V"')
        self.assertLess(stage.index("allowQueued(Ljava/lang/String;Ljava/lang/Object;I)Z"), start)
        hook = stage[start:stage.index("def return_spp(")]
        found = [hook.index(text) for text in (
            ":danpung_auto_allowed", "->val$addr:", "->danpungQueueToken:", "{p0, v0, v1}",
            "holdAttach(Ljava/lang/Runnable;Ljava/lang/String;Ljava/lang/Object;)Z",
            "if-eqz v0, :danpung_attach_now", "return-void")]
        self.assertEqual(found, sorted(found))
        self.assertIn("public static boolean holdAttach(Runnable attach,String address,Object token)",
                      owner.OWNER_SRC.read_text(encoding="utf-8"))


@unittest.skipUnless(os.name == "posix", "테마 응답의 권한·원자적 게시와 /proc 확인에 Linux 필요")
class FirstAttachOrder(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        ensure_wireless_host()
        temporary = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        work = Path(temporary.name)
        cls.classes = work / "classes"
        cls.classes.mkdir()
        sources = [theme.WIRELESS_JAVA, owner.OWNER_SRC, ROOT / "tests/lanes/stubs/android/os/FileObserver.java",
                   Path(__file__).with_name("FirstAttachOrder.java")]
        sources.extend(theme.CPTHEME_JAVA / name for name in ("StartSession.java", "DanpungTheme.java", "CpLayoutDiag.java"))
        sources.extend(ROOT / "src/kr-lanes" / name for name in
                       ("NativeFiles.java", "DIap2Bridge.java", "DanpungThemeGate.java", "DanpungLog.java"))
        for name, text in stubs().items():
            path = work / "stubs" / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
            sources.append(path)
        javac(["-nowarn", "-encoding", "UTF-8", "-d", cls.classes, *sources], check=True, timeout=120)
        # iAP2 관문은 게시한 프로세스의 이름까지 확인한다.
        dipo = subprocess.Popen(["com.daudio.app.dipo", "300"], executable=shutil.which("sleep"))
        cls.addClassCleanup(dipo.wait)
        cls.addClassCleanup(dipo.terminate)
        cls.pid = dipo.pid

    def replay(self, name: str) -> None:
        with tempfile.TemporaryDirectory() as root:
            result = subprocess.run([jdk("java"), f"-Dtest.dipo.pid={self.pid}", "-cp", self.classes,
                                     "kr.danpung.cpc.FirstAttachOrder", name, root],
                                    capture_output=True, text=True, timeout=60)
        self.assertEqual(result.returncode, 0, result.stdout[-2000:] + result.stderr[-4000:])

    def test_phone_first_after_reboot_gets_the_theme(self):
        self.replay("phoneFirst")

    def test_split_off_guarded_and_unknown_are_sent_at_once(self):
        self.replay("noWait")

    def test_hotspot_that_is_still_starting_is_waited_for(self):
        self.replay("hotspotLate")

    def test_screen_width_that_is_late_is_read_again(self):
        self.replay("widthLate")

    def test_one_second_counts_from_the_arrival_of_the_phone(self):
        self.replay("limitFromArrival")

    def test_preparation_that_never_ends_costs_one_second_once(self):
        self.replay("neverReady")

    def test_split_chosen_after_the_offer_turns_the_theme_off(self):
        self.replay("splitAfterOffer")

    def test_changes_during_the_wait(self):
        self.replay("changedWhileHeld")


if __name__ == "__main__":
    unittest.main()
