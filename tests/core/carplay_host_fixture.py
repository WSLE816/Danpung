"""CarPlay 정적 라이브러리와 링크한 C 시험 프로그램을 준비한다. 라이브러리의 호출 경계부터 확인한다."""
from functools import lru_cache
import os
from pathlib import Path
import plistlib
import subprocess
import tempfile

from tools import test_kit


@lru_cache(maxsize=None)
def check_library(archive):
    """후보와 같은 백엔드 소스의 라이브러리인지, C 호출 경계가 맞는지 확인한다."""
    if archive:
        from tools.cp_history_check import archive_inventory, backend_digest, verify_backend_source
        verify_backend_source(archive_inventory(archive)["receipt"], backend_digest())
    harness = test_kit.program("bin/host_check")
    with tempfile.TemporaryDirectory(prefix="dcp-history-") as temp:
        scratch = Path(temp)
        stock_display = dict(uuid="Main", widthPixels=1920, heightPixels=720,
                             widthPhysical=292, heightPhysical=110, viewArea={"widthPixels": 1920})
        (scratch / "stock.bplist").write_bytes(plistlib.dumps({"displays": [stock_display]}, fmt=plistlib.FMT_BINARY))
        subprocess.run([harness, scratch], cwd=scratch, check=True, timeout=30)
        overlay = plistlib.loads((scratch / "overlay.bplist").read_bytes())
    main, cluster = overlay["displays"]
    panel = overlay["displayPanels"][0]
    if (main["uuid"], cluster["uuid"], cluster["type"]) != ("Center_Display", "Cluster_Display", 111):
        raise ValueError("S2 주 화면 또는 클러스터 불일치")
    if (panel["widthPhysical"], panel["heightPhysical"]) != (292, 110):
        raise ValueError("S2 와이드 화면 물리 치수 불일치")
    if set(main) & {"widthPixels", "heightPixels", "viewArea"} or main["viewAreas"][0]["widthPixels"] != 1920:
        raise ValueError("S2 와이드 전체 화면 영역 불일치")


def compile_host(source, output, *, flags=(), screen=False):
    if test_kit.using():
        check_library(os.environ.get("DANPUNG_CP_TEST_ARCHIVE"))
    test_kit.compile_c(source, output, flags=flags, screen=screen)
