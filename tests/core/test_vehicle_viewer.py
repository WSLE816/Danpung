# SPDX-License-Identifier: GPL-3.0-or-later
"""Check the local, parked GL viewer separately from the iPhone Vehicle page."""
from pathlib import Path
from tempfile import TemporaryDirectory
import hashlib
import importlib.util
import json
import struct
import subprocess
import sys
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
APP = ROOT / "toolchain/manager/app"
JAVA = APP / "src/vehicle/kr/danpung/manager"
sys.path.insert(0, str(ROOT / "tools"))
from build import javac, jdk  # noqa: E402


PERMISSIONS = ["android.permission.ACCESS_NETWORK_STATE", "android.permission.INTERNET"]


class VehicleViewerTest(unittest.TestCase):
    def test_exact_permissions(self):
        """업데이트에 필요한 두 권한만 요청한다. 매니페스트와 서명 직전 APK 검사가 같은 목록을 쓴다."""
        attr = "{http://schemas.android.com/apk/res/android}"
        manifest = ET.parse(APP / "AndroidManifest.xml").getroot()
        declared = [(node.tag, dict(node.attrib)) for node in manifest.iter() if "permission" in node.tag]
        self.assertEqual(sorted(declared, key=str), [("uses-permission", {attr + "name": name}) for name in PERMISSIONS])
        self.assertFalse([node.tag for node in manifest.iter() if attr + "permission" in node.attrib])

        spec = importlib.util.spec_from_file_location("manager_build", ROOT / "toolchain/manager/build.py")
        build = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(build)
        rows = [f"uses-permission: name='{name}'" for name in PERMISSIONS]
        rest = ["package: name='kr.danpung.manager'", "sdkVersion:'17'", "uses-implied-feature: name='android.hardware.wifi'"]
        build.check_permissions("\n".join([*rest, *reversed(rows)]))
        extra = "android.permission.READ_EXTERNAL_STORAGE"
        for bad in ([], rows[:1], rows[1:], [*rows, rows[0]], [*rows, f"uses-permission: name='{extra}'"],
                    [*rows, f"uses-permission-sdk-23: name='{extra}'"], [*rows, f"uses-implied-permission: name='{extra}' reason='x'"],
                    [*rows, f"optional-permission: name='{extra}'"], [*rows, "permission: name='kr.danpung.x'"],
                    [rows[0], rows[1] + " maxSdkVersion='18'"], [rows[0], "uses-permission: name='android.permission.INTERNETS'"]):
            with self.subTest(bad), self.assertRaises(ValueError):
                build.check_permissions("\n".join([*rest, *bad]))
        source = (ROOT / "toolchain/manager/build.py").read_text(encoding="utf-8")
        signed = source[source.index("def inspect_signed("):source.index("def sign_apk(")]
        self.assertEqual(signed.count("    check_permissions(badging)\n"), 1)

    def test_local_assets(self):
        manifest = ET.parse(APP / "AndroidManifest.xml")
        attr = "{http://schemas.android.com/apk/res/android}"
        activity, = [node for node in manifest.findall("application/activity")
                     if node.get(attr + "name") == ".VehicleDemoActivity"]
        for name in ("noHistory", "excludeFromRecents"):
            self.assertEqual(activity.get(attr + name), "true")
        self.assertFalse(activity.findall("intent-filter"))
        data = (APP / "res/raw/ioniq5.glb").read_bytes()
        self.assertEqual(hashlib.sha256(data).hexdigest(),
                         "ac137a4687945b5bdd48217f66d3c88ffd423a980679690f9fdd7589522cbc8a")
        magic, version, length, size, tag = struct.unpack_from("<4sIII4s", data)
        self.assertEqual((magic, version, length, tag), (b"glTF", 2, len(data), b"JSON"))
        doc = json.loads(data[20:20+size])
        self.assertEqual(len(doc["meshes"]), 44)
        self.assertFalse(any("uri" in entry for key in ("buffers", "images") for entry in doc.get(key, ())))
        code = (JAVA / "VehicleDemoActivity.java").read_text(encoding="utf-8")
        for forbidden in ("startActivity(", "WebView", "FLAG_SHOW_WHEN_LOCKED", "FLAG_TURN_SCREEN_ON",
                          "SYSTEM_ALERT_WINDOW", "origin.send(", "getStringExtra("):
            self.assertNotIn(forbidden, code)

    def test_exit_and_focus_on_restricted_firmware(self):
        # Run the shipped exit methods under a minimal Activity model. The
        # fixture intentionally has no finish() or launch capability.
        code = (JAVA / "VehicleDemoActivity.java").read_text(encoding="utf-8")
        self.assertNotIn("finish();", code)
        methods = code[code.index("    private void leave(int reason)"):code.rindex("}")]
        driver = r"""
class Intent {}
class Activity {
    protected void onResume() {}
    protected void onPause() {}
    protected void onNewIntent(Intent i) {}
    public void onWindowFocusChanged(boolean hasFocus) {}
    public void onBackPressed() {}
}
public class ExitTest extends Activity {
    static final class View { static final int INVISIBLE = 4; }
    static final class Gravity { static final int CENTER = 17; }
    static final class FrameLayout {
        static class LayoutParams { LayoutParams(int w,int h,int g) {} }
    }
    static final class Log { static void i(String tag,String line) {} }
    static void check(boolean b) { if (!b) throw new AssertionError(); }
    final ExitTest permit=this, clock=this, root=this;
    final Model model=new Model();
    class Model {
        void setVisibility(int value) { hidden=value==4; }
        void onPause() { pauses++; }
    }
    boolean active, closed, focused, movingBack, hidden, revoked, cleared;
    int moves, fails, status, pauses;
    void close() { check(!revoked); revoked=true; }
    void removeCallbacksAndMessages(Object o) { cleared=true; }
    void removeAllViews() { fails++; }
    void addView(Object o, FrameLayout.LayoutParams lp) {}
    Object control(String s,boolean a,int idx) { check(idx==0);return null; }
    String local(String a,String b) { return a; }
    boolean moveTaskToBack(boolean nonRoot) {
        check(!nonRoot && active && hidden && revoked && cleared);
        moves++;
        if (status==1) throw new SecurityException("restricted");
        return status==0;
    }
    public static void main(String[] args) {
        for (int error=0; error<3; error++) {
            ExitTest t=new ExitTest();
            t.status=error;
            t.onResume(); t.onWindowFocusChanged(true); t.leave(0);
            check(t.moves==1 && t.closed && t.fails==(error==0?0:1));
            t.status=0; t.onBackPressed();
            check(t.moves==(error==0?1:2));
            t.onPause(); check(t.pauses==1);
        }
        ExitTest t=new ExitTest();
        t.onResume(); t.onWindowFocusChanged(true);
        t.onWindowFocusChanged(false);
        check(t.moves==0 && t.revoked && t.hidden);
        t.onWindowFocusChanged(true); check(t.moves==1);
        t.onPause(); t.onResume(); check(t.moves==2 && t.revoked);
        ExitTest s=new ExitTest();
        s.leave(1); check(s.moves==0);
        s.onResume(); check(s.moves==1);
        ExitTest u=new ExitTest();
        u.onResume(); u.onPause(); check(u.revoked && u.moves==0);
        for (int reason: new int[]{2,3,4,5,7}) {
            ExitTest v=new ExitTest();
            v.onResume();v.leave(reason);check(v.moves==1);
        }
    }
""" + methods + "\n}"
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "ExitTest.java"
            path.write_text(driver, encoding="utf-8")
            javac(["-encoding", "UTF-8", "-d", tmp, path], check=True)
            subprocess.run([jdk("java"), "-cp", tmp, "ExitTest"], check=True)

    def test_origin_session_and_late_replies(self):
        with TemporaryDirectory() as tmp:
            driver = Path(tmp) / "DemoPermitTest.java"
            driver.write_text(r'''package kr.danpung.manager;
public final class DemoPermitTest {
    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }
    public static void main(String[] args) {
        String d = "com.daudio.app.dipo", a = "kr.danpung.manager.VEHICLE_DEMO";
        check(DemoPermit.origin(a, d, 10004, 10004));
        check(!DemoPermit.origin(null, d, 10004, 10004));
        check(!DemoPermit.origin(a, d, 1, 10004));
        check(!DemoPermit.origin(a, d, -1, -1));
        check(!DemoPermit.origin(a, "com.example", 10004, 10004));
        String prefix = "demo_guard=1\ndemo_session=";
        String ok = prefix + "3\n";
        for (String v : new String[]{null, "", "demo_guard=0\n", "other\n"+ok, ok+ok, ok+"tail",
                prefix + "-1", prefix + "0", prefix + "03", prefix + "10000", prefix + "X"}) {
            DemoPermit p = new DemoPermit();
            check(!p.accept(0, v, 0));
            check(!p.accept(0, ok, 0));
        }
        check(!new DemoPermit().accept(1, ok, 0));
        check(!new DemoPermit().accept(0, ok, -1));
        check(!new DemoPermit().accept(0, ok, DemoPermit.MAX_AGE));
        DemoPermit p = new DemoPermit();
        check(p.accept(0, ok, 0));
        check(p.accept(0, ok, 40));
        check(!p.accept(0, prefix + "4\n", 0));
        check(!p.accept(0, ok, 0));
        p = new DemoPermit();
        check(p.accept(0, prefix + "9999", 0));
        p.close();
        check(!p.accept(0, prefix + "9999", 0));
    }
}
''', encoding="utf-8")
            javac(["-encoding", "UTF-8", "-d", tmp, str(JAVA / "DemoPermit.java"),
                            str(driver)], check=True)
            subprocess.run([jdk("java"), "-cp", tmp, "kr.danpung.manager.DemoPermitTest"], check=True)
