# SPDX-License-Identifier: GPL-3.0-or-later
"""CarPlay music panel ownership, Binder round trips and installed DEX wiring."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT / "toolchain/chain")]
from build import host_library, javac, jdk
import dalvik_verify as dv

PANEL = ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/CpMusicPanel.java"
STUBS = {
    "kr/danpung/dnative/DCarPlayBridge.java": """
package kr.danpung.dnative;
public final class DCarPlayBridge {
    public static final int DRAIN = 0, WAIT = 1, SIGNAL = 2, MATCH = 3, QUIET = 4, PENDING = 5;
    public static volatile int generation = 11, passes;
    public static volatile boolean online = true;
    public static volatile Runnable afterOffline;
    private static int pending;
    private static boolean parked;
    public static synchronized void signal(int bits) {
        pending |= bits;
        DCarPlayBridge.class.notifyAll();
    }
    public static synchronized boolean idle() { return parked && pending == 0; }
    public static synchronized int panelEvent(int op, int id) {
        if (!online) {
            if (op == DRAIN && afterOffline != null) afterOffline.run();
            return -1;
        }
        if (op == PENDING) return pending == 0 ? 0 : 1;
        if (op == MATCH) return generation != 0 && id == generation ? 1 : 0;
        if (op == QUIET) return (pending & 1) == 0 && generation != 0 && id == generation ? 1 : 0;
        if (op == SIGNAL) { signal(1); return 0; }
        if (op == WAIT) {
            parked = true;
            try {
                while (pending == 0) DCarPlayBridge.class.wait();
            } catch (InterruptedException e) { return -1; }
            finally { parked = false; }
        }
        int result = pending;
        pending = 0;
        passes++;
        return result;
    }
}
""",
    "com/ev6/cpwl/DanpungProjectionOwner.java": """
package com.ev6.cpwl;
public class DanpungProjectionOwner {
    public static volatile boolean music;
    public static volatile int reads;
    public static boolean allowMusicPanel() { reads++; return music; }
    public static volatile int gate = 2;
    public static int volumeGate() { return music ? 0 : gate; }
}
""",
    "com/hkmc/media/StreamTypeParameter.java": """
package com.hkmc.media;
public class StreamTypeParameter implements Cloneable {
    public String name = "DiPOMUSIC";
    public int channel = 1, type = 21, group = 20, volume = 4;
    public int micomLevel = 31;
    public boolean hidden, knob;
    public String getName() { return name; }
    public int getChannel() { return channel; }
    public int getType() { return type; }
    public int getTypeGroup() { return group; }
    public int getVolumeGroup() { return volume; }
    public boolean isNotShowVolume() { return hidden; }
    public void setNotShowVolume(boolean on) { hidden = on; }
    StreamTypeParameter copy() throws Exception { return (StreamTypeParameter)clone(); }
}
""",
    "com/hkmc/media/MicomAudioManager.java": """
package com.hkmc.media;
public class MicomAudioManager {
    public static volatile StreamTypeParameter music = new StreamTypeParameter();
    public static volatile boolean reject, failNextRead;
    public static volatile int writes, wrong, reads, created;
    public MicomAudioManager() { created++; }
    public static volatile Runnable onRead;
    public StreamTypeParameter getStreamTypeParameter(int id) throws Exception {
        if (id != 14) { wrong++; return null; }
        if (failNextRead) { failNextRead = false; return null; }
        reads++;
        if (onRead != null) onRead.run();
        return music.copy();
    }
    public void setStreamTypeParameter(int id, StreamTypeParameter value) throws Exception {
        if (id != 14) { wrong++; return; }
        if (!reject) music = value.copy();
        writes++;
    }
}
""",
    "kr/danpung/cpc/DanpungClimate.java": """
package kr.danpung.cpc;
final class CpLayoutDiag {
    static volatile boolean wide;
    static volatile int rechecks;
    static void recheck() { rechecks++; }
    static boolean wirelessSession() { return wide; }
}
final class DanpungClimate {
    static volatile int healthyTicket;
    static volatile boolean media, deny;
    static volatile String mark = "";
    static volatile Runnable onMark, onClaimRead;
    static volatile int source = 11;
    static int mediaGeneration(int ticket) { return ticket == healthyTicket && media ? source : 0; }
    static final StringBuffer lines = new StringBuffer();
    static void log(String message) { lines.append(message).append(' '); System.out.println(message); }
    static String prop(String key) {
        if ("ro.build.product".equals(key)) return "NEEV.KOR.0000.V040.001.261103";
        if (!"sys.danpung.cpvol".equals(key)) throw new AssertionError(key);
        if (onClaimRead != null) onClaimRead.run();
        return mark;
    }
    static void setProp(String key, String value) {
        if (!"sys.danpung.cpvol".equals(key)) throw new AssertionError(key);
        if (!deny) mark = value;
        if (onMark != null && !value.isEmpty()) onMark.run();
    }
}
""",
}


def panel_stubs():
    """표시 이벤트만 모의한다. 세션·재시도 판정은 제품 JNI로 실행한다."""
    path = "kr/danpung/dnative/DCarPlayBridge.java"
    bridge = (ROOT / "src/kr-cpclimate/java" / path).read_text(encoding="utf-8")
    begin = bridge.index("    public static final int DRAIN =")
    end = bridge.index("\n    }", bridge.index("    public static int panelEvent(", begin)) + 6
    stub = STUBS[path]
    return {**STUBS, path: bridge[:begin] + stub[stub.index("    public static final int DRAIN ="):stub.rindex("}")] + bridge[end:]}


PANEL_SOURCES = [ROOT / "src/kr-lanes/NativeFiles.java", ROOT / "tests/climate/HostCarPlayRunner.java"]
PANEL_RUNNER = "kr.danpung.cpc.HostCarPlayRunner"


class MusicPanelTest(unittest.TestCase):
    def test_ownership_and_transitions(self):
        """숨기기 스위치를 다시 켜도 이전 판정과 복원 순서를 그대로 지킨다."""
        off, on = ("HIDE_POPUP = %s;" % state for state in ("false", "true"))
        source = PANEL.read_text(encoding="utf-8")
        self.assertEqual(source.count(off), 1)
        self.run_panel(source.replace(off, on))

    def test_popup_stays_visible(self):
        """제품 원문 그대로. 남은 표식의 복원 말고는 순정 서비스에 쓰지 않는다."""
        self.run_panel(PANEL.read_text(encoding="utf-8"), "shown")

    def run_panel(self, source, *scenario):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            panel = root / "kr/danpung/cpc/CpMusicPanel.java"
            panel.parent.mkdir(parents=True)
            panel.write_text(source, encoding="utf-8")
            inputs = [panel, ROOT / "tests/core/HostCpMusicPanelTest.java", *PANEL_SOURCES]
            for name, text in panel_stubs().items():
                f = root / name
                f.parent.mkdir(parents=True, exist_ok=True)
                f.write_text(text, encoding="utf-8")
                inputs.append(f)
            javac(["--release", "7", "-Xlint:-options", "-encoding", "UTF-8",
                            "-d", root, *inputs], check=True, timeout=30)
            subprocess.run([jdk("java"), "-Xverify:all", "-Xcheck:jni", "-cp", root, PANEL_RUNNER,
                            host_library("d-carplay", "DCarPlay"), "kr.danpung.cpc.HostCpMusicPanelTest",
                            *scenario], check=True, timeout=30)

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "requires assembled DEXes")
    def test_dipo_only_on_both_generations(self):
        base = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        prefix = "Lkr/danpung/cpc/"
        for path in ["usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex", "neev040-port/dex/HKMC_DiPO.dex"]:
            with self.subTest(path=path):
                raw = (base / path).read_bytes()
                dex = dv.DexImage(raw)
                self.assertIn(prefix + "CpMusicPanel$Port;", dex.classes)
                self.assertIn(("wirelessSession", "()Z"), dex.classes[prefix + "CpLayoutDiag;"].methods)
                self.assertIn(("allowMusicPanel", "()Z"),
                              dex.classes["Lcom/ev6/cpwl/DanpungProjectionOwner;"].methods)
                self.assertIn(("volumeGate", "()I"),
                              dex.classes["Lcom/ev6/cpwl/DanpungProjectionOwner;"].methods)
                for name, signature in [("started", "(I)V"), ("finalized", "(ILjava/io/File;Ljava/io/File;)V"),
                                        ("detach", "(Landroid/content/Context;Z)V"),
                                        ("attach", "(Landroid/content/Context;Ljava/io/File;Ljava/io/File;)V"),
                                        ("revoke", "()V")]:
                    body = dex.classes[prefix + "DanpungClimate;"].methods[name, signature]
                    _, calls = dv._iter_method_ops(dex, body.code_off)
                    self.assertTrue(any(c[:2] == (prefix + "CpMusicPanel;", "request") for _, _, c in calls))
                self.assert_event_wiring(dex, prefix, newer=path.startswith("neev040"))
                self.assertNotIn(b"danpung-cplayout", raw)
                self.assertNotIn(b"danpung-cpc-ready", raw)
                self.assertIn(b"setNotShowVolume", raw)
                self.assertNotIn(b"hideVolumeDisplay", raw)

    def assert_event_wiring(self, dex, prefix, *, newer):
        owner = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
        root = "Lcom/daudio/app/dipo/"
        service = root + "service/"
        bridge = "Lkr/danpung/dnative/DCarPlayBridge;"
        change = (owner, "panelChanged", "()V")

        def calls(cls, name, sig="()V"):
            m = dex.classes[cls].methods[name, sig]
            return [entry for _, _, entry in dv._iter_method_ops(dex, m.code_off)[1]]

        def at_exit(typ, name, sig, callback):
            # Dalvik can branch back to a shared return in the middle of a
            # method. Validate the instruction immediately after invoke-static.
            m = dex.classes[typ].methods[name, sig]
            ops = dv._iter_method_ops(dex, m.code_off)[1]
            offsets = [pc for pc, op, target in ops if target == callback and op == "static"]
            self.assertEqual(len(offsets), 1, name)
            self.assertEqual(dex.data[m.code_off + 16 + (offsets[0] + 3) * 2], 0x0e, name)

        # Both generations dispatch screen, MainAudio and speech before the
        # final mode callback. The owner does not sample partially stored data.
        ds = service + "DipoService;"
        dispatch = ("cq", "cr", "cs", "ct") if newer else ("cp", "cq", "cr", "cs")
        mode = service + ("r;" if newer else "q;")
        seen = [n for c, n, s in calls(mode, "b", "(Landroid/dipo/DiPOMode;)V") if c == ds and n in dispatch]
        self.assertEqual(seen, list(dispatch))
        self.assertEqual(calls(ds, dispatch[-1], "(" + ds + ")V")[0], change)
        self.assertEqual(calls(ds, "cn")[0], change)
        activity = root + "ui/DipoActivity;"
        self.assertEqual(calls(activity, "onPause")[0], (owner, "screenPaused", "()V"))
        for cls, name, sig in [
                (activity, "onResume", "()V"),
                (service + ("bc;" if newer else "bb;"), "onModeChanged", "(I)V"),
                (service + ("ak;" if newer else "aj;"), "onVuiStart", "()V"),
                (service + ("ak;" if newer else "aj;"), "onVuiEnd", "()V")]:
            self.assertFalse(any(c == owner for c, _, _ in calls(cls, name, sig)), name)
        listener = owner[:-1] + "$PanelLifecycle;"
        app = "Landroid/app/Application;"
        lifecycle = "(Landroid/app/Application$ActivityLifecycleCallbacks;)V"
        self.assertIn((app, "registerActivityLifecycleCallbacks", lifecycle),
                      calls(owner, "attach", "(" + root + "telechips/CarPlayService;)V"))
        self.assertIn((app, "unregisterActivityLifecycleCallbacks", lifecycle), calls(owner, "stop"))
        self.assertIn(("Landroid/os/Handler;", "post", "(Ljava/lang/Runnable;)Z"),
                      calls(listener, "onActivityResumed", "(Landroid/app/Activity;)V"))
        self.assertIn(change, calls(listener, "run"))
        self.assertIn((listener, "cancel", "()V"), calls(owner, "screenPaused"))
        self.assertIn(("Landroid/os/Handler;", "removeCallbacks", "(Ljava/lang/Runnable;)V"),
                      calls(listener, "cancel"))
        for (name, sig), m in dex.classes[listener].methods.items():
            if m.code_off:
                self.assertFalse(any(n in {"sleep", "wait", "postDelayed"} for _, n, _ in calls(listener, name, sig)))

        def after_store(typ, name, sig, field, opcode):
            m = dex.classes[typ].methods[name, sig]
            fields, invokes = dv._iter_method_ops(dex, m.code_off)
            stores = [pc for pc, _, ref in fields if ref == field]
            self.assertEqual(len(stores), 1)
            self.assertEqual([pc for pc, _, ref in invokes if ref == change], [stores[0] + 2])
            self.assertEqual(dex.data[m.code_off + 16 + stores[0]*2], opcode)

        voice = root + "i/e;"
        getter = dex.classes[voice].methods["it", "()Z"]
        fields = [ref for _, _, ref in dv._iter_method_ops(dex, getter.code_off)[0]]
        self.assertEqual(fields, [(voice, "pO" if newer else "pM", "Z")])
        after_store(voice, "am", "(Z)V", fields[0], 0x5c)  # iput-boolean
        call_state = service + ("j;" if newer else "i;")
        after_store(call_state, "setCallStatus", "(I)V", (call_state, "mCallStatus", "I"), 0x59)
        for old, new, name, sig in [
                ("q", "r", "onScreenStarted", "()V"),
                ("al", "am", "onCallStateChanged", "(ILjava/lang/String;)V"),
                ("t", "u", "onAudioFocusChange", "(I)V"),
                ("ax", "ay", "onPowerStatusChanged", "(I)V"),
                ("ba", "bb", "onRearViewStatusChanged", "(Z)V"),
                ("ba", "bb", "onCamOffViewChanged", "(Z)V")]:
            typ = service + (new if newer else old) + ";"
            at_exit(typ, name, sig, change)
        receiver = service + ("x;" if newer else "w;")
        callbacks = calls(receiver, "onReceive", "(Landroid/content/Context;Landroid/content/Intent;)V")
        indices = [i for i, c in enumerate(callbacks) if c == change]
        self.assertEqual([callbacks[i-1] for i in indices], [
            (ds, "as", "(" + ds + ")V"), (ds, "bI", "(" + ds + ")V"),
            (ds, "a", "(" + ds + "Landroid/content/Intent;)V")])
        self.assertIn((prefix + "DanpungClimate;", "panelChanged", "()V"), calls(owner, "panelChanged"))
        panel = prefix + "CpMusicPanel;"
        self.assertIn((bridge, "panelEvent", "(II)I"), calls(panel, "changed"))
        self.assertIn((bridge, "panelEvent", "(II)I"), calls(panel, "run"))
        self.assertIn((prefix + "CpLayoutDiag;", "recheck", "()V"), calls(panel, "run"))
        for (name, sig), m in dex.classes[panel].methods.items():
            if m.code_off:
                self.assertFalse(any(n in {"sleep", "wait", "postDelayed"} for _, n, _ in calls(panel, name, sig)))
        self.assertIn((prefix + "DanpungClimate;", "panelChanged", "()V"),
                      calls(prefix + "VehicleState;", "mediaDelivered", "(I)V"))
