# SPDX-License-Identifier: GPL-3.0-or-later
"""Build the read-only support index for the input column of the LivePatch table."""
import argparse
from collections import defaultdict
import json
from pathlib import Path
import re
import sys

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

if __package__:
    from .package_format import OFFICIAL_PROFILES
else:
    from package_format import OFFICIAL_PROFILES

ROOT = Path(__file__).resolve().parents[1]
DESTINATION = ROOT / "src/d-native/crates/d-core/src/ctl/livepatch/integrity/references.rs"
REFERENCE_FILES = (
    ("aa_receiver", "lib/libautoreceiver_infobank.so"),
    ("gpm", "app/HKMC_GPM.odex"),
    ("phone_projection", "app/PhoneProjection.odex"),
    ("iap2", "app/Iap2ServerApp.odex"),
    ("dipo", "app/HKMC_DiPO.odex"),
    ("navi", "app/HKMC_Navi_ExSL.odex"),
    ("bluetooth", "app/Bluetooth.odex"),
    ("bt_settings", "app/HKMC_BtSettings.odex"),
    ("iap2_session", "lib/libiap2session.so"),
    ("cp_core", "lib/libCarPlayCore.so"),
    ("cp_audio", "lib/libCarPlayAudio.so"),
    ("cp_utils", "lib/libCarPlayUtils.so"),
    ("feature", "onebin/{model}/featurexml.cfg"),
)


def profiles():
    for key in OFFICIAL_PROFILES.values():
        ref = json.loads((ROOT / "profiles" / key / "profile.json").read_bytes())
        model, _, _, version, _, _ = ref["stock_product"].split(".")
        if (not re.fullmatch(r"[A-Z0-9]{2,16}", model) or not re.fullmatch(r"V[0-9]{3}", version)
                or ref["model"] != model.lower() + "_kr"
                or not ref["selectors"] or ref["stock_product"] not in ref["selectors"]
                or any(not re.fullmatch(r"[A-Z0-9_.]{10,64}", name) for name in ref["selectors"])):
            raise ValueError(f"unsupported reference label for {key}")
        yield model + "." + version, ref


def reference_source() -> str:
    """The table identifies complete inputs, including ODEX headers. It carries no runtime authority."""
    records = list(profiles())
    lines = [
        "// SPDX-License-Identifier: GPL-3.0-or-later",
        "// Generated with python -I -B tools/stock_references.py --write.",
        "// Diagnostic labels only. These do not select or authorize any patch.",
        "pub(super) struct Reference {",
        "    pub(super) field: &'static str,",
        "    pub(super) target: &'static str,",
        "    pub(super) groups: &'static [(&'static str, &'static str)],",
        "}",
        "",
        "#[rustfmt::skip]",
        "pub(super) const VEHICLES: &[(&str, &str, &[&str])] = &[",
    ]
    # 1.18 retains an untouched converter in place. Only identical qualified images
    # can be recognised without a LivePatch table row. A forwarded codec is excluded.
    retained = set()
    for label, ref in records:
        info = ref["stock"]["lib/libCarPlayUtils.so"]
        row, = (p for p in ref["patches"] if p["target"] == "/system/lib/libCarPlayUtils.so")
        if (row.get("native_recipe") == "carplay-utils-converter"
                and row["stock_md5"] == row["out_md5"] == info["md5"]
                and info["sha256"] == row["output_sha256"]):
            if (not re.fullmatch(r"[0-9a-f]{64}", info["sha256"])
                    or not 0 < info["size"] <= 4 * 1024 * 1024):
                raise ValueError(f"invalid converter reference for {label}")
            retained.add((info["md5"], info["sha256"], info["size"]))
    for label, ref in records:
        names = ", ".join(f'"{v}"' for v in ref["selectors"])
        lines.append(f'    ("{label}", "{ref["model"]}", &[{names}]),')
    lines += [
        "];",
        "",
        "#[rustfmt::skip]",
        "pub(super) const FILES: &[Reference] = &[",
    ]
    for field, path in REFERENCE_FILES:
        groups = defaultdict(list)
        for label, ref in records:
            digest = ref["stock"][path.format(model=ref["model"])]["md5"]
            if not re.fullmatch(r"[a-f0-9]{32}", digest):
                raise ValueError(f"invalid input digest for {path} in {label}")
            groups[digest].append(label)
        lines.extend(["    Reference {", f'        field: "stock_{field}",',
                      f'        target: "/system/{path.replace("{model}", "*")}",', "        groups: &["])
        for digest, matches in sorted(groups.items()):
            labels = ",".join(sorted(matches))
            lines.append(f'            ("{digest}", "{labels}"),')
        lines.extend(["        ],", "    },"])
    lines.extend(["];", "", "#[rustfmt::skip]", "pub(super) const UNCHANGED_UTILS: &[(&str, &str, u64)] = &["])
    for original, digest, size in sorted(retained):
        lines.append(f'    ("{original}", "{digest}", {size}),')
    return "\n".join([*lines, "];", ""])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true", help="regenerate the local Rust index")
    if parser.parse_args().write:
        DESTINATION.write_text(reference_source(), encoding="utf-8", newline="\n")
    elif DESTINATION.read_text(encoding="utf-8") != reference_source():
        raise SystemExit("stock reference index is outdated")
    print(f"Checked {len(REFERENCE_FILES)} inputs for {len(OFFICIAL_PROFILES)} profiles")
