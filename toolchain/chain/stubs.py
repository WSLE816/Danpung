"""Stage 1: 로컬 순정 framework와 2층 베이스 DEX에서 컴파일 전용 oem-signatures.jar를 동적 생성한다."""
from __future__ import annotations

import os
from pathlib import Path
import re
import zipfile

from common import (
    ANDROID_API18_SHA256,
    CHAIN_DIR,
    ROOT,
    SPECS_DIR,
    ToolEnv,
    java_base_opts,
    read_json,
    require,
    run_cmd,
    sha256_file,
    write_json,
)


def _type_parts(text: str) -> list[str]:
    return re.findall(r"\[*[VZBSCIJFD]|\[*L[^;]+;", text)


def _java_type(desc: str) -> str:
    count = len(desc) - len(desc.lstrip("["))
    base = desc[count:]
    prim = {
        "V": "void", "Z": "boolean", "B": "byte", "S": "short",
        "C": "char", "I": "int", "J": "long", "F": "float", "D": "double",
    }.get(base)
    if prim is None:
        prim = base[1:-1].replace("/", ".").replace("$", ".")
    return prim + "[]" * count


def _java_name(desc: str) -> str:
    return desc[1:-1].replace("/", ".").replace("$", ".")


def _split_method(method_row: dict) -> tuple[list[str], str]:
    params_s, ret = method_row["descriptor"].split(")")
    return _type_parts(params_s[1:]), ret


def _format_method(method_row: dict, simple: str, interface: bool = False) -> str:
    params, ret = _split_method(method_row)
    args = ", ".join(_java_type(t) + " p" + str(i) for i, t in enumerate(params))
    visible = "public " if method_row["flags"] & 1 else "protected " if method_row["flags"] & 4 else ""
    throws = (" throws " + ", ".join(_java_type(t) for t in method_row["throws"])) if method_row["throws"] else ""
    if method_row["name"] == "<init>":
        return f'{visible}{simple}({args}){throws} {{ throw new UnsupportedOperationException("private signature stub"); }}'
    static = "static " if method_row["flags"] & 8 else ""
    native = "" if interface else "native "
    return f"{visible}{static}{native}{_java_type(ret)} {method_row['name']}({args}){throws};"


def generate_stubs(
    tools: ToolEnv,
    framework_dir: Path,
    dipo_r2_dex: Path,
    btsettings_menu_dex: Path,
    out_dir: Path,
) -> dict:
    """OEM 바이트를 저장소에 남기지 않고 --out/stubs/oem-signatures.jar를 동적 생성한다."""
    tools.require_java_dex_tools()
    require(not out_dir.exists(), f"fresh stubs directory required: {out_dir}")
    spec = read_json(SPECS_DIR / "chain.json")["stubs"]
    catalog = read_json(ROOT / "src/kr-btsettings-menu/stock-sha256.json")

    require(sha256_file(dipo_r2_dex) == spec["dipo_r2_dex_sha256"], "HKMC_DiPO.r2.dex SHA-256 mismatch")
    require(sha256_file(btsettings_menu_dex) == spec["btsettings_menu_dex_sha256"], "HKMC_BtSettings.menu.dex SHA-256 mismatch")
    fw_odexes = {p.name for p in framework_dir.glob("*.odex")}
    require(fw_odexes == set(catalog["framework_odex_sha256"]),
            f"framework/*.odex inventory mismatch (got {len(fw_odexes)}, expected {len(catalog['framework_odex_sha256'])})")
    for name, want in catalog["framework_odex_sha256"].items():
        require(sha256_file(framework_dir / name) == want, f"framework/{name} SHA-256 mismatch")
    require(sha256_file(framework_dir / "com.broadcom.bt.jar") == spec["com_broadcom_bt_jar_sha256"],
            "framework/com.broadcom.bt.jar SHA-256 mismatch")
    require(sha256_file(tools.android_jar) == ANDROID_API18_SHA256, "android.jar SHA-256 mismatch")

    out_dir.mkdir(parents=True)
    tsv_path = out_dir / "authentic-signatures.tsv"
    run_cmd([
        tools.java, *java_base_opts(),
        "-cp", tools.smali_cp,
        CHAIN_DIR / "JavaSignatureInventory.java",
        framework_dir, dipo_r2_dex, btsettings_menu_dex, tsv_path,
    ], log_path=out_dir / "inventory.log", timeout=180)

    rows = [line.split("\t") for line in tsv_path.read_text(encoding="utf-8").splitlines()]
    classes: dict[str, dict] = {}
    for r in rows:
        if r[0] == "CLASS":
            classes[r[2]] = {
                "origin": r[1],
                "flags": int(r[3]),
                "super": r[4],
                "interfaces": r[5].split(",") if len(r) > 5 and r[5] else [],
                "methods": [],
                "fields": [],
            }
    for r in rows:
        if r[0] == "METHOD":
            classes[r[1]]["methods"].append({
                "name": r[2],
                "descriptor": r[3],
                "flags": int(r[4]),
                "throws": r[5].split(",") if len(r) > 5 and r[5] else [],
            })
        elif r[0] == "FIELD":
            classes[r[1]]["fields"].append({"name": r[2], "type": r[3], "flags": int(r[4])})

    selected: dict[str, dict] = {}
    sources: dict[str, str] = {}

    def emit(desc: str, header: str, methods_list: list[dict], fields: str = "", tail: str = "", constructor: bool = True) -> None:
        dotted = _java_name(desc)
        package, simple = dotted.rsplit(".", 1)
        selected[desc] = {"methods": methods_list, "field_names": []}
        lines = [
            "// PRIVATE compile-time signatures only. Never ship these classes.",
            f"package {package};",
            f"{header} {{",
        ]
        if constructor and not any(m["name"] == "<init>" for m in methods_list):
            lines.append(f"private {simple}() {{}}")
        if fields:
            lines.append(fields)
        lines.extend(_format_method(m, simple) for m in methods_list)
        if tail:
            lines.append(tail)
        lines.append("}")
        sources[desc[1:-1] + ".java"] = "\n".join(lines) + "\n"

    def named(desc: str, names: list[str]) -> list[dict]:
        found = [m for m in classes[desc]["methods"] if m["name"] in names and not (m["flags"] & 2)]
        require(set(names) <= {m["name"] for m in found}, f"missing methods in {desc}: {names}")
        return found

    for desc, names in {
        "Landroid/os/ServiceManager;": ["getService", "checkService"],
        "Landroid/dipo/DiPOManager;": ["isDiPOActivated"],
        "Lcom/hkmc/Feature;": ["hasFeature"],
        "Lcom/hkmc/userprofile/UserProfileManager;": ["<init>", "getUserType"],
        "Lcom/broadcom/bt/hfdevice/hfbtcm/HfDeviceBTCMManager;": [
            "IbtcmSppConnect", "IbtcmSppDisconnect", "IbtcmGetSppConnectStatus", "IbtcmIsSppConnectedDevice",
        ],
    }.items():
        emit(desc, "public class " + _java_name(desc).rsplit(".", 1)[1], named(desc, names))

    desc = "Lcom/daudio/app/dipo/telechips/CarPlayService;"
    emit(desc, "public abstract class CarPlayService extends android.app.Service",
         named(desc, ["connectCarPlay", "disconnectCarPlay", "onBind"]))

    desc = "Lcom/android/settings2/bluetooth/aW;"
    emit(desc, "public class aW", named(desc, ["ch"]))

    desc = "Landroid/phoneprojection/WLDeviceInfo;"
    public_methods = [m for m in classes[desc]["methods"] if (m["flags"] & 1) and m["name"] != "<clinit>"]
    emit(desc, "public class WLDeviceInfo implements android.os.Parcelable", public_methods)

    desc = "Lcom/ev6/cpwl/Bridge;"
    bridge_fields = [
        f for f in classes[desc]["fields"]
        if f["name"] in ("sAddr", "sBtcm", "sUsb", "sSession", "sCpClient", "sCpConnected", "sCpWireless")
    ]
    require(len(bridge_fields) == 7 and all(f["flags"] & 8 for f in bridge_fields), "Bridge static fields mismatch")
    emit(
        desc,
        "public final class Bridge",
        named(desc, ["handler", "scheduleSppConnect", "onSppUp", "context", "ensureHotspot"]),
        "\n".join("static volatile " + _java_type(f["type"]) + " " + f["name"] + ";" for f in bridge_fields),
    )
    selected[desc]["field_names"] = [f["name"] for f in bridge_fields]

    desc = "Lcom/daudio/app/dipo/telechips/CarPlayReturn;"
    enum_names = [f["name"] for f in classes[desc]["fields"] if f["flags"] & 0x4000]
    require("OK" in enum_names, "CarPlayReturn enum missing OK")
    emit(desc, "public enum CarPlayReturn", named(desc, ["get", "getValue", "isValid"]),
         ",".join(enum_names) + ";", constructor=False)
    selected[desc]["field_names"] = enum_names

    with zipfile.ZipFile(tools.android_jar) as z:
        sdk_classes = {"L" + n.removesuffix(".class") + ";" for n in z.namelist() if n.endswith(".class")}
    supported = sdk_classes | set(classes)

    for simple in ("IPPActionListener", "IWLDeviceListener", "IPPManager"):
        desc = f"Landroid/phoneprojection/{simple};"
        stub = desc[:-1] + "$Stub;"
        iface_methods: list[dict] = []
        for m in classes[desc]["methods"]:
            params, ret = _split_method(m)
            if all(not t.lstrip("[").startswith("L") or t.lstrip("[") in supported for t in params + [ret]):
                iface_methods.append(m)
        if simple != "IPPManager":
            require(len(iface_methods) == len(classes[desc]["methods"]), f"filtered methods on {simple}")
        nested = named(stub, ["<init>", "asBinder", "asInterface"])
        lines = [
            "// PRIVATE compile-time signatures only. Never ship these classes.",
            "package android.phoneprojection;",
            f"public interface {simple} extends android.os.IInterface {{",
        ]
        lines.extend(_format_method(m, simple, True) for m in iface_methods)
        lines.append(f"public abstract static class Stub extends android.os.Binder implements {simple} {{")
        lines.extend(_format_method(m, "Stub") for m in nested)
        lines.extend(["}", "}"])
        sources[desc[1:-1] + ".java"] = "\n".join(lines) + "\n"
        selected[desc] = {"methods": iface_methods, "field_names": []}
        selected[stub] = {"methods": nested, "field_names": []}

    src_dir = out_dir / "stubs-src"
    cls_dir = out_dir / "stubs-classes"
    src_dir.mkdir()
    cls_dir.mkdir()
    for rel, text in sources.items():
        path = src_dir / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")

    stubs_javac_args = [
        "-encoding", "UTF-8", "-source", "7", "-target", "7", "-g:none", "-Xlint:-options",
        "-bootclasspath", tools.android_jar, "-d", cls_dir,
        *[src_dir / rel for rel in sorted(sources)],
    ]
    if tools.use_smali_daemon():
        tools.run_smali_daemon("javac", *stubs_javac_args, log_path=out_dir / "stubs-javac.log")
    else:
        run_cmd([tools.java, *java_base_opts(), "com.sun.tools.javac.Main", *stubs_javac_args],
                log_path=out_dir / "stubs-javac.log")

    jar_path = out_dir / "oem-signatures.jar"
    with zipfile.ZipFile(jar_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as z:
        for p in sorted(cls_dir.rglob("*.class")):
            info = zipfile.ZipInfo(p.relative_to(cls_dir).as_posix(), (2026, 10, 31, 0, 0, 0))
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            z.writestr(info, p.read_bytes(), compress_type=zipfile.ZIP_DEFLATED, compresslevel=9)

    jar_sha = sha256_file(jar_path)
    require(jar_sha == spec["stub_jar_sha256"],
            f"oem-signatures.jar SHA-256 mismatch: got {jar_sha}, want {spec['stub_jar_sha256']}")

    record = {
        "pass": True,
        "stub_jar_sha256": jar_sha,
        "selected_authentic_signatures": sorted(selected),
        "class_count": len(list(cls_dir.rglob("*.class"))),
    }
    write_json(out_dir / "oem-signatures-provenance.json", record)
    return record
