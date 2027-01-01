"""지문으로 후보 ZIP과 복원 네이티브를 결속한 뒤 해당 NEEV 링커에서 실행한다."""
from functools import lru_cache
import hashlib
import io
import json
import os
from pathlib import Path
import plistlib
import re
import struct
import stat
import shutil
import sys
import tempfile
import zipfile

from tools import package_format as fmt
from tools.d_native import guest
from tools.d_native.build import linker
from tools.cp_history_check import resolve_installed_native_dir

ROOT = Path(__file__).resolve().parents[2]
SONAMES = ("libCarPlayCore.so", "libiap2session.so")
PROFILE = fmt.OFFICIAL_PROFILES["neev"]
# 비공개 볼트의 기기 시험 도구가 두 세대의 게스트를 만들 때 쓴다.
NEEV_PROFILES = {"neev": (PROFILE, "v039"), "neev040": (fmt.OFFICIAL_PROFILES["neev040"], "v040")}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def executable(name, candidates):
    found = shutil.which(name)
    if found:
        return Path(found)
    return next((p for p in candidates if p.is_file()), None)


def build_receipt(outer):
    """Native ZIP의 영수증만 받는다. 판정 함수가 NEEV 프로필도 함께 확인한다."""
    receipt = json.loads(outer.read("BUILD_RECEIPT.json"))
    if not fmt.native_receipt(receipt):
        raise ValueError("Native 설치 ZIP이 아님")
    return receipt


def restored_native_path(chain, archive, name):
    restored = resolve_installed_native_dir(chain, archive)
    if restored is None:
        raise ValueError("후보 ZIP의 체인 네이티브 복원본 누락")
    if archive:
        with zipfile.ZipFile(archive) as outer:
            build_receipt(outer)
    return restored / f"neev-{name}"


def native_output_pins(chain=None, archive=None):
    expected = None
    if archive:
        with zipfile.ZipFile(archive) as outer:
            expected = build_receipt(outer)["profile_sha256"]
    paths = [ROOT / "profiles" / PROFILE / "profile.json"]
    if archive and chain:
        paths.insert(0, Path(chain) / "package/assembled-profile/profile.json")
    for path in paths:
        if path.is_file():
            data = path.read_bytes()
            if expected is None or digest(data) == expected:
                doc = json.loads(data)
                if doc["id"] != PROFILE:
                    break
                return {p["key"]: p["output_sha256"] for p in doc["patches"]
                        if p["key"] in (*SONAMES, "libCarPlayAudio.so")}
    raise ValueError("후보 ZIP에 기록된 NEEV 프로필 SHA-256 불일치")


def pinned_native_bytes(path, name, pins):
    data = Path(path).read_bytes()
    if digest(data) != pins[name]:
        raise ValueError("후보 복원본 지문 불일치 " + name)
    return data


@lru_cache(maxsize=3)
def stage(archive, archive_hash, chain):
    # 현재 파일 내용으로 캐시 키를 정한다. 실행은 별도 네임스페이스와 프로세스에서 매번 한다.
    restored = resolve_installed_native_dir(chain, archive)
    if restored is None:
        raise ValueError("후보 ZIP의 체인 네이티브 복원본 누락")
    archive_bytes = archive.read_bytes()
    if digest(archive_bytes) != archive_hash:
        raise ValueError("시험 시작 뒤 후보 ZIP 변경")
    with zipfile.ZipFile(io.BytesIO(archive_bytes)) as outer:
        receipt = build_receipt(outer)
        inner = outer.read("packages/danpung.zip")
    fixture = Path(os.environ["DANPUNG_PRIVATE"]) / "runtime-fixtures/kitkat19-neev-v039"
    if digest(inner) != receipt["package_sha256"]:
        raise ValueError("내부 패키지 SHA-256 불일치")
    with zipfile.ZipFile(io.BytesIO(inner)) as pkg:
        matches = [n for n in pkg.namelist() if n.startswith("files/lib/") and n.endswith("/libDCarPlay.so")]
        if len(matches) != 1:
            raise ValueError("후보 libDCarPlay.so 구성원 수 오류")
        member = matches[0]
        product = pkg.read(member)
        if digest(product) != receipt["members"][member]:
            raise ValueError("후보 libDCarPlay.so SHA-256 불일치")
    all_pins = native_output_pins(chain, archive)
    pins = {name: all_pins[name] for name in SONAMES}
    images = {name: pinned_native_bytes(restored / f"neev-{name}", name, pins) for name in SONAMES}
    hashes = {"archive": archive_hash, "libDCarPlay.so": digest(product), **pins,
              "linker": digest((fixture / "system/bin/linker").read_bytes())}
    handle, work, qemu = prepare(fixture, images, product, version="v039")
    print("CarPlay QEMU " + json.dumps(hashes, sort_keys=True), flush=True)
    return handle, work, qemu, hashes


def queue_schema():
    """자체 DCarPlay 소비 코드에서 시험 클래스의 데이터 필드만 선택한다."""
    arm = ROOT / "src/d-native/crates/d-carplay/src/arm"
    owner = (arm / "session.rs").read_text(encoding="utf-8")
    link = (arm / "link.rs").read_text(encoding="utf-8")
    # Match each actual read. The wireless field now has a shared accessor
    # (SETUP and INFO), and the foreground flag is read through a byte pointer.
    # SAFETY comments must not be mistaken for a second layout declaration.
    owner = re.sub(r"//[^\n]*", "", owner)
    link = re.sub(r"//[^\n]*", "", link)
    patterns = [
        ("wireless", owner, r"\bfn\s+session_wireless\(key: usize\) -> bool \{[^;]*?"
                            r"ptr::read_unaligned\(key\.wrapping_add\((0x[0-9a-f]+|[0-9]+)\) as \*const usize\)"),
        ("active", owner, r"\bfn\s+main_active\(key: usize\) -> bool \{[^;]*?"
                         r"\(key as \*const u8\)\.add\(([0-9]+)\)"),
        ("queue", owner, r"let queue = [^;]*?ptr::read_unaligned\(key\.wrapping_add\(([0-9]+)\)"),
        ("transport", link, r"word\(session, ([0-9]+)\)"),
        ("server", link, r"\(field\(session, ([0-9]+)\), field"),
        ("context", link, r"\(field\(session, [0-9]+\), field\(session, ([0-9]+)\)"),
        ("http", link, r"field\(context, ([0-9]+)\)"),
    ]
    offsets = []
    for field, text, pattern in patterns:
        values = re.findall(pattern, text)
        if len(values) != 1:
            raise ValueError(f"합성 큐 세션의 {field} 필드 선언이 {len(values)}개입니다")
        offsets.append(int(values[0], 0))
    return struct.pack("<7I", *offsets)


def prepare(fixture, images, product, *, version):
    cache = Path.home() / ".cache/danpung"
    bundle = Path.home() / "leafia-dev/toolchain"
    assembler = executable("arm-linux-gnueabi-as", [d / "arm-binutils-root/usr/bin/arm-linux-gnueabi-as"
                                                     for d in (cache, bundle)])
    qemu = executable("qemu-arm-static", [d / "qemu-root/usr/bin/qemu-arm-static" for d in (cache, bundle)])
    if not assembler or not qemu:
        raise FileNotFoundError("ARM 어셈블러 또는 qemu-arm-static 누락")
    lld = linker()
    tmp = tempfile.TemporaryDirectory(prefix="dcp-archive-guest-")
    try:
        scratch = Path(tmp.name)
        imports = fixture / "system/lib"
        bootstrap = fixture
        if version == "v040":
            guest.verify_fixture(fixture, version)
            # The common guest launcher stages these three files from the V039 fixture.
            # They must be byte-identical to the pinned V040 inputs before reuse.
            bootstrap = fixture.with_name("kitkat19-neev-v039")
            for name in ("system/bin/linker", "system/lib/libc.so", "system/lib/libdl.so"):
                if (bootstrap / name).read_bytes() != (fixture / name).read_bytes():
                    raise ValueError(f"V040 게스트 공용 실행 파일 지문 불일치: {name}")
        work, system_lib, ld, run, compile_c, _ = guest.prepare_guest(
            scratch, bootstrap, imports, assembler, lld)
        for name, data in images.items():
            (system_lib / name).write_bytes(data)
        (system_lib / "libDCarPlay.so").write_bytes(product)
        guest.iap2_stub_providers(fixture, system_lib / "libiap2session.so", system_lib, work, assembler, ld, run)
        for src in sorted((fixture / "system/lib").glob("*.so")):
            if not (system_lib / src.name).exists():
                shutil.copyfile(src, system_lib / src.name)
        main = {"uuid": "Exam_Main", "widthPixels": 1920, "heightPixels": 720,
                "widthPhysical": 292, "heightPhysical": 110, "viewArea": {"widthPixels": 1920}}
        compact = {**main, "widthPixels": 1280, "widthPhysical": 240, "heightPhysical": 135,
                   "viewArea": {"widthPixels": 1280}}
        offer = {"features": ["vehicleStateProtocol", "altScreen", "viewAreas", "uiSync"]}
        # Isolate the driver properties in the zoom guest. The stock and
        # timer regression guests continue to read the original properties.
        for directory, source, define, export in (
            ("overlap", "carplay_guest_overlap", "OBSERVE_TIMER_OPEN", "open"),
            ("zoom", "carplay_guest_overlap", "ZOOM_TEST", "__system_property_get"),
            ("frame-test", "carplay_frame_history", None, None),
            ("packet-test", "carplay_iap2_reject", None, None),
        ):
            side = work / directory
            side.mkdir()
            (side / "root").symlink_to(work / "root", target_is_directory=True)
            compile_c(str(Path(__file__).resolve().with_name(source)), side / "runner.o",
                      *([f"-D{define}"] if define else []))
            run(*ld, *([f"--export-dynamic-symbol={export}"] if export else []),
                "-pie", "--no-rosegment", "--hash-style=sysv", "--dynamic-linker=/system/bin/linker",
                "-e", "_start", "-z", "defs", "-o", side / "host", work / "start.o", side / "runner.o",
                "-L", imports, "-lc", "-ldl")
        split = {**main, "widthPixels": 960, "widthPhysical": 213, "heightPhysical": 119,
                 "viewArea": {"widthPixels": 960, "heightPixels": 720}}
        number = {"displays": [main], "nightMode": 1, "appearanceDefault": 42}
        boolean = {"displays": [main], "nightMode": True, "appearanceDefault": {}}
        scalar_inputs = {
            "truezero": {"nightMode": True, "appearanceDefault": 0},
            "falsecap": {"nightMode": False, "appearanceDefault": 150},
            "negother": {"nightMode": -2, "appearanceDefault": {}},
            "capseven": {"nightMode": 150, "appearanceDefault": 7},
        }
        for name, fields in scalar_inputs.items():
            (work / ("guest-" + name + ".bplist")).write_bytes(
                plistlib.dumps({"displays": [main], **fields}, fmt=plistlib.FMT_BINARY))
        stream = {"streams": [{"type": 111}]}
        rtsp = {"deviceID": "02:00:00:00:00:01", "sessionUUID": bytes(16),
                "sourceVersion": "320.17.10", "name": "fixture", "timingProtocol": "None", "timingPort": 0,
                "isScreenMirroringSession": True,
                "features": ["vehicleStateProtocol", "viewAreas"]}
        audio = {"streams": [{"type": 101, "audioType": "default", "audioFormat": 8388608, "ct": 1, "spf": 352}]}
        # Wide panels either negotiate a smaller stream or keep a wide buffer and
        # identify the visible subrectangle separately. Neither is a compact car.
        split_area = {"widthPixels": 1280, "heightPixels": 720, "originXPixels": 640,
                      "originYPixels": 0, "safeArea": {"originXPixels": 10, "originYPixels": 0,
                      "widthPixels": 1260, "heightPixels": 720, "drawUIOutsideSafeArea": False}}
        crop = {**main, "viewArea": split_area}
        narrow = {**compact, "widthPhysical": 195, "heightPhysical": 110,
                  "viewArea": {"widthPixels": 1280, "heightPixels": 720}}
        narrow_info = {"displays": [narrow], "hidDevices": [
            {"displayUUID": "Exam_Main"}, {"displayUUID": "OtherScreen"}]}
        for name, obj in (("crop", {"displays": [crop]}), ("narrow", narrow_info),
                         ("compact", {"displays": [compact]}), ("wide", {"displays": [main]}), ("stock", {"displays": [main]}), ("offer", offer), ("stream", stream), ("audio", audio),
                         ("split", {"displays": [split]}), ("rtsp", rtsp), ("number", number), ("bool", boolean)):
            (work / ("guest-" + name + ".bplist")).write_bytes(plistlib.dumps(obj, fmt=plistlib.FMT_BINARY))
        return tmp, work, qemu
    except BaseException:
        tmp.cleanup()
        raise


def frame_pages(work, qemu, delay=0, shared=False, fail=False):
    with tempfile.TemporaryDirectory(prefix="frame-session-",dir=work) as name:
        directory=Path(name)
        (directory/"root").symlink_to(work/"root",target_is_directory=True)
        (directory/"host").symlink_to(work/"frame-test/host")
        for fixture_name in ("guest-rtsp.bplist","guest-stock.bplist","guest-offer.bplist"):
            (directory/fixture_name).write_bytes((work/fixture_name).read_bytes())
        (directory/"guest-queue-schema").write_bytes(queue_schema())
        import struct
        (directory/"queue-case.bin").write_bytes(struct.pack("<III",delay,int(shared),int(fail)))
        screen={"streams":[{"type":110,"streamConnectionID":1,"latencyMs":70}]}
        (directory/"guest-screen.bplist").write_bytes(plistlib.dumps(screen,fmt=plistlib.FMT_BINARY))
        guest.run_mode(directory,qemu,"frame-trace",loopback=True)
        pages={p.stem:p.read_bytes() for p in directory.glob("*.page")}
        packets={name:plistlib.loads((directory/(name+".bplist")).read_bytes())
                 for name in ("hid","ui1","ui2","ui3")}
        import re
        events=[(int(t),int(m),int(setting),int(rc)) for t,m,setting,rc in re.findall(
            r"target=(\d+) mode=(\d+) setting=(\d+) serial=\d+ status=(-?\d+)",
            (directory/"queue-appearance.log").read_text(errors="replace"))]
        return pages, packets, events



def link_history(directory):
    history = directory / "danpung-cpc.link.history"
    kind = history.lstat().st_mode
    data = history.read_bytes()
    if not stat.S_ISREG(kind) or stat.S_IMODE(kind) != 0o600 or len(data) > 4096 or not data.endswith(b"\n"):
        raise ValueError("CP 종료 이력 파일의 종류·권한·길이 확인 실패")
    rows = [[int(n) for n in line.split(b" ")] for line in data.splitlines()]
    if len(rows) > 8 or any(len(row) != 39 or row[0] != 1 or row[8] != 2 for row in rows):
        raise ValueError("CP 종료 이력 행 형식 또는 8개 세대 상한 위반")
    return rows


def check_map_zoom(work, qemu):
    with tempfile.TemporaryDirectory(prefix="zoom-", dir=work) as session:
        directory = Path(session)
        (directory / "root").symlink_to(work / "root", target_is_directory=True)
        (directory / "host").symlink_to(work / "zoom" / "host")
        for fixture in work.glob("guest-*.bplist"):
            (directory / fixture.name).symlink_to(fixture)
        (directory / "guest-queue-schema").write_bytes(queue_schema())
        guest.run_mode(directory, qemu, "arm-zoom", loopback=True)
        # The first two inputs are cancelled before send. The last two
        # reach the OEM queue adapter, which has no paired iPhone here.
        lines = (directory / "map.log").read_text(errors="replace").splitlines()
        submissions = [s.split("cpmapzoom ", 1)[1].strip() for s in lines if "cpmapzoom " in s]
        if submissions != [f"v=1 stage=1 dir={i % 2} status={rc} http=0"
                           for i, rc in enumerate((-6709, -6709, -6735, -6735))]:
            raise ValueError("CP 확대·축소 예약·철회·전송 요청 경계 오류")


def execute(work, qemu, mode):
    if mode == "arm-queue-stale":
        check_map_zoom(work, qemu)
    side = mode in ("arm-panel-events", "cp37-view-areas", "arm-layout-latch", "arm-stale-leaf", "arm-overlap", "arm-caps-revoked", "arm-ax1-geometry", "arm-queue-stale", "arm-queue-expiry", "arm-f08-numeric")
    with tempfile.TemporaryDirectory(prefix="session-", dir=work) as session:
        directory = Path(session)
        if mode in ("arm-queue-stale", "arm-queue-expiry", "arm-f08-numeric"):
            (directory / "guest-queue-schema").write_bytes(queue_schema())
        (directory / "root").symlink_to(work / "root", target_is_directory=True)
        (directory / "host").symlink_to((work / "overlap" if side else work) / "host")
        # Use the fixtures prepared for this guest, including both wide split
        # inputs. A second name list can silently omit a newly generated case.
        for fixture in work.glob("guest-*.bplist"):
            (directory / fixture.name).symlink_to(fixture)
        if mode == "arm-stale-leaf":
            canary = directory / "untouched"
            canary.write_bytes(b"keep")
            record = directory / "danpung-cpc.link"
            record.symlink_to(canary.name)
            # 이전 프로세스의 gen=1. 재시작 후 같은 번호의 새 세대와 섞이지 않아야 한다.
            prior = [1, 41, 200, 30230, 1, 7, 1, 12,
                     2, 1, 3, 0, 1, 2, -1, 0, 0, 0, 0, 0, 0, 0, 0, -1, 782, -1, -1,
                     2, -1, 0, 0, 0, 0, 0, 782, 30030, 1, 80, 1]
            (directory / "danpung-cpc.link.history").write_bytes((" ".join(map(str, prior)) + "\n").encode())
        rc = guest.run_mode(directory, qemu, mode if side else "CarPlayCore-" + mode, loopback=True)
        if mode == "arm-panel-events":
            # Restart the guest twice in the same private files directory.
            # The last write is 25%, followed by an intentionally damaged row.
            stored = directory / "danpung-nav.level"
            for next_mode in ("arm-panel-restore", "arm-panel-events"):
                kind = stored.lstat().st_mode
                if (not stat.S_ISREG(kind) or stat.S_IMODE(kind) != 0o600
                        or stored.read_bytes() != bytes((78, 1, 25, 230))
                        or (directory / ".danpung-nav.level.tmp").exists()):
                    raise ValueError("CP 안내 음량 저장 형식이나 접근 권한 오류")
                if next_mode == "arm-panel-events":
                    stored.write_bytes(bytes((78, 1, 25, 230, 0)))
                (directory / "danpung-screen.state").unlink()
                guest.run_mode(directory, qemu, next_mode, loopback=True)
        if mode == "arm-stale-leaf":
            kind = record.lstat().st_mode
            if not stat.S_ISREG(kind) or stat.S_IMODE(kind) != 0o600 or canary.read_bytes() != b"keep":
                raise ValueError("ARM 세션의 기존 링크 안전 복구 실패")
            if any(directory.glob("*.tmp")) or (directory / "danpung-cpc.link.prev").exists():
                raise ValueError("이전 진단 외 파일이 회전되었거나 임시 파일이 남음")
            rows = link_history(directory)
            if len(rows) != 2 or rows[0] != prior or rows[1][1] != 42 or rows[1][9] != 1 or rows[1][27:29] != [1, -3]:
                raise ValueError("기존 연결 세대와 프로세스 재시작 후의 첫 세대 보존 실패")
        if mode == "arm-overlap":
            rows = link_history(directory / "storage-check")
            if [r[9] for r in rows] != list(range(2, 10)) or len({r[1] for r in rows}) != 1:
                raise ValueError("고속 재연결 중 최근 8세대의 정렬·회전 실패")
            if [r[28] for r in rows if r[27]] != [-71, -76, -77, -78]:
                raise ValueError("세대별 실제 종료 사건 유실")
            before_reconnect = rows[5]  # 7세대가 종료되고 디스크 잠금 동안 8·9세대가 연달아 시작됨.
            if (before_reconnect[3] < 0 or before_reconnect[4:7] != [1, 1, 1]
                    or before_reconnect[10] != 3 or min(before_reconnect[34:36]) < 0):
                raise ValueError("재접속 직전 유휴 진입·제어 요청 기록 유실")
        return rc


def run_guest(archive, mode):
    if sys.platform != "linux":
        raise RuntimeError("NEEV ARM 게스트에는 Linux와 QEMU가 필요합니다")
    archive = Path(archive).resolve(strict=True)
    chain = Path(os.environ["DANPUNG_HISTORY_CHAIN_OUT"]).resolve(strict=True)
    _, work, qemu, hashes = stage(archive, digest(archive.read_bytes()), chain)
    execute(work, qemu, mode)
    return {**hashes, "mode": mode, "exit_code": 0}
