"""Run the product recovery state machine with bounded, memory-only I/O."""
import hashlib
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host
from tools.private_vault import find_private_vault



ROOT = Path(__file__).resolve().parents[2]
STOCK_CORE_SHA256 = "3924bfb709e7c84a72b196a17b470edc3e5920de5e41cd699a8a289952af1585"


def _compiler():
    cc = os.environ.get("CC") or shutil.which("cc") or shutil.which("clang") or shutil.which("gcc")
    if cc:
        return [cc]
    cached = Path.home() / ".cache/danpung/zig/zig-x86_64-linux-0.17.1/zig"
    if cached.is_file():
        return [str(cached), "cc"]
    return []


def _parse_kv_rows(text):
    rows = {}
    for line in text.splitlines():
        if not line.strip():
            continue
        item = {}
        for token in line.split():
            k, v = token.split("=", 1)
            item[k] = int(v) if v.lstrip("-").isdigit() else v
        rows[item["scenario"]] = item
    return rows


def _decode_thumb_bl(at, data):
    hw1, hw2 = struct.unpack_from("<HH", data, at)
    if (hw1 & 0xF800) != 0xF000 or (hw2 & 0xD000) != 0xD000:
        raise AssertionError(f"Expected Thumb-2 BL at {at:#x}, got {hw1:#06x} {hw2:#06x}")
    s = (hw1 >> 10) & 1
    imm10 = hw1 & 0x3FF
    j1 = (hw2 >> 13) & 1
    j2 = (hw2 >> 11) & 1
    imm11 = hw2 & 0x7FF
    i1 = 1 ^ (j1 ^ s)
    i2 = 1 ^ (j2 ^ s)
    off = (s << 24) | (i1 << 23) | (i2 << 22) | (imm10 << 12) | (imm11 << 1)
    if s:
        off -= 1 << 25
    return (at + 4 + off) & 0xFFFFFFFF


def _elf_symbols(data):
    shoff = struct.unpack_from("<I", data, 32)[0]
    stride, count = struct.unpack_from("<HH", data, 46)
    secs = [struct.unpack_from("<10I", data, shoff + i * stride) for i in range(count)]
    table = next(s for s in secs if s[1] == 2)
    names = secs[table[6]][4]
    out = {}
    for at in range(table[4], table[4] + table[5], 16):
        key, value = struct.unpack_from("<II", data, at)
        if key:
            pos = names + key
            out[data[pos:data.index(0, pos)].decode()] = value
    return out


def _import_unicorn():
    candidates = [os.getenv("DANPUNG_UNICORN_PATH"), str(Path.home() / ".cache/danpung/unicorn-2.1.4")]
    for cand in candidates:
        if cand and Path(cand).is_dir() and cand not in sys.path:
            sys.path.insert(0, cand)
    try:
        import unicorn
        from unicorn import arm_const
        return unicorn, arm_const
    except ImportError:
        return None, None


def _find_stock_core():
    candidates = [
        os.getenv("DANPUNG_STOCK_CORE"),
        os.getenv("DANPUNG_STOCK_DIR") and str(Path(os.environ["DANPUNG_STOCK_DIR"]) / "lib/libCarPlayCore.so"),
    ]
    for cand in candidates:
        if cand and Path(cand).is_file():
            return Path(cand)
    if vault := find_private_vault(test=True):
        core = vault / "stock/hyundai/neev/kor/260902/system/lib/libCarPlayCore.so"
        if core.is_file():
            return core
    return None


def _find_candidate_core():
    from tests.core.carplay_guest_fixture import native_output_pins, pinned_native_bytes, restored_native_path
    from tools.cp_history_check import resolve_installed_native_dir

    direct = os.getenv("DANPUNG_CONTROL_CORE")
    out = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
    archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
    if archive:
        pins = native_output_pins(out, archive)
        name = "libCarPlayCore.so"
        if direct:
            pinned_native_bytes(direct, name, pins)
        path = restored_native_path(out, archive, name)
        pinned_native_bytes(path, name, pins)
        return path
    if direct and Path(direct).is_file():
        return Path(direct)
    restored = resolve_installed_native_dir(out)
    if restored and (path := restored / "neev-libCarPlayCore.so").is_file():
        return path
    return None


def _find_segment_elf():
    out = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
    candidates = [
        os.getenv("DANPUNG_CONTROL_SEGMENT"),
        out and str(Path(out) / "cpcore-native/build/seg.elf"),
    ]
    for cand in candidates:
        if cand and Path(cand).is_file():
            return Path(cand)
    return None


def _emulate_screen_read_sites(raw, *, stop_targets=None):
    """Execute libCarPlayCore.so 0x1483a..0x148a4 in Unicorn Thumb-2 and capture calls."""
    unicorn, arm_const = _import_unicorn()
    if unicorn is None:
        return None
    if str(ROOT / "tools") not in sys.path:
        sys.path.insert(0, str(ROOT / "tools"))
    from build_cp_fingerprints import Elf

    base = 0x100000
    mem = 0x300000
    fake_read_fn = mem + 0x1000
    fake_screen = mem + 0x2000
    fake_socket = mem + 0x2200
    fake_body = mem + 0x4000
    sp_init = mem + 0x8000

    uc = unicorn.Uc(unicorn.UC_ARCH_ARM, unicorn.UC_MODE_THUMB)
    uc.mem_map(base, 0x100000)
    uc.mem_map(mem, 0x20000)

    phoff = struct.unpack_from("<I", raw, 28)[0]
    stride, count = struct.unpack_from("<HH", raw, 42)
    for k in range(count):
        typ, off, va, _, filesz = struct.unpack_from("<5I", raw, phoff + k * stride)
        if typ == 1:
            uc.mem_write(base + va, raw[off:off + filesz])

    malloc_plt = base + Elf(raw).bindings["plt:malloc"]
    # screen + 0x38 holds body length (4096); socket + 0x14 holds read_fn (Thumb).
    uc.mem_write(fake_screen + 0x38, struct.pack("<I", 4096))
    uc.mem_write(fake_socket + 0x14, struct.pack("<I", fake_read_fn | 1))

    uc.reg_write(arm_const.UC_ARM_REG_SP, sp_init)
    uc.reg_write(arm_const.UC_ARM_REG_R5, 0)
    uc.reg_write(arm_const.UC_ARM_REG_R6, fake_screen)
    uc.reg_write(arm_const.UC_ARM_REG_R9, fake_socket)

    targets = {base + t for t in (stop_targets or ())}
    events = []

    def on_code(u, pc, size, user):
        if pc == malloc_plt:
            u.reg_write(arm_const.UC_ARM_REG_R0, fake_body)
            u.reg_write(arm_const.UC_ARM_REG_PC, u.reg_read(arm_const.UC_ARM_REG_LR))
            return
        if pc == fake_read_fn or pc in targets:
            lr = u.reg_read(arm_const.UC_ARM_REG_LR)
            sp = u.reg_read(arm_const.UC_ARM_REG_SP)
            arg7 = struct.unpack("<I", u.mem_read(sp + 8, 4))[0]
            events.append({
                "pc": pc - base if pc in targets else -1,
                "caller_ret": (lr & ~1) - base,
                "r1": u.reg_read(arm_const.UC_ARM_REG_R1),
                "r7": u.reg_read(arm_const.UC_ARM_REG_R7),
                "arg7": arg7,
            })
            if len(events) >= 2:
                u.emu_stop()
            else:
                u.reg_write(arm_const.UC_ARM_REG_R0, 0)
                u.reg_write(arm_const.UC_ARM_REG_PC, lr)

    uc.hook_add(unicorn.UC_HOOK_CODE, on_code)
    uc.emu_start((base + 0x1483A) | 1, base + 0x148B0, count=2000)
    return events


class CandidatePinTest(unittest.TestCase):
    def test_candidate_profile_pins_cover_overrides_and_restored_audio(self):
        import json
        from unittest.mock import patch
        import zipfile
        from tests.core.carplay_guest_fixture import native_output_pins, pinned_native_bytes

        with tempfile.TemporaryDirectory() as tmp:
            chain = Path(tmp)
            package = chain / "package"
            profiles = package / "assembled-profile"
            profiles.mkdir(parents=True)
            images = {"libCarPlayCore.so": b"candidate core", "libCarPlayAudio.so": b"candidate audio"}
            patches = [{"key": name, "output_sha256": hashlib.sha256(data).hexdigest()}
                       for name, data in images.items()]
            patches.append({"key": "featurexml.cfg"})
            profile = {"id": "hyundai/neev/kor/260902", "patches": patches}
            data = json.dumps(profile).encode()
            (profiles / "profile.json").write_bytes(data)
            archive = chain / "candidate.zip"
            with zipfile.ZipFile(archive, "w") as outer:
                outer.writestr("BUILD_RECEIPT.json", json.dumps({
                    "profile": profile["id"], "profile_sha256": hashlib.sha256(data).hexdigest(),
                    "package_variant": "fast",
                }))
            native = package / "installed-native-fast"
            native.mkdir()
            for name, data in images.items():
                (native / ("neev-" + name)).write_bytes(data)
            stage = {"install_zips": {"fast": {"sha256": hashlib.sha256(archive.read_bytes()).hexdigest()}}}
            (chain / "chain-receipt.json").write_text(json.dumps({"stages": {"package": stage}}))
            direct = chain / "override.so"
            direct.write_bytes(images["libCarPlayCore.so"])
            with patch.dict(os.environ, {"DANPUNG_HISTORY_CHAIN_OUT": str(chain),
                                         "DANPUNG_CP_TEST_ARCHIVE": str(archive),
                                         "DANPUNG_CONTROL_CORE": str(direct)}):
                self.assertEqual(_find_candidate_core(), native / "neev-libCarPlayCore.so")
                direct.write_bytes(b"stock core")
                with self.assertRaisesRegex(ValueError, "libCarPlayCore"):
                    _find_candidate_core()
            pins = native_output_pins(chain, archive)
            name = "libCarPlayAudio.so"
            audio = native / ("neev-" + name)
            self.assertEqual(pinned_native_bytes(audio, name, pins), images[name])
            audio.write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, name):
                pinned_native_bytes(audio, name, pins)


class ScreenDeadlineMatrix(unittest.TestCase):
    def test_f01_grace_caps_and_cancel(self):
        cc = _compiler()
        self.assertTrue(cc, "C compiler required for frame deadline comparisons")
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / ("matrix.exe" if os.name == "nt" else "matrix")
            for ms in (600, 1200, 1500, 10000):
                with self.subTest(cap_ms=ms):
                    compile_host(Path(__file__).with_name("screen_deadline_matrix.c"), binary,
                                 flags=[f"-DCPC_SCREEN_GRACE_MS={ms}u"], screen=True)
                    log = subprocess.check_output([binary], text=True, timeout=15)
                    self.assertEqual(len(log.splitlines()), 28)

    def test_f01_screen_timeout_fair_comparison_vs_upstream38(self):
        if archive := os.getenv("DANPUNG_CP_TEST_ARCHIVE"):
            from tests.core.carplay_guest_fixture import run_guest
            run_guest(archive,"screen-replay")
        cc = _compiler()
        self.assertTrue(cc, "C compiler required for fair #38 vs shipped frame reader comparison")
        matrix = {}
        with tempfile.TemporaryDirectory() as tmp:
            bin600 = Path(tmp) / ("matrix600.exe" if os.name == "nt" else "matrix600")
            bin1500 = Path(tmp) / ("matrix1500.exe" if os.name == "nt" else "matrix1500")
            for cap_ms, binary in ((600, bin600), (1500, bin1500)):
                compile_host(Path(__file__).with_name("screen_deadline_matrix.c"), binary,
                             flags=[f"-DCPC_SCREEN_GRACE_MS={cap_ms}u"], screen=True)
            for model, binary in (
                ("stock_200ms", bin600),
                ("upstream_38_10s", bin600),
                ("danpung_r1_600ms", bin600),
                ("hybrid_1500ms", bin1500),
            ):
                out = subprocess.check_output([binary, "compare", model], text=True, timeout=15)
                rows = _parse_kv_rows(out)
                self.assertEqual(set(rows), {
                    "clean_idle", "stall_450ms", "stall_800ms", "stall_3000ms",
                    "trickle_10x1500ms", "dead_midframe_to_recovered", "cancel_during_stall",
                })
                matrix[model] = rows

        # 1. Clean idle frame: 0 teardowns across all 4 models.
        for model in matrix:
            row = matrix[model]["clean_idle"]
            self.assertEqual((row["frame_ok"], row["teardowns"]), (1, 0), model)

        # 2. 450 ms stall: stock tears down at 200 ms; #38, Danpung 600ms, hybrid 1500ms survive with 0 teardowns.
        self.assertEqual(matrix["stock_200ms"]["stall_450ms"]["teardowns"], 1)
        self.assertEqual(matrix["stock_200ms"]["stall_450ms"]["recover_ms"], -1)
        for model in ("upstream_38_10s", "danpung_r1_600ms", "hybrid_1500ms"):
            row = matrix[model]["stall_450ms"]
            self.assertEqual((row["frame_ok"], row["teardowns"], row["elapsed_ms"]), (1, 0, 450), model)

        # 3. 800 ms & 3000 ms stalls: Danpung bounds detection to 800 ms (1250 ms recovery with Owner).
        self.assertEqual(matrix["danpung_r1_600ms"]["stall_800ms"]["elapsed_ms"], 800)
        self.assertEqual(matrix["danpung_r1_600ms"]["stall_800ms"]["recover_ms"], 1250)
        self.assertEqual(matrix["hybrid_1500ms"]["stall_800ms"]["frame_ok"], 1)
        self.assertEqual(matrix["danpung_r1_600ms"]["stall_3000ms"]["elapsed_ms"], 800)
        self.assertEqual(matrix["danpung_r1_600ms"]["stall_3000ms"]["recover_ms"], 1250)
        self.assertEqual(matrix["hybrid_1500ms"]["stall_3000ms"]["elapsed_ms"], 1700)
        self.assertEqual(matrix["hybrid_1500ms"]["stall_3000ms"]["recover_ms"], 2150)
        self.assertEqual(matrix["upstream_38_10s"]["stall_3000ms"]["elapsed_ms"], 3000)

        # 4. Trickle 10x1500ms: #38 resets 10s per EAGAIN -> >=15,000 ms hang; Danpung bounds to 800 ms (hybrid 1700 ms).
        self.assertGreaterEqual(matrix["upstream_38_10s"]["trickle_10x1500ms"]["elapsed_ms"], 15000)
        self.assertEqual(matrix["upstream_38_10s"]["trickle_10x1500ms"]["elapsed_ms"], 25000)
        self.assertEqual(matrix["danpung_r1_600ms"]["trickle_10x1500ms"]["elapsed_ms"], 800)
        self.assertEqual(matrix["danpung_r1_600ms"]["trickle_10x1500ms"]["recover_ms"], 1250)
        self.assertEqual(matrix["hybrid_1500ms"]["trickle_10x1500ms"]["elapsed_ms"], 1700)
        self.assertEqual(matrix["hybrid_1500ms"]["trickle_10x1500ms"]["recover_ms"], 2150)

        # 5. Dead mid-frame socket: #38 freezes >= 10,000 ms (10,450 ms even with Owner); Danpung detects at 800 ms / recovers at 1,250 ms.
        self.assertGreaterEqual(matrix["upstream_38_10s"]["dead_midframe_to_recovered"]["elapsed_ms"], 10000)
        self.assertEqual(matrix["upstream_38_10s"]["dead_midframe_to_recovered"]["recover_owner_ms"], 10450)
        self.assertEqual(matrix["danpung_r1_600ms"]["dead_midframe_to_recovered"]["elapsed_ms"], 800)
        self.assertEqual(matrix["danpung_r1_600ms"]["dead_midframe_to_recovered"]["recover_ms"], 1250)
        self.assertEqual(matrix["hybrid_1500ms"]["dead_midframe_to_recovered"]["elapsed_ms"], 1700)

        # 6. Cancel during stall: BOTH #38 (cancelFD) and Danpung wake in <= 4 ms.
        for model in ("stock_200ms", "upstream_38_10s", "danpung_r1_600ms", "hybrid_1500ms"):
            row = matrix[model]["cancel_during_stall"]
            self.assertEqual(row["rc"], -6723, model)
            self.assertLessEqual(row["elapsed_ms"], 4, model)
            self.assertEqual(row["teardowns"], 0, model)

        # 7. ARM Unicorn verification of stock vs in-memory 5-byte #38 patch vs candidate Danpung libCarPlayCore.so.
        strict_gate = bool(
            os.getenv("DANPUNG_HISTORY_CHAIN_OUT") or os.getenv("DANPUNG_CONTROL_CORE")
        )
        stock_path = _find_stock_core()
        cand_path = _find_candidate_core()
        unicorn, _ = _import_unicorn()

        if strict_gate:
            if not (cand_path and stock_path and unicorn):
                self.skipTest("INCOMPLETE ARM Unicorn 대조에 순정/후보 libCarPlayCore.so와 Unicorn 필요")

        if stock_path and unicorn:
            stock_raw = stock_path.read_bytes()
            self.assertEqual(hashlib.sha256(stock_raw).hexdigest(), STOCK_CORE_SHA256)
            self.assertEqual(stock_raw[0x1483A:0x1483C], b"\x00\x27")
            self.assertEqual(stock_raw[0x14840:0x14844], b"\xcf\xf6\xff\x77")

            stock_ev = _emulate_screen_read_sites(stock_raw)
            self.assertEqual(len(stock_ev), 2)
            self.assertEqual(stock_ev[0]["caller_ret"], 0x1485A)
            self.assertEqual(stock_ev[1]["caller_ret"], 0x148A4)
            self.assertEqual((stock_ev[0]["r7"], stock_ev[0]["arg7"]), (0xFFFF0000, 0xFFFF0000))
            self.assertEqual((stock_ev[1]["r7"], stock_ev[1]["arg7"]), (0xFFFF0000, 0xFFFF0000))

            # Apply upstream #38's exact 5-byte patch in memory only (1B at 0x1483a + 4B at 0x14840).
            patched38 = bytearray(stock_raw)
            patched38[0x1483A] = 0x0A                      # movs r7, #10
            patched38[0x14840:0x14844] = b"\x00\xbf\x00\xbf"  # nop; nop
            up38_ev = _emulate_screen_read_sites(bytes(patched38))
            self.assertEqual(len(up38_ev), 2)
            self.assertEqual(up38_ev[0]["caller_ret"], 0x1485A)
            self.assertEqual(up38_ev[1]["caller_ret"], 0x148A4)
            self.assertEqual((up38_ev[0]["r7"], up38_ev[0]["arg7"]), (10, 10))
            self.assertEqual((up38_ev[1]["r7"], up38_ev[1]["arg7"]), (10, 10))

        if cand_path:
            cand_raw = cand_path.read_bytes()
            # Shipped Danpung libCarPlayCore.so MUST reject #38 (keep stock r7 = 0xffff0000)
            # and route both 0x14856 and 0x148a0 via Thumb-2 BL to cpc_stub_screen_header/body.
            self.assertEqual(cand_raw[0x1483A:0x1483C], b"\x00\x27", "upstream #38 must not be applied")
            self.assertEqual(cand_raw[0x14840:0x14844], b"\xcf\xf6\xff\x77", "upstream #38 must not be applied")
            hdr_target = _decode_thumb_bl(0x14856, cand_raw)
            body_target = _decode_thumb_bl(0x148A0, cand_raw)
            self.assertGreater(hdr_target, 0x1F000)
            self.assertGreater(body_target, 0x1F000)
            self.assertNotEqual(hdr_target, body_target)
            seg_path = _find_segment_elf()
            if seg_path:
                syms = _elf_symbols(seg_path.read_bytes())
                self.assertEqual(hdr_target, syms["cpc_stub_screen_header"] & ~1)
                self.assertEqual(body_target, syms["cpc_stub_screen_body"] & ~1)
            if unicorn:
                cand_ev = _emulate_screen_read_sites(cand_raw, stop_targets=(hdr_target, body_target))
                self.assertEqual(len(cand_ev), 2)
                self.assertEqual(cand_ev[0]["pc"], hdr_target)
                self.assertEqual(cand_ev[0]["caller_ret"], 0x1485A)
                self.assertEqual(cand_ev[0]["r7"], 0xFFFF0000)
                self.assertEqual(cand_ev[1]["pc"], body_target)
                self.assertEqual(cand_ev[1]["caller_ret"], 0x148A4)
                self.assertEqual(cand_ev[1]["r7"], 0xFFFF0000)
