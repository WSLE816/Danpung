"""Rebuild CarPlay's VSPI and OPACK catalog from one accessory tree (Python standard library)."""
import argparse
import copy
from pathlib import Path
import plistlib
import re
import struct
import zlib

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "src/kr-cpclimate/data/vspi.bplist"
THEME = ROOT / "src/kr-cptheme/data/vspi-theme.bplist"
R1_THEME = ROOT / "toolchain/native-recipes/carplay-core/r1/vspi-theme.bplist"
JAVA = ROOT / "src/kr-cpclimate/java/kr/danpung/cpc/VsData.java"

DYNAMIC_SERVICE_IIDS = frozenset({570, 1033, 1037, 1041, 1045})

CHAR_NAMES = {
    0x30000005: "historyDescription",
    0x30000017: "settingValue",
    0x3000001a: "tireSensorState",
    0x3000001b: "tirePressureKpa",
    0x3000001c: "tirePressureState",
    0x31000003: "compressorOn",
    0x31000012: "fanLevel",
    0x31000014: "defrostTypes",
    0x31000022: "maxACOn",
    0x31000025: "ventCombinations",
    0x31000029: "maxDefrostOn",
    0x32000003: "title",
    0x32000004: "artist",
    0x32000005: "album",
    0x32000020: "artwork",
    0x32000023: "currentMediaSource",
    0x32000034: "playbackState",
    0x33000005: "volumeType",
    0x33000006: "volume",
    0x33000009: "mute",
    0x35000013: "fuelEfficiency",
    0x35000018: "averageFuelEfficiency",
    0x36000004: "sectionName",
    0x36000006: "settingsCategory",
    0x36000028: "settingSection",
    0x36000063: "historyDismissible",
    0x36000065: "vehicleLayoutKey",
    0x41000002: "fuelLevel",
    0x4100001a: "fuelLevelMarkerLow",
    0x41000025: "fuelEfficiencyMax",
    0x45000101: "routeState",
    0x45000102: "userVisibleApplicationName",
    0x45000103: "applicationEnabled",
    0x45000104: "userEnabled",
    0x45000105: "vehicleEnabled",
    0x45000106: "geodeticSystem",
    0x45000107: "origin",
    0x45000108: "destination",
    0x45000109: "legs",
    0x4500010a: "userVisibleNavigationSystemName",
    0x4500010c: "routeSource",
    0x4500010d: "sharingState",
    0x4500010e: "userVisibleReason",
    0x45000110: "rerouteReason",
    0x45000111: "userVisibleVehicleBrand",
    0x45000112: "currentLegIndex",
    0x46000001: "speedUnit",
    0x46000004: "distanceUnit",
    0x46000005: "temperatureUnit",
    0x46000008: "languageIdentifier",
    0x46000011: "fuelEfficiencyUnit",
    0x48000004: "interiorStyle",
    0x49000002: "historySeverity",
    0x49000003: "historyTimestamp",
}

SERVICE_CHAR_NAMES = {
    (0x11000007, 0x30000002): "fanOn",
    (0x11000007, 0x3000005f): "fanAutoMode",
    (0x11000008, 0x30000002): "autoClimateOn",
    (0x11000011, 0x30000002): "recirculationOn",
    (0x11000012, 0x30000002): "zonesSynced",
    (0x13000002, 0x30000001): "volumeLabel",
    (0x16000015, 0x30000001): "settingLabel",
    (0x16000015, 0x30000003): "settingSortOrder",
    (0x16000015, 0x30000019): "settingIdentifier",
    (0x16000015, 0x3000005e): "settingSymbol",
    (0x16000020, 0x30000003): "sectionSortOrder",
    (0x16000020, 0x30000019): "sectionIdentifier",
    (0x1a00000a, 0x3000004a): "odometerKm",
    (0x1a00000a, 0x3000004b): "odometerMiles",
    (0x1a00000b, 0x3000004a): "remainingRangeKm",
    (0x1a00000b, 0x3000004b): "remainingRangeMiles",
    (0x1a00000b, 0x36000023): "remainingRangeHidden",
    (0x1a000015, 0x3000004a): "fuelRangeKm",
    (0x1a000015, 0x3000004b): "fuelRangeMiles",
    (0x1a000015, 0x36000023): "fuelRangeHidden",
    (0x21000001, 0x30000001): "historyLabel",
    (0x21000001, 0x3000005e): "historySymbol",
    (0x21000001, 0x36000023): "historyHidden",
}

QUALIFIED_CHAR_NAMES = {
    (0x11000002, 0x30000002, "seat_front_left"): "driverTemperatureOn",
    (0x11000002, 0x30000002, "seat_front_right"): "passengerTemperatureOn",
    (0x11000002, 0x31000017, "seat_front_left"): "driverTargetTemperature",
    (0x11000002, 0x31000017, "seat_front_right"): "passengerTargetTemperature",
    (0x11000002, 0x31000019, "seat_front_left"): "driverCurrentTemperature",
    (0x11000002, 0x31000019, "seat_front_right"): "passengerCurrentTemperature",
    (0x11000005, 0x30000004, "windshield_front"): "frontWindowHeatingLevel",
    (0x11000005, 0x30000004, "windshield_rear"): "rearWindowHeatingLevel",
    (0x11000006, 0x30000002, 2): "upperVentOn",
    (0x11000006, 0x30000002, 4): "lowerVentOn",
    (0x11000006, 0x3000005f, 2): "upperVentAutoMode",
    (0x11000006, 0x3000005f, 4): "lowerVentAutoMode",
    (0x11000014, 0x30000002, "seat_front_left"): "driverZoneOn",
    (0x11000014, 0x30000002, "seat_front_right"): "passengerZoneOn",
    (0x22000001, 0x30000002, "seat_front_left"): "driverSeatHeatingOn",
    (0x22000001, 0x30000002, "seat_front_right"): "passengerSeatHeatingOn",
    (0x22000001, 0x31000021, "seat_front_left"): "driverSeatHeatingLevel",
    (0x22000001, 0x31000021, "seat_front_right"): "passengerSeatHeatingLevel",
}

CONTROL_NAMES_BY_TYPE = {
    0x0f000032: "play",
    0x0f000033: "pause",
    0x0f000035: "nextItem",
    0x0f000036: "previousItem",
    0x0f00004b: "tuneToIdentifier",
    0x0f00004c: "tuneToFrequency",
    0x0f00004d: "changeMediaSource",
}


def bytestring(base, value):
    n = len(value)
    if n <= 32:
        return bytes([base + n]) + value
    width = (n.bit_length() + 7) // 8
    return bytes([base + 32 + width]) + n.to_bytes(width, "little") + value


def opack(x):
    if x is True:
        return b"\x01"
    if x is False:
        return b"\x02"
    if isinstance(x, int):
        if 0 <= x < 40:
            return bytes([8 + x])
        for prefix, width in enumerate((1, 2, 4, 8), 0x30):
            if -(1 << (width * 8 - 1)) <= x < 1 << (width * 8 - 1):
                return bytes([prefix]) + x.to_bytes(width, "little", signed=True)
    if isinstance(x, float):
        return b"\x36" + struct.pack("<d", x)
    if isinstance(x, str):
        return bytestring(0x40, x.encode())
    if isinstance(x, bytes):
        return bytestring(0x70, x)
    if isinstance(x, (list, dict)):
        body = (
            b"".join(opack(v) for pair in x.items() for v in pair)
            if isinstance(x, dict)
            else b"".join(map(opack, x))
        )
        return (
            bytes([(0xe0 if isinstance(x, dict) else 0xd0) + min(15, len(x))])
            + body
            + (b"\x03" if len(x) >= 15 else b"")
        )
    raise ValueError(type(x))


def telemetry_setting_service():
    return {
        "iid": 1305,
        "type": 0x16000015,
        "characteristics": [
            {
                "iid": 1306,
                "type": 0x30000019,
                "format": 10,
                "mutable": False,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "maximumLength": 65535,
                "initialValue": "DanpungTelemetry",
            },
            {
                "iid": 1307,
                "type": 0x30000001,
                "format": 10,
                "mutable": False,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "maximumLength": 65535,
                "initialValue": "차량 상태",
            },
            {
                "iid": 1308,
                "type": 0x30000017,
                "format": 10,
                "mutable": True,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "maximumLength": 65535,
            },
            {
                "iid": 1309,
                "type": 0x36000006,
                "format": 1,
                "mutable": False,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "minimumValue": 0,
                "maximumValue": 15,
                "stepValue": 1,
                "initialValue": 0,
            },
            {
                "iid": 1310,
                "type": 0x3000005e,
                "format": 10,
                "mutable": False,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "maximumLength": 65535,
                "initialValue": "car",
            },
            {
                "iid": 1311,
                "type": 0x30000003,
                "format": 1,
                "mutable": False,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "minimumValue": 0,
                "maximumValue": 100,
                "stepValue": 1,
                "initialValue": 2,
            },
            {
                "iid": 1312,
                "type": 0x36000028,
                "format": 10,
                "mutable": False,
                "writable": False,
                "oemWritable": True,
                "priority": 1,
                "maximumLength": 65535,
                "initialValue": "Danpung",
            },
        ],
    }


def korean_units_accessory():
    return {
        "iid": 5888,
        "type": 0x01700001,
        "version": "1.0",
        "services": [
            {
                "iid": 5889,
                "type": 0x1F000008,
                "characteristics": [
                    {
                        "iid": 5890,
                        "type": 0x46000004,
                        "format": 2,
                        "mutable": True,
                        "writable": False,
                        "oemWritable": True,
                        "priority": 1,
                        "minimumValue": 0,
                        "maximumValue": 65535,
                        "stepValue": 1,
                        "initialValue": 151,
                    },
                    {
                        "iid": 5891,
                        "type": 0x46000001,
                        "format": 2,
                        "mutable": True,
                        "writable": False,
                        "oemWritable": True,
                        "priority": 1,
                        "minimumValue": 0,
                        "maximumValue": 65535,
                        "stepValue": 1,
                        "initialValue": 162,
                    },
                    {
                        "iid": 5892,
                        "type": 0x46000011,
                        "format": 2,
                        "mutable": True,
                        "writable": False,
                        "oemWritable": True,
                        "priority": 1,
                        "minimumValue": 0,
                        "maximumValue": 65535,
                        "stepValue": 1,
                        "initialValue": 671,
                    },
                    {
                        "iid": 5893,
                        "type": 0x46000005,
                        "format": 2,
                        "mutable": True,
                        "writable": False,
                        "oemWritable": True,
                        "priority": 1,
                        "minimumValue": 0,
                        "maximumValue": 65535,
                        "stepValue": 1,
                        "initialValue": 1082,
                    },
                ],
            },
            {
                "iid": 5894,
                "type": 0x1F000009,
                "characteristics": [
                    {
                        "iid": 5895,
                        "type": 0x46000008,
                        "format": 10,
                        "mutable": True,
                        "writable": False,
                        "oemWritable": True,
                        "priority": 1,
                        "maximumLength": 65535,
                        "initialValue": "ko",
                    },
                ],
            },
        ],
    }


def accessory_tree(doc):
    # Instance IDs are allocated by the accessory. The type IDs come from the CAF
    # serviceIdentifier/characteristic accessors, not from those instance IDs.
    doc["pluginMapping"] = {"Danpung": 0}
    plugin = doc["pluginConfigs"][0]
    plugin["name"] = "Danpung"
    items = plugin["accessories"]

    units_idx = next(i for i, a in enumerate(items) if a["iid"] in (4096, 5888))
    items[units_idx] = korean_units_accessory()

    for acc in items:
        aid = acc["iid"]
        if aid == 256:
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] in (263, 274, 275):
                        ch["initialValue"] = "Danpung"
        elif aid == 1280:
            svcs = [s for s in acc["services"] if s["iid"] != 1305]
            for svc in svcs:
                if svc["iid"] == 1281:
                    updates = {
                        1282: "DanpungVersion",
                        1283: "Version",
                        1284: "0.9.7-r4",
                        1288: "Danpung",
                    }
                elif svc["iid"] == 1289:
                    updates = {
                        1290: "DanpungBuild",
                        1291: "Build",
                        1292: "0.9.7-r4 (Gen5W)",
                        1296: "Danpung",
                    }
                elif svc["iid"] == 1297:
                    updates = {
                        1298: "Danpung",
                        1299: 0,
                        1300: "단풍 (Danpung)",
                    }
                else:
                    updates = {}
                for ch in svc["characteristics"]:
                    if ch["iid"] in updates:
                        ch["initialValue"] = updates[ch["iid"]]
            idx_1289 = next(i for i, s in enumerate(svcs) if s["iid"] == 1289)
            svcs.insert(idx_1289 + 1, telemetry_setting_service())
            acc["services"] = svcs
        elif aid == 512:
            acc["version"] = "1.00512"
            # AUTO and both air directions act on the whole front row. Keep the
            # driver's fan stepper, zone controls and seat services in their own cards.
            front_layout = {529: 569, 548: 552, 558: 562}
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] in (521, 535):
                        ch.pop("initialValue", None)
                    if ch["iid"] == front_layout.get(svc["iid"]):
                        if ch["type"] != 0x36000065 or ch["writable"]:
                            raise ValueError(f"expected fixed vehicleLayoutKey for service {svc['iid']}")
                        ch["initialValue"] = "seat_front"
        elif aid == 1024:
            acc["version"] = "1.01024"
        elif aid == 1536:
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] in (1538, 1541, 1542, 1545, 1546):
                        ch.pop("initialValue", None)
                    elif ch["iid"] == 1539:
                        ch["initialValue"] = 10
                    elif ch["iid"] == 1543:
                        ch["initialValue"] = True
                    elif ch["iid"] == 1547:
                        ch["initialValue"] = 20000
        elif aid == 1792:
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] in (1794, 1795, 1798, 1799):
                        ch.pop("initialValue", None)
                    elif ch["iid"] == 1796:
                        ch["initialValue"] = True
        elif aid == 2048:
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] in (
                        2050, 2052, 2053,
                        2055, 2057, 2058,
                        2060, 2062, 2063,
                        2065, 2067, 2068,
                    ):
                        ch.pop("initialValue", None)
        elif aid == 2304:
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] == 2308:
                        ch["initialValue"] = "시스템"
                    elif ch["iid"] == 2319:
                        ch["initialValue"] = "미디어"
                    elif ch["iid"] in (2306, 2309, 2311, 2314, 2321, 2317):
                        ch.pop("initialValue", None)
        elif aid == 4352:
            for svc in acc["services"]:
                for ch in svc["characteristics"]:
                    if ch["iid"] == 4354:
                        ch["initialValue"] = ""

    hvac = next(a["services"] for a in items if a["iid"] == 512)
    seats = next(a["services"] for a in items if a["iid"] == 1024)
    hvac[:] = [s for s in hvac if s["iid"] != 570]
    seats[:] = [s for s in seats if s["iid"] not in (1033, 1037, 1041, 1045)]
    heat, on, key = seats[0]["characteristics"]
    fan = next(c for s in hvac for c in s["characteristics"] if c["iid"] == 525)
    wheel = dict(heat, iid=571, maximumValue=2)
    hvac.append(dict(iid=570, type=0x11000003, characteristics=[wheel]))
    for sid, loc in (
        (1033, "seat_2ndRow_left"),
        (1037, "seat_2ndRow_right"),
        (1041, "seat_front_left"),
        (1045, "seat_front_right"),
    ):
        vent = sid >= 1041
        level = dict(fan if vent else heat, iid=sid + 1, maximumValue=3, initialValue=0)
        # CAFUI uses fanLevel alone if the optional on characteristic is absent.
        # A seat has one measured 0..N level and a single level actuator.
        chars = [level]
        if not vent:
            chars.append(dict(on, iid=sid + 2))
        chars.append(dict(key, iid=sid + 3, initialValue=loc))
        seats.append(dict(iid=sid, type=0x22000002 if vent else 0x22000001, characteristics=chars))
    return items


def ultra_catalog(standard, r1_theme):
    """표준 카탈로그의 액세서리 768에 r1의 DBX 스타일 특성을 적용한다."""
    doc = copy.deepcopy(standard)
    items = doc["pluginConfigs"][0]["accessories"]
    style, = r1_theme["pluginConfigs"][0]["accessories"]
    ids = [item["iid"] for item in items]
    if len(ids) != 12 or len(set(ids)) != 12 or style["iid"] != 768:
        raise ValueError("expected twelve standard accessories and r1 theme accessory 768")
    items[ids.index(768)] = dict(style, version="1.1")
    return doc


def characteristic_name(svc, ch):
    ct = ch["type"]
    if ct in CHAR_NAMES:
        return CHAR_NAMES[ct]
    st = svc["type"]
    if (st, ct) in SERVICE_CHAR_NAMES:
        return SERVICE_CHAR_NAMES[(st, ct)]
    chars = svc.get("characteristics", ())
    vents = next((c.get("initialValue") for c in chars if c["type"] == 0x31000025), None)
    layout = next((c.get("initialValue") for c in chars if c["type"] == 0x36000065), None)
    qualifier = vents[0] if vents else layout
    if (st, ct, qualifier) in QUALIFIED_CHAR_NAMES:
        return QUALIFIED_CHAR_NAMES[(st, ct, qualifier)]
    raise KeyError(f"unmapped characteristic iid={ch['iid']} svc={st:#010x} type={ct:#010x} q={qualifier!r}")


def format_catalog(raw):
    """Emit a DEX fill-array-data payload for a fixed size-prefixed zlib stream."""
    if not 0 < len(raw) <= 32768:
        raise ValueError("OPACK catalog size outside the expected range")
    blob = struct.pack(">H", len(raw)) + zlib.compress(raw, 9)
    if len(blob) > 12000:
        raise ValueError("compressed OPACK catalog exceeds the table budget")
    signed = [str(b if b < 128 else b - 256) for b in blob]
    rows = [", ".join(signed[i:i+20]) for i in range(0, len(signed), 20)]
    return "{\n        " + ",\n        ".join(rows) + "\n    }"


def format_int_array(values):
    return "{ " + ", ".join(str(v) for v in values) + " }" if values else "{}"


def format_str_array(values):
    return "{ " + ", ".join(f'"{v}"' for v in values) + " }" if values else "{}"


def replace_field(text, pattern, repl_fn, label):
    text, n = re.subn(pattern, repl_fn, text, count=1, flags=re.S)
    if n != 1:
        raise RuntimeError(f"missing {label}")
    return text


def render_vsdata(text, items):
    values = {}
    writable = []
    shared = []
    notifiers = []
    name_iids = []
    names = []
    control_iids = []
    control_names = []

    for acc in items:
        for svc in acc["services"]:
            for ctl in svc.get("controls", ()):
                control_iids.append(ctl["iid"])
                control_names.append(CONTROL_NAMES_BY_TYPE[ctl["type"]])
            if svc["iid"] in DYNAMIC_SERVICE_IIDS:
                continue
            for ch in svc.get("characteristics", ()):
                cid = ch["iid"]
                name_iids.append(cid)
                names.append(characteristic_name(svc, ch))
                if "initialValue" in ch:
                    values[cid] = ch["initialValue"]
                if "iidNotifier" in ch:
                    nid = ch["iidNotifier"]
                    values[nid] = 0
                    notifiers.extend((cid, nid))
                if ch.get("writable"):
                    writable.append(cid)
                    if ch.get("oemWritable"):
                        shared.append(cid)

    sorted_values = dict(sorted(values.items()))
    for label, payload in (("ACCESSORIES", opack(items)), ("VALUES", opack(sorted_values))):
        encoded = format_catalog(payload)
        text = replace_field(
            text, rf'(private static final byte\[\] {label} = )\{{[^}}]*\}};',
            lambda m: m[1] + encoded + ';', label,
        )
    for field, arr in (
        ("WRITABLE", format_int_array(writable)),
        ("SHARED", format_int_array(shared)),
        ("NOTIFIERS", format_int_array(notifiers)),
        ("NAME_IIDS", format_int_array(name_iids)),
        ("NAMES", format_str_array(names)),
        ("CONTROL_IIDS", format_int_array(control_iids)),
        ("CONTROL_NAMES", format_str_array(control_names)),
    ):
        text = replace_field(
            text,
            rf"(static final (?:int|String)\[\] {field} = )\{{[^}}]*\}};",
            lambda m, a=arr: m[1] + a + ";",
            field,
        )
    return text


def verify_bplist_contract(blob, label):
    if len(blob) < 40 or blob[:8] != b"bplist00":
        raise ValueError(f"{label}: invalid bplist00 header")
    trailer = blob[-32:]
    if trailer[6] != 2 or trailer[7] != 2:
        raise ValueError(f"{label}: expected 2-byte offset/ref widths, got {(trailer[6], trailer[7])}")
    for marker in (b"\x571.00512", b"\x571.01024"):
        if blob.count(marker) != 1:
            raise ValueError(f"{label}: expected unique unshared 7-byte version object {marker!r}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true")
    args = parser.parse_args()
    doc = plistlib.loads(DATA.read_bytes())
    items = accessory_tree(doc)
    ids = [item["iid"] for item in items]
    if len(ids) != 12 or len(set(ids)) != 12:
        raise ValueError(f"expected 12 distinct accessories, got {ids}")
    ultra_doc = ultra_catalog(doc, plistlib.loads(R1_THEME.read_bytes()))
    check_ultra = copy.deepcopy(ultra_doc)
    check_items = check_ultra["pluginConfigs"][0]["accessories"]
    check_items[ids.index(768)] = copy.deepcopy(items[ids.index(768)])
    if check_ultra != doc:
        raise ValueError("ultra_catalog differs from standard outside accessory 768")

    data = plistlib.dumps(doc, fmt=plistlib.FMT_BINARY, sort_keys=False)
    theme = plistlib.dumps(ultra_doc, fmt=plistlib.FMT_BINARY, sort_keys=False)
    verify_bplist_contract(data, DATA.name)
    verify_bplist_contract(theme, THEME.name)

    text = render_vsdata(JAVA.read_text(encoding="utf-8"), items).replace("\r\n", "\n")
    for path, content in ((DATA, data), (THEME, theme), (JAVA, text.encode("utf-8"))):
        if not path.is_file() or content != path.read_bytes():
            if not args.write:
                raise SystemExit(f"{path.name}: regenerate with --write")
            path.write_bytes(content)
    print("CarPlay standard and Ultra VSPI and OPACK catalogs match")


if __name__ == "__main__":
    main()
