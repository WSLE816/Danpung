# SPDX-License-Identifier: GPL-3.0-or-later
"""AA shutdown/RELEASE regressions. Optional round-trip on both real receiver DEXes."""
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from build import host_library, javac, jdk
sys.path.insert(0, str(ROOT / "toolchain/chain"))
import dalvik_verify as dv
import dex_stages

JAVA = "Lkr/danpung/DanpungAaAudio;"
PROJECTION = "Lcom/google/android/projection/"
GAL = PROJECTION + "protocol/GalReceiver;"
SINK = PROJECTION + "protocol/AudioSink;"
FOCUS = PROJECTION + "sink/audio/AudioFocusManager;"


class AaAudioGuard(unittest.TestCase):
    def test_pcm_interleavings(self):
        with tempfile.TemporaryDirectory() as folder:
            javac(["--release", "8", "-encoding", "UTF-8", "-d", folder,
                            ROOT / "src/kr-lanes/DanpungAaAudio.java",
                            ROOT / "src/kr-lanes/DAaBridge.java",
                            ROOT / "src/kr-lanes/NativeFiles.java",
                            ROOT / "tests/lanes/stubs/android/os/SystemProperties.java",
                            ROOT / "tests/lanes/stubs/android/os/SystemClock.java",
                            ROOT / "tests/lanes/stubs/android/util/Log.java",
                            ROOT / "tests/core/HostAaAudioGuardTest.java"], check=True, timeout=30)
            subprocess.run([jdk("java"), "-Xcheck:jni", "-Xverify:all", "-cp", folder,
                            "kr.danpung.HostAaAudioGuardTest", host_library("d-aa","DAA")],
                           check=True, timeout=10)

    def test_only_release_skips_the_redundant_query(self):
        self.assertIn(JAVA[1:-1] + ".smali", dex_stages.GPM_ONLY_HELPER_FILES)
        fragments = dex_stages.STOCK_RESTORE_FRAGMENTS
        hooks = {h["fragment"]: h for h in dex_stages.STOCK_RESTORE_HOOKS["HKMC_GPM"]}
        bypass = hooks["gpm-focus-release"]
        after = bypass["at"].removeprefix("inside:")
        stock = bypass["anchor"].removeprefix(after)
        self.assertIn("->isCarPlayingHighPrioritySound()Z", stock)
        self.assertIn("if-eqz v0, :cond_77", stock)
        clock = fragments["gpm-focus-clock"]
        self.assertTrue(fragments["gpm-focus-release"].endswith(clock))
        self.assertEqual(fragments["gpm-focus-release"].removesuffix(clock).strip(),
                         stock[stock.index("sget v0,"):].strip())
        self.assertIn("->priorityChecked(IJ)V", fragments["gpm-focus-priority"])
        self.assertEqual(hooks["gpm-focus-priority"]["method"], bypass["method"])
        self.assertIn("->AUDIO_FOCUS_RELEASE:I", stock)
        self.assertIn("if-eq p1, v0, :cond_77", stock)
        self.assertIn("->isCalling()Z", hooks["gpm-focus-return"]["anchor"])
        self.assertIn("mAudioSinks:", fragments["gpm-pcm-ping"])
        self.assertNotIn("mAudioSinks_AAC", fragments["gpm-pcm-ping"])
        self.assertIn("->doStop(Z)V", hooks["gpm-pcm-stop"]["anchor"])

    def check_dex(self, raw):
        image = dv.DexImage(raw, verify_header=True)
        for owner, method, signature, name, original in [
            (GAL, "start", "()V", "starting", "register"),
            (GAL, "pingTimeOutCallback", "()V", "pingExpired", "pingTimeOutRsponse"),
            (GAL, "stop", "(Z)V", "beforeStop", "doStop"),
            (SINK, "playbackStartCallback", "(I)V", "playbackStarted", "playbackStartCallback"),
            (SINK, "playbackStopCallback", "(I)V", "playbackStopped", "playbackStopCallback"),
        ]:
            body = image.classes[owner].methods[method, signature]
            _, calls = dv._iter_method_ops(image, body.code_off)
            pos, = [pc for pc, _, t in calls if t[:2] == (JAVA, name)]
            self.assertLess(pos, min(pc for pc, _, t in calls if t[1] == original))
        body = image.classes[FOCUS].methods["handleAudioFocusRequest", "(I)V"]
        _, calls = dv._iter_method_ops(image, body.code_off)
        high, = [pc for pc, _, t in calls if t[1] == "isCarPlayingHighPrioritySound"]
        read = min(pc for pc, _, t in calls if t[1] == "isCalling")
        checked, = [pc for pc, _, t in calls if t[:2] == (JAVA, "callChecked")]
        self.assertLess(read, checked)
        self.assertLess(checked, high)
        # DEX035 22t: both RELEASE branches and the original false 21t
        # branch must target precisely the original request dispatch.
        def word(pc):
            return struct.unpack_from("<H", raw, body.code_off + 16 + 2 * pc)[0]
        priority, = [pc for pc, _, t in calls if t[:2] == (JAVA, "priorityChecked")]
        self.assertEqual(priority, high + 4)
        self.assertIn(high - 4, [pc for pc, _, t in calls if t[1] == "elapsedRealtime"])
        bypass, dispatch = high - 6, priority + 3
        self.assertEqual((word(bypass) & 255, word(dispatch) & 255), (0x32, 0x38))
        self.assertEqual(word(bypass), word(dispatch + 4))
        self.assertEqual(bypass + word(bypass + 1), dispatch + word(dispatch + 1))
        self.assertEqual(bypass + word(bypass + 1), dispatch + 4 + word(dispatch + 5))

    @unittest.skipUnless(os.environ.get("DANPUNG_HISTORY_CHAIN_OUT"), "requires assembled DEXes")
    def test_final_receivers(self):
        base = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"])
        for dex in ("usbwifi-existing/HKMC_GPM/HKMC_GPM.dex", "neev040-port/dex/HKMC_GPM.dex"):
            with self.subTest(path=dex):
                self.check_dex((base / dex).read_bytes())
