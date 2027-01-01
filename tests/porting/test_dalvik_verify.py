#!/usr/bin/env python3
"""Unit and V039 integration tests for toolchain/chain/dalvik_verify.py."""
from __future__ import annotations

import hashlib
import os
from pathlib import Path
import re
import struct
import sys
import tempfile
import unittest
import zlib

ROOT = Path(__file__).resolve().parents[2]
CHAIN_DIR = ROOT / "toolchain" / "chain"
TOOLS_DIR = ROOT / "tools"
for _p in (CHAIN_DIR, TOOLS_DIR):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

from private_vault import find_private_vault
import dalvik_verify as dv  # noqa: E402
import vehicle_port as vp  # noqa: E402


def _uleb128(value: int) -> bytes:
    out = bytearray()
    while True:
        b = value & 0x7F
        value >>= 7
        if value:
            b |= 0x80
        out.append(b)
        if not value:
            break
    return bytes(out)


def _align4(buf: bytearray) -> None:
    while len(buf) & 3:
        buf.append(0)


def _build_synthetic_dex(
    classes: list[dict],
    *,
    extra_types: tuple[str, ...] = (),
    extra_fields: list[tuple[str, str, str]] = (),
    extra_methods: list[tuple[str, str, str]] = (),
) -> bytes:
    """Build a minimal valid DEX035 binary image from class specs for deterministic testing.

    Each class spec:
      {
        "desc": "Lp/C;",
        "flags": ACC_PUBLIC,
        "super": "Ljava/lang/Object;" | None,
        "ifaces": ["Lp/I;"],
        "static_fields": [(name, type_desc, flags), ...],
        "instance_fields": [(name, type_desc, flags), ...],
        "direct_methods": [(name, proto_desc, flags, insns_u16_list | None), ...],
        "virtual_methods": [(name, proto_desc, flags, insns_u16_list | None), ...],
      }
    Method instructions may also be built via a callback `lambda ctx: [...]` where `ctx`
    has `field_idx(cls, name, type)` and `method_idx(cls, name, proto)`.
    """
    classes = [{"super": "Ljava/lang/Object;", **c} for c in classes]
    strings_set: set[str] = set(extra_types)
    types_set: set[str] = set(extra_types)
    protos_set: set[tuple[str, str, tuple[str, ...]]] = set()
    fields_set: set[tuple[str, str, str]] = set(extra_fields)
    methods_set: set[tuple[str, str, str]] = set(extra_methods)

    def parse_proto(proto: str) -> tuple[str, str, tuple[str, ...]]:
        assert proto.startswith("(") and ")" in proto
        params_s, ret = proto[1:].split(")", 1)
        params: list[str] = []
        i = 0
        while i < len(params_s):
            start = i
            while params_s[i] == "[":
                i += 1
            if params_s[i] == "L":
                end = params_s.index(";", i) + 1
                params.append(params_s[start:end])
                i = end
            else:
                params.append(params_s[start:i + 1])
                i += 1
        shorty = ("L" if ret[0] in ("L", "[") else ret[0]) + "".join(
            "L" if p[0] in ("L", "[") else p[0] for p in params
        )
        return shorty, ret, tuple(params)

    def reg_type(t: str) -> None:
        types_set.add(t)
        strings_set.add(t)

    def reg_proto(proto: str) -> None:
        shorty, ret, params = parse_proto(proto)
        strings_set.add(shorty)
        reg_type(ret)
        for p in params:
            reg_type(p)
        protos_set.add((shorty, ret, params))

    for c in classes:
        reg_type(c["desc"])
        if c.get("super"):
            reg_type(c["super"])
        for iface in c.get("ifaces", ()):
            reg_type(iface)
        for fn, ft, _ff in list(c.get("static_fields", ())) + list(c.get("instance_fields", ())):
            fields_set.add((c["desc"], fn, ft))
        for mn, mp, _mf, _ins in list(c.get("direct_methods", ())) + list(c.get("virtual_methods", ())):
            methods_set.add((c["desc"], mn, mp))

    for fc, fn, ft in fields_set:
        reg_type(fc)
        strings_set.add(fn)
        reg_type(ft)
    for mc, mn, mp in methods_set:
        reg_type(mc)
        strings_set.add(mn)
        reg_proto(mp)

    strings = sorted(strings_set)
    str_idx = {s: i for i, s in enumerate(strings)}
    types = sorted(types_set, key=lambda t: str_idx[t])
    type_idx = {t: i for i, t in enumerate(types)}

    proto_list = sorted(
        protos_set,
        key=lambda p: (type_idx[p[1]], tuple(type_idx[x] for x in p[2])),
    )
    proto_key_to_idx: dict[str, int] = {}
    for i, (_sh, ret, params) in enumerate(proto_list):
        proto_key_to_idx[f"({''.join(params)}){ret}"] = i

    field_list = sorted(fields_set, key=lambda f: (type_idx[f[0]], str_idx[f[1]], type_idx[f[2]]))
    field_idx_map = {f: i for i, f in enumerate(field_list)}

    method_list = sorted(methods_set, key=lambda m: (type_idx[m[0]], str_idx[m[1]], proto_key_to_idx[m[2]]))
    method_idx_map = {m: i for i, m in enumerate(method_list)}

    class _Ctx:
        def type_idx(self, t: str) -> int:
            return type_idx[t]

        def field_idx(self, c: str, n: str, t: str) -> int:
            return field_idx_map[(c, n, t)]

        def method_idx(self, c: str, n: str, p: str) -> int:
            return method_idx_map[(c, n, p)]

    ctx = _Ctx()

    header_size = 112
    str_ids_off = header_size
    type_ids_off = str_ids_off + 4 * len(strings)
    proto_ids_off = type_ids_off + 4 * len(types)
    field_ids_off = proto_ids_off + 12 * len(proto_list)
    method_ids_off = field_ids_off + 8 * len(field_list)
    class_defs_off = method_ids_off + 8 * len(method_list)
    data_start = class_defs_off + 32 * len(classes)

    buf = bytearray(data_start)

    # String data
    str_data_offs: list[int] = []
    for s in strings:
        str_data_offs.append(len(buf))
        raw = s.encode("utf-8")
        buf.extend(_uleb128(len(s)))
        buf.extend(raw)
        buf.append(0)

    # Type lists (proto params + class interfaces)
    _align4(buf)
    proto_param_offs: list[int] = []
    for _sh, _ret, params in proto_list:
        if not params:
            proto_param_offs.append(0)
        else:
            _align4(buf)
            proto_param_offs.append(len(buf))
            buf.extend(struct.pack("<I", len(params)))
            for p in params:
                buf.extend(struct.pack("<H", type_idx[p]))

    iface_offs: list[int] = []
    for c in classes:
        ifaces = c.get("ifaces", ())
        if not ifaces:
            iface_offs.append(0)
        else:
            _align4(buf)
            iface_offs.append(len(buf))
            buf.extend(struct.pack("<I", len(ifaces)))
            for iface in ifaces:
                buf.extend(struct.pack("<H", type_idx[iface]))

    # Code items & class_data_items
    class_data_offs: list[int] = []
    for c in classes:
        sfields = sorted(c.get("static_fields", ()), key=lambda f: field_idx_map[(c["desc"], f[0], f[1])])
        ifields = sorted(c.get("instance_fields", ()), key=lambda f: field_idx_map[(c["desc"], f[0], f[1])])
        dmethods = sorted(c.get("direct_methods", ()), key=lambda m: method_idx_map[(c["desc"], m[0], m[1])])
        vmethods = sorted(c.get("virtual_methods", ()), key=lambda m: method_idx_map[(c["desc"], m[0], m[1])])

        def write_code(ins) -> int:
            if ins is None:
                return 0
            u16s = ins(ctx) if callable(ins) else ins
            # A tuple supplies a real try_item and encoded_catch_handler_list,
            # optionally followed by the try_item (start_addr, insn_count).
            handlers = b""
            try_range = (0, 1)
            if isinstance(u16s, tuple):
                u16s, handlers, *rest = u16s
                if rest:
                    try_range = rest[0]
            _align4(buf)
            off = len(buf)
            buf.extend(struct.pack("<HHHHII", 4, 2, 2, int(bool(handlers)), 0, len(u16s)))
            for u in u16s:
                buf.extend(struct.pack("<H", u & 0xFFFF))
            if handlers:
                _align4(buf)
                buf.extend(struct.pack("<IHH", try_range[0], try_range[1], 1))
                buf.extend(handlers)
            return off

        dm_code = [write_code(m[3]) for m in dmethods]
        vm_code = [write_code(m[3]) for m in vmethods]

        if not (sfields or ifields or dmethods or vmethods):
            class_data_offs.append(0)
            continue

        class_data_offs.append(len(buf))
        buf.extend(_uleb128(len(sfields)))
        buf.extend(_uleb128(len(ifields)))
        buf.extend(_uleb128(len(dmethods)))
        buf.extend(_uleb128(len(vmethods)))

        prev = 0
        for fn, ft, ff in sfields:
            idx = field_idx_map[(c["desc"], fn, ft)]
            buf.extend(_uleb128(idx - prev))
            buf.extend(_uleb128(ff))
            prev = idx
        prev = 0
        for fn, ft, ff in ifields:
            idx = field_idx_map[(c["desc"], fn, ft)]
            buf.extend(_uleb128(idx - prev))
            buf.extend(_uleb128(ff))
            prev = idx
        prev = 0
        for (mn, mp, mf, _), coff in zip(dmethods, dm_code):
            idx = method_idx_map[(c["desc"], mn, mp)]
            buf.extend(_uleb128(idx - prev))
            buf.extend(_uleb128(mf))
            buf.extend(_uleb128(coff))
            prev = idx
        prev = 0
        for (mn, mp, mf, _), coff in zip(vmethods, vm_code):
            idx = method_idx_map[(c["desc"], mn, mp)]
            buf.extend(_uleb128(idx - prev))
            buf.extend(_uleb128(mf))
            buf.extend(_uleb128(coff))
            prev = idx

    _align4(buf)
    file_size = len(buf)
    data_size = file_size - data_start

    # Fill ID tables
    for i, off in enumerate(str_data_offs):
        struct.pack_into("<I", buf, str_ids_off + 4 * i, off)
    for i, t in enumerate(types):
        struct.pack_into("<I", buf, type_ids_off + 4 * i, str_idx[t])
    for i, (sh, ret, _params) in enumerate(proto_list):
        struct.pack_into("<III", buf, proto_ids_off + 12 * i, str_idx[sh], type_idx[ret], proto_param_offs[i])
    for i, (fc, fn, ft) in enumerate(field_list):
        struct.pack_into("<HHI", buf, field_ids_off + 8 * i, type_idx[fc], type_idx[ft], str_idx[fn])
    for i, (mc, mn, mp) in enumerate(method_list):
        struct.pack_into("<HHI", buf, method_ids_off + 8 * i, type_idx[mc], proto_key_to_idx[mp], str_idx[mn])
    for i, c in enumerate(classes):
        sup_i = 0xFFFFFFFF if not c.get("super") else type_idx[c["super"]]
        struct.pack_into(
            "<8I", buf, class_defs_off + 32 * i,
            type_idx[c["desc"]], c["flags"], sup_i, iface_offs[i],
            0xFFFFFFFF, 0, class_data_offs[i], 0,
        )

    # Header
    buf[0:8] = b"dex\n035\x00"
    struct.pack_into(
        "<20I", buf, 32,
        file_size, header_size, 0x12345678,
        0, 0, 0,
        len(strings), str_ids_off if strings else 0,
        len(types), type_ids_off if types else 0,
        len(proto_list), proto_ids_off if proto_list else 0,
        len(field_list), field_ids_off if field_list else 0,
        len(method_list), method_ids_off if method_list else 0,
        len(classes), class_defs_off if classes else 0,
        data_size, data_start,
    )
    buf[12:32] = hashlib.sha1(bytes(buf[32:])).digest()
    struct.pack_into("<I", buf, 8, zlib.adler32(bytes(buf[12:])) & 0xFFFFFFFF)
    return bytes(buf)


def _base_framework_pool() -> dv.ClassPool:
    """Minimal synthetic framework pool with Object, BluetoothServerSocket, and SpannableString."""
    fw_dex = _build_synthetic_dex([
        {
            "desc": "Ljava/lang/Object;",
            "flags": dv.ACC_PUBLIC,
            "super": None,
            "direct_methods": [("<init>", "()V", dv.ACC_PUBLIC | dv.ACC_CONSTRUCTOR, None)],
            "virtual_methods": [
                ("toString", "()Ljava/lang/String;", dv.ACC_PUBLIC, None),
                ("clone", "()Ljava/lang/Object;", dv.ACC_PROTECTED, None),
            ],
        },
        {
            "desc": "Ljava/lang/String;",
            "flags": dv.ACC_PUBLIC | dv.ACC_FINAL,
            "super": "Ljava/lang/Object;",
        },
        {
            "desc": "Landroid/bluetooth/BluetoothServerSocket;",
            "flags": dv.ACC_PUBLIC | dv.ACC_FINAL,
            "super": "Ljava/lang/Object;",
        },
        {
            "desc": "Landroid/text/SpannableStringInternal;",
            "flags": 0,  # package-private superclass
            "super": "Ljava/lang/Object;",
            "virtual_methods": [("length", "()I", dv.ACC_PUBLIC | dv.ACC_FINAL, None)],
        },
        {
            "desc": "Landroid/text/SpannableString;",
            "flags": dv.ACC_PUBLIC,
            "super": "Landroid/text/SpannableStringInternal;",
        },
        {
            "desc": "La/Base;",
            "flags": dv.ACC_PUBLIC,
            "super": "Ljava/lang/Object;",
            "instance_fields": [
                ("pubF", "I", dv.ACC_PUBLIC),
                ("protF", "I", dv.ACC_PROTECTED),
                ("pkgF", "I", 0),
                ("privF", "I", dv.ACC_PRIVATE),
            ],
            "static_fields": [("statF", "I", dv.ACC_PUBLIC | dv.ACC_STATIC)],
            "direct_methods": [
                ("<init>", "()V", dv.ACC_PUBLIC | dv.ACC_CONSTRUCTOR, None),
                ("privM", "()V", dv.ACC_PRIVATE, None),
                ("statM", "()V", dv.ACC_PUBLIC | dv.ACC_STATIC, None),
            ],
            "virtual_methods": [
                ("pubM", "()V", dv.ACC_PUBLIC, None),
                ("protM", "()V", dv.ACC_PROTECTED, None),
                ("pkgM", "()V", 0, None),
            ],
        },
        {
            "desc": "La/PkgOnly;",
            "flags": 0,  # package-private class
            "super": "Ljava/lang/Object;",
            "static_fields": [("x", "I", dv.ACC_PUBLIC | dv.ACC_STATIC)],
        },
        {
            "desc": "La/Iface;",
            "flags": dv.ACC_PUBLIC | dv.ACC_INTERFACE | dv.ACC_ABSTRACT,
            "super": "Ljava/lang/Object;",
            "virtual_methods": [("ping", "()V", dv.ACC_PUBLIC | dv.ACC_ABSTRACT, None)],
        },
    ])
    pool = dv.ClassPool()
    pool.add_image(dv.DexImage(fw_dex, source="synthetic-fw.dex", verify_header=True))
    return pool


def _find_v039_neev_stock() -> Path | None:
    def valid(directory):
        return (directory / "framework/core.odex").is_file() and (directory / "app/Bluetooth.odex").is_file()
    if stock := os.getenv("DANPUNG_STOCK_DIR"):
        if valid(Path(stock)):
            return Path(stock)
    for directory in (ROOT.parent, Path.home() / ".cache/danpung/wsl-workspace"):
        if vault := find_private_vault(directory, test=True):
            stock = vault / "stock/hyundai/neev/kor/260902/system"
            if valid(stock):
                return stock
    return None


class KitKatInstructionBoundaryTest(unittest.TestCase):
    @staticmethod
    def _decode(units):
        # This is a decoder fixture, never a method to execute. A reference
        # following the instruction makes a one-word drift observable.
        data = _build_synthetic_dex([{
            "desc": "Lt/Boundary;", "flags": dv.ACC_PUBLIC,
            "direct_methods": [("probe", "()V", dv.ACC_STATIC, units)],
        }])
        image = dv.DexImage(data, verify_header=True)
        method = image.classes["Lt/Boundary;"].methods["probe", "()V"]
        return dv._iter_method_ops_detailed(image, method.code_off)

    def test_optimized_opcodes_preserve_the_next_instruction(self):
        # KitKat opcode-gen/bytecode.txt. The first digit counts 16-bit units.
        formats = {
            0xE9: "22c", 0xEA: "21c", 0xEB: "21c", 0xED: "20bc",
            0xEE: "35mi", 0xEF: "3rmi", 0xF0: "35c", 0xF1: "10x", 0xF2: "22cs",
        }
        for op, fmt in formats.items():
            with self.subTest(op=hex(op), fmt=fmt):
                width = int(fmt[0])
                insns = [op] + [0] * (width - 1)
                _, _, types, errors = self._decode(insns + [0x1C, 0, 0x0E])
                self.assertEqual([(pc, kind) for pc, kind, _ in types], [(width, "const-class")])
                self.assertEqual(errors, [])
                if width > 1:
                    with self.assertRaisesRegex(ValueError, "overran insns_size"):
                        self._decode(insns[:-1])

    def test_constructor_barrier_and_debugger_breakpoint(self):
        self.assertEqual(self._decode([0x01F0, 0, 0, 0x00F1]), ([], [], [], []))
        # An on-disk breakpoint alone has no recoverable instruction width.
        with self.assertRaisesRegex(ValueError, "opcode 0xec"):
            self._decode([0xEC, 0, 0])


class DalvikVerifySyntheticTest(unittest.TestCase):
    def _run_verify(self, dex_bytes: bytes, *, stock_bytes: bytes | None = None,
                    fail_on_error: bool = False, framework=None, file_stem="app", **kwargs) -> dict:
        pool = framework or _base_framework_pool()
        with tempfile.TemporaryDirectory() as td:
            dex_p = Path(td) / (file_stem + ".dex")
            dex_p.write_bytes(dex_bytes)
            stock_p = None
            if stock_bytes is not None:
                stock_p = Path(td) / "stock.dex"
                stock_p.write_bytes(stock_bytes)
            return dv.verify_dex(dex_p, pool, stock_odex_path=stock_p, fail_on_error=fail_on_error, **kwargs)

    def test_each_type_instruction_checks_the_component_class(self):
        for op, opname in [(0x1C, "const-class"), (0x1F, "check-cast"), (0x20, "instance-of"),
                           (0x22, "new-instance"), (0x23, "new-array"), (0x24, "filled-new-array"),
                           (0x25, "filled-new-array/range")]:
            prefix = "[[" if op >= 0x23 else ""
            for present in (True, False):
                descriptor = prefix + ("La/Base;" if present else "La/Absent;")
                with self.subTest(op=opname, present=present):
                    app = {"desc": "Lt/Caller;", "flags": dv.ACC_PUBLIC, "direct_methods": [
                        ("m", "()V", dv.ACC_STATIC, lambda c: [
                            op, c.type_idx(descriptor), *([0] if op in (0x24, 0x25) else []), 0x0e])]}
                    result = self._run_verify(_build_synthetic_dex([app], extra_types=(descriptor,)))
                    self.assertEqual(result["pass"], present)
                    self.assertEqual([(v["op"], v["pc"], v["target"]) for v in result["violations"]],
                                     [] if present else [(opname, 0, descriptor)])
        # An array of primitive arrays needs no java class definition.
        dex = _build_synthetic_dex([{"desc": "Lt/Array;", "flags": dv.ACC_PUBLIC, "direct_methods": [
            ("m", "()V", dv.ACC_STATIC, lambda c: [0x23, c.type_idx("[[J"), 0x0e])]}], extra_types=("[[J",))
        self.assertTrue(self._run_verify(dex)["pass"])

    def test_typed_catch_lists_and_catch_all(self):
        exception = "Lt/TestException;"
        ex = {"desc": exception, "flags": dv.ACC_PUBLIC}
        for pad, handlers, present, fails in [
            (False, lambda c: b"\x01\x01" + _uleb128(c.type_idx(exception)) + b"\x01", True, False),
            (True, lambda c: b"\x01\x7f" + _uleb128(c.type_idx(exception)) + b"\x01\x02", False, True),
            (True, lambda c: b"\x01\x00\x01", False, False),
        ]:
            with self.subTest(pad=pad, present=present):
                insns = [0, 0x0e, 0x0e] if pad else [0, 0x0e]
                app = {"desc": "Lt/Caller;", "flags": dv.ACC_PUBLIC, "direct_methods": [
                    ("m", "()V", dv.ACC_STATIC, lambda c: (insns, handlers(c)))]}
                result = self._run_verify(_build_synthetic_dex([app, *([ex] if present else [])],
                                                               extra_types=(exception,)))
                self.assertEqual([(v["op"], v["pc"], v["target"]) for v in result["violations"]],
                                 [("catch", 1, exception)] if fails else [])

    def test_only_declared_app_libraries_resolve_types(self):
        pool = _base_framework_pool()
        target = "Lt/External;"
        pool.libraries["com.tcc.iap2.odex"] = dv.DexImage(_build_synthetic_dex(
            [{"desc": target, "flags": dv.ACC_PUBLIC}]), source="com.tcc.iap2.odex")
        dex = _build_synthetic_dex([{"desc": "Lt/Api;", "flags": dv.ACC_PUBLIC,
                                    "instance_fields": [("value", target, dv.ACC_PUBLIC)]}])
        for name in ("Iap2ServerApp", "Iap2ServerApp.rebuilt"):
            self.assertTrue(self._run_verify(dex, framework=pool, file_stem=name)["pass"])
        self.assertTrue(self._run_verify(dex, framework=pool, file_stem="arbitrary", app_name="Iap2ServerApp")["pass"])
        rep = self._run_verify(dex, framework=pool, file_stem="PhoneProjection")
        self.assertEqual([(v["op"], v["target"]) for v in rep["violations"]], [("field-type", target)])

    def test_header_field_and_transitive_super_resolution(self):
        child = {"desc": "Lt/Child;", "flags": dv.ACC_PUBLIC, "super": "Lt/Parent;",
                 "ifaces": ["Lt/Interface;"], "instance_fields": [("a", "[[Lt/Value;", dv.ACC_PUBLIC)],
                 "static_fields": [("b", "Lt/Value;", dv.ACC_STATIC)]}
        parent = {"desc": "Lt/Parent;", "flags": dv.ACC_PUBLIC, "super": "Lt/Base;"}
        interface = {"desc": "Lt/Interface;", "flags": dv.ACC_INTERFACE | dv.ACC_ABSTRACT}
        base = {"desc": "Lt/Base;", "flags": dv.ACC_PUBLIC}
        value = {"desc": "Lt/Value;", "flags": dv.ACC_PUBLIC}
        all_classes = [child, parent, interface, base, value]
        self.assertTrue(self._run_verify(_build_synthetic_dex(all_classes))["pass"])
        for omitted, want in [(parent, ["superclass"]), (interface, ["interface"]),
                              (value, ["field-type", "field-type"]), (base, ["superclass", "superclass"])]:
            with self.subTest(omitted=omitted["desc"]):
                rep = self._run_verify(_build_synthetic_dex([c for c in all_classes if c is not omitted]))
                self.assertEqual([v["op"] for v in rep["violations"]], want)
                self.assertTrue(all(omitted["desc"] in v["reason"] for v in rep["violations"]))
        base = {**base, "super": child["desc"]}
        rep = self._run_verify(_build_synthetic_dex([child, parent, interface, base, value]))
        self.assertFalse(rep["pass"])
        self.assertTrue(all("cyclic hierarchy" in v["reason"] for v in rep["violations"]))

    def test_native_abstract_prototype_parameter_and_return_resolution(self):
        for flag in (dv.ACC_NATIVE, dv.ACC_ABSTRACT):
            for param, ret, valid in [("[[La/Base;", "Ljava/lang/String;", True),
                                      ("[[Lt/Absent;", "Ljava/lang/String;", False),
                                      ("La/Base;", "[[Lt/Absent;", False)]:
                with self.subTest(flag=flag, param=param, ret=ret):
                    cls = {"desc": "Lt/Api;", "flags": dv.ACC_PUBLIC | dv.ACC_ABSTRACT,
                           "virtual_methods": [("call", f"(I{param}J){ret}", dv.ACC_PUBLIC | flag, None)]}
                    result = self._run_verify(_build_synthetic_dex([cls]))
                    self.assertEqual([(v["op"], v["target"]) for v in result["violations"]],
                                     [] if valid else [("prototype", "[[Lt/Absent;")])

    def test_added_foreign_package_missing_type_and_whole_class(self):
        stock = {"desc": "Lt/Original;", "flags": dv.ACC_PUBLIC}
        new = {"desc": "Lother/Added;", "flags": dv.ACC_PUBLIC, "direct_methods": [
            ("make", "()V", dv.ACC_STATIC, lambda c: [0x22, c.type_idx("Lt/Lost;"), 0x0e])]}
        target = {"desc": "Lt/Lost;", "flags": dv.ACC_PUBLIC}
        def verify(classes):
            return self._run_verify(_build_synthetic_dex(classes, extra_types=("Lt/Lost;",)),
                                    stock_bytes=_build_synthetic_dex([stock]), added_classes={new["desc"]},
                                    edited_methods={stock["desc"]: {"edit()V"}})
        self.assertTrue(verify([stock, new, target])["pass"])
        rep = verify([stock, new])
        self.assertEqual(rep["added_classes_verified"], 1)
        self.assertEqual([v["op"] for v in rep["violations"]], ["new-instance"])
        self.assertEqual(verify([stock])["violations"], [{"kind": "missing-added-class", "target": new["desc"]}])

    def test_catches_exact_3_bluetooth_094_private_access_violations(self):
        """Reproduce exact 0.9.4 Bluetooth.dex J.eQ->u.bu and u.run->J.lc (2x) private violations."""
        j_cls = "Lcom/broadcom/bt/service/btcmservice/J;"
        u_cls = "Lcom/broadcom/bt/service/btcmservice/u;"
        sock = "Landroid/bluetooth/BluetoothServerSocket;"

        dex = _build_synthetic_dex(
            [
                {
                    "desc": j_cls,
                    "flags": dv.ACC_PUBLIC,
                    "super": "Ljava/lang/Object;",
                    "instance_fields": [("lc", u_cls, dv.ACC_PRIVATE)],
                    "virtual_methods": [
                        ("eQ", "()V", dv.ACC_PUBLIC, lambda c: [
                            0x0054, c.field_idx(u_cls, "bu", sock),  # iget-object u->bu (PRIVATE!)
                            0x000E,  # return-void
                        ]),
                    ],
                },
                {
                    "desc": u_cls,
                    "flags": dv.ACC_PUBLIC,
                    "super": "Ljava/lang/Object;",
                    "instance_fields": [("bu", sock, dv.ACC_PRIVATE)],
                    "virtual_methods": [
                        ("run", "()V", dv.ACC_PUBLIC, lambda c: [
                            0x0054, c.field_idx(j_cls, "lc", u_cls),  # iget-object J->lc (PRIVATE!)
                            0x005B, c.field_idx(j_cls, "lc", u_cls),  # iput-object J->lc (PRIVATE!)
                            0x000E,  # return-void
                        ]),
                    ],
                },
            ],
            extra_fields=[(u_cls, "bu", sock), (j_cls, "lc", u_cls)],
        )
        rep = self._run_verify(dex, fail_on_error=False)
        self.assertFalse(rep["pass"])
        self.assertEqual(len(rep["violations"]), 3)
        self.assertEqual([v["kind"] for v in rep["violations"]], ["field-private-access"] * 3)
        self.assertEqual(rep["violations"][0]["caller"], f"{j_cls}->eQ()V")
        self.assertEqual(rep["violations"][0]["target"], f"{u_cls}->bu:{sock}")
        self.assertEqual(rep["violations"][1]["caller"], f"{u_cls}->run()V")
        self.assertEqual(rep["violations"][1]["target"], f"{j_cls}->lc:{u_cls}")
        self.assertEqual(rep["violations"][2]["caller"], f"{u_cls}->run()V")
        self.assertEqual(rep["violations"][2]["target"], f"{j_cls}->lc:{u_cls}")

        with self.assertRaisesRegex(RuntimeError, "violations=3"):
            self._run_verify(dex, fail_on_error=True)

    def test_valid_visibility_interface_object_fallback_and_array_clone(self):
        """Allow public/subclass-protected/same-pkg/SpannableString/interface-Object/array.clone."""
        dex = _build_synthetic_dex(
            [
                {
                    "desc": "Lb/Sub;",
                    "flags": dv.ACC_PUBLIC,
                    "super": "La/Base;",
                    "virtual_methods": [
                        ("ok", "()V", dv.ACC_PUBLIC, lambda c: [
                            0x0052, c.field_idx("La/Base;", "pubF", "I"),
                            0x0052, c.field_idx("La/Base;", "protF", "I"),
                            0x0060, c.field_idx("La/Base;", "statF", "I"),
                            0x106E, c.method_idx("Landroid/text/SpannableString;", "length", "()I"), 0x0000,
                            0x106E, c.method_idx("La/Base;", "protM", "()V"), 0x0000,
                            0x106F, c.method_idx("La/Base;", "pubM", "()V"), 0x0000,
                            0x0071, c.method_idx("La/Base;", "statM", "()V"), 0x0000,
                            0x1072, c.method_idx("La/Iface;", "ping", "()V"), 0x0000,
                            0x1072, c.method_idx("La/Iface;", "toString", "()Ljava/lang/String;"), 0x0000,
                            0x106E, c.method_idx("[I", "clone", "()Ljava/lang/Object;"), 0x0000,
                            0x000E,
                        ]),
                    ],
                },
            ],
            extra_fields=[
                ("La/Base;", "pubF", "I"),
                ("La/Base;", "protF", "I"),
                ("La/Base;", "statF", "I"),
            ],
            extra_methods=[
                ("Landroid/text/SpannableString;", "length", "()I"),
                ("La/Base;", "protM", "()V"),
                ("La/Base;", "pubM", "()V"),
                ("La/Base;", "statM", "()V"),
                ("La/Iface;", "ping", "()V"),
                ("La/Iface;", "toString", "()Ljava/lang/String;"),
                ("[I", "clone", "()Ljava/lang/Object;"),
            ],
        )
        rep = self._run_verify(dex, fail_on_error=True)
        self.assertTrue(rep["pass"])
        self.assertEqual(rep["resolved_fields"], 3)
        self.assertEqual(rep["resolved_methods"], 7)
        self.assertEqual(rep["violations"], [])

    def test_catches_visibility_static_and_invoke_kind_violations(self):
        dex = _build_synthetic_dex(
            [
                {
                    "desc": "Lb/Outsider;",
                    "flags": dv.ACC_PUBLIC,
                    "super": "Ljava/lang/Object;",
                    "virtual_methods": [
                        ("bad", "()V", dv.ACC_PUBLIC, lambda c: [
                            0x0052, c.field_idx("La/Base;", "protF", "I"),      # 1: protected from non-subclass
                            0x0052, c.field_idx("La/Base;", "pkgF", "I"),       # 2: package-private cross-pkg
                            0x0060, c.field_idx("La/PkgOnly;", "x", "I"),       # 3: inaccessible class
                            0x0052, c.field_idx("La/Base;", "statF", "I"),      # 4: iget on static field
                            0x0060, c.field_idx("La/Base;", "pubF", "I"),       # 5: sget on instance field
                            0x106E, c.method_idx("La/Base;", "statM", "()V"), 0x0000,  # 6: invoke-virtual on static
                            0x0071, c.method_idx("La/Base;", "pubM", "()V"), 0x0000,   # 7: invoke-static on virtual
                            0x1070, c.method_idx("La/Base;", "pubM", "()V"), 0x0000,   # 8: invoke-direct on virtual
                            0x1072, c.method_idx("La/Base;", "pubM", "()V"), 0x0000,   # 9: invoke-interface on class
                            0x106E, c.method_idx("La/Iface;", "ping", "()V"), 0x0000,  # 10: invoke-virtual on iface
                            0x106F, c.method_idx("La/Base;", "pubM", "()V"), 0x0000,   # 11: invoke-super non-super
                            0x000E,
                        ]),
                    ],
                },
            ],
            extra_fields=[
                ("La/Base;", "protF", "I"),
                ("La/Base;", "pkgF", "I"),
                ("La/PkgOnly;", "x", "I"),
                ("La/Base;", "statF", "I"),
                ("La/Base;", "pubF", "I"),
            ],
            extra_methods=[
                ("La/Base;", "statM", "()V"),
                ("La/Base;", "pubM", "()V"),
                ("La/Iface;", "ping", "()V"),
            ],
        )
        rep = self._run_verify(dex, fail_on_error=False)
        self.assertFalse(rep["pass"])
        kinds = [v["kind"] for v in rep["violations"]]
        self.assertEqual(
            kinds,
            [
                "field-protected-access",
                "field-package-private-access",
                "field-class-access",
                "field-static-mismatch",
                "field-static-mismatch",
                "invoke-kind-mismatch",
                "invoke-kind-mismatch",
                "invoke-kind-mismatch",
                "invoke-kind-mismatch",
                "invoke-kind-mismatch",
                "invoke-kind-mismatch",
            ],
        )

    def test_app_local_interface_shadows_unrelated_framework_interface(self):
        # The synthetic framework defines La/Iface;->ping()V. The app ships its own interface.
        app = {"desc": "Lp/App;", "flags": dv.ACC_PUBLIC, "ifaces": ["La/Iface;"],
               "virtual_methods": [("call", "()V", dv.ACC_PUBLIC, lambda c: [
                   0x106E, c.method_idx("Lp/App;", "ping", "()V"), 0, 0x000E])]}
        iface = {"desc": "La/Iface;", "flags": dv.ACC_PUBLIC | dv.ACC_INTERFACE}
        dex = _build_synthetic_dex([app, iface], extra_methods=[("Lp/App;", "ping", "()V")])
        stock = _build_synthetic_dex([iface])
        rep = self._run_verify(dex, stock_bytes=stock)
        self.assertFalse(rep["pass"])
        self.assertEqual([v["target"] for v in rep["new_unresolved_details"]], ["Lp/App;->ping()V"])

    def test_invoke_argument_words(self):
        proto = "(JD[J[[DLjava/lang/String;)V"
        self.assertEqual(dv._proto_arg_words(proto, is_static=True), 7)
        self.assertEqual(dv._proto_arg_words(proto, is_static=False), 8)
        # Check both instruction formats and both resolved and absent targets.
        for op, owner, name, sig in [(0x006E, "La/Base;", "pubM", "()V"),
                                     (0x0677, "Lmissing;", "m", proto)]:
            with self.subTest(op=op):
                dex = _build_synthetic_dex([{
                    "desc": "Lp/Test;", "flags": dv.ACC_PUBLIC,
                    "virtual_methods": [("call", "()V", dv.ACC_PUBLIC, lambda c: [
                        op, c.method_idx(owner, name, sig), 0, 0x000E])],
                }], extra_methods=[(owner, name, sig)])
                rep = self._run_verify(dex)
                self.assertEqual([v["kind"] for v in rep["violations"]], ["invoke-argc-mismatch"])

    def test_immediate_move_result_type(self):
        for ret, correct in [("[D", 12), ("Ljava/lang/String;", 12), ("Z", 10), ("I", 10),
                             ("D", 11), ("J", 11), ("V", None)]:
            for move in (10, 11, 12):
                with self.subTest(ret=ret, move=move):
                    sig = "()" + ret
                    dex = _build_synthetic_dex([{
                        "desc": "Lp/Test;", "flags": dv.ACC_PUBLIC,
                        "direct_methods": [("value", sig, dv.ACC_PUBLIC | dv.ACC_STATIC, None)],
                        "virtual_methods": [("call", "()V", dv.ACC_PUBLIC, lambda c: [
                            0x0071, c.method_idx("Lp/Test;", "value", sig), 0, move, 0x000E])],
                    }])
                    rep = self._run_verify(dex)
                    self.assertEqual([v["kind"] for v in rep["violations"]],
                                     [] if move == correct else ["move-result-type-mismatch"])

    def test_fails_on_unresolved_in_danpung_class_and_new_unresolved(self):
        dex = _build_synthetic_dex(
            [
                {
                    "desc": "Lkr/danpung/DanpungCpInput;",
                    "flags": dv.ACC_PUBLIC,
                    "super": "Ljava/lang/Object;",
                    "direct_methods": [
                        ("frameBytes", "()V", dv.ACC_PUBLIC | dv.ACC_STATIC, lambda c: [
                            0x1071, c.method_idx("Lkr/danpung/DanpungPhoneFrame;", "known", "(I)Z"), 0x0000,
                            0x000E,
                        ]),
                    ],
                },
            ],
            extra_methods=[("Lkr/danpung/DanpungPhoneFrame;", "known", "(I)Z")],
        )
        stock = _build_synthetic_dex([
            {"desc": "La/Empty;", "flags": dv.ACC_PUBLIC, "super": "Ljava/lang/Object;"},
        ])
        rep = self._run_verify(dex, stock_bytes=stock, fail_on_error=False)
        self.assertFalse(rep["pass"])
        self.assertEqual(rep["new_unresolved"], 1)
        self.assertEqual(rep["danpung_or_patched_unresolved"], 1)
        with self.assertRaisesRegex(RuntimeError, "new_unresolved=1"):
            self._run_verify(dex, stock_bytes=stock, fail_on_error=True)


def _scope_framework_pool() -> dv.ClassPool:
    """Base pool plus abstract, final and package-private interface targets for scope checks."""
    pool = _base_framework_pool()
    pool.add_image(dv.DexImage(_build_synthetic_dex([
        {"desc": "La/Abstract;", "flags": dv.ACC_PUBLIC | dv.ACC_ABSTRACT},
        {"desc": "La/Final;", "flags": dv.ACC_PUBLIC | dv.ACC_FINAL},
        {"desc": "La/PkgIface;", "flags": dv.ACC_INTERFACE | dv.ACC_ABSTRACT},
    ]), source="synthetic-scope.dex", verify_header=True))
    return pool


def _type_insn(op: int, type_idx: int) -> list[int]:
    """One type instruction with zero registers/arguments followed by return-void."""
    return [op, type_idx, *([0] if op in (0x24, 0x25) else []), 0x000E]


class TypeScopeChecksTest(unittest.TestCase):
    """단풍/신규/수정 범위의 가시성·new-instance·superclass·interface 검사와 핸들러 주소 단언."""

    DANPUNG = "Lkr/danpung/scope/Caller;"
    OPS = [(0x1C, "const-class", ""), (0x1F, "check-cast", ""), (0x20, "instance-of", ""),
           (0x22, "new-instance", ""), (0x23, "new-array", "[["), (0x24, "filled-new-array", "["),
           (0x25, "filled-new-array/range", "[")]

    def verify(self, classes, *, extra_types=(), stock=None, **kwargs) -> dict:
        dex = _build_synthetic_dex(classes, extra_types=extra_types)
        return DalvikVerifySyntheticTest._run_verify(
            None, dex, stock_bytes=stock, framework=_scope_framework_pool(), **kwargs)

    @staticmethod
    def kinds(rep) -> list[tuple[str, str]]:
        return [(v["kind"], v.get("op", "")) for v in rep["violations"]]

    def test_type_instruction_class_access_in_scope_only(self):
        for op, name, prefix in self.OPS:
            for caller, target, added, want in [
                (self.DANPUNG, "La/PkgOnly;", False, True),    # 단풍 클래스: 다른 패키지의 비공개 클래스
                (self.DANPUNG, "La/Base;", False, False),      # 공개 클래스
                ("La/Same;", "La/PkgOnly;", True, False),      # 신규 클래스지만 같은 패키지
                ("Lt/Added;", "La/PkgOnly;", True, True),      # 신규 클래스, 다른 패키지
                ("Lt/Stock;", "La/PkgOnly;", False, False),    # 범위 밖 순정 코드는 런타임 판정에 맡긴다
            ]:
                descriptor = prefix + target
                with self.subTest(op=name, caller=caller, target=target):
                    app = {"desc": caller, "flags": dv.ACC_PUBLIC, "direct_methods": [
                        ("m", "()V", dv.ACC_STATIC, lambda c, op=op, d=descriptor: _type_insn(op, c.type_idx(d)))]}
                    rep = self.verify([app], extra_types=(descriptor,),
                                      added_classes={caller} if added else None)
                    self.assertEqual([(v["kind"], v["op"], v["target"]) for v in rep["violations"]],
                                     [("type-class-access", name, descriptor)] if want else [])
                    self.assertEqual(rep["pass"], not want)

    def test_catch_type_class_access(self):
        for caller, want in [(self.DANPUNG, [("type-class-access", "catch")]), ("Lt/Stock;", [])]:
            for target, expected in [("La/PkgOnly;", want), ("La/Base;", [])]:
                with self.subTest(caller=caller, target=target):
                    app = {"desc": caller, "flags": dv.ACC_PUBLIC, "direct_methods": [
                        ("m", "()V", dv.ACC_STATIC, lambda c, t=target: (
                            [0, 0x0E], b"\x01\x01" + _uleb128(c.type_idx(t)) + b"\x01"))]}
                    self.assertEqual(self.kinds(self.verify([app], extra_types=(target,))), expected)

    def test_field_type_and_prototype_class_access_is_advisory_in_scope_only(self):
        # Dalvik(lookupClassByDescriptor/setTypesFromSignature)은 필드 타입·원형을 접근 검사하지 않는다.
        # 따라서 위반이 아니라 advisory_type_access에만 남고 pass는 유지된다.
        hidden, public = "La/PkgOnly;", "La/Base;"
        for caller, added, scoped in [(self.DANPUNG, False, True), ("Lt/Added;", True, True),
                                      ("La/Same;", True, False), ("Lt/Stock;", False, False)]:
            for target, hit in [(hidden, True), ("[[" + hidden, True), (public, False)]:
                with self.subTest(caller=caller, target=target):
                    app = {"desc": caller, "flags": dv.ACC_PUBLIC,
                           "instance_fields": [("f", target, dv.ACC_PUBLIC)],
                           "virtual_methods": [("m", f"(I{target})V", dv.ACC_PUBLIC | dv.ACC_ABSTRACT, None),
                                               ("r", f"(){target}", dv.ACC_PUBLIC | dv.ACC_NATIVE, None)]}
                    rep = self.verify([app], added_classes={caller} if added else None)
                    self.assertEqual(rep["violations"], [])
                    self.assertTrue(rep["pass"])
                    want = ["field-type", "prototype", "prototype"] if hit and scoped else []
                    self.assertEqual([a["op"] for a in rep["advisory_type_access_details"]], want)
                    self.assertEqual(rep["advisory_type_access"], len(want))
                    self.assertTrue(all(a["target"] == target for a in rep["advisory_type_access_details"]))
        # Dalvik이 검증하는 단풍 메서드 원형(접근 불가 매개변수 + return-void)은 통과해야 한다.
        app = {"desc": "Lkr/danpung/x/H;", "flags": dv.ACC_PUBLIC, "direct_methods": [
            ("h", f"(Ljava/lang/Object;{hidden})V", dv.ACC_STATIC, [0x000E])]}
        rep = self.verify([app])
        self.assertTrue(rep["pass"])
        self.assertEqual(rep["advisory_type_access"], 1)

    def test_new_instance_requires_concrete_class(self):
        for target, bad in [("La/Iface;", True), ("La/Abstract;", True), ("La/Base;", False),
                            ("La/Final;", False)]:
            for op, name, _ in self.OPS[:4]:
                for caller in (self.DANPUNG, "Lt/Stock;"):
                    with self.subTest(target=target, op=name, caller=caller):
                        app = {"desc": caller, "flags": dv.ACC_PUBLIC, "direct_methods": [
                            ("m", "()V", dv.ACC_STATIC, lambda c, op=op, t=target: _type_insn(op, c.type_idx(t)))]}
                        rep = self.verify([app], extra_types=(target,))
                        want = bad and name == "new-instance" and caller == self.DANPUNG
                        self.assertEqual(self.kinds(rep), [("type-instantiation", "new-instance")] if want else [])

    def test_superclass_must_be_accessible_non_final_class(self):
        for parent, want in [("La/Base;", []), ("La/Abstract;", []),
                             ("La/Final;", [("superclass-incompatible", "superclass")]),
                             ("La/Iface;", [("superclass-incompatible", "superclass")]),
                             ("La/PkgOnly;", [("type-class-access", "superclass")])]:
            for caller in ("Lkr/danpung/scope/Sub;", "Lcom/ev6/cpwl/DanpungSub;", "Lt/Sub;"):
                with self.subTest(parent=parent, caller=caller):
                    rep = self.verify([{"desc": caller, "flags": dv.ACC_PUBLIC, "super": parent}])
                    self.assertEqual(self.kinds(rep), want if dv.is_danpung_class(caller) else [])
        # A new class inside the target's package may extend its package-private class.
        rep = self.verify([{"desc": "La/Sub;", "flags": dv.ACC_PUBLIC, "super": "La/PkgOnly;"}],
                          added_classes={"La/Sub;"})
        self.assertTrue(rep["pass"])

    def test_implemented_type_must_be_accessible_interface(self):
        for iface, want in [("La/Iface;", []),
                            ("La/Base;", [("interface-incompatible", "interface")]),
                            ("La/Abstract;", [("interface-incompatible", "interface")]),
                            ("La/PkgIface;", [("type-class-access", "interface")])]:
            for caller, added in [(self.DANPUNG, False), ("Lt/Added;", True), ("Lt/Stock;", False)]:
                with self.subTest(iface=iface, caller=caller):
                    rep = self.verify([{"desc": caller, "flags": dv.ACC_PUBLIC, "ifaces": [iface]}],
                                      added_classes={caller} if added else None)
                    self.assertEqual(self.kinds(rep), want if caller != "Lt/Stock;" else [])
        rep = self.verify([{"desc": "La/Impl;", "flags": dv.ACC_PUBLIC, "ifaces": ["La/PkgIface;"]}],
                          added_classes={"La/Impl;"})
        self.assertTrue(rep["pass"])

    def test_modified_stock_class_and_method_enter_scope(self):
        body = lambda c: _type_insn(0x22, c.type_idx("La/Iface;"))  # noqa: E731
        stock = {"desc": "Lt/Stock;", "flags": dv.ACC_PUBLIC, "super": "La/Final;",
                 "direct_methods": [("m", "()V", dv.ACC_STATIC, body)]}
        stock_dex = _build_synthetic_dex([stock], extra_types=("La/Iface;",))
        added_method = {**stock, "direct_methods": [*stock["direct_methods"], ("n", "()V", dv.ACC_STATIC, None)]}
        header = {**stock, "super": "La/Base;"}
        header_stock = _build_synthetic_dex([header], extra_types=("La/Iface;",))
        gained_field = {**stock, "instance_fields": [("f", "La/PkgOnly;", dv.ACC_PUBLIC)]}
        flags_changed = {**stock, "flags": dv.ACC_PUBLIC | dv.ACC_FINAL}
        # dexopt가 ODEX class_def에 남기는 CLASS_ISPREVERIFIED|CLASS_ISOPTIMIZED 비트는 수정이 아니다.
        odex_stock = _build_synthetic_dex([{**stock, "flags": dv.ACC_PUBLIC | 0x30000}], extra_types=("La/Iface;",))
        super_bad = [("superclass-incompatible", "superclass")]
        for label, final, base, edited, want, advisory in [
            ("unchanged", stock, stock_dex, None, [], 0),
            ("edited", stock, stock_dex, {"Lt/Stock;": {"m()V"}},
             [*super_bad, ("type-instantiation", "new-instance")], 0),
            ("new-method", added_method, stock_dex, None, super_bad, 0),
            ("header-changed", stock, header_stock, None, super_bad, 0),
            ("gained-field", gained_field, stock_dex, None, super_bad, 1),
            ("flags-changed", flags_changed, stock_dex, None, super_bad, 0),
            ("odex-preverified-bits", stock, odex_stock, None, [], 0),
        ]:
            with self.subTest(label=label):
                rep = self.verify([final], extra_types=("La/Iface;",), stock=base, edited_methods=edited)
                self.assertEqual(self.kinds(rep), want)
                self.assertEqual(rep["advisory_type_access"], advisory)
        # 순정과 같은 필드를 가진 순정 클래스는 범위 밖이다(필드 타입 참고 기록도 없다).
        same_fields = _build_synthetic_dex([gained_field], extra_types=("La/Iface;",))
        rep = self.verify([gained_field], extra_types=("La/Iface;",), stock=same_fields)
        self.assertEqual((self.kinds(rep), rep["advisory_type_access"], rep["type_access_checks"]), ([], 0, 0))

    def test_cli_edited_methods_map_brings_stock_body_edits_into_scope(self):
        # 순정 ODEX 코드는 dexopt quickening과 인덱스 재배치로 바이트가 달라 본문 수정을 추론할 수 없다.
        # 체인 밖 단독 실행은 포터 차분 지도를 --edited-methods로 받아 같은 범위를 재현한다.
        import contextlib
        import io
        import json
        from unittest import mock

        body = lambda c: _type_insn(0x22, c.type_idx("La/Iface;"))  # noqa: E731
        stock = {"desc": "Lt/Stock;", "flags": dv.ACC_PUBLIC, "direct_methods": [("m", "()V", dv.ACC_STATIC, body)]}
        dex = _build_synthetic_dex([stock], extra_types=("La/Iface;",))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "app.dex").write_bytes(dex)
            (root / "stock.dex").write_bytes(dex)
            good = root / "edited.json"
            good.write_text(json.dumps({"Lt/Stock;": ["m()V"]}), encoding="utf-8")
            bad = root / "bad.json"
            bad.write_text(json.dumps({"Lt/Stock;": "m()V"}), encoding="utf-8")
            base = ["dalvik_verify", "--framework", str(root), "--dex", str(root / "app.dex"),
                    "--stock-odex", str(root / "stock.dex"), "--app", "Bluetooth", "--no-fail"]
            for extra, want in [([], []), (["--edited-methods", str(good)], [("type-instantiation", "new-instance")])]:
                with self.subTest(extra=extra):
                    out = io.StringIO()
                    with mock.patch.object(dv, "build_framework_pool", lambda *_: _scope_framework_pool()),                             mock.patch.object(sys, "argv", base + extra), contextlib.redirect_stdout(out):
                        dv.main()
                    rep = json.loads(out.getvalue())
                    self.assertEqual(self.kinds(rep), want)
                    self.assertEqual(rep["edited_methods_supplied"], len(extra) // 2)
            with mock.patch.object(dv, "build_framework_pool", lambda *_: _scope_framework_pool()),                     mock.patch.object(sys, "argv", base + ["--edited-methods", str(bad)]):
                with self.assertRaisesRegex(ValueError, "class descriptor"):
                    dv.main()

    def test_handler_and_try_addresses_are_instruction_starts(self):
        exc = "La/Base;"
        two_unit = [0x0013, 0x0000, 0x000E]               # const/16 v0, #0 ; return-void
        payload = [0x000E, 0x0300, 0x0001, 0x0000, 0x0000]  # return-void ; fill-array-data payload
        cases = [
            ("catch-all in range", [0, 0x0E], lambda c: b"\x01\x00\x01", None, []),
            ("catch-all past end", [0, 0x0E], lambda c: b"\x01\x00\x02", None,
             [("catch-handler-address", "catch-all", 2)]),
            ("catch-all far past end", [0, 0x0E], lambda c: b"\x01\x00\x7f", None,
             [("catch-handler-address", "catch-all", 127)]),
            ("catch-all mid-instruction", two_unit, lambda c: b"\x01\x00\x01", None,
             [("catch-handler-address", "catch-all", 1)]),
            ("catch-all at payload", payload, lambda c: b"\x01\x00\x01", None,
             [("catch-handler-address", "catch-all", 1)]),
            ("typed catch past end", [0, 0x0E], lambda c: b"\x01\x01" + _uleb128(c.type_idx(exc)) + b"\x05",
             None, [("catch-handler-address", "catch", 5)]),
            ("typed and catch-all", two_unit,
             lambda c: b"\x01\x7f" + _uleb128(c.type_idx(exc)) + b"\x01\x02", None,
             [("catch-handler-address", "catch", 1)]),
            ("try past end", [0, 0x0E], lambda c: b"\x01\x00\x01", (1, 4), [("try-range", "try", 1)]),
            ("try empty", [0, 0x0E], lambda c: b"\x01\x00\x01", (0, 0), [("try-range", "try", 0)]),
            ("try mid-instruction", two_unit, lambda c: b"\x01\x00\x02", (1, 1), [("try-range", "try", 1)]),
            # scanTryCatchBlocks는 페이로드 표 시작도 명령 폭이 기록된 위치로 보므로 try 시작으로 허용한다.
            ("try at payload start", payload, lambda c: b"\x01\x00\x00", (1, 4), []),
            ("try inside payload", payload, lambda c: b"\x01\x00\x00", (2, 3), [("try-range", "try", 2)]),
        ]
        for label, insns, handlers, try_range, want in cases:
            # 범위 밖 순정 호출자에서도 구조 단언은 항상 적용된다.
            for caller in ("Lt/Stock;", self.DANPUNG):
                with self.subTest(label=label, caller=caller):
                    def code(c, insns=insns, handlers=handlers, try_range=try_range):
                        return (insns, handlers(c), *([try_range] if try_range else []))
                    app = {"desc": caller, "flags": dv.ACC_PUBLIC,
                           "direct_methods": [("m", "()V", dv.ACC_STATIC, code)]}
                    rep = self.verify([app], extra_types=(exc,))
                    self.assertEqual([(v["kind"], v["op"], v["pc"]) for v in rep["violations"]], want)
                    self.assertEqual(rep["pass"], not want)
                    self.assertTrue(all(v["caller"] == f"{caller}->m()V" for v in rep["violations"]))


def _build_arm_elf(sections, *, machine: int = 40, e_type: int = 3) -> bytes:
    """Minimal ELF32 LE image. sections: (name, sh_type, sh_flags, body, link_name, entsize)."""
    sections = [*sections, (".shstrtab", 3, 0, None, None, 0)]
    shstr = bytearray(b"\x00")
    name_offs = []
    for name, *_ in sections:
        name_offs.append(len(shstr))
        shstr += name.encode("ascii") + b"\x00"
    index = {s[0]: i + 1 for i, s in enumerate(sections)}
    buf = bytearray(52)
    headers = [(0,) * 10]
    for (name, kind, flags, body, link, entsize), noff in zip(sections, name_offs):
        body = bytes(shstr) if body is None else body
        while len(buf) % 8:
            buf.append(0)
        off = len(buf)
        buf += body
        headers.append((noff, kind, flags, off if flags & 2 else 0, off, len(body),
                        index.get(link, 0), 0, 4, entsize))
    while len(buf) % 4:
        buf.append(0)
    shoff = len(buf)
    for h in headers:
        buf += struct.pack("<10I", *h)
    struct.pack_into("<4sBBBB8sHHIIIIIHHHHHH", buf, 0, b"\x7fELF", 1, 1, 1, 0, b"\x00" * 8,
                     e_type, machine, 1, 0, 0, shoff, 0x05000000, 52, 32, 0, 40, len(headers), len(headers) - 1)
    return bytes(buf)


def _dynsym(symbols) -> tuple[bytes, bytes]:
    """symbols: (name, shndx, bind). Returns (.dynsym, .dynstr)."""
    strtab = bytearray(b"\x00")
    table = bytearray(16)
    for name, shndx, bind in symbols:
        table += struct.pack("<IIIBBH", len(strtab), 0x100, 4, (bind << 4) | 2, 0, shndx)
        strtab += name.encode("ascii") + b"\x00"
    return bytes(table), bytes(strtab)


def _libd_elf(rodata: bytes, *, symbols=(("JNI_OnLoad", 1, 1),), data: bytes = b"", **kwargs) -> bytes:
    dynsym, dynstr = _dynsym(symbols)
    return _build_arm_elf([
        (".rodata", 1, 0x2, rodata, None, 0),
        (".dynsym", 11, 0x2, dynsym, ".dynstr", 16),
        (".dynstr", 3, 0x2, dynstr, None, 0),
        (".data", 1, 0x3, data, None, 0),
        (".comment", 1, 0, b"DPJNI01\x00 in non-alloc notes is ignored", None, 0),
    ], **kwargs)


class JniScopeAndElfTableTest(unittest.TestCase):
    bridge = "Lkr/danpung/dnative/Bridge;"
    rows = [(bridge, "frame", "(I)V"), (bridge, "frame", "([B)I")]

    def bridge_dex(self):
        return _build_synthetic_dex([{"desc": self.bridge, "flags": dv.ACC_PUBLIC, "direct_methods": [
            (name, proto, dv.ACC_STATIC | dv.ACC_NATIVE, None) for _, name, proto in self.rows]}])

    def test_scope_covers_all_danpung_classes_and_new_stock_natives(self):
        final = _build_synthetic_dex([
            {"desc": "Lkr/danpung/lanes/DanpungLane;", "flags": dv.ACC_PUBLIC,
             "direct_methods": [("encode", "(I)[B", dv.ACC_STATIC | dv.ACC_NATIVE, None)]},
            {"desc": "Lcom/ev6/cpwl/DanpungCp;", "flags": dv.ACC_PUBLIC,
             "virtual_methods": [("tick", "()V", dv.ACC_PUBLIC | dv.ACC_NATIVE, None)]},
            {"desc": "Loem/Media;", "flags": dv.ACC_PUBLIC, "virtual_methods": [
                ("play", "()V", dv.ACC_PUBLIC | dv.ACC_NATIVE, None),    # 순정 native: 범위 밖
                ("stop", "()V", dv.ACC_PUBLIC | dv.ACC_NATIVE, None),    # 순정에 없는 새 native
                ("seek", "(J)V", dv.ACC_PUBLIC | dv.ACC_NATIVE, None)]},  # 순정 Java → native 전환
        ])
        stock = _build_synthetic_dex([{"desc": "Loem/Media;", "flags": dv.ACC_PUBLIC, "virtual_methods": [
            ("play", "()V", dv.ACC_PUBLIC | dv.ACC_NATIVE, None),
            ("seek", "(J)V", dv.ACC_PUBLIC, [0x000E])]}])
        danpung = [("Lcom/ev6/cpwl/DanpungCp;", "tick", "()V"), ("Lkr/danpung/lanes/DanpungLane;", "encode", "(I)[B")]
        new = [("Loem/Media;", "seek", "(J)V"), ("Loem/Media;", "stop", "()V")]

        rep = dv.verify_jni_bindings(final, {}, fail_on_error=False)
        self.assertEqual(rep["violations"], [f"missing RegisterNatives: {o}->{n}{p}" for o, n, p in danpung])
        self.assertEqual((rep["danpung_native_methods"], rep["new_native_methods"], rep["stock_compared"]),
                         (2, 0, False))
        with tempfile.TemporaryDirectory() as directory:
            stock_path = Path(directory) / "Media.odex"
            stock_path.write_bytes(stock)
            for stock_arg in (stock, stock_path):
                with self.subTest(stock=type(stock_arg).__name__):
                    rep = dv.verify_jni_bindings(final, {}, stock_dex=stock_arg, fail_on_error=False)
                    self.assertEqual(rep["violations"], [f"missing RegisterNatives: {o}->{n}{p}"
                                                         for o, n, p in sorted(danpung + new)])
                    self.assertEqual((rep["native_methods"], rep["new_native_methods"]), (4, 4))
        with self.assertRaisesRegex(RuntimeError, "missing RegisterNatives: Loem/Media;->seek"):
            dv.verify_jni_bindings(final, {"libDLanes.so": {"RegisterNatives": danpung}}, stock_dex=stock)
        rep = dv.verify_jni_bindings(final, {"libDLanes.so": {"RegisterNatives": danpung + new}},
                                     stock_dex=stock, fail_on_error=False)
        self.assertEqual(rep["violations"], ["missing RegisterNatives: Loem/Media;->play()V"])
        self.assertEqual(rep["stock_native_overrides"], [])
        # 명시적 소유자 전체를 바인딩하고, 순정 native 인수는 별도 기록한다.
        rep = dv.verify_jni_bindings(final, {"libDLanes.so": {"RegisterNatives": [
            *danpung, *new, ("Loem/Media;", "play", "()V")]}}, stock_dex=stock, fail_on_error=False)
        self.assertEqual(rep["violations"], [])
        self.assertEqual(rep["stock_native_overrides"], ["Loem/Media;->play()V"])
        self.assertEqual((rep["native_methods"], rep["registrations"]), (5, 5))
        # A stock native that is no longer declared is still an unmatched registration.
        rep = dv.verify_jni_bindings(final, {"libDLanes.so": {"RegisterNatives": [
            *danpung, *new, ("Loem/Media;", "play", "()V"), ("Loem/Media;", "pause", "()V")]}},
                                     stock_dex=stock, fail_on_error=False)
        self.assertEqual(rep["violations"], ["no matching ACC_NATIVE declaration: Loem/Media;->pause()V"])
        # Without a baseline an explicitly registered owner keeps the whole-class bijection.
        rep = dv.verify_jni_bindings(final, {"libDLanes.so": {"RegisterNatives": danpung + new}},
                                     fail_on_error=False)
        self.assertEqual(rep["violations"], ["missing RegisterNatives: Loem/Media;->play()V"])

    def test_dpjni_table_roundtrip_from_elf_rodata(self):
        table = dv.build_dpjni_table(self.rows)
        self.assertEqual(table[:8], b"DPJNI01\x00")
        self.assertEqual(struct.unpack_from("<II", table, 8),
                         (2, len(table) - 16))
        elf = _libd_elf(b"\x00" * 8 + table + b"tail")
        self.assertEqual(dv.read_dpjni_table(elf), self.rows)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "libDTest.so"
            path.write_bytes(elf)
            self.assertEqual(dv.read_dpjni_table(path), self.rows)
            for spec in (elf, path):
                with self.subTest(spec=type(spec).__name__):
                    rep = dv.verify_jni_bindings(self.bridge_dex(), {"libDTest.so": spec})
                    self.assertEqual((rep["pass"], rep["native_methods"], rep["registrations"],
                                      rep["elf_tables"]), (True, 2, 2, ["libDTest.so"]))
        self.assertEqual(dv.read_dpjni_table(_libd_elf(dv.build_dpjni_table([]))), [])

    def test_dpjni_table_layout_rejections(self):
        table = dv.build_dpjni_table(self.rows)
        recount = bytearray(table)
        struct.pack_into("<I", recount, 8, 3)
        unterminated = bytearray(table)
        unterminated[-1] = ord("V")
        bad_payload = b"kr/danpung/X\x00f\x00(I)V\x00"
        bad_row = struct.pack("<8sII", dv.DPJNI_MAGIC, 1, len(bad_payload)) + bad_payload
        no_sections = bytearray(_libd_elf(table))
        struct.pack_into("<I", no_sections, 32, 0)
        cases = [
            ("missing", _libd_elf(b"\x00" * 16), "not found"),
            ("two tables", _libd_elf(table + table), "exactly one"),
            ("writable section", _libd_elf(b"\x00" * 4, data=table), "outside read-only .rodata"),
            ("rodata and data", _libd_elf(table, data=table), "outside read-only .rodata"),
            ("misaligned", _libd_elf(b"\x00\x00" + table), "4-byte aligned"),
            ("truncated header", _libd_elf(table[:12]), "truncated DPJNI01 header"),
            ("truncated rows", _libd_elf(table[:-3]), "truncated DPJNI01 rows"),
            ("count mismatch", _libd_elf(bytes(recount)), "does not match"),
            ("unterminated", _libd_elf(bytes(unterminated)), "NUL-terminated"),
            ("malformed row", _libd_elf(bad_row), "malformed RegisterNatives row"),
            ("x86 machine", _libd_elf(table, machine=3), "EM_ARM"),
            ("executable", _libd_elf(table, e_type=2), "ET_DYN"),
            ("no section headers", bytes(no_sections), "section headers required"),
            ("not ELF", b"\x00" * 64, "ELF32"),
        ]
        for label, elf, message in cases:
            with self.subTest(label=label):
                with self.assertRaisesRegex(ValueError, message):
                    dv.read_dpjni_table(elf)
                with self.assertRaisesRegex(ValueError, message):
                    dv.verify_jni_bindings(self.bridge_dex(), {"libDTest.so": elf})
        for row in [("kr/danpung/X", "f", "(I)V"), (self.bridge, "a/b", "()V"), (self.bridge, "f", "(I"),
                    (self.bridge, "f", "(Q)V"), (self.bridge, "f", "()[V"), (self.bridge, "", "()V")]:
            with self.subTest(row=row):
                with self.assertRaises(ValueError):
                    dv.build_dpjni_table([row])
                with self.assertRaises(ValueError):
                    dv.verify_jni_bindings(self.bridge_dex(), {"libDTest.so": {"RegisterNatives": [row]}})
        with self.assertRaisesRegex(ValueError, "explicit RegisterNatives"):
            dv.verify_jni_bindings(self.bridge_dex(), {"libprojection.so": _libd_elf(table)})

    def test_elf_mismatch_duplicates_and_implicit_java_exports(self):
        dex = self.bridge_dex()
        one = dv.build_dpjni_table(self.rows[:1])
        rep = dv.verify_jni_bindings(dex, {"libDTest.so": _libd_elf(one)}, fail_on_error=False)
        self.assertEqual(rep["violations"], [f"missing RegisterNatives: {self.bridge}->frame([B)I"])
        dup = dv.build_dpjni_table([*self.rows, self.rows[0]])
        with self.assertRaisesRegex(RuntimeError, "duplicate registration in libDTest.so and libDTest.so"):
            dv.verify_jni_bindings(dex, {"libDTest.so": _libd_elf(dup)})
        with self.assertRaisesRegex(RuntimeError, "duplicate registration in libDA.so and libDB.so"):
            dv.verify_jni_bindings(dex, {"libDA.so": _libd_elf(dv.build_dpjni_table(self.rows)),
                                         "libDB.so": {"RegisterNatives": self.rows[:1]}})
        exported = "Java_kr_danpung_dnative_Bridge_frame"
        for symbols, want in [
            (((exported, 1, 1),), [f"implicit JNI export in libDTest.so: {exported}"]),   # GLOBAL 정의
            (((exported, 1, 2),), [f"implicit JNI export in libDTest.so: {exported}"]),   # WEAK 정의
            (((exported, 0, 1),), []),                                                    # 미정의 가져오기
            (((exported, 1, 0),), []),                                                    # LOCAL
            ((("JNI_OnLoad", 1, 1),), []),
        ]:
            with self.subTest(symbols=symbols):
                elf = _libd_elf(dv.build_dpjni_table(self.rows), symbols=symbols)
                rep = dv.verify_jni_bindings(dex, {"libDTest.so": elf}, fail_on_error=False)
                self.assertEqual(rep["violations"], want)


class DalvikVerifyV039IntegrationTest(unittest.TestCase):
    def test_v039_reference_dexes_and_bluetooth_094_detection(self):
        stock_dir = _find_v039_neev_stock()
        if stock_dir is None:
            self.skipTest("Local V039 NEEV stock directory not present")

        pool = dv.build_framework_pool(stock_dir / "framework")
        prof_dir = ROOT / "profiles/hyundai/neev/kor/260902"
        prof = vp.read_json(prof_dir / "profile.json")

        with tempfile.TemporaryDirectory() as td:
            td_path = Path(td)
            for row in prof["patches"]:
                if row["kind"] != "odex":
                    continue
                app = row["key"]
                stock_p = stock_dir / row["stock_rel"]
                delta_p = prof_dir / row["pkg_delta"]
                if not delta_p.is_file():
                    continue
                delta_bytes = delta_p.read_bytes()
                dex_bytes = vp.delta_result(stock_p.read_bytes(), delta_bytes)
                dex_p = td_path / f"{app}.dex"
                dex_p.write_bytes(dex_bytes)
                rep = dv.verify_dex(dex_p, pool, stock_odex_path=stock_p, fail_on_error=False)

                delta_sha = hashlib.sha256(delta_bytes).hexdigest()
                if app == "Bluetooth" and delta_sha == "06ae96c50459ed35aebaadd0208fdf77b5b2fead991121d03846afa446f06f20":
                    # Pre-merge 0.9.4 Bluetooth.dex: verifier must catch the exact 3 private-access violations.
                    self.assertFalse(rep["pass"])
                    self.assertEqual(len(rep["violations"]), 3)
                    self.assertEqual([v["kind"] for v in rep["violations"]], ["field-private-access"] * 3)
                elif app == "Iap2ServerApp" and delta_sha == "6d2e223474a1f9f94722661e21e303723d461cb7f255f44c4636d7d148c4dd33":
                    # Pre-propagate 0.9.4 Iap2ServerApp.dex: verifier must catch missing DanpungPhoneFrame.
                    self.assertFalse(rep["pass"])
                    self.assertEqual(rep["new_unresolved"], 1)
                    self.assertIn("DanpungPhoneFrame", rep["new_unresolved_details"][0]["target"])
                else:
                    self.assertTrue(rep["pass"], f"{app} failed dalvik_verify: {rep}")
                    self.assertEqual(rep["violations"], [])
                    self.assertEqual(rep["new_unresolved"], 0)
                    self.assertEqual(rep["danpung_or_patched_unresolved"], 0)


class DalvikVerifyChainOutputIntegrationTest(unittest.TestCase):
    """체인 산출물(V039 최종 DEX + neev040-port/dex)을 확장 범위로 다시 검증한다.

    DANPUNG_DALVIK_CHAIN_DIR=<rebuild.py 출력>, DANPUNG_STOCK_ROOT=<.../neev/kor> 가 있을 때만 실행한다.
    입력은 읽기만 하며 범위 검사 결과와 모든 클래스를 범위에 넣은 상위 집합 결과가 모두 0건이어야 한다.
    V040 수정 메서드 지도는 체인(tools/build_neev040.py)과 같이 포터 deodex ↔ baksmali 차분으로
    임시 디렉터리에서 다시 만든다(JDK·smali 도구 필요, 없으면 실패).
    """

    def test_v039_v040_chain_dexes_have_zero_violations_in_full_scope(self):
        chain = os.environ.get("DANPUNG_DALVIK_CHAIN_DIR")
        stock_root = os.environ.get("DANPUNG_STOCK_ROOT")
        if not chain or not stock_root:
            self.skipTest("DANPUNG_DALVIK_CHAIN_DIR / DANPUNG_STOCK_ROOT not set")
        import json
        import rebuild

        chain, stock_root = Path(chain), Path(stock_root)
        stages = json.loads((chain / "chain-receipt.json").read_text(encoding="utf-8"))["stages"]
        specs = {}
        if stages["dalvik-verify"]["apps"]["HKMC_GPM"].get("jni_bindings", {}).get("elf_tables"):
            artifact_root = Path(os.environ.get("DANPUNG_D_NATIVE_DIR", chain / "d-native"))
            tables = {name for row in stages["dalvik-verify"]["apps"].values()
                      for name in row["jni_bindings"]["elf_tables"]}
            specs = dv.jni_specs_by_app(rebuild.d_native_elfs(artifact_root, tables))
        v039 = rebuild._final_dex_map(chain)
        firmwares = [("260902", v039, rebuild._collect_edited_methods(stages),
                      {a: r["dex_sha256"] for a, r in stages["dalvik-verify"]["apps"].items()})]
        scratch = tempfile.TemporaryDirectory(prefix="dp-dalvik-v040-")
        self.addCleanup(scratch.cleanup)
        if "neev040-port" in stages:
            v040 = {a: chain / "neev040-port/dex" / f"{a}.dex" for a in v039}
            edited040 = self._v040_edited_methods(stock_root / "261103" / "system", v040, Path(scratch.name))
            self.assertIn("handleMessage(Landroid/os/Message;)V",
                          edited040["Bluetooth"]["Lcom/broadcom/bt/service/btcmservice/t;"])
            firmwares.append(("261103", v040, edited040, stages["neev040-port"]["dex_sha256"]))
        for firmware, dex_map, edited, want_sha in firmwares:
            stock = stock_root / firmware / "system"
            for app, path in dex_map.items():
                self.assertEqual(hashlib.sha256(path.read_bytes()).hexdigest(), want_sha[app], f"{firmware}/{app}")
            report = dv.verify_all_apps(dex_map, stock, edited_methods_by_app=edited,
                                        climate_binder=chain / "components/dp-manager/DClimateBinder.jar",
                                        jni_specs_by_app=specs, fail_on_error=False)
            self.assertTrue(report["pass"], report["jni_violations"])
            pool = dv.build_framework_pool(stock / "framework")
            for app, path in dex_map.items():
                with self.subTest(firmware=firmware, app=app):
                    rep = report["apps"][app]
                    self.assertTrue(rep["pass"], rep["violations"][:3])
                    self.assertEqual(rep["violations"], [])
                    if app == "Bluetooth":  # 순정 메서드 본문 수정(t.handleMessage 등)이 범위에 들어와야 한다.
                        self.assertGreater(rep["edited_methods_supplied"], 0)
                        self.assertGreater(rep["type_access_checks"], 0)
                    self.assertTrue(rep["jni_bindings"]["stock_compared"])
                    classes = set(dv.DexImage(dv.extract_dex_bytes(path), source=path.name).classes)
                    owners = {re.sub(r"\$nms[1-8];$", ";", cls) for cls in classes}
                    expected = sum(row[0] in owners for name, elf in specs.get(app, {}).items()
                                   for row in dv.read_dpjni_table(elf, name))
                    self.assertEqual(rep["jni_bindings"]["new_native_methods"], expected)
                    full = dv.verify_dex(path, pool, stock_odex_path=stock / "app" / f"{app}.odex",
                                         added_classes=classes, fail_on_error=False)
                    self.assertEqual(full["violations"], [])
                    self.assertGreaterEqual(full["type_access_checks"], rep["type_access_checks"])

    @staticmethod
    def _v040_edited_methods(stock: Path, dex_map: dict[str, Path], scratch: Path) -> dict:
        import common
        import porter_stage as ps
        from tools import test_kit

        tools = common.ToolEnv(common.default_cache_dir())
        cls = test_kit.porter_classes(tools, scratch / "porter-build")
        return {app: ps._diff_target_edited_methods(tools, cls, stock / "app" / f"{app}.odex",
                                                    stock / "framework", stock / "app", path,
                                                    scratch / "diff" / app)
                for app, path in dex_map.items()}


class JniBindingTest(unittest.TestCase):
    def test_aa_codec_probes_stay_out_of_vehicle_registry(self):
        from d_native.elf import JNI_ROWS
        probes = {"nativeReadControl", "nativeControlMatch", "nativeControlLevel",
                  "nativeControlPlan", "nativeControlTarget", "nativeControlLimit",
                  "nativeControlCatalog", "nativeControlRaw"}
        vehicle = {name for _, name, _ in JNI_ROWS["libDAA.so"]}
        self.assertFalse(probes & vehicle, probes & vehicle)
        self.assertLessEqual({"nativeControlWork", "nativeControlListen", "nativeControlSet",
                              "nativeControlDescription", "nativeProjection", "nativeRouteChunk"}, vehicle)
        fixture = (ROOT / "tests/climate/AaCodecProbe.java").read_text("utf-8")
        self.assertEqual(set(re.findall(r"\bnative \w+ (\w+)\(", fixture)), probes)

    bridge = "Lkr/danpung/dnative/Bridge;"

    def image(self, owner, methods):
        return _build_synthetic_dex([
            {"desc": owner, "flags": dv.ACC_PUBLIC, "direct_methods": methods},
            {"desc": "Loem/Media;", "flags": dv.ACC_PUBLIC,
             "virtual_methods": [("play", "()V", dv.ACC_NATIVE, None)]},
        ])

    def spec(self, rows):
        return {"libDTest.so": {"RegisterNatives": rows}}

    def test_register_natives_matches_exact_overloads_and_excludes_oem(self):
        methods = [("frame", "(I)V", dv.ACC_STATIC | dv.ACC_NATIVE, None),
                   ("frame", "([B)I", dv.ACC_STATIC | dv.ACC_NATIVE, None)]
        for owner in (self.bridge, "Lother/ExplicitBridge;"):
            with self.subTest(owner=owner):
                image = self.image(owner, methods)
                bindings = self.spec([(owner, m[0], m[1]) for m in methods])
                rep = dv.verify_jni_bindings(image, bindings)
                self.assertEqual((rep["native_methods"], rep["registrations"]), (2, 2))
                self.assertEqual(rep["violations"], [])

    def test_renamed_final_dex_needs_same_explicit_method_and_prototype(self):
        renamed = self.bridge[:-1] + "$nms2;"
        image = self.image(renamed, [("frame", "(I)V", dv.ACC_STATIC | dv.ACC_NATIVE, None)])
        with self.assertRaisesRegex(RuntimeError, r"missing RegisterNatives: .*Bridge\$nms2;"):
            dv.verify_jni_bindings(image, {})
        with self.assertRaisesRegex(ValueError, "explicit RegisterNatives"):
            dv.verify_jni_bindings(image, {"libDTest.so": {"Java_kr_danpung_dnative_Bridge_frame": True}})
        for owner in (self.bridge, renamed):
            self.assertTrue(dv.verify_jni_bindings(image, self.spec([(owner, "frame", "(I)V")]))["pass"])
        for owner, name, proto in [(self.bridge, "other", "(I)V"), (self.bridge, "frame", "(J)V"),
                                   ("Lkr/danpung/dnative/Other;", "frame", "(I)V")]:
            with self.subTest(owner=owner, name=name, proto=proto):
                rep = dv.verify_jni_bindings(image, self.spec([(owner, name, proto)]), fail_on_error=False)
                registration_error = (f"no matching ACC_NATIVE declaration: {owner}->{name}{proto}"
                                      if owner == self.bridge else "no matching JNI bridge owner in DEX for libDTest.so")
                self.assertEqual(rep["violations"], [f"missing RegisterNatives: {renamed}->frame(I)V",
                                                     registration_error])

    def test_three_dsos_match_only_their_final_app_dexes_and_reject_implicit_export(self):
        owner = "Lkr/danpung/dnative/DLanesBridge;"
        rows = [
            (owner, "nativeAbiVersion", "()I"),
            (owner, "nativeFrames", "(I[B[B[IIIII)I"),
            (owner, "nativeTiming", "(II[B[IIJJ)I"),
            (owner, "nativeEncodeCpFrame", "([B[I[I[I[I)I"),
            (owner, "nativeCpJunction", "([I[I)I"),
            (owner, "nativeCpAngles", "(II[I[I[I)Z"),
            (owner, "nativeGuidance", "(I[IJJ)I"),
        ]
        flags = dv.ACC_PRIVATE | dv.ACC_STATIC | dv.ACC_NATIVE
        carplay = "Lkr/danpung/dnative/DCarPlayBridge;"
        aa = "Lkr/danpung/dnative/DAaBridge;"
        exports = {
            "libDLanes.so": rows,
            "libDCarPlay.so": [(carplay, "nativeAbiVersion", "()I"), (carplay, "nativeOpen", "(I)I"),
                               (carplay, "nativeSend", "(II[BI)I"), (carplay, "nativeRecv", "(II[BI)I"),
                               (carplay, "nativeClose", "(I)V")],
            "libDAA.so": [(aa, "nativeAbiVersion", "()I"), (aa, "nativeBindAutoReceiver", "()I"),
                          (aa, "nativeClimateExchange", "(III[I)Z")],
        }
        expected = {"HKMC_GPM": ("libDLanes.so", "libDAA.so"), "HKMC_DiPO": ("libDLanes.so", "libDCarPlay.so"),
                    "HKMC_Navi_ExSL": ("libDLanes.so",), "Iap2ServerApp": ("libDLanes.so",)}
        apps = ("HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL", "Iap2ServerApp")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "app").mkdir()
            (root / "framework").mkdir()
            base = _build_synthetic_dex([{"desc": "Ljava/lang/Object;", "super": None, "flags": dv.ACC_PUBLIC}])
            for library in dv._boot_odex_names():
                (root / "framework" / library).write_bytes(base)
            stock = _build_synthetic_dex([{"desc": "Loem/Media;", "flags": dv.ACC_PUBLIC,
                                          "virtual_methods": [("play", "()V", dv.ACC_NATIVE, None)]}])
            dex = {}
            for i, app in enumerate(apps):
                (root / "app" / (app + ".odex")).write_bytes(stock)
                dex[app] = root / (app + ".dex")
                classes = [{"desc": "Loem/Media;", "flags": dv.ACC_PUBLIC,
                            "virtual_methods": [("play", "()V", dv.ACC_NATIVE, None)]}]
                for dso in expected[app]:
                    desc = exports[dso][0][0]
                    classes.append({"desc": desc if not i else desc[:-1] + f"$nms{i};", "flags": dv.ACC_PUBLIC,
                                    "direct_methods": [(n, p, flags, None) for _, n, p in exports[dso]]})
                dex[app].write_bytes(_build_synthetic_dex(classes))
            elfs = {name: root / name for name in exports}
            for name, elf in elfs.items():
                elf.write_bytes(_libd_elf(dv.build_dpjni_table(exports[name])))
            specs = dv.jni_specs_by_app(elfs)
            self.assertEqual(set(specs), set(apps))
            verified = dv.verify_all_apps(dex, root, jni_specs_by_app=specs)
            for app, report in verified["apps"].items():
                jni = report["jni_bindings"]
                count = sum(len(exports[name]) for name in expected[app])
                self.assertEqual((jni["elf_tables"], jni["new_native_methods"], jni["registrations"]),
                                 (sorted(expected[app]), count, count))
                self.assertEqual(jni["elf_sha256"], {name: hashlib.sha256(elfs[name].read_bytes()).hexdigest()
                                                     for name in expected[app]})
            with self.assertRaisesRegex(RuntimeError, "missing RegisterNatives"):
                dv.verify_jni_bindings(dex["HKMC_GPM"], specs["HKMC_DiPO"])
            with self.assertRaisesRegex(RuntimeError, "no matching JNI bridge owner in DEX for libDAA.so"):
                dv.verify_jni_bindings(dex["HKMC_Navi_ExSL"], specs["HKMC_GPM"])
            name = "Java_kr_danpung_dnative_DLanesBridge_nativeFrames"
            elfs["libDLanes.so"].write_bytes(_libd_elf(dv.build_dpjni_table(rows), symbols=((name, 1, 1),)))
            with self.assertRaisesRegex(RuntimeError, "implicit JNI export in libDLanes.so: " + name):
                dv.verify_all_apps(dex, root, jni_specs_by_app=specs)

    def test_wireless_delete_registration_is_local_to_bt_settings(self):
        from d_native.elf import JNI_ROWS
        dso = "libDWireless.so"
        rows = JNI_ROWS[dso]
        self.assertEqual(rows[-2:], [dv._DELETE_ROW, dv._BINDER_ROW])
        assigned = dv.jni_specs_by_app({dso: _libd_elf(dv.build_dpjni_table(rows))})
        flags = dv.ACC_PRIVATE | dv.ACC_STATIC | dv.ACC_NATIVE

        def dex(local, suffix=""):
            desc = local[0][0][:-1] + suffix + ";"
            return _build_synthetic_dex([{"desc": desc, "flags": dv.ACC_PUBLIC,
                    "direct_methods": [(name, sig, flags, None) for _, name, sig in local]}])

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "app").mkdir()
            (root / "framework").mkdir()
            base = _build_synthetic_dex([{"desc": "Ljava/lang/Object;", "super": None, "flags": dv.ACC_PUBLIC}])
            for lib in dv._boot_odex_names():
                (root / "framework" / lib).write_bytes(base)
            files = {}
            for app in ("PhoneProjection", "HKMC_BtSettings"):
                (root / "app" / (app + ".odex")).write_bytes(base)
                files[app] = root / (app + ".dex")
            pp, bt = files.values()
            pp.write_bytes(dex(rows[:-2]))
            bt.write_bytes(dex([dv._DELETE_ROW], "$nms8"))
            self.assertTrue(dv.verify_app_subset(files, root, jni_specs_by_app=assigned)["pass"])
            import zipfile
            binder = root / "DClimateBinder.jar"
            def verify():
                return dv.verify_all_apps(files,root,jni_specs_by_app=assigned,climate_binder=binder)
            with self.assertRaisesRegex(RuntimeError, "missing DClimateBinder"):
                verify()
            for bad in ([dv._DELETE_ROW], [dv._BINDER_ROW, (dv._BINDER_ROW[0],"extra","()V")]):
                with zipfile.ZipFile(binder,"w") as jar:
                    jar.writestr("classes.dex",dex(bad))
                with self.assertRaisesRegex(RuntimeError, "wrong DClimateBinder"):
                    verify()
            with zipfile.ZipFile(binder,"w") as jar:
                jar.writestr("classes.dex",dex([dv._BINDER_ROW]))
            report = verify()
            self.assertTrue(report["pass"])
            self.assertEqual(report["unclaimed_registrations"], [])
            self.assertEqual(report["climate_binder"]["matched_registrations"][dso], [dv._BINDER_ROW])
            for wrong, path in ((rows[:-2], bt), ([dv._DELETE_ROW], pp), ([dv._BINDER_ROW], pp)):
                before = path.read_bytes()
                path.write_bytes(dex(wrong))
                with self.assertRaisesRegex(RuntimeError, "wrong libDWireless.so process owner"):
                    dv.verify_app_subset(files, root, jni_specs_by_app=assigned)
                path.write_bytes(before)

    def test_shared_carplay_elf_requires_local_owner_bijection_and_full_app_coverage(self):
        dso = "libDCarPlay.so"
        carplay = "Lkr/danpung/dnative/DCarPlayBridge;"
        iap2 = "Lkr/danpung/dnative/DIap2Bridge;"
        from d_native.elf import JNI_ROWS
        rows = list(JNI_ROWS[dso])
        # The first iAP2 registration delimits the complete DiPO table.
        # Check the precise tail below so declarations cannot silently migrate.
        split_at = next(i for i, row in enumerate(rows) if row[0] == iap2)
        self.assertEqual(rows[13], (carplay, "nativePrimaryTbt", "(IIIIIIIII)I"))
        self.assertEqual(rows[14:split_at], [(carplay, "nativeDisplayFlags", "()I"),
                         (carplay, "nativeProjectionWidth", "(IIII)I"),
                         (carplay, "nativePanelEvent", "(II)I"),
                         (carplay, "nativeDemoArchive", "(I[B)I"),
                         (carplay, "nativeClimateLayout", "([BII)I"),
                         (carplay, "nativeOpackDecode", "([B[I)[I"),
                         (carplay, "nativeOpackEncode", "([I[B)[B"),
                         (carplay, "nativeVehicle", "(IIII[IJJ)I"),
                         (carplay, "nativeClimateFrame", "(I[I[BJ)I"),
                         (carplay, "nativeVehicleFrame", "(I[BII[IJ)I"),
                         (carplay, "nativeOpackView", "(I[I[B)[B")])
        self.assertEqual([row[0] for row in rows], [carplay] * split_at + [iap2] * 3)
        typo = ("Lkr/danpung/dnative/DIap2Brigde;", "nativeStop", "()V")
        flags = dv.ACC_PRIVATE | dv.ACC_STATIC | dv.ACC_NATIVE

        def bridge(owner, declarations):
            return {"desc": owner, "flags": dv.ACC_PUBLIC,
                    "direct_methods": [(name, proto, flags, None) for _, name, proto in declarations]}

        def specs(registrations):
            return dv.jni_specs_by_app({dso: _libd_elf(dv.build_dpjni_table(registrations))})

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "app").mkdir()
            (root / "framework").mkdir()
            base = _build_synthetic_dex([{"desc": "Ljava/lang/Object;", "super": None, "flags": dv.ACC_PUBLIC}])
            for library in dv._boot_odex_names():
                (root / "framework" / library).write_bytes(base)
            dex = {}
            for app in ("HKMC_GPM", "HKMC_DiPO", "Iap2ServerApp", "HKMC_Navi_ExSL",
                        "HKMC_BtSettings", "PhoneProjection", "Bluetooth"):
                (root / "app" / (app + ".odex")).write_bytes(base)
                dex[app] = root / (app + ".dex")
                dex[app].write_bytes(base)
            dex["HKMC_DiPO"].write_bytes(_build_synthetic_dex([bridge(carplay, rows[:split_at])]))
            renamed = iap2[:-1] + "$nms8;"
            dex["Iap2ServerApp"].write_bytes(_build_synthetic_dex([bridge(renamed, rows[split_at:])]))

            assigned = specs(rows)
            self.assertEqual({app for app, dsos in assigned.items() if dso in dsos}, {"HKMC_DiPO", "Iap2ServerApp"})
            for apps in (("Bluetooth", "HKMC_GPM", "HKMC_DiPO"), ("Iap2ServerApp",)):
                subset = {app: dex[app] for app in apps}
                partial = dv.verify_app_subset(subset, root, jni_specs_by_app=assigned)
                self.assertTrue(partial["pass"])
                self.assertEqual(set(partial["apps"]), set(apps))
                with self.assertRaisesRegex(RuntimeError, "unclaimed JNI registrations"):
                    dv.verify_all_apps(subset, root, jni_specs_by_app=assigned)
            report = dv.verify_all_apps(dex, root, jni_specs_by_app=assigned)
            self.assertTrue(report["pass"])
            self.assertEqual(report["unclaimed_registrations"], [])
            for app, owner, claimed, absent in [("HKMC_DiPO", carplay, rows[:split_at], rows[split_at:]),
                                                ("Iap2ServerApp", iap2, rows[split_at:], rows[:split_at])]:
                jni = report["apps"][app]["jni_bindings"]
                self.assertEqual(jni["matched_owners"][dso], [owner])
                self.assertEqual(jni["matched_registrations"][dso], sorted(claimed))
                self.assertEqual(jni["unmatched_absent_owners"][dso], sorted(absent))

            mixed = specs(rows)
            mixed["HKMC_DiPO"][dso] = {"RegisterNatives": list(reversed(rows))}
            self.assertTrue(dv.verify_all_apps(dex, root, jni_specs_by_app=mixed)["pass"])

            misspelled = specs(rows + [typo])
            report = dv.verify_all_apps(dex, root, jni_specs_by_app=misspelled, fail_on_error=False)
            self.assertTrue(all(r["pass"] for r in report["apps"].values()))
            self.assertFalse(report["pass"])
            self.assertEqual(report["unclaimed_registrations"], [(dso, *typo)])
            with self.assertRaisesRegex(RuntimeError, "unclaimed JNI registrations.*DIap2Brigde"):
                dv.verify_all_apps(dex, root, jni_specs_by_app=misspelled)

            # 같은 이름의 다른 ELF가 앱별로 나뉘어 들어와 두 등록표를 합산하는 경우도 거부한다.
            split = specs(rows)
            split["HKMC_DiPO"][dso] = _libd_elf(dv.build_dpjni_table(rows[:split_at]))
            with self.assertRaisesRegex(RuntimeError, "different JNI tables or ELF bytes"):
                dv.verify_all_apps(dex, root, jni_specs_by_app=split)

            for local in (rows[split_at:split_at+1], []):
                with self.subTest(iap2_declarations=local):
                    dex["Iap2ServerApp"].write_bytes(_build_synthetic_dex([bridge(renamed, local)]))
                    with self.assertRaisesRegex(RuntimeError, "no matching ACC_NATIVE declaration: .*DIap2Bridge;"):
                        dv.verify_app_subset({"Iap2ServerApp": dex["Iap2ServerApp"]}, root,
                                             jni_specs_by_app=assigned)
            with self.assertRaisesRegex(RuntimeError, "no matching JNI bridge owner in DEX for libDCarPlay.so"):
                dv.verify_jni_bindings(base, assigned["HKMC_DiPO"])

    def test_original_and_renamed_native_owners_are_ambiguous(self):
        flags = dv.ACC_STATIC | dv.ACC_NATIVE
        classes = [{"desc": owner, "flags": dv.ACC_PUBLIC, "direct_methods": [("frame", "(I)V", flags, None)]}
                   for owner in (self.bridge, self.bridge[:-1] + "$nms1;")]
        with self.assertRaisesRegex(RuntimeError, "ambiguous ACC_NATIVE owners"):
            dv.verify_jni_bindings(_build_synthetic_dex(classes), self.spec([(self.bridge, "frame", "(I)V")]))
        with self.assertRaisesRegex(RuntimeError, "duplicate registration"):
            dv.verify_jni_bindings(_build_synthetic_dex(classes[:1]),
                                   self.spec([(c["desc"], "frame", "(I)V") for c in classes]))

    def test_nms_suffix_restricted_to_1_through_8(self):
        flags = dv.ACC_STATIC | dv.ACC_NATIVE
        for idx in range(1, 9):
            renamed = f"{self.bridge[:-1]}$nms{idx};"
            with self.subTest(suffix=idx):
                rep = dv.verify_jni_bindings(
                    self.image(renamed, [("frame", "(I)V", flags, None)]),
                    self.spec([(self.bridge, "frame", "(I)V")]),
                )
                self.assertTrue(rep["pass"])
        for bad in (0, 9, 10):
            renamed = f"{self.bridge[:-1]}$nms{bad};"
            with self.subTest(bad_suffix=bad):
                rep = dv.verify_jni_bindings(
                    self.image(renamed, [("frame", "(I)V", flags, None)]),
                    self.spec([(self.bridge, "frame", "(I)V")]),
                    fail_on_error=False,
                )
                self.assertFalse(rep["pass"])
                self.assertEqual(rep["violations"], [
                    f"missing RegisterNatives: {renamed}->frame(I)V",
                    "no matching JNI bridge owner in DEX for libDTest.so",
                ])

    def test_non_native_colliding_class_with_nms_bridge_is_ambiguous(self):
        flags = dv.ACC_STATIC | dv.ACC_NATIVE
        # 비-native 원본 클래스와 native $nms1 브리지가 공존하면 ambiguous JNI bridge classes 위반이어야 한다.
        colliding = _build_synthetic_dex([
            {"desc": self.bridge, "flags": dv.ACC_PUBLIC},
            {"desc": self.bridge[:-1] + "$nms1;", "flags": dv.ACC_PUBLIC,
             "direct_methods": [("frame", "(I)V", flags, None)]},
        ])
        rep = dv.verify_jni_bindings(colliding, self.spec([(self.bridge, "frame", "(I)V")]), fail_on_error=False)
        self.assertFalse(rep["pass"])
        self.assertEqual(rep["violations"], [
            f"ambiguous JNI bridge classes: {self.bridge[:-1]}$nms1;, {self.bridge}",
        ])
        with self.assertRaisesRegex(RuntimeError, "ambiguous JNI bridge classes"):
            dv.verify_jni_bindings(colliding, self.spec([(self.bridge, "frame", "(I)V")]))

        # $nms1(native)와 $nms2(비-native) 공존 역시 거부된다.
        two_nms = _build_synthetic_dex([
            {"desc": self.bridge[:-1] + "$nms1;", "flags": dv.ACC_PUBLIC,
             "direct_methods": [("frame", "(I)V", flags, None)]},
            {"desc": self.bridge[:-1] + "$nms2;", "flags": dv.ACC_PUBLIC},
        ])
        with self.assertRaisesRegex(RuntimeError, "ambiguous JNI bridge classes"):
            dv.verify_jni_bindings(two_nms, self.spec([(self.bridge, "frame", "(I)V")]))

        # 중첩/익명 클래스($Platform, $1)는 $nms 브리지와 공존해도 오탐하지 않는다.
        nested_ok = _build_synthetic_dex([
            {"desc": self.bridge[:-1] + "$nms1;", "flags": dv.ACC_PUBLIC,
             "direct_methods": [("frame", "(I)V", flags, None)]},
            {"desc": self.bridge[:-1] + "$Platform;", "flags": dv.ACC_PUBLIC},
            {"desc": self.bridge[:-1] + "$1;", "flags": dv.ACC_PUBLIC},
        ])
        self.assertTrue(dv.verify_jni_bindings(nested_ok, self.spec([(self.bridge, "frame", "(I)V")]))["pass"])

    def test_iap2_jni_ownership_follows_native_abi_even_for_same_version(self):
        from tools.d_native.elf import JNI_ROWS
        cp, lanes, wireless = "libDCarPlay.so", "libDLanes.so", "libDWireless.so"
        current = {lib: {"RegisterNatives": rows} for lib, rows in JNI_ROWS.items()}
        before_wireless = {lib: table for lib, table in current.items() if lib != wireless}
        previous = {**before_wireless, cp: {"RegisterNatives": [r for r in JNI_ROWS[cp] if r != dv._PRIMARY_TBT_ROW]}}
        self.assertEqual(set(dv.jni_specs_by_app({lanes: current[lanes]})["Iap2ServerApp"]), {lanes})
        self.assertEqual(set(dv.jni_specs_by_app(previous)["Iap2ServerApp"]), {lanes, cp})
        self.assertEqual(set(dv.jni_specs_by_app(before_wireless)["Iap2ServerApp"]), {cp})
        self.assertEqual(set(dv.jni_specs_by_app(current)["Iap2ServerApp"]), {cp, wireless})
        self.assertEqual({app for app, dsos in dv.jni_specs_by_app(current).items() if wireless in dsos},
                         {"Iap2ServerApp", "PhoneProjection", "HKMC_GPM", "HKMC_DiPO", "HKMC_BtSettings"})
        before_delete = {**current, wireless: {"RegisterNatives": [
            r for r in JNI_ROWS[wireless] if r != dv._DELETE_ROW]}}
        self.assertNotIn("HKMC_BtSettings", dv.jni_specs_by_app(before_delete))
        self.assertEqual(set(dv.jni_specs_by_app(current)["HKMC_BtSettings"]), {wireless})
        for app in ("HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL"):
            self.assertIn(lanes, dv.jni_specs_by_app(previous)[app])
            self.assertIn(lanes, dv.jni_specs_by_app(current)[app])

    @staticmethod
    def _legacy_iap2_helpers():
        # 구형 34개 도우미 회귀는 현행 포터 델타의 클래스 정리와 독립적으로 검사한다.
        path = ROOT / "tests/fixtures/iap2_v039_legacy_helpers.txt"
        return {Path(name) for name in path.read_text(encoding="utf-8").splitlines()}

    REMOVED_AP_FD = {Path(f"kr/danpung/usbexisting/ExistingApClient${suffix}.smali")
                     for suffix in ("CloseableSocket", "FdCloser", "2", "3")}

    SHARED_BASE = Path("kr/danpung/dnative")
    PER_APP_TASK = SHARED_BASE / "DIap2Bridge$1.smali"
    SHARED_TASK = SHARED_BASE / "NativeFiles$Health.smali"
    SHARED_STORE = SHARED_BASE / "NativeFiles$Store.smali"

    def _bridge_layout(self, paths):
        tasks = {p for p in paths if p.parent == self.SHARED_BASE}
        core = {self.SHARED_BASE / (name+".smali") for name in
                ("DIap2Bridge", "DIap2Bridge$Platform", "NativeFiles")}
        self.assertTrue(core <= tasks)
        different = tasks - core
        self.assertIn(different, ({self.PER_APP_TASK}, {self.SHARED_TASK},
                                   {self.SHARED_TASK, self.SHARED_STORE}))
        return different

    def test_iap2_worker_layout_rejects_mixed_and_partial_declarations(self):
        core = {self.SHARED_BASE / (name+".smali") for name in
                ("DIap2Bridge", "DIap2Bridge$Platform", "NativeFiles")}
        for extras in (set(), {self.SHARED_STORE}, {self.SHARED_TASK, self.PER_APP_TASK},
                       {self.PER_APP_TASK, self.SHARED_STORE},
                       {self.SHARED_TASK, self.SHARED_BASE / "NativeFiles$Other.smali"}):
            with self.assertRaises(AssertionError):
                self._bridge_layout(core | extras)

    def _shipped_iap2_inventory(self, generation):
        import json

        folder = Path("profiles/hyundai/neev/kor") / generation
        ref = folder / "porter-pins.json"
        pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
        raw = (ROOT / ref).read_bytes()
        self.assertEqual(hashlib.sha256(raw).hexdigest(), pins[ref.as_posix()])
        profile = json.loads(raw)
        delta = "delta/Iap2ServerApp.delta"
        data = (ROOT / folder / "porter" / delta).read_bytes()
        self.assertEqual(len(data), profile["files"][delta]["size"])
        self.assertEqual(hashlib.sha256(data).hexdigest(), profile["files"][delta]["sha256"])
        added = []
        for line in data.decode("utf-8").splitlines():
            if line.startswith("N "):
                _, descriptor, path, _ = line.split()
                self.assertTrue(path.endswith(".smali"))
                self.assertEqual(descriptor, "L" + path[:-6] + ";")
                added.append(Path(path))
        self.assertEqual(len(added), len(set(added)))
        metric = Path("kr/danpung/DanpungIapMetric.smali") in added
        omitted_fd = self.REMOVED_AP_FD.difference(added)
        self.assertIn(omitted_fd, (set(), self.REMOVED_AP_FD))
        workers = self._bridge_layout(added)
        self.assertEqual(len(added), (28 if metric else 29) - len(omitted_fd) + len(workers))
        for name in ("DanpungLog", "DanpungLog$FenceWatch"):
            self.assertEqual(Path("kr/danpung/" + name + ".smali") in added, not metric)
        self.assertIn(Path("kr/danpung/dnative/NativeFiles.smali"), added)
        return set(added)

    def test_iap2_shipped_inventory_matches_wake_helpers(self):
        import port_neev040_iap2 as port

        for generation in ("260902", "261103"):
            with self.subTest(generation=generation):
                added = self._shipped_iap2_inventory(generation)
                bridges = {Path("kr/danpung/dnative/DIap2Bridge" + suffix + ".smali")
                           for suffix in ("", "$Platform")}
                bridges.update(self._bridge_layout(added))
                bridges.update({Path("kr/danpung/usbexisting/WirelessPolicy.smali"),
                                Path("kr/danpung/DanpungLog$FenceWatch.smali"),
                                Path("kr/danpung/dnative/NativeFiles.smali")})
                if port.IAP_METRIC in added:
                    bridges.remove(Path("kr/danpung/DanpungLog$FenceWatch.smali"))
                    bridges.add(port.IAP_METRIC)
                port.check_helpers(added, bridges, port.PENDING_WAKE_OMITTED, len(added))
                with self.assertRaises(ValueError):
                    port.check_helpers(added, bridges, port.WAKE_OMITTED, len(added))
                callback = Path("kr/danpung/usbexisting/DanpungExistingAp$PendingWake$1.smali")
                self.assertIn(callback, added)
                for altered in (added - {callback}, (added - {callback}) | {callback.with_name("Other.smali")}):
                    with self.assertRaises(ValueError):
                        port.check_helpers(altered, bridges, port.PENDING_WAKE_OMITTED, len(altered))

    def test_iap2_v040_helper_inventory_preserves_exact_legacy_and_w2_classes(self):
        import json
        import port_neev040_iap2 as port

        legacy = self._legacy_iap2_helpers()
        names = ["kr/danpung/dnative/" + n + ".smali" for n in
                 ("DLanesBridge", "DLanesCodec", "DLanesBridge$Fuse", "DIap2Bridge", "DIap2Bridge$Fuse")]
        with tempfile.TemporaryDirectory() as tmp:
            receipt = Path(tmp) / "compile-receipt.json"
            receipt.write_bytes(json.dumps({"smali_sha256": dict.fromkeys(names + ["kr/danpung/Other.smali"], "0"*64)}).encode())
            required = port.compiled_lanes_helpers(receipt)
        self.assertEqual(required, set(map(Path, names)))
        helpers = legacy | required
        port.check_helpers(helpers, required)
        for missing in (*required, Path("kr/danpung/DanpungPhoneFrame.smali")):
            with self.subTest(missing=missing), self.assertRaises(ValueError):
                port.check_helpers((helpers - {missing}) | {Path("kr/danpung/Forged.smali")}, required)

    def test_iap2_trim_requires_exact_proven_paths_and_matching_donor(self):
        import json
        import port_neev040_iap2 as port
        from copy import deepcopy

        legacy = self._legacy_iap2_helpers()
        removed = {Path("kr/danpung/DanpungPhoneFrame.smali")} | {
            Path(f"kr/danpung/usbexisting/DanpungExistingAp${n}.smali") for n in ("3", "3$1", "4")}
        present = legacy - removed
        sha = "9" * 64
        app = "Iap2ServerApp"
        proof = {"pass": True, "pruned_refs": 0, "pruned_method_refs": 0}
        entry = {"dex_sha256": sha, "closure": {
            "pruned_classes": ["L" + p.as_posix()[:-6] + ";" for p in sorted(removed)],
            "pruned_methods": ["Lkr/danpung/DanpungCpInput;->lane(IIII)V"],
            "soundness": proof}}
        receipt = {"stages": {"dalvik-verify": {"pass": True, "apps": {app: {"dex_sha256": sha}}},
                              "usbwifi-existing": {"apps": {app: entry}}}}
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "receipt.json"
            def checked(obj, digest=sha):
                path.write_text(json.dumps(obj), encoding="utf-8")
                return port.proven_omissions(path, digest)
            missing = checked(receipt)
            self.assertEqual(missing, removed)
            port.check_helpers(present, set(), missing)
            with self.assertRaises(ValueError):
                port.check_helpers(present, set())
            with self.assertRaises(ValueError):
                port.check_helpers(legacy, set(), missing)
            with self.assertRaises(ValueError):
                port.check_helpers((present - {next(iter(present))}) | {Path("Fake.smali")}, set(), missing)
            with self.assertRaises(ValueError):
                checked(receipt, "a" * 64)
            for key, value in (("pass", False), ("pruned_refs", 1), ("pruned_method_refs", 1)):
                bad = deepcopy(receipt)
                bad["stages"]["usbwifi-existing"]["apps"][app]["closure"]["soundness"][key] = value
                with self.assertRaises(ValueError):
                    checked(bad)
            bad = deepcopy(receipt)
            bad["stages"]["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"].pop()
            with self.assertRaises(ValueError):
                checked(bad)
            bad = deepcopy(receipt)
            bad["stages"]["dalvik-verify"]["apps"][app]["dex_sha256"] = "b" * 64
            with self.assertRaises(ValueError):
                checked(bad)

    def test_iap2_dedicated_wake_preserves_exact_service_roles_and_rejects_mixed_layouts(self):
        import json
        import port_neev040_iap2 as port

        app = "Iap2ServerApp"
        root = "kr/danpung/usbexisting/DanpungExistingAp"
        # Separate, independently declared symbols for the new V039 donor.
        nested = ("3", "4", "IapWake", "PendingWake", "ServiceBinding")
        names = {"com/tcc/iap2server/Ev6BtTrigger", root}
        names.update("kr/danpung/Danpung" + n for n in ("CpInput", "CpRoute", "Log", "ThemeGate"))
        names.update(root + "$" + n for n in nested)
        names.update("kr/danpung/usbexisting/" + n for n in ("ApLease", "IapNativeHealth", "ExistingApClient"))
        names.update("kr/danpung/usbexisting/ExistingApClient$" + n for n in (
            "1", "2", "3", "AndroidRuntime", "AndroidRuntime$1", "CloseableSocket", "FdCloser", "Listener",
            "Runtime", "StateListener"))
        paths = {Path(n + ".smali") for n in names}
        dropped = ["L" + p.with_suffix("").as_posix() + ";" for p in sorted(port.WAKE_OMITTED)]
        hooks = ["L" + root + ";->attach" + r + "(Ljava/lang/Object;)V" for r in ("Pp", "Dipo", "Gpm")]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "receipt.json"

            def proof(classes, methods):
                closure = {"pruned_classes": classes, "pruned_methods": methods,
                           "soundness": {"pass": True, "pruned_refs": 0, "pruned_method_refs": 0}}
                dex = {"dex_sha256": "a" * 64}
                path.write_bytes(json.dumps({"stages": {
                    "dalvik-verify": {"pass": True, "apps": {app: dex}},
                    "usbwifi-existing": {"apps": {app: {**dex, "closure": closure}}}}}).encode())
                return port.proven_omissions(path, dex["dex_sha256"])

            current = ["L" + p.with_suffix("").as_posix() + ";" for p in sorted(port.PENDING_WAKE_OMITTED)]
            self.assertEqual(proof(current, hooks), port.PENDING_WAKE_OMITTED)
            for bad in (current[1:], current + ["L" + root + "$PendingWake$1;"]):
                with self.assertRaises(ValueError):
                    proof(bad, hooks)
            missing = proof(dropped, hooks)
            port.check_helpers(paths, set(), missing)
            for role in ("PendingWake", "IapWake", "ServiceBinding"):
                forged = (paths - {Path(root + "$" + role + ".smali")}) | {Path(root + "$Other.smali")}
                with self.assertRaises(ValueError):
                    port.check_helpers(forged, set(), missing)
            for denied in (frozenset(), port.OMITTED_HELPERS):
                with self.assertRaises(ValueError):
                    port.check_helpers(paths, set(), denied)
            for idx in range(len(dropped)):
                with self.assertRaises(ValueError):
                    proof(dropped[:idx] + dropped[idx+1:], hooks)
            for idx in range(len(hooks)):
                with self.assertRaises(ValueError):
                    proof(dropped, hooks[:idx] + hooks[idx+1:])
            with self.assertRaises(ValueError):
                proof(dropped + ["L" + root + "$IapWake;"], hooks)
            with self.assertRaises(ValueError):
                proof(dropped, hooks + ["L" + root + ";->attachIap2(Ljava/lang/Object;)V"])

    def test_iap2_v040_dedicated_bridge_needs_complete_compile_closure_and_elf_proof(self):
        import json
        import port_neev040_iap2 as port
        from copy import deepcopy

        app = "Iap2ServerApp"
        so = "libDCarPlay.so"
        sha = "a" * 64
        lanes = {"DLanesBridge", "DLanesBridge$1", "DLanesBridge$Platform", "DLanesCodec"}
        kept = {"DIap2Bridge", "DIap2Bridge$1", "DIap2Bridge$Platform"}
        files = {"kr/danpung/dnative/" + name + ".smali": "3" * 64 for name in lanes | kept}
        removed = ["L" + p.as_posix()[:-6] + ";" for p in port.OMITTED_HELPERS]
        removed.extend("Lkr/danpung/dnative/" + name + ";" for name in sorted(lanes))
        closure = {"pruned_classes": removed, "pruned_methods": ["Lkr/danpung/A;->unused()V"],
                   "soundness": {"pass": True, "pruned_refs": 0, "pruned_method_refs": 0}}
        with tempfile.TemporaryDirectory() as tmp:
            cp = Path(tmp) / so
            cp.write_bytes(b"fixture")
            comp = Path(tmp) / "compile.json"
            comp.write_bytes(json.dumps({"smali_sha256": files}).encode())
            receipt = Path(tmp) / "chain.json"
            jni = {"pass": True, "elf_tables": [so], "elf_sha256": {so: port.sha(cp)},
                   "matched_owners": {so: ["Lkr/danpung/dnative/DIap2Bridge;"]}}
            stages = {"java-lanes": {"pass": True, "smali_sha256": files},
                      "usbwifi-existing": {"apps": {app: {"dex_sha256": sha, "closure": closure}}},
                      "dalvik-verify": {"pass": True, "apps": {app: {"dex_sha256": sha, "jni_bindings": jni}}}}

            def checked(st, compilation=comp, digest=sha, elf=cp, wireless=None):
                receipt.write_bytes(json.dumps({"stages": st}).encode())
                return port.iap2_helpers(compilation, receipt, digest, None, elf, wireless)

            self.assertEqual({p.stem for p in checked(stages)}, kept)
            # 현재 iAP2는 전용 브리지와 무선 정책을 모두 결속한 경우에만 추가 클래스를 받는다.
            wifi = Path(tmp) / "libDWireless.so"
            row = ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeDecide", "(IIIIIJJ)I")
            rows = [row, ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeEvaluate", "(IIII[IJJ)J"),
                         ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativeFields", "(IIII[C)[B"),
                         ("Lkr/danpung/usbexisting/WirelessPolicy;", "nativePacket", "(IIII[B)[B")]
            wifi.write_bytes(_libd_elf(dv.build_dpjni_table(rows)))
            current = deepcopy(stages)
            proof = current["usbwifi-existing"]["apps"][app]["closure"]
            proof["pruned_classes"] = ["L" + p.as_posix()[:-6] + ";" for p in port.WAKE_OMITTED] + [
                "Lkr/danpung/dnative/" + name + ";" for name in lanes]
            proof["pruned_methods"] = ["Lkr/danpung/usbexisting/DanpungExistingAp;->attach" + r
                                       + "(Ljava/lang/Object;)V" for r in ("Gpm", "Pp", "Dipo")]
            bindings = current["dalvik-verify"]["apps"][app]["jni_bindings"]
            bindings["elf_tables"].append(wifi.name)
            bindings["elf_sha256"][wifi.name] = port.sha(wifi)
            bindings["matched_owners"][wifi.name] = [row[0]]
            bindings["matched_registrations"] = {wifi.name: [row]}
            with self.assertRaisesRegex(ValueError, "무선 정책 JNI 서명"):
                checked(current, wireless=wifi)
            bindings["matched_registrations"] = {wifi.name: rows}
            required = checked(current, wireless=wifi)
            self.assertEqual({p.stem for p in required}, kept | {"WirelessPolicy"})
            five = Path(tmp) / "shared.so"
            five.write_bytes(_libd_elf(dv.build_dpjni_table([*rows, dv._DELETE_ROW, dv._BINDER_ROW])))
            linked = deepcopy(current)
            verified = linked["dalvik-verify"]
            verified["apps"][app]["jni_bindings"]["elf_sha256"][wifi.name] = port.sha(five)
            with self.assertRaisesRegex(ValueError, "독립 DCB1"):
                checked(linked, wireless=five)
            linked["components"] = {"pass":True, "built_sha256":{"dp-manager/DClimateBinder.jar": "e"*64}}
            verified["climate_binder"] = {"pass":True, "jar_sha256":"e"*64,
                "elf_sha256":{wifi.name:port.sha(five)}, "matched_registrations":{wifi.name:[dv._BINDER_ROW]}}
            self.assertEqual(checked(linked, wireless=five),required)
            for key,value in (("jar_sha256","d"*64),("pass",False),("elf_sha256",{wifi.name:port.sha(wifi)}),
                              ("matched_registrations",{wifi.name:[dv._DELETE_ROW]})):
                invalid = deepcopy(linked)
                invalid["dalvik-verify"]["climate_binder"][key] = value
                with self.assertRaisesRegex(ValueError, "독립 DCB1"):
                    checked(invalid, wireless=five)
            # The observer is required only when the matching compilation and
            # closure prove its presence. The old 24 paths remain unchanged.
            nested = Path("kr/danpung/DanpungLog$FenceWatch.smali")
            observed = deepcopy(current)
            emitted = observed["java-lanes"]["smali_sha256"]
            emitted.update({"kr/danpung/DanpungLog.smali": "4" * 64, nested.as_posix(): "5" * 64})
            full = Path(tmp) / "full.json"
            full.write_bytes(json.dumps({"smali_sha256": emitted}).encode())
            bound = checked(observed, compilation=full, wireless=wifi)
            self.assertEqual(bound, required | {nested})
            with_shared = deepcopy(observed)
            common = Path("kr/danpung/dnative/NativeFiles.smali")
            files_shared = with_shared["java-lanes"]["smali_sha256"]
            files_shared[common.as_posix()] = "c" * 64
            expanded = Path(tmp) / "native-files.json"
            expanded.write_bytes(json.dumps({"smali_sha256": files_shared}).encode())
            self.assertEqual(checked(with_shared, compilation=expanded, wireless=wifi), bound | {common})
            # One shared worker replaces both per-bridge anonymous tasks.
            # Mixed inventories, forged digests and pruned workers must fail.
            modern = deepcopy(with_shared)
            health = common.with_name("NativeFiles$Health.smali")
            per_app = [common.with_name(b+"$1.smali") for b in ("DLanesBridge","DIap2Bridge")]
            receipt_file = Path(tmp) / "shared-worker.json"

            def worker_test(case):
                rows = case["java-lanes"]["smali_sha256"]
                receipt_file.write_bytes(json.dumps({"smali_sha256": rows}).encode())
                return checked(case, compilation=receipt_file, wireless=wifi)

            files_modern = modern["java-lanes"]["smali_sha256"]
            files_modern[health.as_posix()] = "e" * 64
            for path in per_app:
                with self.assertRaises(ValueError):
                    worker_test(modern)
                del files_modern[path.as_posix()]
            evidence = modern["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"]
            evidence.remove("Lkr/danpung/dnative/DLanesBridge$1;")
            expected = (bound - set(per_app)) | {common,health}
            self.assertEqual(worker_test(modern), expected)
            for path in (common, health):
                for invalid in (None, "bad"):
                    corrupt = deepcopy(modern)
                    damaged = corrupt["java-lanes"]["smali_sha256"]
                    if invalid is None:
                        del damaged[path.as_posix()]
                    else:
                        damaged[path.as_posix()] = invalid
                    with self.assertRaises(ValueError):
                        worker_test(corrupt)
            store = common.with_name("NativeFiles$Store.smali")
            modern_io = deepcopy(modern)
            modern_io["java-lanes"]["smali_sha256"][store.as_posix()] = "a" * 64
            self.assertEqual(worker_test(modern_io), expected | {store})
            for key, value in ((health, None), (store, "bad"), (store.with_name("NativeFiles$Unknown.smali"), "e"*64)):
                bad = deepcopy(modern_io)
                files = bad["java-lanes"]["smali_sha256"]
                if value is None:
                    del files[key.as_posix()]
                else:
                    files[key.as_posix()] = value
                with self.assertRaises(ValueError):
                    worker_test(bad)
            modern_io["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"].append(
                "Lkr/danpung/dnative/NativeFiles$Store;")
            with self.assertRaises(ValueError):
                worker_test(modern_io)
            evidence.append("Lkr/danpung/dnative/NativeFiles$Health;")
            with self.assertRaises(ValueError):
                worker_test(modern)
            rejected = deepcopy(with_shared)
            rejected["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"].append(
                "Lkr/danpung/dnative/NativeFiles;")
            with self.assertRaises(ValueError):
                checked(rejected, compilation=expanded, wireless=wifi)
            with self.assertRaises(ValueError):
                checked(with_shared, compilation=full, wireless=wifi)
            for st, compile_file in ((observed, comp), (current, full)):
                with self.assertRaises(ValueError):
                    checked(st, compilation=compile_file, wireless=wifi)
            broken = Path(tmp) / "broken.json"
            for key, value in (("kr/danpung/DanpungLog.smali", None), (nested.as_posix(), "bad")):
                invalid = deepcopy(observed)
                records = invalid["java-lanes"]["smali_sha256"]
                records[key] = value
                broken.write_bytes(json.dumps({"smali_sha256": records}).encode())
                with self.assertRaises(ValueError):
                    checked(invalid, compilation=broken, wireless=wifi)
            removed_observer = deepcopy(observed)
            removed_observer["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"].append(
                "Lkr/danpung/DanpungLog$FenceWatch;")
            with self.assertRaises(ValueError):
                checked(removed_observer, compilation=full, wireless=wifi)
            metric = deepcopy(with_shared)
            table = metric["java-lanes"]["smali_sha256"]
            table[port.IAP_METRIC.as_posix()] = "d" * 64
            compiled = Path(tmp) / "metric.json"
            compiled.write_bytes(json.dumps({"smali_sha256": table}).encode())
            prune = metric["usbwifi-existing"]["apps"][app]["closure"]
            omitted = ["L" + p.as_posix()[:-6] + ";" for p in port.PENDING_WAKE_OMITTED]
            omitted += ["Lkr/danpung/dnative/" + name + ";" for name in lanes]
            writer = Path("kr/danpung/DanpungLog.smali")
            logs = ["Lkr/danpung/DanpungLog;", "Lkr/danpung/DanpungLog$FenceWatch;"]
            for wrong in ([], logs[:1], logs[1:], logs + ["Lkr/danpung/DanpungIapMetric;"]):
                prune["pruned_classes"] = omitted + wrong
                with self.assertRaises(ValueError):
                    checked(metric, compilation=compiled, wireless=wifi)
            prune["pruned_classes"] = omitted + logs
            isolated = checked(metric, compilation=compiled, wireless=wifi)
            self.assertEqual(isolated, required | {common, port.IAP_METRIC})
            for generation in ("260902", "261103"):
                shipped = self._shipped_iap2_inventory(generation)
                # Validate the real worker layout above, then reconstruct the
                # historical per-bridge worker for the 25/29/30 compatibility cases.
                workers = self._bridge_layout(shipped)
                selected = (isolated - {self.PER_APP_TASK}) | workers
                if port.IAP_METRIC in shipped:
                    port.check_helpers(shipped, selected, port.PENDING_WAKE_OMITTED, len(shipped))
                shipped = (shipped - workers) | {self.PER_APP_TASK}
                # Exercise both compile closures even when the checkout pins only one of them.
                lean = (shipped - {nested, writer}) | {port.IAP_METRIC} | self.REMOVED_AP_FD
                shared_fd = lean - self.REMOVED_AP_FD
                port.check_helpers(shared_fd, isolated, port.PENDING_WAKE_OMITTED, 25)
                for retired in self.REMOVED_AP_FD:
                    for wrong in (shared_fd | {retired}, (shared_fd - {port.IAP_METRIC}) | {retired},
                                  (shared_fd - {port.PKG / "Ev6BtTrigger.smali"}) | {retired}):
                        with self.assertRaises(ValueError):
                            port.check_helpers(wrong, isolated, port.PENDING_WAKE_OMITTED, len(wrong))
                port.check_helpers(lean, isolated, port.PENDING_WAKE_OMITTED, 29)
                for bad in (lean | {nested}, lean | {writer}, lean - {port.IAP_METRIC}):
                    with self.assertRaises(ValueError):
                        port.check_helpers(bad, isolated, port.PENDING_WAKE_OMITTED, len(bad))
                shipped = (lean - {port.IAP_METRIC}) | {nested, writer}
                port.check_helpers(shipped, bound | {common}, port.PENDING_WAKE_OMITTED, 30)
                # Rebuild the pre-1.0.5 closure explicitly. Do not mix the two 24-helper sets.
                ap = "kr/danpung/usbexisting/DanpungExistingAp$"
                current_paths = (shipped - {common, Path(ap + "2.smali"), Path(ap + "PendingWake$1.smali")}) | {
                    Path(ap + "4.smali")}
                self.assertEqual(len(current_paths), 28)
                port.check_helpers(current_paths, bound, port.WAKE_OMITTED, 28)
                port.check_helpers(current_paths | {common}, bound | {common}, port.WAKE_OMITTED, 29)
                for wrong in (current_paths, current_paths | {common.with_name("Other.smali")}):
                    with self.assertRaises(ValueError):
                        port.check_helpers(wrong, bound | {common}, port.WAKE_OMITTED, 29)
                with self.assertRaises(ValueError):
                    port.check_helpers(current_paths | {common}, bound, port.WAKE_OMITTED, 29)
                # Rebuild the historical 24-path fixture without the shared bridge input.
                client = Path("kr/danpung/usbexisting/ExistingApClient$Listener.smali")
                self.assertNotIn(client, current_paths)
                self.assertTrue(bound <= current_paths)
                old = (current_paths - bound) | {client}
                port.check_helpers(old | required, required, port.WAKE_OMITTED)
                port.check_helpers(old | bound, bound, port.WAKE_OMITTED)
                # 제거한 콜백만 빠져야 한다. 이전 영수증이나 다른 1개 누락과 섞지 않는다.
                slim = (old - {client}) | bound
                self.assertEqual(slim, current_paths)
                port.check_helpers(slim, bound, port.WAKE_OMITTED, len(slim))
                for cls in old - {client}:
                    with self.assertRaises(ValueError):
                        port.check_helpers((old - {cls}) | bound, bound, port.WAKE_OMITTED, len(slim))
                for actual, submitted, count in (
                        (slim, bound, None), (slim, bound, len(slim) + 1),
                        (old | bound, bound, len(slim)),
                        (slim - {nested}, required, len(slim) - 1)):
                    with self.assertRaises(ValueError):
                        port.check_helpers(actual, submitted, port.WAKE_OMITTED, count)
                with self.assertRaises(ValueError):
                    port.check_helpers(old | required, bound, port.WAKE_OMITTED)
                with self.assertRaises(ValueError):
                    port.check_helpers(old | required | {nested.with_name("DanpungLog$Other.smali")},
                                       bound, port.WAKE_OMITTED)
                with self.assertRaises(ValueError):
                    port.check_helpers(old | bound, required, port.WAKE_OMITTED)
                with self.assertRaises(ValueError):
                    port.check_helpers(old, required, port.WAKE_OMITTED)
            with self.assertRaises(ValueError):
                checked(current)
            for key in ("elf_sha256", "matched_owners", "matched_registrations"):
                bad = deepcopy(current)
                del bad["dalvik-verify"]["apps"][app]["jni_bindings"][key][wifi.name]
                with self.subTest(key=key), self.assertRaises(ValueError):
                    checked(bad, wireless=wifi)
            wifi.write_bytes(_libd_elf(dv.build_dpjni_table([(*row[:2], "(II)I")])))
            bindings["elf_sha256"][wifi.name] = port.sha(wifi)
            with self.assertRaises(ValueError):
                checked(current, wireless=wifi)
            for kwargs in (dict(compilation=None), dict(digest="b" * 64), dict(elf=None)):
                with self.subTest(**kwargs), self.assertRaises(ValueError):
                    checked(stages, **kwargs)
            for key, value in (("pass", False), ("elf_tables", [so, "libDLanes.so"]),
                               ("elf_sha256", {so: "2" * 64}),
                               ("matched_owners", {so: ["Lkr/danpung/dnative/DCarPlayBridge;"]})):
                bad = deepcopy(stages)
                bad["dalvik-verify"]["apps"][app]["jni_bindings"][key] = value
                with self.subTest(key=key), self.assertRaises(ValueError):
                    checked(bad)
            for offset in range(1, len(lanes) + 1):
                bad = deepcopy(stages)
                bad["usbwifi-existing"]["apps"][app]["closure"]["pruned_classes"].pop(-offset)
                with self.assertRaises(ValueError):
                    checked(bad)
            bad = deepcopy(stages)
            bad["java-lanes"]["smali_sha256"].popitem()
            with self.assertRaises(ValueError):
                checked(bad)
            for missing in sorted(kept | lanes):
                bad = deepcopy(stages)
                subset = bad["java-lanes"]["smali_sha256"]
                del subset["kr/danpung/dnative/" + missing + ".smali"]
                comp.write_bytes(json.dumps({"smali_sha256": subset}).encode())
                with self.subTest(missing=missing), self.assertRaises(ValueError):
                    checked(bad)

    def test_duplicate_extra_and_wrong_signature_registrations_fail(self):
        key = (self.bridge, "frame", "(I)V")
        image = self.image(self.bridge, [("frame", "(I)V", dv.ACC_STATIC | dv.ACC_NATIVE, None)])
        duplicate = self.spec([key])
        duplicate["libDOther.so"] = {"RegisterNatives": [key]}
        with self.assertRaisesRegex(RuntimeError, "duplicate registration"):
            dv.verify_jni_bindings(image, duplicate)
        for rows, number in (([key, (self.bridge, "gone", "()V")], 1),
                             ([(self.bridge, "frame", "(J)V")], 2)):
            with self.subTest(rows=rows):
                rep = dv.verify_jni_bindings(image, self.spec(rows), fail_on_error=False)
                self.assertFalse(rep["pass"])
                self.assertEqual(len(rep["violations"]), number)

    def test_porter_declared_addition_checked_after_rename_even_without_methods(self):
        import porter_stage

        original = "Lkr/danpung/dnative/Empty;"
        renamed = "Lkr/danpung/dnative/Empty$nms2;"
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sample.delta"
            path.write_text(f"N {original} kr/danpung/dnative/Empty.smali 2\n"
                            f".class public {original}\n.super Ljava/lang/Object;\n", encoding="utf-8")
            expected = porter_stage._expected_added_classes(
                path, ["kr.danpung.dnative.Empty -> kr.danpung.dnative.Empty$nms2"])
            self.assertEqual(expected, {renamed})
            dex = Path(directory) / "ported.dex"
            for owner in (renamed, original):
                with self.subTest(owner=owner):
                    dex.write_bytes(self.image(owner, []))
                    rep = dv.verify_dex(dex, _base_framework_pool(), added_classes=expected, fail_on_error=False)
                    self.assertEqual(rep["pass"], owner == renamed)
                    self.assertEqual(rep["added_classes_verified"], int(owner == renamed))


if __name__ == "__main__":
    unittest.main()
