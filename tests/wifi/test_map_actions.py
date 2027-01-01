# SPDX-License-Identifier: GPL-3.0-or-later
"""제품 JNI와 Java 훅에 순정 서비스·로컬 소켓 대역을 연결한다."""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import compile_java, ensure_wireless_host, jdk


class MapActionTest(unittest.TestCase):
    def test_rotary_is_key_only(self):
        # A logical TUNE event must never become a synthetic touch or a
        # frame capture. OEM forwarding and the media observer are separate.
        root = ROOT / 'src/kr-usbwifi-existing'
        for name in ('kr/danpung/usbexisting/MapActions.java', 'hooks.json'):
            code = (root / name).read_text(encoding="utf-8")
            for item in ('nativeSendTouchEvent', 'SurfaceControl', 'screenshot', 'map-aa-touch', 'aaTouch('):
                self.assertNotIn(item, code)
        self.assertFalse((root / 'hooks/map-aa-touch.smali.inc').exists())
        self.assertFalse((ROOT / 'src/d-native/crates/d-wireless/src/map_actions/zoom.rs').exists())

    def test_android_bridge_with_rust_policy(self):
        ensure_wireless_host()
        java = ROOT / 'src/kr-usbwifi-existing/kr/danpung/usbexisting'
        hooks = json.loads((java.parents[2] / 'hooks.json').read_bytes())['hooks']
        for kind, name in [('map-aa-register', 'registerGpmInput'), ('map-cp-start', 'attachCarPlayInput')]:
            slot, = [h for h in hooks if h['kind'] == kind]
            fragment = (java.parents[2] / slot['fragment']).read_text(encoding='utf-8')
            self.assertIn("MapActions;->" + name + "(", fragment)
        for kind, name in [('map-cp-finalized', 'finalized'), ('map-cp-failed', 'sessionFailed')]:
            hook, = [h for h in hooks if h['kind'] == kind]
            self.assertIn('DanpungProjectionOwner;->' + name + '(', hook['split'])
            fragment = (java.parents[2] / hook['fragment']).read_text(encoding='utf-8')
            self.assertIn('MapActions;->cpEnded(', fragment)
            self.assertNotIn('MapActions;->stop(', fragment)
        # The knob's home/back fields follow the four unrelated consumer controls.
        reg, = [h for h in hooks if h["kind"] == "map-cp-register"]
        self.assertEqual(reg["anchor"], reg["split"])
        self.assertEqual(reg["split"].strip(), "move/from16 v34, p31")
        body = (java.parents[2] / reg["fragment"]).read_text(encoding="utf-8")
        self.assertEqual([s.strip() for s in body.splitlines() if s.strip().startswith("move/16 ")],
                         ["move/16 v33, v0", "move/16 v34, v0", "move/16 v20, v0"])
        self.assertIn("->knob(Ljava/lang/Object;)I", body)
        self.assertIn("shr-int/lit8 v0, v0, 0x1", body)
        self.assertIn("if-eqz v0, :danpung_map_focus_only", body)
        focus = body.split("\n    :danpung_map_focus_only\n")[1]
        self.assertNotIn("v33", focus)
        self.assertNotIn("v34", focus)
        self.assertIn("const/4 v0, 0x1\n    move/16 v20, v0", focus)
        fixture = ROOT / 'tests/wifi/map'
        stubs = ROOT / 'tests/lanes/stubs/android'
        sources = [java / 'MapActions.java', java / 'WirelessPolicy.java',
                   stubs / 'net/LocalSocketAddress.java', stubs / 'net/Credentials.java',
                   stubs / 'os/SystemClock.java', stubs / 'os/SystemProperties.java', stubs / 'util/Log.java',
                   *fixture.glob('*.java')]
        with tempfile.TemporaryDirectory() as work:
            compile_java(sources, Path(work))
            subprocess.run([jdk("java"), "-cp", work, "kr.danpung.usbexisting.MapActionsTest"],
                           cwd=work, env=dict(os.environ, DANPUNG_HUB_HOST_MOCK=work), timeout=30, check=True)


if __name__ == "__main__":
    unittest.main()
