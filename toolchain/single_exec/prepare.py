"""Extract verified r4 test inputs for the single-exec experiment. Never creates an installer."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "tools"), str(ROOT / "toolchain/chain")]
import package_format as fmt
from porter_stage import _vehicle_input_digest
from select_install import _shared
from vehicle_port import delta_result, relative_file

COMMIT = "24de25bea0f555fe628b21ab9a2d4cd16f7c9780"
# This experiment is bound to the archived r4 inputs and their original cohort.
R4_PROFILES = {key: fmt.OFFICIAL_PROFILES[key] for key in (
    "neev", "ax1", "nx4", "ceev", "neev040", "ax1040", "nx4040", "cvev040",
)}
ARCHIVES = {
    "fast": "ef0728c2660faf7267206cf286f6f31756f5309cad54d82985d5accd08dfe6e7",
    "universal": "3ecc094b59a0274c629ef14e6ae84e863130154a222d600c452fd02f4fd5b7f0",
}
# The experiment changes the checkout, so verify the archived proofs by exact
# digest instead of rebinding these historical trials to the current source.
PROOFS = {
    "chain-receipt.json": "7b71826ac167dfdeafbe8f21f4703fff8c74ce3e112d1a9cc9948e7d9f95eb90",
    "cp-history-receipt-fast.json": "c18e31b5e6bd982b3da062eb54c0dede55b670490331844edac0f6d4aa8ccfca",
    "cp-history-receipt-universal.json": "b134b159be398f1b34608afc07c790870bf40c1cb0fbb09b78dbc69bc7716ea1",
}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def proof(bundle, name):
    raw = relative_file(bundle, name).read_bytes()
    require(fmt.sha256(raw) == PROOFS[name], "r4 receipt mismatch")
    return json.loads(raw)


def inputs(bundle):
    chain = proof(bundle, "chain-receipt.json")
    stages = chain["stages"]
    pkg = stages["package"]
    require(chain["commit"] == COMMIT and chain["universal_test"] and chain["with_fast_test"]
            and chain["qemu_arm_verified"] and all(s["pass"] for s in stages.values())
            and pkg["cp_history"] == "passed"
            and pkg["fast_matches_universal"] == {k: list(fmt.PORTER_APPS) for k in R4_PROFILES},
            "incomplete paired chain")
    members, shared = {}, {}
    for variant, expected in ARCHIVES.items():
        name = f"Danpung_0.9.9-r4_{variant.capitalize()}_Test_Install.zip"
        raw = relative_file(bundle, name).read_bytes()
        require(fmt.sha256(raw) == expected == pkg["install_zips"][variant]["sha256"],
                f"wrong r4 {variant} ZIP")
        outer = fmt.read_zip(raw)
        receipt = json.loads(outer["BUILD_RECEIPT.json"])
        cp = proof(bundle, f"cp-history-receipt-{variant}.json")
        for doc in (receipt, cp):
            require(all(doc[field] == COMMIT for field in ("commit", "product_commit", "test_commit"))
                    and doc["package_variant"] == variant and doc["build_tier"] == "fast-test",
                    "wrong r4 trial identity")
        require(cp["status"] == "PASS" and cp["strict_all_engines"] and cp["archive_sha256"] == expected
                and not any(cp[k] for k in ("missing", "skipped", "failed", "binding_violations", "trace_errors")),
                "incomplete CP proof")
        inner = outer["packages/danpung.zip"]
        files = fmt.read_zip(inner)
        require(receipt["version"] == "0.9.9-r4" and receipt["qemu_arm_verified"]
                and receipt["dex_engine"] == ("exec" if variant == "fast" else "dex")
                and receipt["package_sha256"] == fmt.sha256(inner)
                and receipt["members"] == {k: fmt.sha256(v) for k, v in files.items()}
                and receipt["payload_sha256"] == fmt.payload_sha256(files) == cp["payload_sha256"],
                "inconsistent r4 members")
        members[variant] = files
        shared[variant] = _shared(receipt)
    require(shared["fast"] == shared["universal"], "different common components")
    return members["fast"], members["universal"], stages["porter-fp"]


def packs(universal, fp):
    require(fmt.porter_pack_index(universal) == universal[fmt.PORTER_PACK_INDEX], "pack index")
    result = {}
    for generation, key in (("V039", "pack_files"), ("V040", "v040_pack_files")):
        prefix = "files/porter-" + generation.lower() + "/"
        expected = {f"{folder}/{app}.{ext}" for app in fmt.PORTER_APPS for folder, ext in
                    (("fp", "ids"), ("fp", "zip"), ("ref", "res"), ("delta", "delta"))}
        require(set(fp[key]) == expected, "unexpected pack member list")
        for rel in sorted(expected):
            data = universal[prefix + rel]
            require(fp[key][rel] == {"sha256": fmt.sha256(data), "bytes": len(data)}, "pack digest")
            result[f"pack/{generation}/{rel}"] = data
    return result


def deltas(fast):
    indexed = {}
    for row in fmt.lp_table_rows(fast):
        kind, app, source, target, name, digest = row.split("|")
        require(kind == "odex" and app in fmt.PORTER_APPS and (app, source) not in indexed, "Fast table")
        data = fmt.read_fast_delta(fast, name)
        require(data.startswith(b"LPD1") and data[8:24].hex() == source
                and data[28:44].hex() == target and fmt.sha256(data) == digest, "LPD1 digest")
        indexed[app, source] = data
    require(len(indexed) == 41, "Fast row count")
    return indexed


def components(bundle: Path, vault: Path):
    """Verify and assemble all payloads in memory, without writing to the vault."""
    fast, universal, fp = inputs(bundle)
    files = packs(universal, fp)
    rows = deltas(fast)
    apps, frameworks = [], []
    for key, profile in R4_PROFILES.items():
        generation = "V040" if key.endswith("040") else "V039"
        system = relative_file(vault / "stock", profile + "/system")
        report = fp["verify_" + key]
        fw = system / "framework"
        require(not fw.is_symlink() and not any(p.is_symlink() for p in fw.iterdir()), "framework link")
        for app in fmt.PORTER_APPS:
            for ext in ("apk", "odex"):
                relative_file(system, f"app/{app}.{ext}")
        require(report["pass"] and _vehicle_input_digest(system) == report["input_digest"],
                f"{key} stock does not match the verified chain")
        for app in fmt.PORTER_APPS:
            stock = (system / "app" / (app + ".odex")).read_bytes()
            apk = (system / "app" / (app + ".apk")).read_bytes()
            delta = rows[app, fmt.md5(stock)]
            dex = delta_result(stock, delta)
            output = fmt.sha256(dex)
            require(dex.startswith(b"dex\n035\0") and output == report["apps"][app]["rebuilt_dex_sha256"],
                    f"{key} {app} differs from Universal")
            source = fmt.sha256(stock)
            files[f"fast/{app}/{source}.lpd"] = delta
            apps.append(("app", key, generation, app, source, fmt.sha256(apk), output))
        for path in sorted(fw.iterdir()):
            if path.is_file():
                require(re.fullmatch(r"[A-Za-z0-9._-]+", path.name), "unexpected framework name")
                frameworks.append(("fw", key, path.name, fmt.sha256(path.read_bytes())))

    require(len(files) == 97 and len(apps) == 56 and len(frameworks) == 344, "incomplete r4 inputs")
    entries = [("file", name, fmt.sha256(data)) for name, data in sorted(files.items())]
    catalog = "".join("\t".join(row) + "\n" for row in entries + apps + frameworks).encode("utf-8")
    return files, catalog, {"file": len(entries), "app": len(apps), "fw": len(frameworks),
                            "sha256": fmt.sha256(catalog)}


def prepare(bundle: Path, vault: Path, out: Path):
    if out.exists() or out.is_symlink():
        raise FileExistsError("new output directory required")
    require(not any(out.resolve().is_relative_to(p.resolve()) for p in (bundle, vault / "stock")),
            "output inside input")
    files, catalog, counts = components(bundle, vault)
    # Only publish a catalog after every input was checked and all payloads were written.
    out.mkdir(parents=True, exist_ok=False)
    for name, data in files.items():
        dest = out / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        with dest.open("xb") as stream:
            stream.write(data)
    with (out / "catalog.tsv").open("xb") as stream:
        stream.write(catalog)
    return counts


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    for arg in ("bundle", "vault", "out"):
        cli.add_argument("--" + arg, type=Path, required=True)
    try:
        print(json.dumps(prepare(**vars(cli.parse_args())), sort_keys=True))
    except (OSError, KeyError, ValueError) as exc:
        cli.exit(1, f"Preparation failed: {exc if type(exc) is ValueError else type(exc).__name__}\n")
