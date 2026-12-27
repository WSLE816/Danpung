"""NEMESIS 1.17.2 engine=dex rule packs for both firmware generations and their replay on every stock system.

Compiles the vendored AGPL-3.0 `toolchain/chain/porter/` sources with ToolEnv's JDK 17 +
smali/baksmali/dexlib2 2.5.2, builds the V039 and V040 `{fp,delta,ref}/*` packs in memory (28 files
for 7 apps each), audits `fp/*.zip` for zero OEM opcode leaks, and replays `porter serve` on the nine
registered stock systems. The Native package carries the ARM rules built from these packs, not the packs.

GPL-3.0-or-later (invokes vendored AGPL-3.0 NEMESIS 1.17.2 porter).
"""
from __future__ import annotations

from concurrent.futures import ProcessPoolExecutor, ThreadPoolExecutor
import ctypes
import hashlib
import json
import multiprocessing
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib

CHAIN_DIR = Path(__file__).resolve().parent
if str(CHAIN_DIR) not in sys.path:
    sys.path.insert(0, str(CHAIN_DIR))

from common import (  # noqa: E402
    PROFILE_ID,
    ROOT,
    TOOLS_DIR,
    ToolEnv,
    baksmali_d,
    dex_classes,
    ensure_case_sensitive_dir,
    java_base_opts,
    read_json,
    require,
    run_cmd,
    sha256_bytes,
    sha256_file,
    write_json,
)
import dalvik_verify as dv  # noqa: E402

if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))
import package_format as fmt  # noqa: E402
import vehicle_port as vp  # noqa: E402

PORTER_ROOT = CHAIN_DIR / "porter"
PORTER_SRC_DIR = PORTER_ROOT / "src" / "porter"
PORTER_APPS = fmt.PORTER_APPS
_DESC_RE = re.compile(r"L[A-Za-z0-9_/$\-]+;")


def compact_injected_smali(delta: bytes) -> bytes:
    """Reduce the text parsed on the unit, without changing the stock edit language.

    Fp.read consumes an N header followed by exactly n LF-delimited lines. Smali.Cls
    uses indentation to recognize a field's annotation. Preserve all directives,
    annotations and literal contents. Only drop empty rows in a new class and strip
    the four initial spaces from method instructions and labels.
    """
    if not delta.endswith(b"\n") or b"\r" in delta:
        raise ValueError("porter delta must be LF terminated")
    rows = delta[:-1].split(b"\n")
    out = []
    pos = 0
    in_edit = False
    while pos < len(rows):
        line = rows[pos]
        pos += 1
        if in_edit or line.startswith(b"C "):
            in_edit = line != b"E"
            out.append(line)
            continue
        if not line.startswith(b"N "):
            out.append(line)
            continue
        fields = line.split(b" ")
        if len(fields) != 4 or not fields[3].isdigit():
            raise ValueError("malformed N record")
        _, desc, path, size = fields
        end = pos + int(size)
        if (end <= pos or end > len(rows) or not desc.startswith(b"L") or not desc.endswith(b";")
                or path != desc[1:-1] + b".smali" or not rows[pos].startswith(b".class ")
                or rows[pos].rsplit(b" ", 1)[-1] != desc
                or (end < len(rows) and rows[end] and not rows[end].startswith((b"C ", b"N ", b"D ", b"R ")))):
            raise ValueError(f"inconsistent N record {line!r}")
        body = []
        method = False
        for index in range(pos, end):
            text = rows[index]
            if not text.strip(b" \t"):
                continue
            if text.startswith(b".method "):
                if method:
                    raise ValueError(f"nested method in {desc!r}")
                method = True
            elif text == b".end method":
                if not method:
                    raise ValueError(f"unexpected method end in {desc!r}")
                method = False
            elif method and text.startswith(b"    ") and (text[4:5] == b":" or text[4:5].islower()):
                text = text[4:]
            elif index != pos and (text.startswith(b".class ") or re.match(rb"[A-Z](?: |$)", text)):
                raise ValueError(f"class record crosses boundary {desc!r}")
            body.append(text)
        if method:
            raise ValueError(f"truncated method in {desc!r}")
        out.append(b"N %s %s %d" % (desc, path, len(body)))
        out.extend(body)
        pos = end
    if in_edit:
        raise ValueError("unterminated stock edit")
    return b"\n".join(out) + b"\n"


# Stock classes changed exclusively by the five pinned upstream DEX bases
# in chain-specs/chain.json (wired, combined, r2 and menu deltas).
_BASE_ONLY_CLASSES = {
    "HKMC_BtSettings": {"Lcom/android/settings2/bluetooth/BluetoothSettings;"},
    "HKMC_DiPO": {"Lcom/daudio/app/dipo/e/h;", "Lcom/daudio/app/dipo/f/a;",
                  "Lcom/daudio/app/dipo/i/e;", "Lcom/daudio/app/dipo/service/aa;"},
    "HKMC_GPM": {"Lcom/google/android/projection/service/GalConnectionSession$4;"},
    "HKMC_Navi_ExSL": {"Lcom/mnsoft/navi/b/i;"},
    "Iap2ServerApp": {"Lcom/tcc/iap2server/Iap2Service$1;"},
}


def _audit_delta_classes(app, delta_path, edited_methods_by_app, *, firmware="260902"):
    require(firmware in ("260902", "261103"), "unknown NEEV firmware")
    renamed = {
        "Lcom/mnsoft/navi/b/i;": "Lcom/mnsoft/navi/util/NaviConfig;",
        "Lcom/daudio/app/dipo/service/aa;": "Lcom/daudio/app/dipo/service/ab;",
        "Lcom/tcc/iap2server/Iap2Service$1;": "Lcom/tcc/iap2server/f;",
    } if firmware == "261103" else {}
    classes = {line[2:] for line in delta_path.read_text(encoding="utf-8").splitlines()
               if line.startswith("C ")}
    if app == "Bluetooth":
        expected = {f"Lcom/broadcom/bt/service/btcmservice/{name};"
                    for name in ("HfDeviceBTCMService", "J", "d", "h", "t")}
    elif app == "PhoneProjection":
        hooks = read_json(ROOT / "src/kr-usbwifi-existing/hooks.json")["hooks"]
        expected = {"L" + h["class_path"].removesuffix(".smali") + ";"
                    for h in hooks if h["app"] == app}
        # The retired SPP probes were the only hooks in c/b. Verify the actual remaining owners.
        required = {"Lcom/daudio/app/phoneprojection/wireless/" + suffix + ";" for suffix in
                    ("a/f", "service/a", "service/l", "service/WirelessPhoneProjectionService")}
        require(expected == required, f"{app}: unexpected hook owners: {sorted(expected ^ required)}")
    else:
        expected = None
    if expected is not None:
        require(classes == expected, f"{app}: delta class mismatch: {sorted(classes ^ expected)}")
    if edited_methods_by_app is not None:
        allowed = set(edited_methods_by_app.get(app, {})) | {renamed.get(c, c) for c in _BASE_ONLY_CLASSES.get(app, set())}
        require(not classes - allowed, f"{app}: unexpected delta classes: {sorted(classes - allowed)}")
    return sorted(classes)

# Matches porter Main.CONST_NOTE (baksmali volatile double comments on const lines)
CONST_NOTE_RE = re.compile(r"^(    const[^\"\n]*?)    # [^\n]*$", re.M)
# Matches porter Smali.DEBUG (debug metadata stripped by Fp.apply / Smali.canon)
SMALI_DEBUG_PREFIXES = (
    ".line ",
    ".local ",
    ".end local",
    ".restart local",
    ".prologue",
    ".param ",
    ".source ",
)


def _baksmali_d17(tools: ToolEnv, dex_path: Path, out_dir: Path, log_path: Path) -> None:
    baksmali_d(tools, dex_path, out_dir, log_path, api=17)


def compile_porter(tools: ToolEnv, build_dir: Path) -> Path:
    """Compile vendored NEMESIS 1.17.2 porter Java sources and run `porter.Main selftest`."""
    require(tools.java is not None and tools.smali_cp is not None,
            "JDK 17 java and smali/baksmali/dexlib2 2.5.2 classpath are required for porter")
    java_sources = sorted(PORTER_SRC_DIR.glob("*.java"))
    require(len(java_sources) == 13, f"expected 13 vendored porter Java sources in {PORTER_SRC_DIR}, found {len(java_sources)}")

    src_key = sha256_bytes(
        "".join(f"{p.name}:{sha256_file(p)}\n" for p in java_sources).encode("utf-8")
    )[:16]
    cached_dir = tools.cache / "porter-classes" / src_key
    cached_ok = cached_dir / ".selftest-ok"
    classes_dir = build_dir / "classes"
    if cached_ok.is_file() and (cached_dir / "porter/Main.class").is_file():
        if classes_dir.exists():
            shutil.rmtree(classes_dir)
        shutil.copytree(cached_dir, classes_dir)
        return classes_dir

    if classes_dir.exists():
        shutil.rmtree(classes_dir)
    classes_dir.mkdir(parents=True)

    run_cmd([
        tools.java, "com.sun.tools.javac.Main",
        "--release", "8", "-encoding", "UTF-8", "-Xlint:-options", "-nowarn",
        "-cp", tools.smali_cp, "-d", classes_dir, *java_sources,
    ], log_path=build_dir / "javac-porter.log")

    cp = os.pathsep.join([str(classes_dir), tools.smali_cp])
    res = run_cmd([tools.java, *java_base_opts(), "-Xmx1536m", "-cp", cp, "porter.Main", "selftest"],
                  log_path=build_dir / "selftest.log")
    require("selftest ok" in res.stdout, f"porter selftest failed: {res.stdout!r}")

    try:
        cached_dir.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=cached_dir.parent, prefix="porter-cls-") as td:
            stage = Path(td) / "classes"
            shutil.copytree(classes_dir, stage)
            (stage / ".selftest-ok").write_bytes(b"ok\n")
            try:
                stage.rename(cached_dir)
            except OSError:
                pass
    except OSError:
        pass
    return classes_dir


def unpack_dz(dz_path: Path) -> bytes:
    """Unpack NEMESIS NDZ1 compressed DEX payload and verify CRC32 + DEX035 header."""
    raw = dz_path.read_bytes()
    require(len(raw) >= 16 and raw[:4] == b"NDZ1", f"invalid NDZ1 header: {dz_path}")
    want_crc, want_size, csize = struct.unpack_from("<III", raw, 4)
    require(csize == len(raw) - 16, f"NDZ1 compressed size mismatch: {dz_path}")
    dex = zlib.decompress(raw[16:], -15)
    require(len(dex) == want_size, f"NDZ1 uncompressed size mismatch: {len(dex)} != {want_size}")
    require((zlib.crc32(dex) & 0xFFFFFFFF) == want_crc, f"NDZ1 CRC32 mismatch: {dz_path}")
    require(dex[:8] == b"dex\n035\x00", f"NDZ1 payload is not DEX035: {dz_path}")
    return dex


def wrap_dex_as_odex(dex_bytes: bytes, stock_odex_bytes: bytes) -> bytes:
    """Wrap an unoptimized DEX035 payload in a Dalvik dey\\n036\\0 ODEX container using stock deps.

    Used on host to simulate NEMESIS 1.17.2's post-dexopt chained ODEX handoff between pos=1 and pos=2.
    """
    require(dex_bytes[:8] == b"dex\n035\x00", "wrap_dex_as_odex requires DEX035 payload")
    require(stock_odex_bytes[:8] == b"dey\n036\x00", "wrap_dex_as_odex requires stock dey\\n036\\0 ODEX")
    _, _, s_deps_off, s_deps_len, _, _, s_flags, _ = struct.unpack_from("<IIIIIIII", stock_odex_bytes, 8)
    deps_bytes = stock_odex_bytes[s_deps_off:s_deps_off + s_deps_len]
    pad = (-len(dex_bytes)) & 7
    dex_padded = dex_bytes + (b"\x00" * pad)
    dex_off = 40
    deps_off = dex_off + len(dex_padded)
    deps_pad = (-len(deps_bytes)) & 7
    opt_off = deps_off + len(deps_bytes) + deps_pad
    opt_bytes = struct.pack("<II", 0x41454E44, 0)  # kDexChunkEnd ("AEND")
    tail = deps_bytes + (b"\x00" * deps_pad) + opt_bytes
    checksum = zlib.adler32(tail) & 0xFFFFFFFF
    header = b"dey\n036\x00" + struct.pack(
        "<IIIIIIII",
        dex_off, len(dex_bytes),
        deps_off, len(deps_bytes),
        opt_off, len(opt_bytes),
        s_flags, checksum,
    )
    return header + dex_padded + tail


def normalize_and_audit_fp_zip(zip_path: Path) -> dict:
    """Validate zero OEM opcode leaks in fp/<App>.zip and rewrite with deterministic timestamps."""
    raw = zip_path.read_bytes()
    audit = fmt.validate_porter_fp_zip(raw, zip_path.name)
    entries = fmt.read_zip(raw)
    deterministic = fmt.make_zip(entries)
    zip_path.write_bytes(deterministic)
    # Re-audit the normalized archive to be 100% certain round-trip is identical.
    fmt.validate_porter_fp_zip(deterministic, zip_path.name)
    return {
        "sha256": sha256_bytes(deterministic),
        "bytes": len(deterministic),
        "classes": audit["classes"],
        "lines": audit["lines"],
    }


def _parse_names_file(names_path: Path) -> tuple[dict[str, str], dict[tuple[str, str], str]]:
    """Parse porter Main.saveNames `<app>.<sha1>.names` file into (cls_map, mem_map)."""
    cls_map: dict[str, str] = {}
    mem_map: dict[tuple[str, str], str] = {}
    text = names_path.read_text(encoding="utf-8")
    require(text.endswith("END\n"), f"truncated porter names cache file: {names_path}")
    for line in text.splitlines():
        if line == "END":
            break
        parts = line.split("\t", 2)
        if len(parts) != 3:
            continue
        kind, src, dst = parts
        if kind == "C":
            cls_map[src] = dst
        elif kind == "M" and "->" in src:
            c, sig = src.split("->", 1)
            mem_map[(c, sig)] = dst
    return cls_map, mem_map


def _map_edited_methods(
    ref_edited: dict[str, set[str]],
    cls_map: dict[str, str],
    mem_map: dict[tuple[str, str], str],
) -> dict[str, set[str]]:
    """Map reference-DEX edited method coordinates onto target-DEX class/method names."""
    mapped: dict[str, set[str]] = {}
    for ref_cls, sigs in ref_edited.items():
        tgt_cls = cls_map.get(ref_cls, ref_cls)
        tgt_set = mapped.setdefault(tgt_cls, set())
        for sig in sigs:
            if "(" not in sig:
                tgt_set.add(sig)
                continue
            mname, rest = sig.split("(", 1)
            mproto = "(" + rest
            tgt_name = mem_map.get((ref_cls, sig), mname)
            tgt_proto = _DESC_RE.sub(lambda m: cls_map.get(m.group(0), m.group(0)), mproto)
            tgt_set.add(f"{tgt_name}{tgt_proto}")
    return mapped


def _parse_smali_file_methods(path_str: str) -> tuple[str | None, dict[str, str]]:
    with open(path_str, "r", encoding="utf-8") as f:
        cleaned = CONST_NOTE_RE.sub(r"\1", f.read())
    cls_desc: str | None = None
    methods: dict[str, str] = {}
    cur_sig: str | None = None
    cur_lines: list[str] = []
    for raw in cleaned.splitlines():
        s = raw.strip()
        if not s or s.startswith("#") or s.startswith(SMALI_DEBUG_PREFIXES):
            continue
        if cls_desc is None and s.startswith(".class "):
            cls_desc = s.split()[-1]
            continue
        if s.startswith(".method "):
            cur_sig = s.split()[-1]
            cur_lines = [s]
        elif s == ".end method" and cur_sig is not None:
            cur_lines.append(s)
            methods[cur_sig] = "\n".join(cur_lines)
            cur_sig = None
            cur_lines = []
        elif cur_sig is not None:
            cur_lines.append(s)
    return cls_desc, methods


def _smali_methods_by_class(smali_dir: Path) -> dict[str, dict[str, str]]:
    """Extract canonicalized per-method bodies keyed by {class_desc: {method_sig: body}}."""
    paths: list[str] = []
    for dirpath, _, filenames in os.walk(smali_dir):
        for fn in filenames:
            if fn.endswith(".smali"):
                paths.append(os.path.join(dirpath, fn))
    paths.sort()
    out: dict[str, dict[str, str]] = {}
    if os.name == "nt" and len(paths) > 16:
        workers = max(1, min(16, os.cpu_count() or 1))
        with ThreadPoolExecutor(max_workers=workers) as pool:
            parsed = list(pool.map(_parse_smali_file_methods, paths))
    else:
        parsed = [_parse_smali_file_methods(p) for p in paths]
    for cls_desc, methods in parsed:
        if cls_desc is not None:
            out[cls_desc] = methods
    return out


def _diff_target_edited_methods(
    tools: ToolEnv,
    porter_cls_dir: Path,
    stock_odex: Path,
    fw_dir: Path,
    app_dir: Path,
    rebuilt_dex: Path,
    diff_work: Path,
) -> dict[str, set[str]]:
    """Return all methods whose canonical API-17 smali differs from `porter deodex` of stock_odex."""
    if diff_work.exists():
        shutil.rmtree(diff_work)
    diff_work.mkdir(parents=True)
    ensure_case_sensitive_dir(diff_work)
    cp = os.pathsep.join([str(porter_cls_dir), tools.smali_cp])
    stock_smali = diff_work / "stock-smali"
    rebuilt_smali = diff_work / "rebuilt-smali"
    run_cmd([
        tools.java, *java_base_opts(), "-Xmx2048m", "-cp", cp, "porter.Main", "deodex",
        stock_odex, stock_smali, fw_dir, app_dir,
    ], log_path=diff_work / "deodex.log")
    _baksmali_d17(tools, rebuilt_dex, rebuilt_smali, diff_work / "baksmali.log")

    stock_methods = _smali_methods_by_class(stock_smali)
    rebuilt_methods = _smali_methods_by_class(rebuilt_smali)
    diff: dict[str, set[str]] = {}
    for cls_desc, mdict in rebuilt_methods.items():
        base_m = stock_methods.get(cls_desc)
        for msig, body in mdict.items():
            if base_m is None or base_m.get(msig) != body:
                diff.setdefault(cls_desc, set()).add(msig)
    shutil.rmtree(diff_work)
    return diff


def _expected_added_classes(delta_path: Path, renames: list[str]) -> set[str]:
    """N 레코드가 약속한 신규 클래스의 포팅 후 이름을 복원한다."""
    names = dict(line.split(" -> ", 1) for line in renames)
    added = set()
    with delta_path.open(encoding="utf-8") as stream:
        for line in stream:
            if line.startswith("N "):
                _, descriptor, _path, _length = line.split()
                name = descriptor[1:-1].replace("/", ".")
                added.add("L" + names.get(name, name).replace(".", "/") + ";")
    return added


def _diff_trees(tools: ToolEnv, dex_map: dict[str, Path], expected: dict[str, Path], work_dir: Path) -> dict[str, list[str]]:
    """기준 DEX가 있는 앱마다 정규화한 smali가 다른 클래스 파일을 모두 돌려준다. smali를 디스크에 쓰지 않는다."""
    apps = [app for app in dex_map if app in expected]
    if not apps:
        return {}
    import port_neev040_apps as pna

    classes = pna.compile_neev040_classes(tools.java, tools.smali_cp)
    out_json = work_dir / "diff/trees.json"
    out_json.parent.mkdir(exist_ok=True)
    run_cmd([
        tools.java, *java_base_opts(), "-Xmx2048m", "-cp", os.pathsep.join([str(classes), tools.smali_cp]),
        "porter.Neev040Apps", "diff-trees", out_json,
        *(arg for app in apps for arg in (app, dex_map[app], expected[app])),
    ], log_path=work_dir / "diff/trees.log")
    trees = read_json(out_json)
    require(list(trees) == apps, f"smali 비교 결과의 앱이 다릅니다: {sorted(trees)}")
    return trees


def _check_rebuilt(dex_map, stock_dir, jni_specs, edited, added) -> dict[str, tuple[dict, dict | None]]:
    """다시 만든 DEX의 JNI 표를 순정과 대조하고, edited가 있으면 Dalvik 규칙도 검사한다."""
    pool = dv.build_framework_pool(stock_dir / "framework") if edited is not None else None
    checked = {}
    for app, path in dex_map.items():
        stock_odex = stock_dir / "app" / f"{app}.odex"
        jni = dv.verify_jni_bindings(path.read_bytes(), jni_specs[app], stock_dex=stock_odex)
        checked[app] = jni, None if pool is None else dv.verify_dex(
            path, pool, stock_odex_path=stock_odex, edited_methods=edited[app],
            added_classes=added[app], fail_on_error=True,
        )
    return checked


def verify_porter_serve(
    tools: ToolEnv,
    porter_cls_dir: Path,
    pack_dir: Path,
    stock_dir: Path,
    apps: tuple[str, ...] | list[str],
    work_dir: Path,
    *,
    expected_dex_map: dict[str, Path] | None = None,
    require_identical: bool = False,
    verify_dalvik: bool = True,
    ref_edited_methods_by_app: dict[str, dict[str, set[str]]] | None = None,
    jni_specs_by_app: dict[str, dict] | None = None,
    in_odex_map: dict[str, Path] | None = None,
    pos: int = 1,
    below_name: str = "-",
    below_dir: str = "-",
    checks: ProcessPoolExecutor | None = None,
) -> dict:
    """Run `porter.Main serve` exactly as NEMESIS 1.17.2 livepatch.c does and verify outputs.

    `checks` runs the Python DEX checks in another process, so vehicles do not share one interpreter lock.
    """
    work_dir.mkdir(parents=True, exist_ok=True)
    ensure_case_sensitive_dir(work_dir)
    jni_specs = dv.REGISTER_NATIVES_BY_APP if jni_specs_by_app is None else jni_specs_by_app
    added_by_app: dict[str, set[str]] = {}
    cp = os.pathsep.join([str(porter_cls_dir), tools.smali_cp])
    fw_dir = stock_dir / "framework"
    app_dir = stock_dir / "app"
    require(fw_dir.is_dir() and app_dir.is_dir(), f"invalid stock_dir for porter serve: {stock_dir}")

    porter_sha = porter_sources_sha256()
    if not verify_dalvik:
        names_cache_dir = tools.cache / "porter-names" / porter_sha[:16]
        names_cache_dir.mkdir(parents=True, exist_ok=True)
    else:
        names_cache_dir = work_dir / "names-cache"
        if names_cache_dir.exists():
            shutil.rmtree(names_cache_dir)
        names_cache_dir.mkdir(parents=True)
    serve_env = tools.env_with_libs()
    serve_env["PORTER_CACHE"] = str(names_cache_dir)
    serve_env["PORTER_CACHE_KEY"] = porter_sha

    stderr_log = work_dir / "porter-serve.stderr.log"
    with stderr_log.open("wb") as err_f:
        proc = subprocess.Popen(
            [tools.java, *java_base_opts(), "-Xmx2048m", "-cp", cp, "porter.Main", "serve", str(fw_dir), str(app_dir)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=err_f,
            text=True,
            encoding="utf-8",
            bufsize=1,
            env=serve_env,
        )
        assert proc.stdin is not None and proc.stdout is not None
        results: dict[str, dict] = {}
        try:
            for app in apps:
                stock_odex = app_dir / f"{app}.odex"
                in_odex = (in_odex_map or {}).get(app, stock_odex)
                apk = app_dir / f"{app}.apk"
                dz_out = work_dir / f"{app}.dz"
                rep_out = work_dir / f"{app}.report.json"
                require(stock_odex.is_file() and in_odex.is_file() and apk.is_file(),
                        f"missing stock odex/apk for {app} in {app_dir}")
                req = (
                    f"port\t{app}\t{pack_dir}\t{stock_odex}\t{in_odex}\t{apk}\t{dz_out}\t"
                    f"{pos}\t{below_name}\t{below_dir}\t0.00\t100.00\t{rep_out}\n"
                )
                proc.stdin.write(req)
                proc.stdin.flush()

                reply_line: str | None = None
                renames: list[str] = []
                while True:
                    line = proc.stdout.readline()
                    if not line:
                        break
                    line = line.rstrip("\r\n")
                    if line.startswith("N "):
                        renames.append(line[2:])
                    elif line.startswith("R "):
                        reply_line = line[2:]
                        break

                require(reply_line is not None, f"porter serve exited early while porting {app}")
                require(reply_line.startswith("ok"), f"porter serve failed for {app}: R {reply_line}")
                if require_identical:
                    require(reply_line == "ok identical",
                            f"expected 'ok identical' for {app}, got {reply_line!r}")
                require(dz_out.is_file() and rep_out.is_file(), f"porter did not emit dz/report for {app}")

                rep = read_json(rep_out)
                raw_conflicts = rep.get("conflicts", [])
                raw_refs_differ = rep.get("refs_differ", [])
                conflicts = len(raw_conflicts) if isinstance(raw_conflicts, list) else int(raw_conflicts)
                refs_differ = len(raw_refs_differ) if isinstance(raw_refs_differ, list) else int(raw_refs_differ)
                require(conflicts == 0, f"porter conflicts={conflicts} for {app}: {raw_conflicts[:3] if isinstance(raw_conflicts, list) else raw_conflicts}")
                require(refs_differ == 0, f"porter refs_differ={refs_differ} for {app}: {raw_refs_differ[:3] if isinstance(raw_refs_differ, list) else raw_refs_differ}")

                rebuilt_dex = unpack_dz(dz_out)
                rebuilt_path = work_dir / f"{app}.rebuilt.dex"
                rebuilt_path.write_bytes(rebuilt_dex)
                added_by_app[app] = _expected_added_classes(pack_dir / "delta" / f"{app}.delta", renames)
                if not verify_dalvik:
                    # V040의 일부 DEX는 일곱 앱이 모인 뒤 정적 검증한다.
                    missing = added_by_app[app] - dex_classes(rebuilt_dex)
                    require(not missing, f"{app}: porter omitted added classes: {sorted(missing)}")
                results[app] = {
                    "reply": reply_line,
                    "conflicts": conflicts,
                    "refs_differ": refs_differ,
                    "renames": renames,
                    "dz_sha256": sha256_file(dz_out),
                    "rebuilt_dex_sha256": sha256_bytes(rebuilt_dex),
                }
        finally:
            if proc.stdin is not None:
                proc.stdin.close()
            if proc.stdout is not None:
                proc.stdout.close()
            proc.wait(timeout=60)

    require(proc.returncode == 0, f"porter serve exited with rc={proc.returncode} (see {stderr_log})")

    dex_map = {app: work_dir / f"{app}.rebuilt.dex" for app in apps}
    names_files = {app: next(iter(sorted(names_cache_dir.glob(f"{app}.*.names"))), None) for app in apps}
    mapped: dict[str, dict[str, set[str]]] = {}
    edited: dict[str, dict[str, set[str]]] | None = None
    if verify_dalvik:
        from build_neev040 import _diff_methods_in_memory

        # 순정과 다시 만든 DEX의 메서드 차분을 모든 앱에 대해 JVM 하나의 메모리에서 구한다.
        diff = _diff_methods_in_memory(tools, stock_dir, dex_map, work_dir)
        edited = {}
        for app in apps:
            cls_map, mem_map = _parse_names_file(names_files[app]) if names_files[app] else ({}, {})
            mapped[app] = _map_edited_methods((ref_edited_methods_by_app or {}).get(app, {}), cls_map, mem_map)
            edited[app] = {cls: mapped[app].get(cls, set()) | diff[app].get(cls, set())
                           for cls in mapped[app].keys() | diff[app].keys()}
            require(
                any(edited[app].values()) or added_by_app[app],
                f"dalvik_verify: expected edited methods or added classes for {app}",
            )
    call = (dex_map, stock_dir, {app: jni_specs.get(app, {}) for app in apps}, edited, added_by_app)
    pending = checks.submit(_check_rebuilt, *call) if checks else None
    trees = _diff_trees(tools, dex_map, expected_dex_map or {}, work_dir)
    checked = pending.result() if pending else _check_rebuilt(*call)
    shutil.rmtree(work_dir / "diff", ignore_errors=True)

    dalvik_summary: dict[str, dict] | None = {} if verify_dalvik else None
    for app in apps:
        jni, dv_rep = checked[app]
        results[app]["jni_bindings"] = jni
        if app in trees:
            require(not trees[app], f"canon_smali_diff={len(trees[app])} for {app}: {trees[app][:5]}")
            results[app]["canon_smali_diff"] = 0
        if dalvik_summary is not None:
            dalvik_summary[app] = {
                "pass": dv_rep["pass"],
                "names_cache_used": names_files[app] is not None,
                "mapped_edited_methods": sum(len(v) for v in mapped[app].values()),
                "diff_edited_methods": sum(len(v) for v in diff[app].values()),
                "edited_methods_checked": sum(len(v) for v in edited[app].values()),
                "added_classes_verified": dv_rep["added_classes_verified"],
                "patched_methods_verified": dv_rep["patched_methods_verified"],
                "resolved_fields": dv_rep["resolved_fields"],
                "unresolved_fields": dv_rep["unresolved_fields"],
                "resolved_methods": dv_rep["resolved_methods"],
                "unresolved_methods": dv_rep["unresolved_methods"],
                "new_unresolved": dv_rep["new_unresolved"],
                "danpung_or_patched_unresolved": dv_rep["danpung_or_patched_unresolved"],
                "violations": len(dv_rep["violations"]),
            }

    return {
        "pass": True,
        "apps": results,
        **({"dalvik_verify": dalvik_summary} if dalvik_summary is not None else {}),
    }


PORTER_EXTRA_SOURCES = (
    ROOT / "toolchain/managed/Neev040Apps.java",
    ROOT / "toolchain/chain/porter_stage.py",
    ROOT / "tools/port_neev040_apps.py",
)


def porter_sources_sha256(
    src_root: Path | None = None,
    extra_files: tuple[Path, ...] | list[Path] | None = None,
) -> str:
    """`toolchain/chain/porter/src/**` 및 `Neev040Apps.java`·포터 드라이버 소스의 결정론적 SHA-256."""
    base = PORTER_ROOT / "src" if src_root is None else Path(src_root)
    if not base.is_dir():
        raise FileNotFoundError(f"porter 소스 디렉터리 없음: {base}")
    entries: list[tuple[str, Path]] = []
    for p in base.rglob("*"):
        if not p.is_file():
            continue
        rel = p.relative_to(base).as_posix()
        parts = set(rel.split("/"))
        if "__pycache__" in parts or rel.endswith((".pyc", ".pyo")):
            continue
        entries.append((rel, p))
    extras = PORTER_EXTRA_SOURCES if (extra_files is None and src_root is None) else (extra_files or ())
    repo_root = ROOT.resolve()
    for extra in extras:
        ep = Path(extra)
        if not ep.is_file():
            raise FileNotFoundError(f"porter 보조 생성기 소스 없음: {ep}")
        resolved = ep.resolve()
        if resolved.is_relative_to(repo_root):
            key = "extra/" + resolved.relative_to(repo_root).as_posix()
        else:
            key = "extra/" + ep.name
        entries.append((key, ep))
    if not entries:
        raise ValueError(f"porter 소스가 비어 있습니다: {base}")
    h = hashlib.sha256()
    for rel, path in sorted(entries):
        data = path.read_bytes()
        h.update(rel.encode("utf-8"))
        h.update(b"\0")
        h.update(str(len(data)).encode("ascii"))
        h.update(b"\0")
        h.update(data)
        h.update(b"\0")
    return h.hexdigest()


def build_porter_pins_doc(
    stock_dir: Path,
    dex_map: dict[str, Path],
    pack_files: dict[str, dict],
) -> dict:
    """Build canonical `porter-pins.json` binding 28 pack files + 7 reference DEXes. No release version belongs here."""
    files_map = {
        rel: {"size": int(meta["bytes"]), "sha256": meta["sha256"]}
        for rel, meta in sorted(pack_files.items())
    }
    pack_sha = fmt.compute_porter_pack_sha256(files_map)
    ref_dex: dict[str, dict] = {}
    for app in PORTER_APPS:
        srel = f"app/{app}.odex"
        sbytes = (stock_dir / srel).read_bytes()
        dbytes = dex_map[app].read_bytes()
        ref_dex[app] = {
            "stock_rel": srel,
            "stock_md5": fmt.md5(sbytes),
            "stock_sha256": sha256_bytes(sbytes),
            "out_md5": fmt.md5(dbytes),
            "output_sha256": sha256_bytes(dbytes),
        }
    from cp_history_check import backend_digest
    return {
        "schema": 1,
        "profile_id": PROFILE_ID,
        "backend_sources_sha256": backend_digest(),
        "porter_sources_sha256": porter_sources_sha256(),
        "pack_sha256": pack_sha,
        "reference_dex": ref_dex,
        "files": files_map,
    }


def build_reference_pack(
    tools,
    stock_dir,
    dex_map,
    out_dir,
    edited_methods_by_app,
    *,
    firmware="260902",
):
    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)

    porter_cls = compile_porter(tools, out_dir / "porter-build")
    pack_dir = out_dir / "pack"
    for name in ("fp", "delta", "ref"):
        (pack_dir / name).mkdir(parents=True, exist_ok=True)

    # 메모리 내 Neev040Apps pack-fp로 .smali를 디스크에 쓰지 않고 지문 팩을 만든다.
    import port_neev040_apps as pna

    n040_cls = pna.compile_neev040_classes(tools.java, tools.smali_cp)
    n040_cp = os.pathsep.join([str(n040_cls), tools.smali_cp])
    run_cmd([
        tools.java, *java_base_opts(), "-Xmx3072m", "-cp", n040_cp,
        "porter.Neev040Apps", "pack-fp", stock_dir, pack_dir,
        *(f"{app}={dex_map[app]}" for app in PORTER_APPS),
    ], log_path=out_dir / "pack-fp-inmem.log")
    for app in PORTER_APPS:  # 커밋한 핀은 압축한 델타의 지문이다.
        delta = pack_dir / "delta" / f"{app}.delta"
        delta.write_bytes(compact_injected_smali(delta.read_bytes()))

    # Normalize fp/<App>.zip timestamps deterministically & audit zero OEM opcode leaks
    pack_files: dict[str, dict] = {}
    fp_audit: dict[str, dict] = {}
    delta_classes = {}
    for app in PORTER_APPS:
        fp_zip = pack_dir / "fp" / f"{app}.zip"
        fp_ids = pack_dir / "fp" / f"{app}.ids"
        delta_f = pack_dir / "delta" / f"{app}.delta"
        res_f = pack_dir / "ref" / f"{app}.res"
        for f in (fp_zip, fp_ids, delta_f, res_f):
            require(f.is_file() and f.stat().st_size > 0, f"porter pack --fp missing output: {f}")
        delta_classes[app] = _audit_delta_classes(app, delta_f, edited_methods_by_app, firmware=firmware)
        fp_audit[app] = normalize_and_audit_fp_zip(fp_zip)
        for f in (fp_zip, fp_ids, delta_f, res_f):
            rel = f.relative_to(pack_dir).as_posix()
            pack_files[rel] = {"bytes": f.stat().st_size, "sha256": sha256_file(f)}

    require(len(pack_files) == 28, f"expected 28 porter pack files, got {len(pack_files)}")

    return porter_cls, pack_dir, pack_files, fp_audit, delta_classes


def _free_memory_gb() -> int:
    if os.name != "nt":
        return os.sysconf("SC_AVPHYS_PAGES") * os.sysconf("SC_PAGE_SIZE") >> 30
    status = (ctypes.c_uint64 * 8)()  # MEMORYSTATUSEX: 길이와 부하(4 B씩) 다음에 전체·남은 메모리
    ctypes.cast(status, ctypes.POINTER(ctypes.c_uint32))[0] = ctypes.sizeof(status)
    require(bool(ctypes.windll.kernel32.GlobalMemoryStatusEx(status)), "남은 메모리를 읽지 못했습니다")
    return status[2] >> 30


def _resolve_vehicle_jobs(raw: str | None = None, *, cpu_count: int | None = None, free_gb: int | None = None) -> int:
    """Resolve DANPUNG_VEHICLE_JOBS ('auto' or integer 1..4). 'auto' wants 4 cores and 3 GB a vehicle, 8 at most."""
    value = (os.environ.get("DANPUNG_VEHICLE_JOBS", "auto") if raw is None else str(raw)).strip().lower()
    if value == "auto":
        cpus = (os.cpu_count() or 1) if cpu_count is None else int(cpu_count)
        memory = _free_memory_gb() if free_gb is None else free_gb
        return max(1, min(8, cpus, max(2, cpus // 4), memory // 3))
    try:
        jobs = int(value)
    except ValueError as exc:
        raise RuntimeError(f"DANPUNG_VEHICLE_JOBS must be 1..4 or 'auto', got {value!r}") from exc
    require(1 <= jobs <= 4, "DANPUNG_VEHICLE_JOBS must be 1..4 or 'auto'")
    return jobs


def _vehicle_input_digest(system: Path, apps: tuple[str, ...] = PORTER_APPS) -> str:
    """Deterministic SHA-256 over all stock inputs read by `porter serve` and `dalvik_verify`.

    Covers every app's `.odex`/`.apk` plus every file under `framework/`. Any 1-byte difference
    yields a different digest so identical-input deduplication is strictly Fail-Closed.
    """
    app_dir = system / "app"
    fw_dir = system / "framework"
    require(app_dir.is_dir() and fw_dir.is_dir(), f"invalid stock_dir for input digest: {system}")
    entries: list[tuple[str, Path]] = []
    for app in sorted(apps):
        for suffix in (".odex", ".apk"):
            path = app_dir / f"{app}{suffix}"
            require(path.is_file(), f"missing stock input for digest: {path}")
            entries.append((f"app/{app}{suffix}", path))
    fw_files = sorted(p for p in fw_dir.iterdir() if p.is_file())
    require(bool(fw_files), f"empty framework directory for digest: {fw_dir}")
    for path in fw_files:
        entries.append((f"framework/{path.name}", path))
    lines = [f"{rel}:{sha256_file(path)}\n" for rel, path in entries]
    return sha256_bytes("".join(lines).encode("utf-8"))


def _clone_verified_vehicle_outputs(
    lead_dir: Path,
    peer_dir: Path,
    lead_report: dict,
    *,
    lead_model: str,
    input_digest: str,
    apps: tuple[str, ...] = PORTER_APPS,
) -> dict:
    """Materialize identical rebuilt DEX files and report for a deduplicated identical-input peer."""
    peer_dir.mkdir(parents=True, exist_ok=True)
    for app in apps:
        src = lead_dir / f"{app}.rebuilt.dex"
        dst = peer_dir / f"{app}.rebuilt.dex"
        require(src.is_file(), f"dedup missing lead rebuilt DEX: {src}")
        shutil.copyfile(src, dst)
        require(sha256_file(dst) == lead_report["apps"][app]["rebuilt_dex_sha256"],
                f"dedup copied DEX digest mismatch for {app}")
    cloned = json.loads(json.dumps(lead_report))
    cloned["deduplicated_from"] = lead_model
    cloned["input_digest"] = input_digest
    return cloned


def _build_v040_pack(tools, stock039, stock040, out_dir, jni_specs_by_app):
    from build_neev040 import run_port

    work = out_dir.parent / "neev040-port"
    elfs = {name: path for spec in (jni_specs_by_app or {}).values() for name, path in spec.items()}
    built = run_port(tools, stock039, stock040, out_dir.parent, work,
                     jni_elfs=elfs or None, ref039_dir=out_dir)
    pins_file = work / "porter-pins.json"
    return {
        "v040_pack_dir": str(work / "ref040/pack"), "v040_porter_pins_path": str(pins_file),
        "v040_pack_sha256": read_json(pins_file)["pack_sha256"], "v040_delta_classes": built["delta_classes"],
    }


def _replay_targets(pool, out_dir, targets, layouts, reference, check):
    """차종마다 재현을 시작하고 결과를 모으는 함수를 돌려준다. 입력이 모두 같은 차종은 한 번만 재현한다."""
    futures, peers, leads = {}, [], {}
    for model, system in targets.items():
        digest = _vehicle_input_digest(system)
        lead = leads.setdefault((digest, layouts[model], model == reference), model)
        if lead == model:
            futures[model] = digest, pool.submit(check, model, system)
        else:
            peers.append((model, lead, digest))

    def collect() -> dict[str, dict]:
        reports = {model: {**future.result(), "input_digest": digest} for model, (digest, future) in futures.items()}
        for peer, lead, digest in peers:
            reports[peer] = _clone_verified_vehicle_outputs(
                out_dir / f"verify-{lead}", out_dir / f"verify-{peer}", reports[lead],
                lead_model=lead, input_digest=digest,
            )
        return {f"verify_{model}": reports[model] for model in targets}

    return collect


def _v040_targets(additional_stock_dirs):
    return {key: value for key, value in additional_stock_dirs.items()
            if fmt.OFFICIAL_PROFILES[key].endswith("/261103")}


def build_packs(
    tools: ToolEnv,
    stock_dir: Path,
    dex_map: dict[str, Path],
    out_dir: Path,
    *,
    additional_stock_dirs: dict[str, Path],
    edited_methods_by_app: dict[str, dict[str, set[str]]] | None = None,
    jni_specs_by_app: dict[str, dict] | None = None,
) -> dict:
    """Build the V039 and V040 packs. verify_packs replays them on the stock systems, possibly on another host."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh porter-fp directory required: {out_dir}")
    require(set(dex_map) == set(PORTER_APPS), f"porter-fp requires all 7 apps, got {sorted(dex_map)}")
    from v040_inputs import check_v040_inputs
    expected = set(fmt.OFFICIAL_PROFILES) - {"neev"}
    require(set(additional_stock_dirs) == expected, f"porter-fp requires stock targets {sorted(expected)}")
    for model, system in additional_stock_dirs.items():
        profile_id = fmt.OFFICIAL_PROFILES[model]
        vp.check_stock(read_json(ROOT / "profiles" / profile_id / "profile.json"), system)
        if profile_id.endswith("/261103"):
            check_v040_inputs(system, profile_id)

    porter_cls, pack_dir, pack_files, fp_audit, delta_classes = build_reference_pack(
        tools, stock_dir, dex_map, out_dir, edited_methods_by_app)
    porter_pins_doc = build_porter_pins_doc(stock_dir, dex_map, pack_files)
    porter_pins_out = out_dir / "porter-pins.json"
    write_json(porter_pins_out, porter_pins_doc)
    return {
        "pass": True,
        "vehicle_checks": "pending",
        "pack_dir": str(pack_dir),
        "porter_pins_path": str(porter_pins_out),
        "pack_sha256": porter_pins_doc["pack_sha256"],
        "file_count": len(pack_files),
        "fp_audit": fp_audit,
        "delta_classes": delta_classes,
        "pack_files": pack_files,
        **_build_v040_pack(tools, stock_dir, additional_stock_dirs["neev040"], out_dir, jni_specs_by_app),
    }


def verify_packs(
    tools: ToolEnv,
    stock_dir: Path,
    dex_map: dict[str, Path],
    out_dir: Path,
    built: dict,
    *,
    additional_stock_dirs: dict[str, Path],
    verify_dalvik: bool = True,
    edited_methods_by_app: dict[str, dict[str, set[str]]] | None = None,
    jni_specs_by_app: dict[str, dict] | None = None,
) -> dict:
    """Replay both packs on every stock system of their firmware, all vehicles side by side."""
    from build_neev040 import checked_pack
    import port_neev040_apps as pna
    from port_neev040_reflection import V040_PHONE_LAYOUT, verify_navi, verify_phone

    pins = read_json(out_dir / "porter-pins.json")
    require(pins["pack_sha256"] == built["pack_sha256"], "V039 pack differs from its build receipt")
    porter_cls, pack_dir = checked_pack(out_dir, pins)
    work040 = out_dir.parent / "neev040-port"
    pins040 = read_json(work040 / "porter-pins.json")
    porter_cls040, pack_dir040 = checked_pack(work040 / "ref040", pins040)
    require(pins040["pack_sha256"] == built["v040_pack_sha256"], "V040 pack differs from its build receipt")
    dex_map040 = {app: work040 / "dex" / (app + ".dex") for app in PORTER_APPS}

    v040 = _v040_targets(additional_stock_dirs)
    v039 = {"neev": stock_dir, **{key: value for key, value in additional_stock_dirs.items() if key not in v040}}
    layouts = {**{model: 139 if model == "ceev" else 39 for model in v039},
               **{model: V040_PHONE_LAYOUT[model] for model in v040}}
    pna.compile_neev040_classes(tools.java, tools.smali_cp)  # 차종들이 함께 쓰므로 먼저 한 번 컴파일한다.

    # Each vehicle owns its own output. Keep the NEEV byte comparison and every
    # foreign Dalvik check identical regardless of the number of workers.
    def check039(model, system):
        dest = out_dir / f"verify-{model}"
        report = verify_porter_serve(
            tools, porter_cls, pack_dir, system, PORTER_APPS, dest,
            expected_dex_map=dex_map if model == "neev" else None,
            require_identical=model == "neev",
            verify_dalvik=verify_dalvik,
            ref_edited_methods_by_app=edited_methods_by_app,
            jni_specs_by_app=jni_specs_by_app,
            checks=checks,
        )
        verify_phone((dest / "PhoneProjection.rebuilt.dex").read_bytes(), layout=layouts[model])
        return report

    def check040(model, system):
        dest = out_dir / f"verify-{model}"
        report = verify_porter_serve(
            tools, porter_cls040, pack_dir040, system, PORTER_APPS, dest,
            expected_dex_map=dex_map040 if model == "neev040" else None,
            require_identical=model == "neev040", jni_specs_by_app=jni_specs_by_app,
            checks=checks,
        )
        verify_phone((dest / "PhoneProjection.rebuilt.dex").read_bytes(), layout=layouts[model])
        verify_navi((dest / "HKMC_Navi_ExSL.rebuilt.dex").read_bytes())
        return {**report, "pack_sha256": pins040["pack_sha256"]}

    jobs = _resolve_vehicle_jobs()
    # 스레드가 도는 중에 fork하면 멈출 수 있으므로 모든 OS에서 새 프로세스를 띄운다.
    with (ProcessPoolExecutor(max_workers=jobs, mp_context=multiprocessing.get_context("spawn")) as checks,
          ThreadPoolExecutor(max_workers=jobs) as pool):
        collect = [_replay_targets(pool, out_dir, v039, layouts, "neev", check039),
                   _replay_targets(pool, out_dir, v040, layouts, "neev040", check040)]
        verified = {name: report for reports in collect for name, report in reports().items()}

    receipt = {
        **{key: value for key, value in built.items()
           if key not in ("vehicle_checks", "seconds") and not key.startswith("v040_")},
        **verified,
        **{key: value for key, value in built.items() if key.startswith("v040_")},
        "file_count_by_firmware": {"v039": 28, "v040": len(pins040["files"])},
        "total_files": 28 + len(pins040["files"]),
        "v040_pack_files": {path: {"bytes": row["size"], "sha256": row["sha256"]}
                             for path, row in pins040["files"].items()},
    }
    write_json(out_dir / "porter-receipt.json", receipt)
    return receipt
