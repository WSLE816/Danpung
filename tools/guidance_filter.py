# SPDX-License-Identifier: GPL-3.0-or-later
"""Validate or compare Danpung AA schema 1 presets offline (Python 3.11+)."""
from __future__ import annotations

import argparse
import json
import re
import sys
import tomllib
import unicodedata
from pathlib import Path

PRESETS = Path(__file__).resolve().parents[1] / "src/d-native/schema/guidance"
LIMIT = 8192
# Order is part of the DCore → GPM record. Enum values are encoded by index.
FIELDS = {
    "name_change.mode": ("off", "paired"),
    "name_change.speed_margin_mps": (0, 20),
    "name_change.base_margin_m": (0, 200),
    "name_change.long_from_m": (500, 5000),
    "name_change.long_extra_m": (0, 300),
    "name_change.pair_ms": (100, 3000),
    "name_change.hold_ms": (100, 15000),
    "gap.mode": ("original", "bounded", "until_passed"),
    "gap.max_s": (1, 600),
    "gap.increase": ("original", "confirm"),
    "lanes.min_delta_m": (-250, 0),
    "lanes.max_delta_m": (0, 250),
    "arrival.mode": ("original", "on_end"),
    "arrival.within_m": (0, 50),
    "arrival.show_ms": (1000, 15000),
    "arrival.block_ms": (1000, 15500),
    "icons.fork": ("original", "next_66_71"),
    "tunnel.max_s": (0, 600),
    "tunnel.exit_s": (0, 10),
}
TUNNEL_DEFAULTS = {"tunnel.max_s": 120, "tunnel.exit_s": 5}
INPUT_FIELDS = FIELDS
FIELDS = {k: v for k, v in INPUT_FIELDS.items() if not k.startswith(("arrival.", "tunnel."))}
GROUPS = {key.partition(".")[0] for key in INPUT_FIELDS}
STRING = re.compile(r'"(?:[^"\\]|\\["\\])*"[ \t]*(?:#.*)?\Z')
INTEGER = re.compile(r'(?:0|-?[1-9][0-9]*)\Z')
CONTROL = re.compile(r"[\x00-\x08\x0a-\x1f\x7f]")


def valid_name(value: str) -> bool:
    return (
        1 <= len(value) <= 40 and value.strip() == value
        and all(unicodedata.category(ch) not in {"Cc", "Cf", "Cs", "Zl", "Zp"}
                and not 0x2060 <= ord(ch) <= 0x206F
                and not 0x13430 <= ord(ch) <= 0x1343F for ch in value)
    )


def parse(data: bytes) -> dict:
    """Use the restricted on-device syntax before accepting general TOML."""
    if not data or len(data) > LIMIT or data.startswith(b"\xef\xbb\xbf"):
        raise ValueError("file")
    try:
        raw = data.decode("utf-8")
    except UnicodeError as exc:
        raise ValueError("file") from exc
    values, groups = {}, set()
    table = ""
    for line in raw.replace("\r\n", "\n").split("\n"):
        if CONTROL.search(line):
            raise ValueError("syntax")
        line = line.strip(" \t")
        if not line or line.startswith("#"):
            continue
        if line.startswith("["):
            header = line.partition("#")[0].rstrip(" \t")
            if not header.endswith("]") or header[1:-1] not in GROUPS:
                raise ValueError("table")
            table = header[1:-1]
            if table in groups:
                raise ValueError("duplicate")
            groups.add(table)
            continue
        field, equal, text = line.partition("=")
        if not equal:
            raise ValueError("syntax")
        field = field.rstrip(" \t")
        if table:
            key = table + "." + field
            if key not in INPUT_FIELDS:
                raise ValueError("unknown")
        else:
            # Match DCore's root-key allowlist. A dotted key would otherwise
            # bypass the optional-table check and silently receive defaults.
            if field not in ("name", "schema", "target"):
                raise ValueError("unknown")
            key = field
        text = text.lstrip(" \t")
        if key in values:
            raise ValueError(key)
        bounds = INPUT_FIELDS.get(key)
        if key == "schema" or (bounds and isinstance(bounds[0], int)):
            decimal = text.partition("#")[0].rstrip(" \t")
            if not INTEGER.fullmatch(decimal) or len(decimal) > 11:
                raise ValueError(key)
            value = int(decimal)
            if key == "schema" and value != 1:
                raise ValueError(key)
            if not -(2**31) <= value < 2**31:
                raise ValueError(key)
        else:
            if not STRING.fullmatch(text):
                raise ValueError(key)
            value = tomllib.loads("value = " + text)["value"]
            if key == "target" and value != "aa" or bounds and value not in bounds:
                raise ValueError(key)
        values[key] = value
    for key in ("schema", "target"):
        if key not in values:
            raise ValueError(key)
    if "lanes" not in groups:
        values.update({"lanes.min_delta_m": -120, "lanes.max_delta_m": 80})
    if "tunnel" not in groups:
        values.update(TUNNEL_DEFAULTS)
    if "arrival" not in groups:
        values.update({"arrival.mode": "original", "arrival.within_m": 30,
                       "arrival.show_ms": 15000, "arrival.block_ms": 15500})
    for key in INPUT_FIELDS:
        if key not in values:
            raise ValueError(key)
    if not valid_name(values.get("name", "")):
        raise ValueError("name")
    for key, bounds in INPUT_FIELDS.items():
        if isinstance(bounds[0], int) and not bounds[0] <= values[key] <= bounds[1]:
            raise ValueError(key)
    if values["name_change.hold_ms"] < values["name_change.pair_ms"]:
        raise ValueError("name_change.hold_ms")
    if values["gap.mode"] == "bounded" and values["gap.max_s"] > 60:
        raise ValueError("gap.max_s")
    if not 0 <= values["arrival.block_ms"] - values["arrival.show_ms"] <= 500:
        raise ValueError("arrival.block_ms")
    # This independently rejects any accidental extension outside standard TOML.
    tomllib.loads(raw)
    return {k: v for k, v in values.items() if not k.startswith(("arrival.", "tunnel."))}


def vector(values: dict) -> str:
    return ",".join(str(values[k] if isinstance(b[0], int) else b.index(values[k]))
                    for k, b in FIELDS.items())


def load(path: Path) -> dict:
    if path.is_symlink() or not path.is_file():
        raise ValueError("file")
    with path.open("rb") as stream:
        return parse(stream.read(LIMIT + 1))


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", type=Path, nargs="*", help="TOML presets. Defaults to both built-ins.")
    parser.add_argument("--compare", type=Path, metavar="BASE", help="Show differences from this valid preset.")
    parser.add_argument("--json", action="store_true", help="Output one JSON object per file.")
    args = parser.parse_args(argv)
    try:
        baseline = load(args.compare) if args.compare else None
    except (OSError, ValueError) as error:
        parser.error(f"{args.compare} · {error}")
    bad = False
    for path in args.files or [PRESETS / f"preset-{n}.toml" for n in (1, 2)]:
        try:
            config = load(path)
            changes = {k: [baseline[k], config[k]] for k in FIELDS if baseline and baseline[k] != config[k]}
            info = {"file": str(path), "valid": True, "name": config["name"], "values": config, "changes": changes}
        except (OSError, ValueError) as error:
            info = {"file": str(path), "valid": False, "error": str(error)}
            bad = True
        if args.json:
            print(json.dumps(info, ensure_ascii=False))
        elif info["valid"]:
            print(f"{path} · OK · {info['name']}")
            for field, (old, new) in info["changes"].items():
                print(f"  {field}  {old} -> {new}")
        else:
            print(f"{path} · ERROR · {info['error']}", file=sys.stderr)
    return int(bad)


if __name__ == "__main__":
    raise SystemExit(main())
