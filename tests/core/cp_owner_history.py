"""기존 DiPO JVM 시험을 한 번 컴파일해 개별 사건 단위로 호출한다."""
import subprocess
import tempfile
import unittest
from pathlib import Path
from . import test_dipo_owner as owner


SCENARIOS = {
    "CP05_attach_and_detect": "test05_attemptLifecycleAndEarlySpp",
    "CP06_delete_and_binder_swap": "testCycle2_c2_02_and_c2_05_deleteAndOwnerBinder",
    "CP11_wired_late_wireless_end": "test42_wiredOwnershipAndLateFinalize",
    "CP14_status3_failed_publication": "test62_status3Reconciliation",
    "CP14_second_phone_late_end": "testP1_dualIphoneLateStatus5SharedField30",
    "CP15_cancel_only_selected_slot": "test41_independentSlotCancel",
    "CP15_stop_and_deferred_connect": "test40_deferredConnect",
    "CP16_stop_fallback": "test39_stopRetryFallback",
    "CP17_unselected_waiter_after_restart": "testCycle1_c1_06_ownerConcurrentWaiterAndPpRestart",
    "CP18_retiring_holder_expiry": "testCycle1_c1_05_ambiguousAndRetiringTtl",
    "CP19_audio_ready_and_playback_progress": "audioOwnership",
    "CP21_restore_same_phone_radio_and_map": "test06_carplayInitialAutoplayWindow",
    "CP20_F05_keepbt_default_and_override": "testKeepBtDefaultOffAndExplicitOn",
    "CP27_retired_generation": "test01_handoverGenerations",
    "CP29_rejected_subscription": "testRouteSubscriptionRetry",
    "CP30_channels_after_generation_change": "testCycle1_c1_04_themeClimateMultiGen",
    "F06_active_profile_isolation": "test49_profileIsolation",
}


class OwnerHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from tools.build import ensure_wireless_host
        ensure_wireless_host()
        temp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(temp.cleanup)
        cls.root = Path(temp.name)
        files = dict(owner.STUBS)
        files["com/ev6/cpwl/OwnerRegressionSuite.java"] = owner.TEST_MAIN_JAVA
        files["com/ev6/cpwl/RunCase.java"] = """package com.ev6.cpwl;
public class RunCase {
    public static void main(String[] a) throws Exception {
        if ("audioOwnership".equals(a[0])) { AudioOwnership.run(); return; }
        OwnerRegressionSuite.class.getDeclaredMethod(a[0]).invoke(null);
    }
}"""
        paths = [owner.ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", owner.OWNER_SRC, owner.DELETE_SRC, Path(__file__).with_name("AudioOwnership.java")]
        for rel, data in files.items():
            path = cls.root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(data, encoding="utf-8")
            paths.append(path)
        subprocess.run(["javac", "-encoding", "UTF-8", "-Xlint:none", "-d", cls.root, *paths],
                       check=True, timeout=120)


def replay(method):
    def run(self):
        subprocess.run(["java", "-cp", self.root, "com.ev6.cpwl.RunCase", method],
                       cwd=self.root, check=True, timeout=45)
    return run


for name, method in SCENARIOS.items():
    setattr(OwnerHistory, "test_" + name, replay(method))
