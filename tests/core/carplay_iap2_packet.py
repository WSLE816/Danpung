"""실제 Java 응답을 출고 ARM iAP2 전송기가 거절한 뒤 패킷·페이로드를 회수하는지 확인한다."""
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
import time

from tools.d_native.guest import guest_environment

from .carplay_guest_fixture import digest, stage


def check_rejected_packet(archive, reply):
    archive = Path(archive).resolve(strict=True)
    chain = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"]).resolve(strict=True)
    _, work, qemu, _ = stage(archive, digest(archive.read_bytes()), chain)
    with tempfile.TemporaryDirectory(dir=work) as folder:
        root = Path(folder)
        files = root / "data/data/com.daudio.app.dipo/files"
        control = root / "data/nemesis/danpung-control"
        files.mkdir(parents=True)
        control.mkdir(parents=True)
        for flag in ("cpclimate.on", "cptheme.on"):
            (control / flag).touch()
        (files / "danpung-theme.reply").write_bytes(reply)
        output = root / "observation"
        output.mkdir()
        # 같은 PID 네임스페이스의 합성 앱 소유자와 실제 /proc을 KitKat 링커에 제공한다.
        setup = ('(exec -a com.daudio.app.dipo sleep 25) & '
                 'echo "$!" > /data/data/com.daudio.app.dipo/files/danpung-theme.ready; exec "$@"')
        prefix = ["bwrap", "--unshare-user", "--uid", "0", "--gid", "0", "--unshare-net", "--unshare-pid", "--ro-bind", "/", "/",
                  "--proc", "/proc", "--dev-bind", "/dev", "/dev", "--bind", root / "data", "/data",
                  "--bind", output, output, "--chdir", output, "--", "bash", "-ec", setup, "iap2",
                  qemu, "-L", work / "root"]
        env = guest_environment()
        runner = work / "packet-test/host"
        subprocess.run([*prefix, runner, "locate"], env=env, check=True, timeout=25)
        symbols = (output / "observer.bin").read_bytes()
        addresses = [address & ~1 for address in struct.unpack("<5I", symbols)]
        if len(set(addresses)) != len(addresses):
            raise AssertionError("iAP2 패킷 소유권 함수의 주소가 중복됨")
        (files / "danpung-theme.gate").write_text(f"1 1 0 {int(time.monotonic())} 1\n", encoding="ascii")
        ranges = ",".join(f"{address:#x}+2" for address in addresses)
        subprocess.run([*prefix, "-d", "exec,nochain", "-dfilter", ranges, "-D", "events",
                        runner, "refuse"], env=env, check=True, timeout=25)
        if symbols != (output / "observer.bin").read_bytes():
            raise AssertionError("심벌 위치 확인과 실제 재생의 적재 배치가 다름")
        if (files / "danpung-theme.req").read_bytes() != b"1 1 0 6\n":
            raise AssertionError("네이티브 iAP2 거절 기록이 실제 수신 1·송신 0·링크 거절이 아님")
        rows = (output / "events").read_text(encoding="ascii")
        pcs = [int(pc, 16) for pc in re.findall(r"Trace \d+: [^\n]*?\[[^ /]+/([0-9a-f]+)/", rows)]
        observed = [addresses.index(pc) for pc in pcs if pc in addresses]
        # create → 객체 할당 → 본문 할당 → send 거절 → destroy → 본문/객체 회수
        if observed != [0, 1, 1, 2, 3, 4, 4]:
            raise AssertionError(f"iAP2 송신 거절 후 실제 소유권 경로 불일치 {observed}")
