"""NEMESIS 1.17.2 (version=1.3) engine=dex fingerprint pack stage (`porter pack --fp` & `porter serve`).

Compiles the vendored AGPL-3.0 `toolchain/chain/porter/` sources using ToolEnv's JDK 17 +
smali/baksmali/dexlib2 2.5.2 classpath, normalizes stock & patched DEXes via API 17 round-trip,
generates deterministic `files/porter/{fp,delta,ref}/*` packs (28 files for 7 apps), audits
`fp/*.zip` for zero OEM opcode leaks, and verifies `porter serve` on NEEV V039 (`7/7 R ok
identical`, `canon_smali_diff=0`) and Casper AX1 / Tucson NX4 V039 (`7/7 R ok`, `conflicts=0`).

GPL-3.0-or-later (invokes vendored AGPL-3.0 NEMESIS 1.17.2 porter).
"""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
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
    PROFILE_DIR,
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
    smali_a,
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


def _smali_a17(tools: ToolEnv, smali_dir: Path, out_dex: Path, log_path: Path) -> None:
    smali_a(tools, smali_dir, out_dex, log_path, api=17)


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


def _canon_smali_text(text: str) -> str:
    """Canonicalize smali text identically to NEMESIS porter Smali.canon() + CONST_NOTE stripping."""
    cleaned = CONST_NOTE_RE.sub(r"\1", text)
    out = []
    for line in cleaned.splitlines():
        s = line.strip()
        if not s or s.startswith("#") or s.startswith(SMALI_DEBUG_PREFIXES):
            continue
        out.append(s)
    return "\n".join(out)


def _canon_smali_tree(tools: ToolEnv, dex_path: Path, out_dir: Path) -> dict[str, str]:
    if out_dir.exists():
        shutil.rmtree(out_dir)
    _baksmali_d17(tools, dex_path, out_dir, out_dir.parent / f"{out_dir.name}.log")
    tree: dict[str, str] = {}
    for p in sorted(out_dir.rglob("*.smali")):
        rel = p.relative_to(out_dir).as_posix()
        tree[rel] = _canon_smali_text(p.read_text(encoding="utf-8"))
    shutil.rmtree(out_dir)
    return tree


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
) -> dict:
    """Run `porter.Main serve` exactly as NEMESIS 1.17.2 livepatch.c does and verify outputs."""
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
                jni = dv.verify_jni_bindings(rebuilt_dex, jni_specs.get(app, {}), stock_dex=stock_odex)

                canon_diff = None
                if expected_dex_map and app in expected_dex_map:
                    got_tree = _canon_smali_tree(tools, rebuilt_path, work_dir / f"{app}-got-smali")
                    exp_tree = _canon_smali_tree(tools, expected_dex_map[app], work_dir / f"{app}-exp-smali")
                    diff_keys = sorted(
                        (set(got_tree) ^ set(exp_tree))
                        | {k for k in set(got_tree) & set(exp_tree) if got_tree[k] != exp_tree[k]}
                    )
                    canon_diff = len(diff_keys)
                    require(canon_diff == 0, f"canon_smali_diff={canon_diff} for {app}: {diff_keys[:5]}")

                results[app] = {
                    "reply": reply_line,
                    "conflicts": conflicts,
                    "refs_differ": refs_differ,
                    "renames": renames,
                    "dz_sha256": sha256_file(dz_out),
                    "rebuilt_dex_sha256": sha256_bytes(rebuilt_dex),
                    "jni_bindings": jni,
                    **({"canon_smali_diff": canon_diff} if canon_diff is not None else {}),
                }
        finally:
            if proc.stdin is not None:
                proc.stdin.close()
            if proc.stdout is not None:
                proc.stdout.close()
            proc.wait(timeout=60)

    require(proc.returncode == 0, f"porter serve exited with rc={proc.returncode} (see {stderr_log})")

    dalvik_summary: dict[str, dict] | None = None
    if verify_dalvik:
        pool = dv.build_framework_pool(fw_dir)
        dalvik_summary = {}
        for app in apps:
            rebuilt_path = work_dir / f"{app}.rebuilt.dex"
            stock_odex = app_dir / f"{app}.odex"
            cls_map: dict[str, str] = {}
            mem_map: dict[tuple[str, str], str] = {}
            names_files = sorted(names_cache_dir.glob(f"{app}.*.names"))
            if names_files:
                cls_map, mem_map = _parse_names_file(names_files[0])
            mapped_edited = _map_edited_methods(
                (ref_edited_methods_by_app or {}).get(app, {}), cls_map, mem_map
            )
            diff_edited = _diff_target_edited_methods(
                tools, porter_cls_dir, stock_odex, fw_dir, app_dir, rebuilt_path, work_dir / f"{app}-diff"
            )
            union_edited: dict[str, set[str]] = {}
            for src_map in (mapped_edited, diff_edited):
                for cdesc, msigs in src_map.items():
                    union_edited.setdefault(cdesc, set()).update(msigs)
            require(
                any(union_edited.values()) or added_by_app[app],
                f"dalvik_verify: expected edited methods or added classes for {app}",
            )
            dv_rep = dv.verify_dex(
                rebuilt_path,
                pool,
                stock_odex_path=stock_odex,
                edited_methods=union_edited,
                added_classes=added_by_app[app],
                fail_on_error=True,
            )
            dalvik_summary[app] = {
                "pass": dv_rep["pass"],
                "names_cache_used": bool(names_files),
                "mapped_edited_methods": sum(len(v) for v in mapped_edited.values()),
                "diff_edited_methods": sum(len(v) for v in diff_edited.values()),
                "edited_methods_checked": sum(len(v) for v in union_edited.values()),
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
    existing_pins_path: Path | None = None,
) -> dict:
    """Build canonical `porter-pins.json` binding 28 pack files + 7 reference DEXes + PACKAGE_VERSION."""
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
    locked: dict[str, str] = {"0.9.4": "legacy-lpd-pre-porter-0.9.4"}
    if existing_pins_path is not None and existing_pins_path.is_file():
        old_locked = read_json(existing_pins_path).get("locked_package_versions", {})
        if isinstance(old_locked, dict):
            locked.update({str(k): str(v) for k, v in old_locked.items()})
    locked[fmt.PACKAGE_VERSION] = pack_sha
    from cp_history_check import backend_digest
    return {
        "schema": 1,
        "profile_id": PROFILE_ID,
        "package_version": fmt.PACKAGE_VERSION,
        "backend_sources_sha256": backend_digest(),
        "porter_sources_sha256": porter_sources_sha256(),
        "pack_sha256": pack_sha,
        "locked_package_versions": locked,
        "reference_dex": ref_dex,
        "files": files_map,
    }


def _can_reuse_committed_app(
    app: str,
    stock_odex: Path,
    patched_dex: Path,
    committed_pack: Path,
    pins: dict,
    *,
    current_porter_sha: str | None = None,
) -> bool:
    """커밋된 porter 팩에서 해당 앱 4파일의 포터 소스·순정·패치 DEX·팩 SHA-256이 모두 일치하는지 검증한다."""
    cur_porter = porter_sources_sha256() if current_porter_sha is None else current_porter_sha
    pinned_porter = pins.get("porter_sources_sha256")
    if not isinstance(pinned_porter, str) or pinned_porter != cur_porter:
        return False
    ref_row = pins.get("reference_dex", {}).get(app)
    files_pins = pins.get("files", {})
    if not isinstance(ref_row, dict) or not isinstance(files_pins, dict):
        return False
    if sha256_file(stock_odex) != ref_row.get("stock_sha256"):
        return False
    if sha256_file(patched_dex) != ref_row.get("output_sha256"):
        return False
    for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
        src = committed_pack / rel
        meta = files_pins.get(rel)
        if not src.is_file() or not isinstance(meta, dict):
            return False
        if sha256_file(src) != meta.get("sha256"):
            return False
    return True


def build_reference_pack(
    tools,
    stock_dir,
    dex_map,
    out_dir,
    edited_methods_by_app,
    *,
    firmware="260902",
    allow_committed_reuse: bool = False,
):
    out_dir.mkdir(parents=True)
    ensure_case_sensitive_dir(out_dir)

    porter_cls = compile_porter(tools, out_dir / "porter-build")
    cp = os.pathsep.join([str(porter_cls), tools.smali_cp])

    u_dir = out_dir / "universal"
    pack_dir = out_dir / "pack"
    fw_dir = stock_dir / "framework"
    app_dir = stock_dir / "app"
    (pack_dir / "fp").mkdir(parents=True, exist_ok=True)
    (pack_dir / "delta").mkdir(parents=True, exist_ok=True)
    (pack_dir / "ref").mkdir(parents=True, exist_ok=True)

    reused_apps: set[str] = set()
    if allow_committed_reuse and firmware == "260902":
        committed_pins_path = PROFILE_DIR / "porter-pins.json"
        committed_pack = PROFILE_DIR / "porter"
        if committed_pins_path.is_file() and committed_pack.is_dir():
            committed_pins = read_json(committed_pins_path)
            cur_porter_sha = porter_sources_sha256()
            for app in PORTER_APPS:
                if _can_reuse_committed_app(
                    app, app_dir / f"{app}.odex", dex_map[app], committed_pack, committed_pins,
                    current_porter_sha=cur_porter_sha,
                ):
                    for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
                        shutil.copyfile(committed_pack / rel, pack_dir / rel)
                    reused_apps.add(app)

    apps_to_build = [app for app in PORTER_APPS if app not in reused_apps]
    if apps_to_build and allow_committed_reuse:
        # fast-test 경로: 메모리 내 Neev040Apps pack-fp로 .smali 디스크 쓰기 없이 바이트 동치 지문 팩을 생성한다.
        import port_neev040_apps as pna

        n040_cls = pna.ensure_neev040_classes(tools.java, tools.smali_cp, tools.cache)
        n040_cp = os.pathsep.join([str(n040_cls), tools.smali_cp])
        run_cmd([
            tools.java, *java_base_opts(), "-Xmx3072m", "-cp", n040_cp,
            "porter.Neev040Apps", "pack-fp", stock_dir, pack_dir,
            *(f"{app}={dex_map[app]}" for app in apps_to_build),
        ], log_path=out_dir / "pack-fp-inmem.log")
    elif apps_to_build:
        (u_dir / "ref" / "stock").mkdir(parents=True, exist_ok=True)
        (u_dir / "ref" / "patched").mkdir(parents=True, exist_ok=True)

        def _build_one_app(app: str) -> None:
            stock_odex = app_dir / f"{app}.odex"
            stock_smali = u_dir / "ref" / "stock" / f"{app}_smali"
            patched_smali = u_dir / "ref" / "patched" / f"{app}_smali"
            norm_work = out_dir / "norm" / app
            norm_work.mkdir(parents=True)

            def _do_deodex() -> None:
                run_cmd([
                    tools.java, *java_base_opts(), "-Xmx2048m", "-cp", cp, "porter.Main", "deodex",
                    stock_odex, stock_smali, fw_dir, app_dir,
                ], log_path=norm_work / "deodex.log")

            def _do_norm_patched() -> None:
                p1 = norm_work / "p1"
                p_dex17 = norm_work / f"{app}.api17.dex"
                _baksmali_d17(tools, dex_map[app], p1, norm_work / "baksmali1.log")
                _smali_a17(tools, p1, p_dex17, norm_work / "smali17.log")
                _baksmali_d17(tools, p_dex17, patched_smali, norm_work / "baksmali2.log")
                shutil.rmtree(p1)
                p_dex17.unlink()

            with ThreadPoolExecutor(max_workers=2) as sub:
                f_deo = sub.submit(_do_deodex)
                f_norm = sub.submit(_do_norm_patched)
                f_deo.result()
                f_norm.result()

            run_cmd([
                tools.java, *java_base_opts(), "-Xmx2048m", "-cp", cp, "porter.Main", "pack", "--fp",
                u_dir, pack_dir, app_dir, app,
            ], log_path=norm_work / "pack-fp.log")
            delta = pack_dir / "delta" / f"{app}.delta"
            delta.write_bytes(compact_injected_smali(delta.read_bytes()))

        with ThreadPoolExecutor(max_workers=min(len(apps_to_build), os.cpu_count() or 1)) as pool:
            list(pool.map(_build_one_app, apps_to_build))

    # 4. Normalize fp/<App>.zip timestamps deterministically & audit zero OEM opcode leaks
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

    # Clean large intermediate smali trees now that pack is built
    if u_dir.exists():
        shutil.rmtree(u_dir)
    if (out_dir / "norm").exists():
        shutil.rmtree(out_dir / "norm")

    return porter_cls, pack_dir, pack_files, fp_audit, delta_classes


def _resolve_vehicle_jobs(raw: str | None = None, *, cpu_count: int | None = None) -> int:
    """Resolve DANPUNG_VEHICLE_JOBS ('auto' or integer 1..4)."""
    value = (os.environ.get("DANPUNG_VEHICLE_JOBS", "1") if raw is None else str(raw)).strip().lower()
    if value == "auto":
        cpus = (os.cpu_count() or 1) if cpu_count is None else int(cpu_count)
        return max(1, min(4, cpus))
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


def _verify_v040_pack(tools, stock039, targets, out_dir, jni_specs_by_app, jobs):
    """Build the V040 pack once, then replay that exact pack through NEMESIS serve."""
    from concurrent.futures import ThreadPoolExecutor
    from build_neev040 import run_port
    from port_neev040_reflection import V040_PHONE_LAYOUT, verify_navi, verify_phone

    work = out_dir.parent / "neev040-port"
    elfs = {name: path for spec in (jni_specs_by_app or {}).values() for name, path in spec.items()}
    built = run_port(tools, stock039, targets["neev040"], out_dir.parent, work,
                     jni_elfs=elfs or None, ref039_dir=out_dir)
    pack_dir = work / "ref040/pack"
    pins_file = work / "porter-pins.json"
    pins = read_json(pins_file)
    dex_map = {app: work / "dex" / (app + ".dex") for app in PORTER_APPS}

    unique_targets: list[tuple[str, Path, str]] = []
    dedup_peers: list[tuple[str, str, str]] = []
    seen_keys: dict[tuple[str, int, bool], str] = {}
    for model, system in targets.items():
        digest = _vehicle_input_digest(system)
        layout = V040_PHONE_LAYOUT[model]
        key = (digest, layout, model == "neev040")
        if key in seen_keys:
            dedup_peers.append((model, seen_keys[key], digest))
        else:
            seen_keys[key] = model
            unique_targets.append((model, system, digest))

    def check(item):
        model, system, digest = item
        dest = out_dir / ("verify-" + model)
        report = verify_porter_serve(
            tools, work / "ref040/porter-build/classes", pack_dir, system, PORTER_APPS, dest,
            expected_dex_map=dex_map if model == "neev040" else None,
            require_identical=model == "neev040", jni_specs_by_app=jni_specs_by_app,
        )
        verify_phone((dest / "PhoneProjection.rebuilt.dex").read_bytes(), layout=V040_PHONE_LAYOUT[model])
        verify_navi((dest / "HKMC_Navi_ExSL.rebuilt.dex").read_bytes())
        report["pack_sha256"] = pins["pack_sha256"]
        report["input_digest"] = digest
        return model, report

    with ThreadPoolExecutor(max_workers=min(jobs, len(unique_targets))) as pool:
        verified_by_model = dict(pool.map(check, unique_targets))
    for peer, lead, digest in dedup_peers:
        verified_by_model[peer] = _clone_verified_vehicle_outputs(
            out_dir / ("verify-" + lead),
            out_dir / ("verify-" + peer),
            verified_by_model[lead],
            lead_model=lead,
            input_digest=digest,
        )
    verified = {"verify_" + model: verified_by_model[model] for model in targets}
    return {
        **verified,
        "v040_pack_dir": str(pack_dir), "v040_porter_pins_path": str(pins_file),
        "v040_pack_sha256": pins["pack_sha256"], "v040_delta_classes": built["delta_classes"],
        "file_count_by_firmware": {"v039": 28, "v040": len(pins["files"])},
        "total_files": 28 + len(pins["files"]),
        "v040_pack_files": {path: {"bytes": row["size"], "sha256": row["sha256"]}
                             for path, row in pins["files"].items()},
    }


def run_porter_fp(
    tools: ToolEnv,
    stock_dir: Path,
    dex_map: dict[str, Path],
    out_dir: Path,
    *,
    additional_stock_dirs: dict[str, Path],
    verify_dalvik: bool = True,
    edited_methods_by_app: dict[str, dict[str, set[str]]] | None = None,
    jni_specs_by_app: dict[str, dict] | None = None,
    fast_only: bool = False,
) -> dict:
    """Verify the same 28-file pack against every stock target used by this build."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh porter-fp directory required: {out_dir}")
    require(set(dex_map) == set(PORTER_APPS), f"porter-fp requires all 7 apps, got {sorted(dex_map)}")
    from v040_inputs import check_v040_inputs
    expected = {"ax1", "nx4", "ceev"} if fast_only else set(fmt.OFFICIAL_PROFILES) - {"neev"}
    require(set(additional_stock_dirs) == expected, f"porter-fp requires stock targets {sorted(expected)}")
    for model, system in additional_stock_dirs.items():
        profile_id = fmt.OFFICIAL_PROFILES[model]
        vp.check_stock(read_json(ROOT / "profiles" / profile_id / "profile.json"), system)
        if profile_id.endswith("/261103"):
            check_v040_inputs(system, profile_id)

    porter_cls, pack_dir, pack_files, fp_audit, delta_classes = build_reference_pack(
        tools, stock_dir, dex_map, out_dir, edited_methods_by_app)
    # Each vehicle owns its own output. Keep the NEEV byte comparison and every
    # foreign Dalvik check identical regardless of the number of workers.
    from concurrent.futures import ThreadPoolExecutor

    def check_vehicle(item):
        model, system, digest = item
        result = verify_porter_serve(
            tools, porter_cls, pack_dir, system, PORTER_APPS, out_dir / f"verify-{model}",
            expected_dex_map=dex_map if model == "neev" else None,
            require_identical=model == "neev",
            verify_dalvik=verify_dalvik,
            ref_edited_methods_by_app=edited_methods_by_app,
            jni_specs_by_app=jni_specs_by_app,
        )
        from port_neev040_reflection import verify_phone
        verify_phone((out_dir / f"verify-{model}/PhoneProjection.rebuilt.dex").read_bytes(),
                     layout=139 if model == "ceev" else 39)
        result["input_digest"] = digest
        return model, result

    v040 = {key: value for key, value in additional_stock_dirs.items()
            if fmt.OFFICIAL_PROFILES[key].endswith("/261103")}
    targets = [("neev", stock_dir), *((key, value) for key, value in additional_stock_dirs.items() if key not in v040)]
    unique_targets: list[tuple[str, Path, str]] = []
    dedup_peers: list[tuple[str, str, str]] = []
    seen_keys: dict[tuple[str, int, bool], str] = {}
    for model, system in targets:
        digest = _vehicle_input_digest(system)
        layout = 139 if model == "ceev" else 39
        key = (digest, layout, model == "neev")
        if key in seen_keys:
            dedup_peers.append((model, seen_keys[key], digest))
        else:
            seen_keys[key] = model
            unique_targets.append((model, system, digest))

    jobs = _resolve_vehicle_jobs()
    with ThreadPoolExecutor(max_workers=min(jobs, len(unique_targets))) as pool:
        results_by_model = dict(pool.map(check_vehicle, unique_targets))
    for peer, lead, digest in dedup_peers:
        results_by_model[peer] = _clone_verified_vehicle_outputs(
            out_dir / f"verify-{lead}",
            out_dir / f"verify-{peer}",
            results_by_model[lead],
            lead_model=lead,
            input_digest=digest,
        )
    neev_verify = results_by_model["neev"]
    foreign_results = {f"verify_{model}": results_by_model[model] for model, _ in targets[1:]}

    porter_pins_doc = build_porter_pins_doc(
        stock_dir, dex_map, pack_files, existing_pins_path=PROFILE_DIR / "porter-pins.json"
    )
    porter_pins_out = out_dir / "porter-pins.json"
    write_json(porter_pins_out, porter_pins_doc)
    if v040:
        foreign_results.update(_verify_v040_pack(tools, stock_dir, v040, out_dir, jni_specs_by_app, jobs))

    receipt = {
        "pass": True,
        "pack_dir": str(pack_dir),
        "porter_pins_path": str(porter_pins_out),
        "pack_sha256": porter_pins_doc["pack_sha256"],
        "file_count": len(pack_files),
        "fp_audit": fp_audit,
        "delta_classes": delta_classes,
        "pack_files": pack_files,
        "verify_neev": neev_verify,
        **foreign_results,
    }
    write_json(out_dir / "porter-receipt.json", receipt)
    return receipt
