#!/usr/bin/env python3
"""실제 설치 전 트램펄린(pre.sh -> DCore hook pre)과 관리 앱 등급 판정(DCore ctl ui-state)을 검증한다."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import queue
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT)]
import package_format as fmt
import package_usb
import vehicle_port
from tests.porting.native_package import build_external, native_package

REFUSAL = "펌웨어 버전을 확인해주세요"
EXPECTED_TOAST = [
    "broadcast",
    "-a",
    "com.hkmc.intent.action.TOAST",
    "-e",
    "com.hkmc.intent.extra.TOAST_MESSAGE",
    REFUSAL,
    "--ez",
    "com.hkmc.intent.extra.TOAST_POPUPSHOWING",
    "true",
]
EXPECTED_PRE_LINES = [
    "#!/system/bin/sh",
    "chmod 0755 ./bin/DCore 2>/dev/null",
    'exec ./bin/DCore hook pre "$@"',
]
CLUSTER_SYMBOLS = (
    b"updateTBTInfo\0updateTBTSubInfo\0updateTBTSubInfo2C\0updateTBTTrapInfo\0"
    b"updateTPTurnList\0updateTPTurnListNew\0updateTPCrossroadName\0"
    b"updateTPFlexibleDestinationName\0updateLaneInfo\0updateOperationStatus\0"
    b"responseNaviAliveStatus"
)


def _to_wsl_path(path: Path) -> str:
    text = str(path.resolve())
    match = re.fullmatch(r"([A-Za-z]):[\\/](.*)", text)
    if match:
        return f"/mnt/{match.group(1).lower()}/" + match.group(2).replace("\\", "/")
    return subprocess.check_output(["wsl.exe", "-e", "wslpath", "-u", text], text=True).strip()


def _build_selection_matrix() -> tuple[list[dict], int, dict]:
    nx4 = json.loads((ROOT / "profiles/hyundai/nx4/kor/260902/profile.json").read_bytes())
    prod, shared = nx4["stock_product"], nx4["selectors"][2]
    tdir = "/system/onebin/nx4_kr"

    # (product, targetdir, onebindir, expected_model, expected_tier, scoped_allowed)
    raw_cases: list[tuple[str, str, str, str, str, bool]] = [
        (prod, tdir, "", "nx4_kr", "verified", True),
        (prod.replace("V039.001.260902", "V036.001.251027"), tdir, "", "nx4_kr", "unsupported", False),
        (prod.replace("260902", "250601"), tdir, "", "nx4_kr", "unsupported", False),
        ("NEEV.KOR.S5W_M.V039.001.250601", "neev_kr", "", "neev_kr", "unsupported", False),
        ("NEEV.KOR.S5W_M.V039.001.261201", "neev_kr", "", "neev_kr", "compat", False),
        ("NEEV.KOR.0000.V040.001.261103", "neev_kr", "", "neev_kr", "verified", False),
        ("NEEV.KOR.0000.V040.001.261103", "nx4_kr", "", "nx4_kr", "unsupported", False),
        ("NEEV.KOR.S5W_M.V040.001.270101", "neev_kr", "", "neev_kr", "compat", False),
        ("NEEV.KOR.S5W_M.V040.001.270101", "nx4_kr", "", "nx4_kr", "unsupported", False),
        ("NX4.KOR.0000.V040.001.270101", tdir, "", "nx4_kr", "compat", False),
        ("CVEV.KOR.S5W_M.V040.002.270101", "", "/system/onebin/cvev_kr", "cvev_kr", "compat", False),
        ("CVEV.KOR.0000.V040.001.261103", "cn7_kr", "", "cn7_kr", "unsupported", False),
        ("CVEV.KOR.S5W_M.V040.001.261103", "", "cv_kr", "cv_kr", "unsupported", False),
        ("ECOKMC.KOR.0000.V040.001.261103", "other_kr", "", "other_kr", "compat", False),
        ("OTHER.KOR.0000.V040.001.261103", "cvev_kr", "", "cvev_kr", "unsupported", False),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "ax1_kr", "", "ax1_kr", "unsupported", False),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "nx4_kr", "", "nx4_kr", "unsupported", False),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "cn7_kr", "", "cn7_kr", "unsupported", False),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "", "", "none", "unsupported", False),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "neev_kr", "", "neev_kr", "unsupported", False),
        (prod, "", "nx4_kr", "nx4_kr", "verified", True),
        # Empty onebin (0 candidate dirs) -> genuine "none": dedicated NX4 verified & admitted in Universal, rejected in single-model scoped
        (prod, "", "", "none", "verified", False),
        # Dedicated NX4 with wrong/unlisted model -> unsupported
        (prod, "/system/onebin/nx4hev_kr", "", "nx4hev_kr", "unsupported", False),
        (shared, tdir + "/", "", "nx4_kr", "verified", True),
        (shared, "", "", "none", "unsupported", False),
        (shared, "", "nx4_kr", "nx4_kr", "verified", True),
        (shared, "nx4_kr", "", "nx4_kr", "verified", True),
        (shared, "/system/onebin/nx4_kr", "nx4_kr", "nx4_kr", "verified", True),
        (shared, "ax1_kr", "", "ax1_kr", "verified", False),
        (shared, "", "/system/onebin/nx4_kr/", "nx4_kr", "verified", True),
        (shared.replace("V039.001.260902", "V036.001.251027"), tdir, "", "nx4_kr", "unsupported", False),
        # Unreadable targetdir & conflicting targetdir vs onebindir -> ALWAYS unsupported
        (shared, "/bad/nx4_kr", "nx4_kr", "unreadable", "unsupported", False),
        (shared, "/system/onebin/other_kr", "nx4_kr", "ambiguous", "unsupported", False),
        # Shared platform with valid unlisted domestic model -> ctl::platform tier is compat, hook pre refuses unknown shared-head model
        (shared, "/system/onebin/nx4hev_kr", "", "nx4hev_kr", "compat", False),
        (shared, "/system/onebin/cn7_kr", "", "cn7_kr", "compat", False),
        (shared, "/system/onebin/neev_kr", "", "neev_kr", "unsupported", False),
        ("ECOHMC.KOR.S5W_M.V039.001.260902", "", "", "none", "unsupported", False),
        ("ECOHMC.KOR.S5W_M.V039.001.260902", "", "ceev_kr", "ceev_kr", "unsupported", False),
        ("ECOHMC.KOR.S5W_M.V039.001.260902", "", "dn8_hev_kr", "dn8_hev_kr", "compat", False),
        # Strict domestic model token format [a-z0-9][a-z0-9_]*_kr rejects bare _kr, leading _, hyphen, uppercase
        (shared, "/system/onebin/_kr", "", "_kr", "unsupported", False),
        (shared, "/system/onebin/_bad_kr", "", "_bad_kr", "unsupported", False),
        (shared, "/system/onebin/ax1-US_kr", "", "ax1-US_kr", "unsupported", False),
        ("ECOHMCSE.KOR.S5W_M.V039.001.260902", "", "_kr", "_kr", "unsupported", False),
        (shared.replace(".KOR.", ".EUR."), tdir, "", "nx4_kr", "unsupported", False),
    ]
    for head in ("CVEV", "ECOKMC"):
        for revision in ("0000", "S5W_M"):
            product = f"{head}.KOR.{revision}.V040.001.261103"
            raw_cases.extend([
                (product, "cvev_kr", "", "cvev_kr", "verified", False),
                (product, "", "/system/onebin/cvev_kr/", "cvev_kr", "verified", False),
                (product, "", "", "none", "unsupported", False),
                (product, "ceev_kr", "", "ceev_kr", "unsupported", False),
                (product, "cvev_kr", "nx4_kr", "ambiguous", "unsupported", False),
                (f"{head}.KOR.{revision}.V039.001.260902", "cvev_kr", "", "cvev_kr", "compat", False),
            ])
    for product in ("CEEV", "ECOHMCSE"):
        for revision in ("0000", "S5W_M"):
            version = f"{product}.KOR.{revision}.V039.001.260902"
            for model in ("ceev_kr", "neev_kr", "nx4_kr", "none"):
                b_tier = "verified" if model == "ceev_kr" or (product == "CEEV" and model == "none") else "unsupported"
                raw_cases.append((version, "", model if model != "none" else "", model, b_tier, False))
            if product == "ECOHMCSE":
                raw_cases.append((version, "", "sv_kr", "sv_kr", "compat", False))
            version = f"{product}.KOR.{revision}.V040.001.261103"
            raw_cases.extend([
                (version, "ceev_kr", "", "ceev_kr", "verified", False),
                (version, "", "/system/onebin/ceev_kr/", "ceev_kr", "verified", False),
                (version, "", "", "none", "unsupported", False),
                (version, "ceev_kr", "cvev_kr", "ambiguous", "unsupported", False),
                (version, "cvev_kr", "", "cvev_kr", "unsupported", False),
                (version.replace(".261103", ".261104"), "ceev_kr", "", "ceev_kr", "compat", False),
            ])

    selectors: set[str] = set()
    for name in ("neev", "ax1", "nx4", "ceev"):
        profile = json.loads((ROOT / f"profiles/hyundai/{name}/kor/260902/profile.json").read_bytes())
        model = profile["model"]
        for selector in profile["selectors"]:
            selectors.add(selector)
            raw_cases.append((selector, model, "", model, "verified", model == nx4["model"]))

    for product, unlisted_model in (
        ("CV.KOR.S5W_M.V039.001.260902", "cv_kr"),
        ("GN7.KOR.0000.V039.001.260902", "gn7_kr"),
        ("CV.KOR.S5W_M.V040.001.270101", "cv_kr"),
        ("GN7.KOR.0000.V040.001.290101", "gn7_kr"),
    ):
        raw_cases.append((product, "", "", "none", "unsupported", False))
        raw_cases.append((product, "", unlisted_model, unlisted_model, "compat", False))
        raw_cases.append((product, "", "_kr", "_kr", "unsupported", False))

    for generation in ("041", "049", "050", "100", "999"):
        for head, active in (("CVEV", "cvev_kr"), ("GN7", "gn7_kr"), ("NEEV", "neev_kr")):
            future = f"{head}.KOR.0000.V{generation}.001.290101"
            raw_cases.append((future, active, "", active, "unsupported", False))

    invalid = [
        "",
        " ",
        "NEEV..0000.V039.001",
        "NE EV.KOR.0000.V039.001",
        "NEEV.KOR..V039.001",
        ".KOR.0000.V039.001",
        "NEEV.KOR.0000.V039.",
        "NEEV.OTHER.KOR.0000.V039.001",
        "NEEV.KOR.0000.OLD.V039.001",
        "NEEV.KOR.0000.V039",
        "OTHER.KOR.0000.V039.x",
        "OTHER.KOR.0000.V039.001",
        "OTHER.KOR.0000.V039.001.260902.1",
        "other.KOR.0000.V039.001.260902",
    ]
    invalid += [prod.replace("V039", v) for v in ("V036", "V038", "V000", "V0390", "V04x")]
    invalid += [prod.replace(".KOR.", f".{r}.") for r in ("EUR", "USA", "CAN")]
    raw_cases.extend((v, "", "", "none", "unsupported", False) for v in invalid)
    for bad_prod in (
        "OTHER.KOR.0000.V039.x",
        "OTHER.KOR.0000.V039.001",
        "OTHER.KOR.0000.V039.001.260902.1",
        "other.KOR.0000.V039.001.260902",
    ):
        raw_cases.append((bad_prod, "", "other_kr", "other_kr", "unsupported", False))

    # Only the Native package may try another generation, and only with an identified matching vehicle.
    native_only = {
        (prod.replace("V039.001.260902", "V036.001.251027"), "nx4_kr"),
        (prod.replace("260902", "250601"), "nx4_kr"),
        ("NEEV.KOR.S5W_M.V039.001.250601", "neev_kr"),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "ax1_kr"),
        ("HYUNDAI.KOR.S5W_M.V041.001.270601", "nx4_kr"),
        (shared.replace("V039.001.260902", "V036.001.251027"), "nx4_kr"),
        *((f"{head}.KOR.0000.V{generation}.001.290101", model) for generation in ("041", "049", "050", "100", "999")
          for head, model in (("CVEV", "cvev_kr"), ("GN7", "gn7_kr"), ("NEEV", "neev_kr"))),
    }
    official_models = {"neev_kr", "ax1_kr", "nx4_kr", "ceev_kr", "cvev_kr"}
    shared_heads = {"HYUNDAI", "ECOHMC", "ECOHMCSE"}
    cases = []
    for product, targetdir, onebindir, expected_model, expected_tier, scoped_allowed in raw_cases:
        head = product.split(".", 1)[0] if product else ""
        universal_allowed = expected_tier in ("verified", "compat") and not (
            head in shared_heads and expected_model not in official_models
        )
        cases.append(
            {
                "product": product,
                "targetdir": targetdir,
                "onebindir": onebindir,
                "expected_model": expected_model,
                "expected_tier": expected_tier,
                "universal_allowed": universal_allowed,
                "native_allowed": universal_allowed or (product, expected_model) in native_only,
                "scoped_allowed": scoped_allowed,
            }
        )
    return cases, len(selectors), nx4


def _find_linux_rust_toolchain() -> tuple[Path, Path]:
    home = Path.home()
    candidates = [
        home / ".cache/danpung/rust-1.98.1/bin",
        *sorted((home / ".cache/danpung").glob("rust-*/bin"), reverse=True),
        home / ".cargo/bin",
    ]
    for bindir in candidates:
        cargo = bindir / "cargo"
        rustc = bindir / "rustc"
        if cargo.is_file() and rustc.is_file():
            return cargo, rustc
    cargo_which = shutil.which("cargo")
    rustc_which = shutil.which("rustc")
    if cargo_which and rustc_which:
        return Path(cargo_which), Path(rustc_which)
    raise RuntimeError("Linux/WSL 고정 Rust 툴체인을 찾을 수 없습니다.")


def _prepare_linux_cc(work: Path, env: dict[str, str]) -> Path:
    found = shutil.which("cc", path=env.get("PATH"))
    if found:
        return Path(found)
    for zig in sorted((Path.home() / ".cache/danpung/zig").glob("*/zig"), reverse=True):
        if zig.is_file():
            wrapper = work / "cc"
            arch = os.uname().machine
            wrapper.write_text(
                f'#!/bin/sh\nexec "{zig}" cc -target "{arch}-linux-gnu.2.31" "$@"\n',
                encoding="ascii",
                newline="\n",
            )
            wrapper.chmod(0o755)
            env["ZIG_LOCAL_CACHE_DIR"] = str(work / "zig-local")
            env["ZIG_GLOBAL_CACHE_DIR"] = str(work / "zig-global")
            env["PATH"] = f"{work}:{env.get('PATH', '')}"
            return wrapper
    raise RuntimeError("Linux/WSL C 컴파일러(cc/zig)를 찾을 수 없습니다.")


def _init_sandbox(
    sandbox: Path,
    dcore_bin: Path,
    pre_sh_bytes: bytes,
    native_members: dict[str, bytes],
    onebin_dirs: tuple[str, ...] = (),
    onebin_mode: int = 0o755,
) -> dict[str, Path]:
    root = sandbox / "root"
    stage = sandbox / "stage"
    native = sandbox / "native"
    props = sandbox / "props"
    for rel in (
        "proc/sys/kernel/random",
        "system/xbin",
        "system/bin",
        "system/lib",
        "system/framework",
        "system/onebin/car_region",
        "data/nemesis/apps/danpung/bin",
        "data/nemesis/danpung-control",
        "data/property",
    ):
        (root / rel).mkdir(parents=True, exist_ok=True)
    for name in onebin_dirs:
        mdir = root / "system/onebin" / name
        mdir.mkdir(parents=True, exist_ok=True)
        (mdir / "featurexml.cfg").write_bytes(b"")
    (stage / "bin").mkdir(parents=True, exist_ok=True)
    (stage / "scripts").mkdir(parents=True, exist_ok=True)
    props.mkdir(parents=True, exist_ok=True)

    (root / "proc/sys/kernel/random/boot_id").write_text(
        "01234567-89ab-cdef-0123-456789abcdef\n", encoding="ascii", newline="\n"
    )
    (root / "proc/uptime").write_text("120.50 240.00\n", encoding="ascii", newline="\n")

    nemesis = root / "system/xbin/nemesis"
    nemesis.write_text(
        '#!/bin/sh\ncase "$*" in version) echo 1.17.4;; "livepatch status") echo "wrapper=1 safe=0";; *) exit 1;; esac\n',
        encoding="utf-8",
        newline="\n",
    )
    nemesis.chmod(0o755)

    am = root / "system/bin/am"
    am.write_text(
        '#!/bin/sh\nfor arg in "$@"; do printf "%s\\n" "$arg"; done > "$DANPUNG_TOAST_TRACE"\n',
        encoding="utf-8",
        newline="\n",
    )
    am.chmod(0o755)

    (root / "system/framework/automotive.odex").write_bytes(CLUSTER_SYMBOLS)
    for lib_name in ("libCarPlayUtils.so", "libopus.so"):
        (root / "system/lib" / lib_name).write_bytes(b"")

    # The assembled Native package needs its own descriptor, DEX porter and rules. Only the ARM tools are replaced.
    for name, data in native_members.items():
        (native / name).parent.mkdir(parents=True, exist_ok=True)
        if name != "bin/DCore":
            (native / name).write_bytes(data)
    (stage / "scripts/pre.sh").write_bytes(pre_sh_bytes)

    for dst in (stage / "bin/DCore", native / "bin/DCore", root / "data/nemesis/apps/danpung/bin/DCore"):
        if not dst.exists():
            os.symlink(dcore_bin, dst)
    for package in (stage, native):
        lp_tool = package / "bin/lp-danpung"
        lp_tool.write_text(
            '#!/bin/sh\n[ "$1" = audit-audio ] && [ -f "$3" ]\n',
            encoding="utf-8",
            newline="\n",
        )
        lp_tool.chmod(0o755)
        (package / "scripts/pre.sh").chmod(0o755)

    if onebin_mode != 0o755:
        os.chmod(root / "system/onebin", onebin_mode)

    return {
        "root": root,
        "stage": stage,
        "native": native,
        "props": props,
        "toast": sandbox / "toast.txt",
        "receipt": root / "data/nemesis/danpung-native/install",
    }


def _set_prop(props: Path, key: str, value: str) -> None:
    target = props / key
    if value:
        target.write_text(value, encoding="utf-8", newline="\n")
    elif target.exists():
        target.unlink()


def _probe_case(
    paths: dict[str, Path],
    dcore_bin: Path,
    base_env: dict[str, str],
    product: str,
    targetdir: str,
    onebindir: str,
    descriptors: dict[str, str],
) -> dict:
    props = paths["props"]
    _set_prop(props, "sys.boot_completed", "1")
    _set_prop(props, "ro.build.product", product)
    _set_prop(props, "ro.mobis.targetdir", targetdir)
    _set_prop(props, "ro.mobis.onebindir", onebindir)

    env = dict(
        base_env,
        DANPUNG_ROOT=str(paths["root"]),
        DANPUNG_PROP_MOCK_DIR=str(props),
        DANPUNG_TOAST_TRACE=str(paths["toast"]),
    )
    env.pop("DANPUNG_ALLOWED_MODELS", None)

    ui_proc = subprocess.run(
        [str(dcore_bin), "ctl", "ui-state"],
        cwd=paths["stage"],
        env=env,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    kv = {}
    for line in ui_proc.stdout.splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            kv[k] = v

    hook_results = {}
    for variant in (*descriptors, "native"):
        if paths["toast"].exists():
            paths["toast"].unlink()
        if paths["receipt"].exists():
            paths["receipt"].unlink()
        package = paths["native" if variant == "native" else "stage"]
        if variant != "native":
            (package / "NEMESIS.data").write_text(descriptors[variant], encoding="utf-8", newline="\n")
        pre_proc = subprocess.run(
            ["/bin/sh", "./scripts/pre.sh"],
            cwd=package,
            env=env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            check=False,
        )
        toast_lines = (
            paths["toast"].read_text(encoding="utf-8").splitlines()
            if paths["toast"].exists()
            else []
        )
        receipt_text = (
            paths["receipt"].read_text(encoding="utf-8")
            if paths["receipt"].exists()
            else ""
        )
        hook_results[variant] = {
            "rc": pre_proc.returncode,
            "stdout": pre_proc.stdout,
            "stderr": pre_proc.stderr,
            "toast": toast_lines,
            "receipt": receipt_text,
        }

    return {
        "ui_rc": ui_proc.returncode,
        "ui_stdout": ui_proc.stdout,
        "ui_stderr": ui_proc.stderr,
        "ui_tier": kv.get("compat_tier"),
        "ui_model": kv.get("onebin_model"),
        **hook_results,
    }


def _execute_linux_batch() -> dict:
    cases, selector_count, nx4 = _build_selection_matrix()
    pre_sh_bytes = (ROOT / "packaging/runtime/scripts/pre.sh").read_bytes()
    # 이미 설치된 이전 형식의 패키지도 같은 DCore가 판정하므로 그 선택자를 그대로 적는다.
    descriptors = {
        name: f"[nemesis]\nid=danpung\nos={','.join(selectors)}\nmodels={models}\n"
        for name, selectors, models in (
            ("universal", (*fmt.V039_SELECTORS, "*.KOR.*.V039.*", "*.KOR.*.V040.*"),
             "neev_kr,ax1_kr,nx4_kr,ceev_kr,cvev_kr,*_kr"),
            ("scoped", nx4["selectors"], nx4["model"]),
        )
    }
    native_members = native_package("official-release").members

    cargo, rustc = _find_linux_rust_toolchain()
    tmp_root = Path(tempfile.mkdtemp(prefix="dp-vsel-dcore-", dir="/tmp"))
    unreadable_dirs: list[Path] = []
    try:
        env = os.environ.copy()
        env["PATH"] = f"{cargo.parent}:{env.get('PATH', '')}"
        cc = _prepare_linux_cc(tmp_root, env)
        cargo_env = dict(
            env,
            CARGO_TARGET_DIR=str(tmp_root / "target"),
            CARGO_PROFILE_DEV_DEBUG="0",
            CARGO_PROFILE_TEST_DEBUG="0",
            CARGO_INCREMENTAL="0",
            RUSTC=str(rustc),
        )
        manifest = str(ROOT / "src/d-native/Cargo.toml")

        build_proc = subprocess.run(
            [str(cargo), "build", "--offline", "--locked", "--manifest-path", manifest, "-p", "d-core", "--bins"],
            env=cargo_env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=240,
            check=False,
        )
        if build_proc.returncode != 0:
            raise RuntimeError(f"DCore build failed:\n{build_proc.stdout}\n{build_proc.stderr}")

        unit_proc = subprocess.run(
            [str(cargo), "test", "--offline", "--locked", "--manifest-path", manifest, "-p", "d-core", "--", "hooks::pre::tests::"],
            env=cargo_env,
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=240,
            check=False,
        )
        unit_output = unit_proc.stdout + unit_proc.stderr
        if unit_proc.returncode != 0:
            raise RuntimeError(f"hooks::pre::tests failed:\n{unit_output}")

        dcore_bin = tmp_root / "target/debug/DCore"
        run_env = dict(env)
        if os.geteuid() != 0:
            fake_root_so = tmp_root / "fake_root.so"
            subprocess.run(
                [str(cc), "-shared", "-fPIC", "-x", "c", "-", "-o", str(fake_root_so)],
                input="unsigned int geteuid(void) { return 0; }\n",
                text=True,
                encoding="ascii",
                env=env,
                check=True,
            )
            preload = run_env.get("LD_PRELOAD")
            run_env["LD_PRELOAD"] = f"{fake_root_so}:{preload}" if preload else str(fake_root_so)

        workers = min(16, max(4, os.cpu_count() or 4))
        sandbox_pool: queue.Queue[dict[str, Path]] = queue.Queue()
        for idx in range(workers):
            sandbox_pool.put(_init_sandbox(tmp_root / f"w{idx}", dcore_bin, pre_sh_bytes, native_members))

        def run_matrix_item(item: tuple[int, dict]) -> tuple[int, dict]:
            idx, row = item
            sb = sandbox_pool.get()
            try:
                res = _probe_case(
                    sb,
                    dcore_bin,
                    run_env,
                    row["product"],
                    row["targetdir"],
                    row["onebindir"],
                    descriptors,
                )
                return idx, res
            finally:
                sandbox_pool.put(sb)

        matrix_results: list[dict | None] = [None] * len(cases)
        with ThreadPoolExecutor(max_workers=workers) as pool:
            for idx, res in pool.map(run_matrix_item, enumerate(cases)):
                matrix_results[idx] = res

        # 2. Multi-dir ambiguous onebin (nx4_kr + nx4hev_kr)
        ambig_sb = _init_sandbox(
            tmp_root / "ambig",
            dcore_bin,
            pre_sh_bytes,
            native_members,
            onebin_dirs=("nx4_kr", "nx4hev_kr"),
        )
        ambiguous_products = [
            "NX4.KOR.S5W_M.V039.001.260902",
            "HYUNDAI.KOR.S5W_M.V039.001.260902",
            "NEEV.KOR.0000.V039.001.260902",
            "CV.KOR.S5W_M.V039.001.260902",
        ]
        ambiguous_results = {
            prod_id: _probe_case(ambig_sb, dcore_bin, run_env, prod_id, "", "", descriptors)
            for prod_id in ambiguous_products
        }

        # Conflicting vs agreeing targetdir and onebindir
        conflict_results = {
            "conflict_shared": _probe_case(
                ambig_sb,
                dcore_bin,
                run_env,
                "HYUNDAI.KOR.S5W_M.V039.001.260902",
                "/system/onebin/other_kr",
                "nx4_kr",
                descriptors,
            ),
            "conflict_dedicated": _probe_case(
                ambig_sb,
                dcore_bin,
                run_env,
                "NX4.KOR.S5W_M.V039.001.260902",
                "/system/onebin/nx4_kr",
                "ceev_kr",
                descriptors,
            ),
            "agree_shared": _probe_case(
                ambig_sb,
                dcore_bin,
                run_env,
                "HYUNDAI.KOR.S5W_M.V039.001.260902",
                "/system/onebin/nx4_kr",
                "nx4_kr",
                descriptors,
            ),
            "bad_targetdir_dedicated": _probe_case(
                ambig_sb,
                dcore_bin,
                run_env,
                "NX4.KOR.S5W_M.V039.001.260902",
                "/bad/nx4_kr",
                "nx4_kr",
                descriptors,
            ),
        }

        # 3. Unreadable chmod 000 onebin directory (real kernel non-root uid enforces EACCES)
        unreadable_tested = os.geteuid() != 0
        unreadable_results = {}
        if unreadable_tested:
            unread_sb = _init_sandbox(
                tmp_root / "unreadable",
                dcore_bin,
                pre_sh_bytes,
                native_members,
                onebin_dirs=(),
                onebin_mode=0o000,
            )
            unreadable_dirs.append(unread_sb["root"] / "system/onebin")
            for prod_id in (
                "NX4.KOR.S5W_M.V039.001.260902",
                "NEEV.KOR.0000.V039.001.260902",
                "HYUNDAI.KOR.S5W_M.V039.001.260902",
                "CV.KOR.S5W_M.V039.001.260902",
            ):
                unreadable_results[prod_id] = _probe_case(
                    unread_sb, dcore_bin, run_env, prod_id, "", "", descriptors
                )

        return {
            "selector_count": selector_count,
            "unit_output": unit_output,
            "matrix": matrix_results,
            "ambiguous": ambiguous_results,
            "conflicts": conflict_results,
            "unreadable_tested": unreadable_tested,
            "unreadable": unreadable_results,
        }
    finally:
        for locked_dir in unreadable_dirs:
            try:
                os.chmod(locked_dir, 0o755)
            except OSError:
                pass
        shutil.rmtree(tmp_root, ignore_errors=True)


def _load_or_run_dcore_batch() -> dict:
    if os.name != "nt":
        return _execute_linux_batch()
    script_wsl = _to_wsl_path(Path(__file__))
    proc = subprocess.run(
        [
            "wsl.exe",
            "-e",
            "env",
            "PYTHONDONTWRITEBYTECODE=1",
            "python3",
            "-I",
            "-B",
            script_wsl,
            "--wsl-batch",
        ],
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=300,
        check=False,
    )
    if proc.returncode != 0:
        raise AssertionError(f"WSL DCore batch execution failed (rc={proc.returncode}):\n{proc.stdout}\n{proc.stderr}")
    return json.loads(proc.stdout)


class VehicleSelectionTest(unittest.TestCase):
    batch: dict | None = None

    @staticmethod
    def _cargo_output():
        # A checkout may already have a developer's Cargo cache. The test build
        # must leave it untouched and must not create one in a fresh checkout.
        target = ROOT / "src/d-native/target"
        if not target.exists():
            return None
        paths = [target, *target.rglob("*")]
        return {p.relative_to(target): (s.st_ino, s.st_size, s.st_mode, s.st_mtime_ns)
                for p in paths for s in (p.lstat(),)}

    def _batch(self) -> dict:
        cls = type(self)
        if cls.batch is None:
            before = self._cargo_output()
            try:
                cls.batch = _load_or_run_dcore_batch()
            finally:
                self.assertEqual(self._cargo_output(), before, "DCore batch changed src/d-native/target")
        return cls.batch

    def _assert_hook_outcome(self, actual: dict, allowed: bool, context: str) -> None:
        if allowed:
            self.assertEqual(actual["rc"], 0, f"{context}: unexpected refusal stderr={actual['stderr']!r}")
            self.assertEqual(actual["toast"], [], f"{context}: unexpected toast on success")
            self.assertEqual(actual["receipt"], "v1 0 0\n", f"{context}: audio install receipt missing")
        else:
            self.assertEqual(actual["rc"], 1, f"{context}: expected refusal stdout={actual['stdout']!r}")
            self.assertIn(REFUSAL, actual["stderr"], f"{context}: missing refusal message in stderr")
            self.assertEqual(actual["toast"], EXPECTED_TOAST, f"{context}: toast broadcast mismatch")
            self.assertEqual(actual["receipt"], "", f"{context}: refused vehicle must not write install receipt")

    def _assert_ui_outcome(self, actual: dict, expected_tier: str, expected_model: str, context: str) -> None:
        if expected_tier == "unsupported":
            self.assertEqual(actual["ui_rc"], 1, f"{context}: unsupported tier must exit 1")
            self.assertIn("거부: 한국형(*.KOR.*) Gen5W 차량 전용입니다.", actual["ui_stdout"], context)
        else:
            self.assertEqual(actual["ui_rc"], 0, f"{context}: ui-state failed: {actual['ui_stdout']} {actual['ui_stderr']}")
            self.assertEqual(actual["ui_tier"], expected_tier, f"{context}: tier mismatch")
            self.assertEqual(actual["ui_model"], expected_model, f"{context}: model mismatch")

    def test_pre_hook_trampoline_guard_contract(self) -> None:
        self.assertFalse((ROOT / "packaging/runtime/dp-manager/common.sh").exists())
        self.assertFalse(hasattr(package_usb, "_stamp_foreign_scripts"))

        pre_sh = ROOT / "packaging/runtime/scripts/pre.sh"
        raw = pre_sh.read_bytes()
        self.assertFalse(raw.startswith(b"\xef\xbb\xbf"))
        self.assertNotIn(b"\r", raw)
        self.assertTrue(raw.endswith(b"\n"))
        self.assertEqual(raw.decode("utf-8").splitlines(), EXPECTED_PRE_LINES)

        pkg_src = (ROOT / "tools/package_usb.py").read_text(encoding="utf-8")
        self.assertIn("if members['scripts/pre.sh'].splitlines() != [", pkg_src)
        for line in EXPECTED_PRE_LINES:
            self.assertIn(line, pkg_src)
        self.assertIn("raise ValueError('설치 전 훅은 패키지의 DCore hook pre로 위임해야 합니다.')", pkg_src)

        # Runtime execution of package_usb.build() with tampered scripts/pre.sh must raise the guard ValueError
        real_read_bytes = Path.read_bytes
        pre_resolved = pre_sh.resolve()
        fake_libs = {
            fmt.d_lib_member(fmt.LABEL, name, b"\x7fELF" + name.encode("ascii")): b"\x7fELF" + name.encode("ascii")
            for name in fmt.ACTIVE_D_LIBS
        }
        lp = package_usb.template_engine()
        _, fake_native_table = lp.stamp_role(
            lp.TEMPLATE_PATH.read_bytes(), lp.ROLE_NATIVE, fmt.LABEL, fmt.PACKAGE_VERSION, []
        )

        def tampered_read_bytes(path_obj: Path) -> bytes:
            if path_obj.resolve() == pre_resolved:
                return b"#!/system/bin/sh\nexit 0\n"
            return real_read_bytes(path_obj)

        with tempfile.TemporaryDirectory(prefix="dp-pre-guard-") as td:
            work = Path(td)
            sample_profile = json.loads(vehicle_port.REFERENCE.read_bytes())
            sample_profile["id"] = "hyundai/sample/kor/260902"
            profile_file = work / "profile.json"
            profile_file.write_text(json.dumps(sample_profile), encoding="utf-8", newline="\n")
            stock_dir = work / "system"
            stock_dir.mkdir()
            porter_hashes = {app: "0" * 64 for app in fmt.PORTER_APPS}

            with (
                mock.patch.object(Path, "read_bytes", tampered_read_bytes),
                mock.patch.object(package_usb, "check_stock", return_value=None),
                mock.patch.object(package_usb, "checked_rows", return_value=({}, porter_hashes)),
                mock.patch.object(package_usb, "native_bundle_for", return_value=({}, b"", {})),
                mock.patch.object(
                    package_usb.asm_package_rows,
                    "portable_tool",
                    return_value=(b"\x7fELFporter", fake_native_table),
                ),
                mock.patch.object(package_usb, "d_native_runtime", return_value=(b"\x7fELFdcore", fake_libs)),
                mock.patch.object(package_usb, "audit_binaries", return_value=None),
            ):
                with self.assertRaisesRegex(ValueError, "설치 전 훅은 패키지의 DCore hook pre로 위임해야 합니다"):
                    build_external(profile_file, stock_dir)

    def test_shared_images_and_profile_scoped_packages(self) -> None:
        cases, selector_count, _ = _build_selection_matrix()
        self.assertEqual(selector_count, 14)

        data = self._batch()
        self.assertEqual(data["selector_count"], 14)
        for rust_test in (
            "hooks::pre::tests::descriptor_and_version",
            "hooks::pre::tests::firmware_must_match_both_the_profile_and_active_model",
            "hooks::pre::tests::staged_descriptor_is_mandatory_and_audio_qualification_is_recorded",
        ):
            self.assertRegex(data["unit_output"], rf"test {re.escape(rust_test)} \.\.\. ok")

        self.assertEqual(len(data["matrix"]), len(cases))
        for expected, actual in zip(cases, data["matrix"]):
            label = f"product={expected['product']!r} T={expected['targetdir']!r} O={expected['onebindir']!r}"
            with self.subTest(
                product=expected["product"],
                targetdir=expected["targetdir"],
                onebindir=expected["onebindir"],
            ):
                self._assert_ui_outcome(actual, expected["expected_tier"], expected["expected_model"], label)
                self._assert_hook_outcome(actual["universal"], expected["universal_allowed"], label + " [universal]")
                self._assert_hook_outcome(actual["scoped"], expected["scoped_allowed"], label + " [scoped=nx4_kr]")
                self._assert_hook_outcome(actual["native"], expected["native_allowed"], label + " [native]")

    def test_ambiguous_multi_dir_and_unreadable_onebin(self) -> None:
        data = self._batch()

        for product, actual in data["ambiguous"].items():
            with self.subTest(kind="ambiguous_multi_dir", product=product):
                self._assert_ui_outcome(actual, "unsupported", "ambiguous", f"ambiguous {product}")
                self._assert_hook_outcome(actual["universal"], False, f"ambiguous {product} [universal]")
                self._assert_hook_outcome(actual["scoped"], False, f"ambiguous {product} [scoped]")
                self._assert_hook_outcome(actual["native"], False, f"ambiguous {product} [native]")

        conflicts = data["conflicts"]
        for key, expected_model in (
            ("conflict_shared", "ambiguous"),
            ("conflict_dedicated", "ambiguous"),
            ("bad_targetdir_dedicated", "unreadable"),
        ):
            with self.subTest(kind=key):
                self._assert_ui_outcome(conflicts[key], "unsupported", expected_model, key)
                self._assert_hook_outcome(conflicts[key]["universal"], False, key + " [universal]")
                self._assert_hook_outcome(conflicts[key]["scoped"], False, key + " [scoped]")
                self._assert_hook_outcome(conflicts[key]["native"], False, key + " [native]")

        agree = conflicts["agree_shared"]
        self._assert_ui_outcome(agree, "verified", "nx4_kr", "agree_shared")
        self._assert_hook_outcome(agree["universal"], True, "agree_shared [universal]")
        self._assert_hook_outcome(agree["scoped"], True, "agree_shared [scoped]")
        self._assert_hook_outcome(agree["native"], True, "agree_shared [native]")

        self.assertTrue(data["unreadable_tested"], "chmod 000 unreadable onebin test must run as non-root")
        for product, actual in data["unreadable"].items():
            with self.subTest(kind="unreadable_onebin", product=product):
                self._assert_ui_outcome(actual, "unsupported", "unreadable", f"unreadable {product}")
                self._assert_hook_outcome(actual["universal"], False, f"unreadable {product} [universal]")
                self._assert_hook_outcome(actual["scoped"], False, f"unreadable {product} [scoped]")
                self._assert_hook_outcome(actual["native"], False, f"unreadable {product} [native]")


if __name__ == "__main__":
    if "--wsl-batch" in sys.argv[1:]:
        sys.stdout.write(json.dumps(_execute_linux_batch(), ensure_ascii=False))
        sys.stdout.flush()
    else:
        unittest.main()
