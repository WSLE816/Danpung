# SPDX-License-Identifier: GPL-3.0-or-later
"""Build the Rust DEX porter, then compare its installed bytes with Java.

Compilation consumes two NEEV reference systems and Danpung source edits.
The verifier alone receives the Java porter's separate per-vehicle outputs.
"""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tomllib

from .patch_source import APPS, compile_rules, require

ROOT = Path(__file__).resolve().parents[2]
MANIFEST = ROOT / "src/kr-livepatch/dex-porter/Cargo.toml"
TARGET = "armv7-unknown-linux-musleabi"
TOOL = "bin/lp-dex-porter"
INDEX = "files/dex-native/SHA256SUMS"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def compile_binary(work: Path, *, stamp: str | None = None) -> Path:
    """Build the host compiler first. Bind the target ELF to all fourteen rules."""
    require(sys.platform == "linux", "ARM cross-build requires Linux")
    target = work / "cargo"
    env = dict(os.environ, CARGO_TARGET_DIR=str(target))
    env.pop("RUSTFLAGS", None)
    env.pop("CARGO_ENCODED_RUSTFLAGS", None)
    env.pop("DANPUNG_DEX_STAMP", None)
    cargo = ["cargo", "build", "--locked", "--offline", "--release", "--manifest-path", MANIFEST]
    if stamp is None:
        subprocess.run([*cargo, "--features", "tools"], check=True, env=env, timeout=600)
        return target / "release/lp-dex-porter"
    env["DANPUNG_DEX_STAMP"] = stamp
    rustc = subprocess.check_output(["rustc", "-vV"], text=True)
    host, = [line.split()[1] for line in rustc.splitlines() if line.startswith("host: ")]
    sysroot = Path(subprocess.check_output(["rustc", "--print", "sysroot"], text=True).strip())
    linker = sysroot / "lib/rustlib" / host / "bin/rust-lld"
    require(linker.is_file(), "rust-lld missing")
    env["CARGO_TARGET_ARMV7_UNKNOWN_LINUX_MUSLEABI_LINKER"] = str(linker)
    env["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join([
        "-Clinker-flavor=ld.lld", "-Clink-self-contained=yes", "-Ctarget-feature=+crt-static",
        "-Crelocation-model=static", "-Clink-arg=--build-id=none", "-Clink-arg=-z",
        "-Clink-arg=noexecstack", "--remap-path-prefix=" + str(ROOT) + "=/danpung",
        "--remap-path-prefix=" + str(Path.home()) + "=/home/build",
    ])
    subprocess.run([*cargo, "--target", TARGET], check=True, env=env, timeout=600)
    return target / TARGET / "release/lp-dex-porter"


def build(tools, work, stocks, packs):
    """Only the package subtree will be installed. Do not copy the compiler."""
    work.mkdir(parents=True, exist_ok=False)
    host = compile_binary(work)
    package = work / "package"
    (package / "bin").mkdir(parents=True)
    rules = compile_rules(host, stocks, packs, package / "files/dex-native", tools.java, tools.smali_cp)
    members = {p.relative_to(package).as_posix(): sha(p.read_bytes())
               for p in package.rglob("*") if p.is_file()}
    require(len(members) == 14, "incomplete native DEX recipe set")
    rows = "".join(f"{members[n]}  {n}\n" for n in sorted(members)).encode("ascii")
    version = tomllib.loads(MANIFEST.read_text(encoding="utf-8"))["package"]["version"]
    stamp = f"DANPUNG-DNP1|{version}|{sha(rows)}"
    arm = compile_binary(work, stamp=stamp)
    data = arm.read_bytes()
    require(data.count(stamp.encode("ascii")) == 1, "missing or duplicate rule binding")
    (package / TOOL).write_bytes(data)
    members[TOOL] = sha(data)
    index = f"{members[TOOL]}  {TOOL}\n".encode("ascii") + rows
    (package / INDEX).write_bytes(index)
    result = {"sha256": {**members, INDEX: sha(index)}, "edits": rules}
    (work / "build.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n", encoding="ascii")
    return package


def _verified_recipes(run, reference, label):
    """Determine the expected recipe without consulting a product label."""
    require(reference.startswith(b"dex\n035\0"), f"Bad Java reference {label}")
    matched = []
    output = None
    for candidate in ("V039", "V040"):
        result = run(candidate)
        if result.returncode == 0:
            require(result.stdout == reference and not result.stderr,
                    f"Rust/Java mismatch {label} {candidate}")
            matched.append(candidate)
            output = result.stdout
        else:
            # A killed QEMU, I/O trace or partially emitted DEX is never a negative match.
            require(result.returncode == 1 and not result.stdout and result.stderr.startswith(b"dex-porter: "),
                    f"Failed native probe {label} {candidate}: {result.stderr[-500:]!r}")
    require(matched, f"No compatible recipe for {label}")
    return matched, output


def compare(members, profiles, java_root, work, qemu):
    """Check the actual USB's ARM ELF and native rules directly on stock ODEX."""
    from package_format import OFFICIAL_PROFILES
    require(len(profiles) == len(OFFICIAL_PROFILES)
            and {p[0] for p in profiles} == set(OFFICIAL_PROFILES), "all stock profiles required")
    work.mkdir(parents=True, exist_ok=False)
    for name in (TOOL, INDEX, "files/lp/manifest-dex.txt"):
        dest = work / name
        dest.parent.mkdir(exist_ok=True, parents=True)
        dest.write_bytes(members[name])
    for generation in ("V039", "V040"):
        for app in APPS:
            name = f"files/dex-native/{generation}/{app}.dnp"
            dest = work / name
            dest.parent.mkdir(exist_ok=True, parents=True)
            dest.write_bytes(members[name])
    (work / TOOL).chmod(0o755)

    def run(task):
        (key, system, profile), app = task
        gen = profile["stock_product"].split(".")[3]
        src = system / "app" / (app + ".odex")
        stock_sha = sha(src.read_bytes())
        require(stock_sha == profile["stock"]["app/" + src.name]["sha256"], f"changed stock {key}/{app}")
        # Never pass the reference path, bytes, hash or profile to the ARM tool.
        ref = (java_root / ("verify-" + key) / (app + ".rebuilt.dex")).read_bytes()

        def forced(candidate):
            return subprocess.run([qemu, work / TOOL, "verify", app, candidate, src, system / "framework"],
                                  cwd=work, capture_output=True, timeout=240)

        matched, dex = _verified_recipes(forced, ref, f"{key}/{app}")
        expected = "both" if len(matched) == 2 else matched[0]
        probe = "V038" if gen == "V039" else "V041"
        chosen = {}
        # Change only field 4. Do not rewrite a product/model with a similar name.
        fields = profile["stock_product"].split(".")
        for label in dict.fromkeys((gen, "V039", "V040", probe)):
            fields[3] = label
            product = ".".join(fields)
            trial = subprocess.run([qemu, work / TOOL, "verify-product", app, product, src, system / "framework"],
                                   cwd=work, capture_output=True, timeout=240)
            expected_line = f"dex-porter app={app} gen={label} recipe={expected}\n".encode("ascii")
            require(trial.returncode == 0 and trial.stdout == dex and trial.stderr == expected_line,
                    f"Native product probe {key}/{app} {label}: {trial.stderr[-500:]!r}")
            chosen[label] = expected
        restored = work / ("restored-" + key) / (app + ".dex")
        restored.parent.mkdir(exist_ok=True)
        restored.write_bytes(dex)
        rules = {g: sha(members[f"files/dex-native/{g}/{app}.dnp"]) for g in matched}
        return key, app, {"bytes": len(ref), "stock_sha256": stock_sha, "dex_sha256": sha(dex),
                          "rule_sha256": rules[gen if gen in rules else matched[0]], "matched_rules": rules,
                          "synthetic_generation": probe, "selected_recipe": expected, "product_probes": chosen}

    with ThreadPoolExecutor(max_workers=min(6, os.cpu_count() or 1)) as pool:
        results = list(pool.map(run, [(p, a) for p in profiles for a in APPS]))
    report = {k: {a: v for key, a, v in results if k == key} for k, _, _ in profiles}
    return {"arm_sha256": sha(members[TOOL]), "index_sha256": sha(members[INDEX]),
            "java_matches": len(results), "profiles": report}
