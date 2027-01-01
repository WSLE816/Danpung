#!/usr/bin/env python3
"""toolchain/chain/dex_closure.py: DEX035 바이트코드 추이 폐포 부분집합 엔진 단위·음성 시험.

합성 DEX035(test_dalvik_verify._build_synthetic_dex + 주석 덧붙이기)로 간선 종류마다 주입 클래스가 남는지,
닿지 않는 주입 클래스만 가지치는지, 필수 근·감사된 리플렉션 예외·MemberClasses 정리·건전성 증명이
실패를 숨기지 않는지 확인한다. 끝으로 kr-lanes/kr-usbwifi-existing의 정적 결합 해제와 Iap2ServerApp 진단 앵커
개발 플래그(8 -> 5)를 소스·명세 수준에서 고정한다.
"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib

ROOT = Path(__file__).resolve().parents[2]
CHAIN_DIR = ROOT / "toolchain" / "chain"
TESTS_DIR = Path(__file__).resolve().parent
for _p in (CHAIN_DIR, ROOT / "tools", TESTS_DIR, ROOT):
    if str(_p) not in sys.path:
        sys.path.insert(0, str(_p))

import dalvik_verify as dv  # noqa: E402
import dex_closure as dc  # noqa: E402
from test_dalvik_verify import _build_synthetic_dex, _uleb128  # noqa: E402

PUB = dv.ACC_PUBLIC
STATIC = dv.ACC_PUBLIC | dv.ACC_STATIC
RET = 0x000E  # return-void
BASE = "Lstock/App;"
NAMES = "Lfix/Names;"


def _cls(desc, **kw):
    return {"desc": desc, "flags": PUB, **kw}


def _entry(*insns):
    """BASE의 정적 메서드 run()V 하나에 명령을 넣는다."""
    return _cls(BASE, direct_methods=[("run", "()V", STATIC, insns[0] if len(insns) == 1 else list(insns))])


def _fix_header(buf: bytearray) -> bytes:
    struct.pack_into("<I", buf, 32, len(buf))
    data_off = struct.unpack_from("<I", buf, 108)[0]
    struct.pack_into("<I", buf, 104, len(buf) - data_off)
    buf[12:32] = hashlib.sha1(bytes(buf[32:])).digest()
    struct.pack_into("<I", buf, 8, zlib.adler32(bytes(buf[12:])) & 0xFFFFFFFF)
    return bytes(buf)


def _ev_index(kind: int, idx: int) -> bytes:
    """type(0x18)/string(0x17)/method(0x1a) encoded_value, 2바이트 인덱스."""
    return bytes([(1 << 5) | kind]) + struct.pack("<H", idx)


def _with_class_annotations(dex: bytes, annotations: dict) -> bytes:
    """{class: [(annotation_type, [(name, value_fn(img)->bytes)])]}를 class_def annotations_off에 붙인다."""
    img = dv.DexImage(dex)
    buf = bytearray(dex)
    class_cnt, class_off = struct.unpack_from("<II", dex, 96)
    index = {img.types[struct.unpack_from("<I", dex, class_off + 32 * i)[0]]: i for i in range(class_cnt)}
    for desc, items in annotations.items():
        item_offs = []
        for atype, elements in items:
            item_offs.append(len(buf))
            buf.append(0x02)  # VISIBILITY_SYSTEM
            buf += _uleb128(img.types.index(atype)) + _uleb128(len(elements))
            for name, value in elements:
                buf += _uleb128(img.strings.index(name)) + value(img)
        while len(buf) & 3:
            buf.append(0)
        set_off = len(buf)
        buf += struct.pack("<I", len(item_offs)) + b"".join(struct.pack("<I", o) for o in item_offs)
        dir_off = len(buf)
        buf += struct.pack("<4I", set_off, 0, 0, 0)
        struct.pack_into("<I", buf, class_off + 32 * index[desc] + 20, dir_off)
    return _fix_header(buf)


def _string_dex(classes_fn, strings, **kw) -> bytes:
    """const-string 문자열 인덱스가 필요한 합성 DEX. 문자열은 필드 이름으로 문자열 표에만 넣는다."""
    extra = [(NAMES, s, "I") for s in strings]
    probe = dv.DexImage(_build_synthetic_dex(classes_fn({s: 0 for s in strings}), extra_fields=extra, **kw))
    idx = {s: probe.strings.index(s) for s in strings}
    return _build_synthetic_dex(classes_fn(idx), extra_fields=extra, **kw)


def _resolve_android_jar() -> Path | None:
    from common import ANDROID_API18_SHA256, ToolEnv, default_cache_dir, sha256_file

    sdk = os.environ.get("DANPUNG_ANDROID_JAR")
    jar = ToolEnv(default_cache_dir(), android_jar=Path(sdk) if sdk else None).android_jar
    if jar is not None:
        return jar
    if os.name == "nt":
        for prefix in (["wsl.exe", "--"], ["wsl.exe", "-d", "Ubuntu", "--"]):
            try:
                raw_bytes = subprocess.check_output(
                    [*prefix, "sh", "-c", 'wslpath -w "$HOME/.cache/danpung/android/android.jar"'],
                    stderr=subprocess.DEVNULL, timeout=10,
                )
                raw = raw_bytes.decode("utf-8", errors="ignore").replace("\x00", "").strip()
                cand = Path(raw) if raw else None
                if cand and cand.is_file() and sha256_file(cand) == ANDROID_API18_SHA256:
                    return cand
            except (OSError, subprocess.SubprocessError):
                continue
    return None


def _android_classpath(work: Path, *, force_fallback: bool = False) -> Path:
    from tools.build import compile_java

    if not force_fallback:
        jar = _resolve_android_jar()
        if jar is not None:
            return jar
    fallback = work / "android-fallback"
    src_dir = work / "android-fallback-src"
    src_dir.mkdir(parents=True, exist_ok=True)
    extra_stubs = {
        "Context.java": (
            "package android.content; import android.os.Handler; import java.io.File; "
            "public abstract class Context { "
            "public abstract Object getSystemService(String name); "
            "public File getFilesDir() { return new File(\".\"); } "
            "public Intent registerReceiver(BroadcastReceiver r, IntentFilter f, String p, Handler s) { return null; } "
            "public void sendBroadcast(Intent i) { } }"
        ),
        "Handler.java": (
            "package android.os; public class Handler { "
            "public Handler() { } public Handler(Looper l) { } "
            "public boolean post(Runnable r) { return true; } "
            "public boolean postDelayed(Runnable r, long d) { return true; } "
            "public void removeCallbacks(Runnable r) { } }"
        ),
        "Credentials.java": (
            "package android.net; public class Credentials { "
            "public int getUid() { return 0; } }"
        ),
        "LocalSocketAddress.java": (
            "package android.net; public class LocalSocketAddress { "
            "public enum Namespace { ABSTRACT, RESERVED, FILESYSTEM } "
            "public LocalSocketAddress(String name, Namespace ns) { } }"
        ),
        "LocalSocket.java": (
            "package android.net; import java.io.*; public class LocalSocket implements Closeable { "
            "public void connect(LocalSocketAddress a) throws IOException { throw new IOException(\"stub\"); } "
            "public void setSoTimeout(int n) throws IOException { } "
            "public Credentials getPeerCredentials() throws IOException { return new Credentials(); } "
            "public InputStream getInputStream() throws IOException { return null; } "
            "public OutputStream getOutputStream() throws IOException { return null; } "
            "public FileDescriptor getFileDescriptor() { return null; } "
            "public void close() throws IOException { } }"
        ),
        "IBinder.java": (
            "package android.os; public interface IBinder { "
            "boolean transact(int c, Parcel d, Parcel r, int f) throws RemoteException; }"
        ),
        "RemoteException.java": "package android.os; public class RemoteException extends Exception { }",
        "ServiceManager.java": (
            "package android.os; public final class ServiceManager { "
            "public static IBinder checkService(String name) { return null; } "
            "public static IBinder getService(String name) { return null; } }"
        ),
        "Parcel.java": (
            "package android.os; public final class Parcel { "
            "public static Parcel obtain() { return new Parcel(); } "
            "public void recycle() { } "
            "public void writeInterfaceToken(String s) { } "
            "public void writeInt(int v) { } "
            "public void writeString(String s) { } "
            "public void readException() { } "
            "public int readInt() { return 0; } "
            "public String readString() { return null; } }"
        ),
        "BluetoothDevice.java": (
            "package android.bluetooth; public final class BluetoothDevice { "
            "public String getAddress() { return \"\"; } }"
        ),
        "WifiConfiguration.java": (
            "package android.net.wifi; import java.util.BitSet; public class WifiConfiguration { "
            "public static final class KeyMgmt { public static final int NONE = 0, WPA_PSK = 1, WPA2_PSK = 4; } "
            "public String SSID, preSharedKey; public int apBand, apChannel; "
            "public final BitSet allowedKeyManagement = new BitSet(); }"
        ),
    }
    # Keep the isolated fallback stubs authoritative even when a host transport test
    # supplies its own android.net implementations.
    overridden = set(extra_stubs)
    sources = [p for p in (ROOT / "tests/lanes/stubs/android").rglob("*.java") if p.name not in overridden]
    sources.append(ROOT / "docs/technical/examples/connection/Message.java")
    for fname, body in extra_stubs.items():
        f = src_dir / fname
        f.write_text(body, encoding="utf-8")
        sources.append(f)
    compile_java(sources, fallback)
    return fallback


def _plan(dex: bytes, baseline=(BASE,), **kw):
    return dc.plan_closure(dv.DexImage(dex, source="synthetic.dex"), set(baseline), **kw)


class EdgeKindTest(unittest.TestCase):
    """간선 종류마다 주입 클래스가 남고, 아무 데서도 닿지 않는 주입 클래스만 가지친다."""

    def assertKeeps(self, dex, kept, *, baseline=(BASE,), dead="Lkr/danpung/Dead;"):
        plan = _plan(dex, baseline)
        for desc in kept:
            self.assertIn(desc, plan.retained, desc)
        self.assertIn(dead, plan.pruned)
        self.assertTrue(set(baseline) <= plan.defined - plan.pruned)
        return plan

    def test_hierarchy_field_and_prototype_types(self):
        dex = _build_synthetic_dex([
            _cls(BASE, super="Lkr/danpung/Sup;", ifaces=["Lkr/danpung/Iface;"],
                 static_fields=[("f", "[[Lkr/danpung/FieldT;", STATIC)],
                 direct_methods=[("n", "(Lkr/danpung/Param;)[Lkr/danpung/Ret;", STATIC | dv.ACC_NATIVE, None)],
                 virtual_methods=[("a", "()Lkr/danpung/AbsRet;", PUB | dv.ACC_ABSTRACT, None)]),
            _cls("Lkr/danpung/Sup;"), _cls("Lkr/danpung/Iface;", flags=PUB | dv.ACC_INTERFACE | dv.ACC_ABSTRACT),
            _cls("Lkr/danpung/FieldT;"), _cls("Lkr/danpung/Param;"), _cls("Lkr/danpung/Ret;"),
            _cls("Lkr/danpung/AbsRet;"), _cls("Lkr/danpung/Dead;"),
        ])
        self.assertKeeps(dex, ["Lkr/danpung/Sup;", "Lkr/danpung/Iface;", "Lkr/danpung/FieldT;",
                               "Lkr/danpung/Param;", "Lkr/danpung/Ret;", "Lkr/danpung/AbsRet;"])

    def test_field_and_invoke_ops_follow_owner_and_types(self):
        def insns(ctx):
            return [0x0060, ctx.field_idx("Lkr/danpung/Owner;", "x", "Lkr/danpung/FType;"),  # sget v0
                    0x0071, ctx.method_idx("Lkr/danpung/MOwner;", "m", "(Lkr/danpung/MArg;)Lkr/danpung/MRet;"), 0,
                    RET]
        dex = _build_synthetic_dex([
            _entry(insns),
            _cls("Lkr/danpung/Owner;", static_fields=[("x", "Lkr/danpung/FType;", STATIC)]),
            _cls("Lkr/danpung/FType;"), _cls("Lkr/danpung/MArg;"), _cls("Lkr/danpung/MRet;"),
            _cls("Lkr/danpung/MOwner;"), _cls("Lkr/danpung/Dead;"),
        ], extra_methods=[("Lkr/danpung/MOwner;", "m", "(Lkr/danpung/MArg;)Lkr/danpung/MRet;")])
        self.assertKeeps(dex, ["Lkr/danpung/Owner;", "Lkr/danpung/FType;", "Lkr/danpung/MOwner;",
                               "Lkr/danpung/MArg;", "Lkr/danpung/MRet;"])

    def test_every_type_instruction(self):
        for op, prefix in ((0x1C, ""), (0x1F, ""), (0x20, ""), (0x22, ""), (0x23, "[["), (0x24, "["), (0x25, "[")):
            with self.subTest(op=hex(op)):
                target = prefix + "Lkr/danpung/T;"
                dex = _build_synthetic_dex(
                    [_entry(lambda ctx, t=target, o=op: [o, ctx.type_idx(t), *([0] if o in (0x24, 0x25) else []), RET]),
                     _cls("Lkr/danpung/T;"), _cls("Lkr/danpung/Dead;")],
                    extra_types=(target,))
                self.assertKeeps(dex, ["Lkr/danpung/T;"])

    def test_typed_catch_handler(self):
        def insns(ctx):
            handlers = (_uleb128(1) + _uleb128(1) + _uleb128(ctx.type_idx("Lkr/danpung/Exc;")) + _uleb128(0))
            return [RET], handlers
        dex = _build_synthetic_dex([_entry(insns), _cls("Lkr/danpung/Exc;", super="Ljava/lang/Throwable;"),
                                    _cls("Lkr/danpung/Dead;")])
        self.assertKeeps(dex, ["Lkr/danpung/Exc;"])

    def test_reflection_strings_dotted_slashed_and_descriptor(self):
        for literal in ("kr.danpung.Refl", "kr/danpung/Refl", "[Lkr/danpung/Refl;"):
            with self.subTest(literal=literal):
                dex = _string_dex(lambda idx, s=literal: [
                    _entry([0x001A, idx[s], RET]), _cls("Lkr/danpung/Refl;"), _cls("Lkr/danpung/Dead;")],
                    [literal])
                self.assertKeeps(dex, ["Lkr/danpung/Refl;"])
        dex = _string_dex(lambda idx: [_entry([0x001A, idx["kr.danpung.socket.v1"], RET]),
                                       _cls("Lkr/danpung/Dead;")], ["kr.danpung.socket.v1"])
        self.assertKeeps(dex, [])

    def test_jumbo_const_string(self):
        dex = _string_dex(lambda idx: [_entry([0x001B, idx["kr.danpung.Big"], 0, RET]),
                                       _cls("Lkr/danpung/Big;"), _cls("Lkr/danpung/Dead;")], ["kr.danpung.Big"])
        self.assertKeeps(dex, ["Lkr/danpung/Big;"])

    def test_transitive_chain_and_cycle(self):
        def call(owner):
            return lambda ctx: [0x0071, ctx.method_idx(owner, "go", "()V"), 0, RET]
        dex = _build_synthetic_dex([
            _entry(call("Lkr/danpung/A;")),
            _cls("Lkr/danpung/A;", direct_methods=[("go", "()V", STATIC, call("Lkr/danpung/B;"))]),
            _cls("Lkr/danpung/B;", direct_methods=[("go", "()V", STATIC, call("Lkr/danpung/A;"))]),
            _cls("Lkr/danpung/Dead;", direct_methods=[("go", "()V", STATIC, call("Lkr/danpung/Dead2;"))]),
            _cls("Lkr/danpung/Dead2;", direct_methods=[("go", "()V", STATIC, call("Lkr/danpung/Dead;"))]),
        ])
        plan = self.assertKeeps(dex, ["Lkr/danpung/A;", "Lkr/danpung/B;"])
        self.assertEqual(plan.pruned, {"Lkr/danpung/Dead;", "Lkr/danpung/Dead2;"})
        self.assertEqual(plan.witness["Lkr/danpung/B;"], "Lkr/danpung/A;")

    def test_unreferenced_baseline_is_always_retained(self):
        dex = _build_synthetic_dex([_cls(BASE), _cls("Lstock/Unused;"), _cls("Lkr/danpung/Dead;")])
        plan = _plan(dex, (BASE, "Lstock/Unused;"))
        self.assertEqual(plan.pruned, {"Lkr/danpung/Dead;"})
        self.assertIn("Lstock/Unused;", plan.defined - plan.pruned)
        with self.assertRaises(dc.ClosureError):
            _plan(dex, (BASE, "Lstock/Missing;"))


class AnnotationTest(unittest.TestCase):
    INNER = "Lkr/danpung/Outer$Inner;"

    def dex(self):
        raw = _build_synthetic_dex(
            [_entry(lambda ctx: [0x0022, ctx.type_idx("Lkr/danpung/Outer;"), RET]),
             _cls("Lkr/danpung/Outer;"), _cls(self.INNER), _cls("Lkr/danpung/Sig;"), _cls("Lkr/danpung/Dead;")],
            extra_types=(dc.MEMBER_CLASSES, "Ldalvik/annotation/Signature;"),
            extra_fields=[(NAMES, "value", "I"), (NAMES, "Lkr/danpung/Sig;", "I")])
        return _with_class_annotations(raw, {
            "Lkr/danpung/Outer;": [
                (dc.MEMBER_CLASSES, [("value", lambda img: bytes([0x1C]) + _uleb128(1)
                                      + _ev_index(0x18, img.types.index(self.INNER)))]),
                ("Ldalvik/annotation/Signature;", [("value", lambda img: bytes([0x1C]) + _uleb128(1)
                                                    + _ev_index(0x17, img.strings.index("Lkr/danpung/Sig;")))]),
            ],
        })

    def test_member_classes_is_not_an_edge_but_is_reported_stale(self):
        plan = _plan(self.dex())
        self.assertIn("Lkr/danpung/Sig;", plan.retained)
        self.assertIn(self.INNER, plan.pruned)
        self.assertEqual(plan.stale_members, {"Lkr/danpung/Outer;": (self.INNER,)})

    def test_enclosing_annotation_follows_inner_to_outer(self):
        raw = _build_synthetic_dex(
            [_entry(lambda ctx: [0x0022, ctx.type_idx(self.INNER), RET]),
             _cls("Lkr/danpung/Outer;", direct_methods=[("m", "()V", STATIC, [RET])]), _cls(self.INNER),
             _cls("Lkr/danpung/Dead;")],
            extra_types=("Ldalvik/annotation/EnclosingMethod;",), extra_fields=[(NAMES, "value", "I")])
        dex = _with_class_annotations(raw, {self.INNER: [("Ldalvik/annotation/EnclosingMethod;", [(
            "value", lambda img: _ev_index(0x1A, img.method_ids.index(("Lkr/danpung/Outer;", "m", "()V"))))])]})
        self.assertIn("Lkr/danpung/Outer;", _plan(dex).retained)

    def test_strip_member_classes_text(self):
        text = (".class public Lkr/danpung/Outer;\n.super Ljava/lang/Object;\n\n# annotations\n"
                ".annotation system Ldalvik/annotation/MemberClasses;\n    value = {\n"
                "        Lkr/danpung/Outer$A;,\n        Lkr/danpung/Outer$B;,\n        Lkr/danpung/Outer$C;\n"
                "    }\n.end annotation\n\n\n# direct methods\n")
        kept = dc.strip_member_classes(text, {"Lkr/danpung/Outer$C;"})
        self.assertIn("        Lkr/danpung/Outer$A;,\n        Lkr/danpung/Outer$B;\n    }", kept)
        gone = dc.strip_member_classes(text, {"Lkr/danpung/Outer$A;", "Lkr/danpung/Outer$B;", "Lkr/danpung/Outer$C;"})
        self.assertNotIn("MemberClasses", gone)
        self.assertIn("# direct methods", gone)
        with self.assertRaises(dc.ClosureError):
            dc.strip_member_classes(".class Lx;\n", {"Lkr/danpung/Outer$A;"})


class RootsAndPolicyTest(unittest.TestCase):
    def test_jni_roots_match_dpjni_owner_apps_and_carplay_split(self):
        self.assertEqual(set(dc.JNI_ROOTS), set(dv.JNI_DSOS_BY_APP))
        for app, roots in dc.JNI_ROOTS.items():
            lanes = app in {"HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL"}
            self.assertEqual("libDLanes.so" in dv.JNI_DSOS_BY_APP[app], lanes)
            self.assertEqual("Lkr/danpung/dnative/DLanesBridge;" in roots, lanes)
            self.assertEqual("Lkr/danpung/dnative/DLanesCodec;" in roots, lanes)
            self.assertEqual(dc.WIRELESS in roots, app not in {"HKMC_Navi_ExSL", "HKMC_BtSettings"})
            self.assertEqual(dc.DELETE_OWNER in roots, app == "HKMC_BtSettings")
            self.assertEqual("libDWireless.so" in dv.JNI_DSOS_BY_APP[app],
                             dc.WIRELESS in roots or dc.DELETE_OWNER in roots)
        self.assertEqual(dc.JNI_ROOTS["Iap2ServerApp"], ("Lkr/danpung/dnative/DIap2Bridge;", dc.WIRELESS))
        self.assertIn("Lkr/danpung/dnative/DAaBridge;", dc.JNI_ROOTS["HKMC_GPM"])
        self.assertIn("Lkr/danpung/dnative/DCarPlayBridge;", dc.JNI_ROOTS["HKMC_DiPO"])
        self.assertIn("Lkr/danpung/dnative/DIap2Bridge;", dc.JNI_ROOTS["Iap2ServerApp"])
        self.assertNotIn("Lkr/danpung/dnative/DIap2Bridge;", dc.JNI_ROOTS["HKMC_DiPO"])

    def test_no_legacy_climate_roots_and_contract_roots_are_pinned(self):
        # 0.9.7-r3: LEGACY_JAVA 공조 폴백 제거. 휴면 Java 공조 엔진을 강제 보존하는 근이 없어야 한다.
        self.assertFalse(hasattr(dc, "LEGACY_CLIMATE_ROOTS"))
        dipo = dc.app_roots("HKMC_DiPO")
        gpm = dc.app_roots("HKMC_GPM")
        self.assertNotIn("legacy-climate", set(dipo.values()) | set(gpm.values()))
        for name in ("LocalClimate", "CarClimate", "ClimateMap", "AaClimateMap", "CpClimateCatalog", "VehicleState"):
            self.assertNotIn(f"Lkr/danpung/cpc/{name};", dipo)
        for name in ("DanpungAaClimateClient", "DanpungCarControl", "DanpungCcProto", "DanpungCcGuard"):
            self.assertNotIn(f"Lkr/danpung/{name};", gpm)
        # 트리 밖 V040 이식 감사(tools/port_neev040_apps.py)가 이름으로 요구하는 공조 브리지·소유자는 남는다.
        self.assertNotIn("Lkr/danpung/cpc/DipoBinderPort;", dipo)
        for name in ("ClimateAuthority", "DCoreClimateClient"):
            self.assertEqual(dipo[f"Lkr/danpung/cpc/{name};"], "contract")
        for name in ("DanpungCpStandard", "DanpungCpStandard$GuardedManeuver", "DanpungCpTurn",
                     "DanpungCpLaneSet", "DanpungJunction"):
            desc = f"Lkr/danpung/{name};"
            self.assertEqual(dipo[desc], "contract")
            self.assertNotIn(desc, gpm)
        # The V040 port pins these stems by name; keep the table in step with the tool.
        port = (ROOT / "tools/port_neev040_apps.py").read_text(encoding="utf-8")
        helpers = re.search(r"HELPERS = \{(.*?)\n\}", port, re.S)[1]
        self.assertEqual({f"Lkr/danpung/{s};" for s in re.findall(r'"([^"]+)":', helpers)}, set(dc._V040_HELPERS))
        self.assertFalse(dc.FROZEN_APPS)

    def test_missing_mandatory_root_fails_closed(self):
        dex = _build_synthetic_dex([_cls(BASE), _cls("Lkr/danpung/dnative/DLanesBridge;")])
        with self.assertRaisesRegex(dc.ClosureError, "mandatory closure roots missing"):
            _plan(dex, app="HKMC_Navi_ExSL")

    def test_jni_root_without_bytecode_edge_survives(self):
        classes = [_cls(BASE), _cls("Lkr/danpung/DanpungLane;"), _cls("Lkr/danpung/DanpungStandard;"),
                   _cls("Lkr/danpung/dnative/DLanesBridge;"), _cls("Lkr/danpung/dnative/DLanesCodec;"),
                   _cls("Lkr/danpung/Dead;")]
        plan = _plan(_build_synthetic_dex(classes), app="HKMC_Navi_ExSL")
        self.assertEqual(plan.pruned, {"Lkr/danpung/Dead;"})
        self.assertEqual(plan.roots["Lkr/danpung/dnative/DLanesBridge;"], "jni")

    def test_iap2_keeps_upstream_trigger_hook_and_jni_roots(self):
        trigger = "Lcom/tcc/iap2server/Ev6BtTrigger;"
        helper = "Lkr/danpung/FromHook;"
        dead = "Lkr/danpung/Dead;"
        jni = set(dc.JNI_ROOTS["Iap2ServerApp"])
        classes = [_entry(lambda c: [0x0071, c.method_idx(helper, "receive", "()V"), 0, RET]),
                   _cls(helper, direct_methods=[("receive", "()V", STATIC, [RET])]),
                   _cls(trigger), _cls(dead)] + [_cls(d) for d in jni]
        plan = _plan(_build_synthetic_dex(classes), baseline=(BASE, trigger), app="Iap2ServerApp")
        self.assertEqual(plan.baseline, {BASE, trigger})
        self.assertEqual(plan.retained, jni | {helper})
        self.assertEqual(plan.pruned, {dead})

    def test_iap2_prunes_unused_lane_codec_but_fails_on_any_new_dependency(self):
        codec = "Lkr/danpung/dnative/DLanesCodec;"
        jni = [_cls(d) for d in dc.JNI_ROOTS["Iap2ServerApp"]]
        dex = _build_synthetic_dex([_cls(BASE), *jni, _cls(codec)])
        plan = _plan(dex, app="Iap2ServerApp")
        self.assertEqual(plan.pruned, {codec})
        dc.verify_closure_soundness(_build_synthetic_dex([_cls(BASE), *jni]), dex, plan)
        for referenced in (
            _build_synthetic_dex([_entry(lambda c: [0x001C, c.type_idx(codec), RET]), *jni, _cls(codec)]),
            _string_dex(lambda idx: [_entry([0x001A, idx["kr.danpung.dnative.DLanesCodec"], RET]), *jni,
                                      _cls(codec)], ["kr.danpung.dnative.DLanesCodec"]),
        ):
            plan = _plan(referenced, app="Iap2ServerApp")
            self.assertIn(codec, plan.retained)
            with self.assertRaisesRegex(dc.ClosureError, "foreign projection helper"):
                dc.verify_closure_soundness(referenced, referenced, plan)

    def test_soft_reflection_edge_dangles_only_where_audited(self):
        src, dst = "Lkr/danpung/Link;", "Lkr/danpung/Parser;"
        soft = {(src, dst): ("test", frozenset({"Navi"}))}
        dex = _string_dex(lambda idx: [
            _entry(lambda ctx: [0x0071, ctx.method_idx(src, "go", "()V"), 0, RET]),
            _cls(src, direct_methods=[("go", "()V", STATIC, [0x001A, idx["kr.danpung.Parser"], RET])]),
            _cls(dst)], ["kr.danpung.Parser"])
        img = dv.DexImage(dex)
        dangling = dc.plan_closure(img, {BASE}, app="Navi", soft_edges=soft)
        self.assertEqual(dangling.pruned, {dst})
        self.assertEqual(dangling.soft_dangling, ((src, dst),))
        followed = dc.plan_closure(img, {BASE}, app="Gpm", soft_edges=soft)
        self.assertIn(dst, followed.retained)
        for (owner, target), (_why, apps) in dc.SOFT_REFLECTION_EDGES.items():
            self.assertTrue(apps)
            self.assertNotIn({"Lkr/danpung/DanpungNavBridge;": "HKMC_GPM",
                              "Lkr/danpung/usbexisting/DanpungPendingSwitch;": "PhoneProjection"}[target], apps)


class StaticHelperTest(unittest.TestCase):
    """The only selectable unit is a direct static in an audited injected final helper."""

    C = "Lkr/danpung/DanpungLane;"
    A = "Lkr/danpung/usbexisting/DanpungExistingAp;"
    T = "Lkr/danpung/OwnerOnly;"
    X = "Lkr/danpung/Excluded;"
    APP = "test-only"

    def setUp(self):
        from unittest.mock import patch
        eligible = patch.dict(dc.STATIC_HELPERS, {self.APP: frozenset((self.C, self.A))})
        eligible.start()
        self.addCleanup(eligible.stop)

    def helper(self, *methods, cls=None, **kw):
        return _cls(cls or self.C, flags=PUB | dv.ACC_FINAL, direct_methods=list(methods), **kw)

    def plan(self, dex, **kw):
        return _plan(dex, app=self.APP, **kw)

    def test_java_jni_wrappers_prune_only_exact_unused_signatures(self):
        from dataclasses import replace

        for app, owner, name, sig in (
                ("PhoneProjection", dc.WIRELESS, "permitsAuto", "(I)Z"),
                ("HKMC_DiPO", dc.WIRELESS, "decide", "(II)I"),
                ("HKMC_GPM", dc.WIRELESS, "decide", "(III)I"),
                ("Iap2ServerApp", dc.WIRELESS, "decide", "(IIII)I"),
                ("PhoneProjection", dc.WIRELESS, "decide", "(IIIII)I"),
                ("PhoneProjection", dc.WIRELESS, "videoSetup", "([I)[I"),
                ("HKMC_GPM", dc.WIRELESS, "themeRecord", "(I[BIJ)J"),
                ("HKMC_DiPO", dc.WIRELESS, "configuredChannel", "(Ljava/lang/Object;Ljava/lang/String;)I"),
                ("Iap2ServerApp", dc.WIRELESS, "mapAction", "(IIIIIJJ)I"),
                ("HKMC_DiPO", "Lkr/danpung/dnative/DLanesBridge;", "laneEstimate", "(I[B[IJJ)I"),
                ("HKMC_DiPO", "Lkr/danpung/dnative/DLanesBridge;", "stockDirections", "([B)I"),
                ("HKMC_GPM", "Lkr/danpung/dnative/DLanesBridge;", "renderJunction", "([BI)[B"),
                ("HKMC_Navi_ExSL", "Lkr/danpung/dnative/DLanesBridge;", "compareJunction", "(IIIIIIII)I"),
                ("HKMC_Navi_ExSL", "Lkr/danpung/dnative/DLanesBridge;", "tunnelMotion", "([IIIJJ)I"),
                ("HKMC_GPM", "Lkr/danpung/dnative/DLanesBridge;", "cpAngles", "([II[I[I)[I"),
                ("HKMC_GPM", "Lkr/danpung/dnative/DLanesBridge;", "cpJunction", "([I[I)Z"),
                ("HKMC_DiPO", "Lkr/danpung/dnative/DLanesBridge;", "laneInfo", "([B[B[I)I"),
                ("HKMC_GPM", "Lkr/danpung/dnative/DLanesCodec;", "observation", "([I[BI)Ljava/lang/String;"),
                ("HKMC_DiPO", "Lkr/danpung/dnative/DLanesCodec;", "icon", "(I)I"),
                ("HKMC_Navi_ExSL", "Lkr/danpung/dnative/DLanesCodec;", "summary", "([B)I"),
                ("HKMC_Navi_ExSL", "Lkr/danpung/dnative/DLanesCodec;", "legacy", "([B[B)I"),
                ("PhoneProjection", dc.WIRELESS, "fields", "(IIII[Ljava/lang/String;)Ljava/nio/ByteBuffer;"),
                ("PhoneProjection", dc.WIRELESS, "field", "(Ljava/nio/ByteBuffer;)Ljava/lang/String;"),
                ("PhoneProjection", dc.WIRELESS, "packet", "(IIII[B)[B"),
                ("Iap2ServerApp", dc.WIRELESS, "line", "(I[I)Ljava/lang/String;"),
                ("HKMC_GPM", "Lkr/danpung/dnative/DLanesBridge;", "cpExitScores", "([I)I"),
                ("HKMC_Navi_ExSL", "Lkr/danpung/dnative/DLanesCodec;", "aaStepHint", "(III)I")):
            with self.subTest(app=app):
                roots = set(dc.JNI_ROOTS[app]) | set(dc.CONTRACT_ROOTS.get(app, ()))
                roots.remove(owner)

                def fixture(drop=(), entry=None):
                    methods = [(name, sig, STATIC, [RET]), (name, "()V", STATIC, [RET]),
                               ("dispatch", "()V", STATIC, [RET]),
                               ("nativeEntry", "()V", STATIC | dv.ACC_NATIVE, None)]
                    return _build_synthetic_dex([_entry(entry or [RET]), *(_cls(c) for c in sorted(roots)),
                        self.helper(*(m for m in methods if m[:2] not in drop), cls=owner)])

                full = fixture()
                plan = _plan(full, app=app)
                self.assertEqual(plan.pruned_methods, ((owner, name, sig),))
                dc.verify_closure_soundness(fixture({(name, sig)}), full, plan)
                for other in ("dispatch", "nativeEntry", name):
                    forged = replace(plan, pruned_methods=plan.pruned_methods + ((owner, other, "()V"),))
                    with self.assertRaisesRegex(dc.ClosureError, "protected method"):
                        dc.verify_closure_soundness(fixture({(name, sig), (other, "()V")}), full, forged)
                for invoke in (0x71, 0x77):
                    used = fixture(entry=lambda c: [invoke, c.method_idx(owner, name, sig), 0, RET])
                    self.assertFalse(_plan(used, app=app).pruned_methods)

    def test_ap_recheck_and_signal_are_required_before_foreign_roles_are_removed(self):
        from dataclasses import replace
        client = "Lkr/danpung/usbexisting/ExistingApClient;"
        for app, selected in dc._AP_ENTRIES.items():
            roots = set(dc.JNI_ROOTS[app]) | set(dc.CONTRACT_ROOTS.get(app, ()))
            roots.difference_update((self.A, client))

            def full(bad=None):
                def handler(entry):
                    def body(c):
                        read = [0x71, c.method_idx(client, "state", "()I"), 0]
                        wake = [0x71, c.method_idx(self.A, "signalPending", "()V"), 0]
                        return read * (1 if entry == bad else 2) + wake + [RET]
                    return (*entry, STATIC, body)

                return _build_synthetic_dex([
                    _entry(lambda c: [0x71, c.method_idx(self.A, *selected), 0, RET]),
                    *(_cls(name) for name in sorted(roots)),
                    self.helper(("state", "()I", STATIC, [RET]), cls=client),
                    self.helper(("signalPending", "()V", STATIC, [RET]),
                            *(handler(e) for e in dc._AP_ENTRIES.values()), cls=self.A),
                ])

            with self.subTest(app=app):
                dex = full()
                plan = _plan(dex, app=app)
                removed = {(self.A, *entry) for entry in dc._AP_ENTRIES.values() if entry != selected}
                self.assertEqual(set(plan.pruned_methods), removed)
                image = dv.DexImage(dex, source=app)
                dc.verify_ap_entries(image, plan)
                for entry in dc._AP_ENTRIES.values():
                    with self.assertRaisesRegex(dc.ClosureError, "incomplete AP recheck"):
                        dc.verify_ap_entries(dv.DexImage(full(entry), source=app), plan)
                with self.assertRaisesRegex(dc.ClosureError, "unexpected AP call graph"):
                    dc.verify_ap_entries(image, replace(plan, pruned_methods=()))
                with self.assertRaisesRegex(dc.ClosureError, "unexpected AP call graph"):
                    dc.verify_ap_entries(image, replace(plan, pruned_methods=(*removed, (self.A, *selected))))

    def test_shared_ap_recheck_must_be_reachable_ordered_and_locked(self):
        client = "Lkr/danpung/usbexisting/ExistingApClient;"
        wake = self.A[:-1] + "$PendingWake;"
        state, signal = (client, "state", "()I"), (self.A, "signalPending", "()V")
        step, live = (wake, "step", "(IJ)Z"), (wake, "valid", "(Ljava/lang/Object;JJ)Z")
        wait = (self.A, "waitForAp", "(Lkr/danpung/usbexisting/DanpungExistingAp$ServiceBinding;I)Z")
        route = (self.A, "requestAp", "(I)Z")

        def body(*keys):
            return lambda c: [item for key in keys for item in (0x71, c.method_idx(*key), 0)] + [RET]

        for app, selected in dc._AP_ENTRIES.items():
            roots = (set(dc.JNI_ROOTS[app]) | set(dc.CONTRACT_ROOTS.get(app, ()))) - {self.A, client, wake}

            def full(bad=None):
                return _build_synthetic_dex([
                    _entry(body((self.A, *selected))),
                    *(_cls(name) for name in sorted(roots)),
                    self.helper((*state[1:], STATIC, [RET]), cls=client),
                    self.helper((*step[1:], STATIC, [RET]), (*live[1:], STATIC, [RET]), cls=wake),
                    self.helper((*signal[1:], STATIC, [RET]),
                                (*route[1:], STATIC, body(wait, state) if bad == "early" else body(state, wait)),
                                (*wait[1:], STATIC | (0 if bad == "lock" else 0x20000),
                                 body(state, step, live, signal) if bad == "order" else
                                 body(step, state, signal) if bad == "live" else
                                 body(step, state, live) if bad == "signal" else body(step, state, live, signal)),
                                *((*entry, STATIC, body() if role == bad else
                                   body(state, wait) if role == "Iap2ServerApp" else body(route))
                                  for role, entry in dc._AP_ENTRIES.items()), cls=self.A),
                ])

            image = full()
            plan = _plan(image, app=app)
            dc.verify_ap_entries(dv.DexImage(image, source=app), plan)
            for mutation in (*dc._AP_ENTRIES, "lock", "order", "live", "signal", "early"):
                with self.subTest(app=app, mutation=mutation), self.assertRaises(dc.ClosureError):
                    dc.verify_ap_entries(dv.DexImage(full(mutation), source=app), plan)

    def test_cp38_restored_ap_poll_is_a_precise_external_call(self):
        client = "Lkr/danpung/usbexisting/ExistingApClient;"
        for app in ("HKMC_DiPO", "Iap2ServerApp", "HKMC_GPM", "PhoneProjection"):
            with self.subTest(app=app):
                roots = set(dc.JNI_ROOTS.get(app, ())) | set(dc.CONTRACT_ROOTS.get(app, ()))
                classes = [_entry([RET]), *(_cls(name) for name in sorted(roots))]
                def image(*params):
                    methods = [("pollOnce", sig, STATIC, [RET]) for sig in params]
                    return _build_synthetic_dex([*classes, self.helper(*methods, cls=client)])

                full = image("()V", "(I)V")
                plan = _plan(full, app=app, extra_roots=(client,))
                self.assertIn((client, "pollOnce", "(I)V"), plan.pruned_methods)
                if app in ("HKMC_DiPO", "Iap2ServerApp"):
                    self.assertNotIn((client, "pollOnce", "()V"), plan.pruned_methods)
                    dc.verify_closure_soundness(image("()V"), full, plan)
                    empty = image()
                    with self.assertRaisesRegex(dc.ClosureError, "pollOnce"):
                        dc.verify_closure_soundness(empty, empty, _plan(empty, app=app, extra_roots=(client,)))
                else:
                    self.assertIn((client, "pollOnce", "()V"), plan.pruned_methods)

    def test_dipo_external_climate_and_start_session_descriptors(self):
        # CP33/36 end a restored session. CP37 encodes a packet with a port.
        # Only the exact production descriptors used by these callers survive.
        app = "HKMC_DiPO"
        roots = set(dc.JNI_ROOTS[app]) | set(dc.CONTRACT_ROOTS[app])
        for cls, name, sig in (
            ("Lkr/danpung/cpc/DanpungClimate;", "detach", "()V"),
            ("Lkr/danpung/cpc/StartSession;", "encode",
             "(Ljava/lang/String;Ljava/lang/String;ILjava/util/List;"
             "Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;I)[B"),
        ):
            with self.subTest(cls=cls):
                classes = [_entry([RET]), *(_cls(key) for key in sorted(roots - {cls}))]

                def image(*protos):
                    methods = [(name, proto, STATIC, [RET] if proto.endswith("V") else [0x12, 0x11])
                               for proto in protos]
                    return _build_synthetic_dex([*classes, self.helper(*methods, cls=cls)])

                full = image(sig, "(I)V")
                plan = _plan(full, app=app, extra_roots=(cls,))
                self.assertNotIn((cls, name, sig), plan.pruned_methods)
                self.assertIn((cls, name, "(I)V"), plan.pruned_methods)
                dc.verify_closure_soundness(image(sig), full, plan)
                empty = image()
                with self.assertRaisesRegex(dc.ClosureError, name):
                    dc.verify_closure_soundness(empty, empty, _plan(empty, app=app, extra_roots=(cls,)))

    def test_runtime_owner_constants_are_separate_from_hook_entry_points(self):
        literal = dv.ACC_PRIVATE | dv.ACC_FINAL | dv.ACC_STATIC
        for app, desc in (("HKMC_DiPO", "Lcom/ev6/cpwl/DanpungProjectionOwner;"),
                          ("PhoneProjection", "Lkr/danpung/usbexisting/DanpungPendingSwitch;"),
                          ("HKMC_GPM", "Lkr/danpung/DanpungAaRoute;")):
            with self.subTest(app=app):
                roots = set(dc.app_roots(app)) - {desc}
                dex = _build_synthetic_dex([
                    _entry([RET]), *(_cls(name) for name in sorted(roots)),
                    self.helper(("fromFirmware", "()V", STATIC, [RET]), cls=desc,
                                static_fields=[("PLAN", "I", literal), ("STATUS", "I", STATIC)])])
                plan = _plan(dex, app=app, extra_roots=(desc,))
                self.assertEqual(plan.pruned_fields, ((desc, "PLAN", "I"),))
                self.assertFalse(plan.pruned_methods)

    def test_map_callbacks_follow_real_invocations_even_for_another_role(self):
        owner = "Lkr/danpung/usbexisting/MapActions;"
        entries = (("service", "(Ljava/lang/Object;)V"), ("knob", "(Ljava/lang/Object;)I"))
        for app in ("HKMC_GPM", "HKMC_DiPO"):
            for invoke, chosen in ((0x71, entries[0]), (0x77, entries[1])):
                with self.subTest(app=app, chosen=chosen):
                    dex = _build_synthetic_dex([
                        _entry(lambda c: [invoke, c.method_idx(owner, *chosen), 0, RET]),
                        *(_cls(name) for name in sorted(dc.app_roots(app))),
                        self.helper(*((*item, STATIC, [RET]) for item in entries), cls=owner)])
                    plan = _plan(dex, app=app)
                    self.assertEqual(plan.pruned_methods, tuple((owner, *e) for e in entries if e != chosen))

    def test_inline_only_preserves_methods_and_their_field_reads(self):
        from unittest.mock import patch
        literal = dv.ACC_PRIVATE | dv.ACC_FINAL | dv.ACC_STATIC
        dex = _build_synthetic_dex([
            _entry([RET]),
            self.helper(("other", "()V", STATIC, lambda ctx: [
                0x60, ctx.field_idx(self.C, "READ", "I"), RET]),
                static_fields=[("READ", "I", literal), ("BUILD_HASH", "J", literal), ("UNUSED", "Z", literal)])
        ])
        with patch.dict(dc.STATIC_HELPERS, {self.APP: frozenset()}), \
                patch.dict(dc.INLINE_ONLY, {self.APP: frozenset((self.C,))}):
            plan = self.plan(dex, extra_roots=(self.C,))
            self.assertEqual(plan.pruned_fields, ((self.C, "UNUSED", "Z"),))
            self.assertFalse(plan.pruned_methods)
            self.assertFalse(self.plan(dex, baseline=(BASE, self.C)).pruned_fields)
            with patch.dict(dc.JNI_ROOTS, {self.APP: (self.C,)}):
                self.assertFalse(self.plan(dex).pruned_fields)

    def test_inlined_constants_keep_bytecode_names_annotations_and_contracts(self):
        literal = dv.ACC_PRIVATE | dv.ACC_FINAL | dv.ACC_STATIC
        def create(idx):
            return [_entry([0x1a, idx["REFLECTED"], RET]),
                    self.helper(("keep", "()V", STATIC, lambda ctx: [
                        0x60, ctx.field_idx(self.C, "READ", "I"),
                        0x67, ctx.field_idx(self.C, "WRITTEN", "I"), RET]),
                        static_fields=[(n, "I", literal) for n in
                                       ("READ", "WRITTEN", "REFLECTED", "ANNOTATION", "UNUSED", "other")]
                        + [("TEXT", "Ljava/lang/String;", literal), ("STATE", "I", dv.ACC_STATIC | dv.ACC_PRIVATE),
                           ("EXPORTED", "I", STATIC | dv.ACC_FINAL), ("MASK", "J", literal), ("FLAG", "Z", literal)])]
        dex = _string_dex(create, ["REFLECTED"])
        dex = _with_class_annotations(dex, {BASE: [(self.C, [("keep", lambda img: _ev_index(
            0x19, img.field_ids.index((self.C, "ANNOTATION", "I"))))])]})
        plan = self.plan(dex, extra_roots=(self.C,))
        self.assertEqual(set(plan.pruned_fields), {(self.C, "UNUSED", "I"), (self.C, "FLAG", "Z"),
                                                   (self.C, "MASK", "J")})
        self.assertFalse(self.plan(dex, baseline=(BASE, self.C)).pruned_fields)
        self.assertFalse(_plan(dex, extra_roots=(self.C,)).pruned_fields)

    def test_final_field_inventory_including_bytecode_only_references(self):
        literal = dv.ACC_PRIVATE | dv.ACC_FINAL | dv.ACC_STATIC
        def create(*fields, extra=()):
            return _build_synthetic_dex([_entry([RET]), self.helper(static_fields=list(fields))],
                                        extra_fields=extra)
        retain = ("LIMIT", "I", STATIC | dv.ACC_FINAL)
        full = create(retain, ("MASK", "I", literal))
        plan = self.plan(full, extra_roots=(self.C,))
        self.assertEqual(plan.pruned_fields, ((self.C, "MASK", "I"),))
        self.assertEqual(dc.verify_closure_soundness(create(retain), full, plan)["pruned_field_refs"], 0)
        for bad in (full, create(), create(("LIMIT", "I", literal)), create(retain, extra=plan.pruned_fields)):
            with self.assertRaises(dc.ClosureError):
                dc.verify_closure_soundness(bad, full, plan)
        plan.pruned_fields += ((self.C, "LIMIT", "I"),)
        with self.assertRaisesRegex(dc.ClosureError, "invalid pruned field"):
            dc.verify_closure_soundness(create(), full, plan)

    def test_strip_constants_rejects_disagreement(self):
        keep = ".field public static final LIMIT:I = 0x3\n"
        remove = ".field private static final MASK:J = -0x2L\n"
        self.assertEqual(dc._strip_inlined_constants(keep + remove, {"MASK:J"}), keep)
        for bad in (keep, remove * 2, remove.replace("-0x2L", "other"), remove.replace("private", "public")):
            with self.assertRaises(dc.ClosureError):
                dc._strip_inlined_constants(bad, {"MASK:J"})

    def test_overloads_and_transitive_static_calls(self):
        def call(cls, name, opcode=0x71):
            return lambda ctx: [opcode, ctx.method_idx(cls, name, "()V"), 0, RET]

        dex = _build_synthetic_dex([
            _entry(call(self.C, "root")),
            self.helper(("root", "()V", STATIC, call(self.A, "next", 0x77)),
                        ("root", "(I)V", STATIC, [RET]),
                        ("cycleA", "()V", STATIC, call(self.A, "cycleB")),
                        ("usesType", "(" + self.T + ")V", STATIC, [RET])),
            self.helper(("next", "()V", STATIC, call(self.C, "root")),
                        ("cycleB", "()V", STATIC, call(self.C, "cycleA")), cls=self.A),
            _cls(self.T),
        ])
        plan = self.plan(dex)
        self.assertEqual(plan.retained, {self.A, self.C})
        self.assertEqual(plan.pruned, {self.T})
        self.assertEqual(set(plan.pruned_methods), {
            (self.A, "cycleB", "()V"), (self.C, "cycleA", "()V"),
            (self.C, "usesType", "(" + self.T + ")V"), (self.C, "root", "(I)V")})
        self.assertEqual(len(plan.summary()["pruned_methods"]), 4)
        self.assertFalse(_plan(dex).pruned_methods, "unknown applications must keep the class-only policy")

    def test_baseline_instance_initializer_native_and_unlisted_are_opaque(self):
        m = ("cold", "()V", STATIC, [RET])
        v = ("onEvent", "()V", PUB, [RET])
        dex = _build_synthetic_dex([
            _cls(BASE, static_fields=[("c", self.C, STATIC), ("a", self.A, STATIC), ("x", self.X, STATIC)]),
            self.helper(m, ("<clinit>", "()V", STATIC | dv.ACC_CONSTRUCTOR, [RET]),
                        ("resetForTest", "()V", STATIC, [RET]), virtual_methods=[v]),
            self.helper(m, ("nativeCall", "()V", STATIC | dv.ACC_NATIVE, None), cls=self.A),
            self.helper(m, cls=self.X),
        ])
        self.assertEqual(self.plan(dex).pruned_methods, ((self.C, "cold", "()V"),))
        self.assertFalse(self.plan(dex, baseline=(BASE, self.C)).pruned_methods)
        poly = _build_synthetic_dex([_cls(BASE, super=self.C), _cls(self.C, direct_methods=[m])])
        self.assertFalse(self.plan(poly).pruned_methods)

    def test_runtime_lookup_name_and_enclosing_method(self):
        name = "callback"
        ann = "Ldalvik/annotation/EnclosingMethod;"
        def build(ids):
            return [
                _entry(0x1b, ids[name], 0, RET),
                self.helper((name, "()V", STATIC, [RET]), (name, "(I)V", STATIC, [RET]),
                            ("outer", "()V", STATIC, [RET]), ("unused", "()V", STATIC, [RET])),
            ]
        dex = _string_dex(build, [name, "value"], extra_types=(ann,))
        dex = _with_class_annotations(dex, {
            BASE: [(ann, [("value", lambda img: _ev_index(
                0x1a, img.method_ids.index((self.C, "outer", "()V"))))])]})
        self.assertEqual(self.plan(dex).pruned_methods, ((self.C, "unused", "()V"),))

    def test_final_ids_definitions_and_application(self):
        def build(*methods, extra=()):
            return _build_synthetic_dex([
                _cls(BASE, static_fields=[("c", self.C, STATIC)]), self.helper(*methods)], extra_methods=extra)
        drop = ("drop", "()V", STATIC, [RET])
        keep = ("drop", "(I)V", STATIC, [RET])
        # A live initializer can call one overload while another is safely removed.
        init = ("<clinit>", "()V", STATIC | dv.ACC_CONSTRUCTOR,
                lambda ctx: [0x1071, ctx.method_idx(self.C, "drop", "(I)V"), 0, RET])
        full = build(drop, keep, init)
        plan = self.plan(full)
        self.assertEqual(plan.pruned_methods, ((self.C, "drop", "()V"),))
        final = build(keep, init)
        self.assertEqual(dc.verify_closure_soundness(final, full, plan)["pruned_method_refs"], 0)
        for invalid in (full, build(keep), build(keep, init, extra=plan.pruned_methods)):
            with self.assertRaises(dc.ClosureError):
                dc.verify_closure_soundness(invalid, full, plan)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            path = root / dc.smali_rel(self.C)
            path.parent.mkdir(parents=True)
            body = (".class final " + self.C + "\n.super Ljava/lang/Object;\n"
                    ".method public static drop(I)V\n    return-void\n.end method\n")
            remove = ".method private static drop()V\n    return-void\n.end method"
            path.write_bytes((body + remove + "\n").encode())
            applied = dc.apply_plan_to_smali(plan, root)
            self.assertEqual(applied["removed_methods"], 1)
            self.assertEqual(path.read_bytes().strip(), body.encode().strip())
            for wrong in ("", remove.replace(" static", ""), (remove + "\n") * 2,
                          remove.replace(".end method", ""), remove.replace("static", "static native")):
                path.write_bytes((body + wrong).encode())
                with self.assertRaises(dc.ClosureError):
                    dc.apply_plan_to_smali(plan, root)


    def test_projection_helper_families_are_closed_before_assembly(self):
        for app, names in {
            "HKMC_GPM": ("DanpungNav", "DanpungNavBridge", "DanpungAaSide", "dnative/DAaBridge"),
            "HKMC_DiPO": ("DanpungCpTurn", "DanpungCpStandard", "DanpungCpLaneSet", "DanpungJunction",
                          "dnative/DCarPlayBridge"),
            "Iap2ServerApp": ("dnative/DIap2Bridge",),
        }.items():
            for parent in names:
                for suffix in ("", "$1", "$2$3", "$Stream"):
                    self.assertEqual(dc.helper_process("Lkr/danpung/" + parent + suffix + ";"), app)
        for shared in ("DanpungAaLink", "DanpungJunctionLog", "DanpungCpRoute", "DanpungGuide", "DanpungNavExtra"):
            self.assertIsNone(dc.helper_process("Lkr/danpung/" + shared + ";"))

    def test_cp_message_readers_have_two_consumers(self):
        for name in ("DanpungCpRoute", "DanpungCpInput"):
            for suffix in ("", "$1", "$Nested$2"):
                self.assertTrue(dc.cp_message_helper("Lkr/danpung/" + name + suffix + ";"))
            self.assertFalse(dc.cp_message_helper("Lkr/danpung/" + name + "Log;"))
        self.assertEqual({app for app, helpers in dc.STATIC_HELPERS.items() if helpers & dc._CP},
                         {"HKMC_DiPO", "Iap2ServerApp"})

    def test_foreign_projection_reference_needs_audited_soft_edge(self):
        foreign = "Lkr/danpung/DanpungNavBridge;"
        def build(ids):
            return [_entry(0x1a, ids["kr.danpung.DanpungNavBridge"], RET)]
        dex = _string_dex(build, ["kr.danpung.DanpungNavBridge"])
        from unittest.mock import patch
        with patch.dict(dc.JNI_ROOTS, {"HKMC_Navi_ExSL": ()}), patch.dict(
                dc.CONTRACT_ROOTS, {"HKMC_Navi_ExSL": ()}):
            plan = _plan(dex, app="HKMC_Navi_ExSL")
            with self.assertRaisesRegex(dc.ClosureError, "string"):
                dc.verify_closure_soundness(dex, dex, plan)
            typed = _build_synthetic_dex([_cls(BASE, static_fields=[("aa", foreign, STATIC)])])
            with self.assertRaisesRegex(dc.ClosureError, "foreign"):
                dc.verify_closure_soundness(typed, typed, _plan(typed, app="HKMC_Navi_ExSL"))

class SoundnessTest(unittest.TestCase):
    def build(self, *, keep_ref: bool):
        def insns(ctx):
            return [0x0022, ctx.type_idx("Lkr/danpung/Live;"), RET]
        live = [_entry(insns), _cls("Lkr/danpung/Live;")]
        full = _build_synthetic_dex(live + [_cls("Lkr/danpung/Dead;")])
        if keep_ref:
            pruned = _build_synthetic_dex([
                _entry(lambda ctx: [0x0022, ctx.type_idx("Lkr/danpung/Live;"), 0x001F, ctx.type_idx("Lkr/danpung/Dead;"), RET]),
                _cls("Lkr/danpung/Live;")], extra_types=("Lkr/danpung/Dead;",))
        else:
            pruned = _build_synthetic_dex(live)
        return full, pruned

    def test_pruned_dex_with_zero_references_passes(self):
        full, pruned = self.build(keep_ref=False)
        plan = _plan(full)
        self.assertEqual(plan.pruned, {"Lkr/danpung/Dead;"})
        proof = dc.verify_closure_soundness(pruned, full, plan)
        self.assertEqual(proof["pruned_refs"], 0)

    def test_dangling_reference_or_class_drift_is_rejected(self):
        full, bad = self.build(keep_ref=True)
        plan = _plan(full)
        with self.assertRaisesRegex(dc.ClosureError, "type_ids still reference pruned"):
            dc.verify_closure_soundness(bad, full, plan)
        with self.assertRaisesRegex(dc.ClosureError, "final class set mismatch"):
            dc.verify_closure_soundness(full, full, plan)
        string_bad = _string_dex(lambda idx: [_entry([0x001A, idx["kr.danpung.Dead"], RET]),
                                              _cls("Lkr/danpung/Live;")], ["kr.danpung.Dead"])
        with self.assertRaisesRegex(dc.ClosureError, "references to pruned classes"):
            dc.verify_closure_soundness(string_bad, full, plan)

    def test_apply_plan_removes_files_and_stale_members(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            outer = root / "kr/danpung/Outer.smali"
            outer.parent.mkdir(parents=True)
            outer.write_text(".class Lkr/danpung/Outer;\n.annotation system Ldalvik/annotation/MemberClasses;\n"
                             "    value = {\n        Lkr/danpung/Outer$Gone;\n    }\n.end annotation\n\n",
                             encoding="utf-8", newline="\n")
            gone = root / "kr/danpung/Outer$Gone.smali"
            gone.write_text(".class Lkr/danpung/Outer$Gone;\n", encoding="utf-8")
            only = root / "kr/danpung/solo/Solo.smali"
            only.parent.mkdir()
            only.write_text(".class Lkr/danpung/solo/Solo;\n", encoding="utf-8")
            plan = dc.ClosurePlan(app="t", defined=frozenset(), baseline=frozenset(), injected=frozenset(),
                                  roots={}, retained=frozenset({"Lkr/danpung/Outer;"}),
                                  pruned=frozenset({"Lkr/danpung/Outer$Gone;", "Lkr/danpung/solo/Solo;"}),
                                  witness={}, soft_dangling=(),
                                  stale_members={"Lkr/danpung/Outer;": ("Lkr/danpung/Outer$Gone;",)})
            res = dc.apply_plan_to_smali(plan, root)
            self.assertEqual(len(res["removed_smali"]), 2)
            self.assertFalse(gone.exists() or only.parent.exists())
            self.assertNotIn("MemberClasses", outer.read_text(encoding="utf-8"))
            with self.assertRaises(dc.ClosureError):
                dc.apply_plan_to_smali(plan, root)


class DecouplingContractTest(unittest.TestCase):
    """공유 클래스가 다른 출처 전용 클래스로 가는 정적 간선을 다시 만들지 않는다(폐포가 그 앱에서 떼어 냄)."""

    SHARED_LANES = ("DanpungGuide", "DanpungLane", "DanpungResend", "DanpungTrapBar", "DanpungTurn", "DanpungMapTheme",
                    "DanpungLaneOffer", "DanpungStockLanes",
                    "DanpungStandard", "DanpungStockJunction", "DanpungJunctionLog", "DanpungJunction",
                    "DanpungMainOwner", "DanpungAaLink")

    def test_one_stock_message_hook_without_carplay(self):
        # A separate cache fragment used to run immediately before the HUD gate.
        from toolchain.chain import dex_stages
        self.assertNotIn("navi-stock-cache-msg", dex_stages.STOCK_RESTORE_FRAGMENTS)
        hooks = dex_stages.STOCK_RESTORE_HOOKS["HKMC_Navi_ExSL"]
        self.assertFalse(any(h["id"] == "lanes.navi-stock-cache-msg" for h in hooks))
        lanes = ROOT / "src/kr-lanes"
        hook = (lanes / "hooks/navi-hud-msg.smali.inc").read_text(encoding="utf-8")
        self.assertEqual(hook.count("invoke-static"), 1)
        self.assertIn("->bq:Lcom/hkmc/cluster/NavigationCluster;", hook)
        self.assertIn("DanpungStockJunction;->keep(Ljava/lang/Object;I[I)Z", hook)
        body = self.code(lanes / "DanpungStockJunction.java")
        self.assertLess(body.index("DanpungStockCluster.msg("), body.index("DanpungStandard.hudMsgStock("))
        # Rust distinguishes the independent 0x17e9, ordinary messages,
        # clear and suppress. Only the first can bypass both observers.
        self.assertLess(body.index("DLanesBridge.guidance(178,"), body.index("if (plan<=0) return true;"))
        self.assertLess(body.index("if (plan<=0) return true;"), body.index("DanpungStockCluster.msg("))
        for action in ("if (plan==2)", "if (plan==3 && DanpungStandard.projection())"):
            self.assertLess(body.index("DanpungStandard.hudMsgStock("), body.index(action))
        for path in ("DanpungStockJunction.java", "DanpungJunctionLog.java"):
            self.assertNotRegex(self.code(lanes / path), r"\bDanpung(?:Cp\w+|Junction)\b")
    AA_PARSER = re.compile(r"Lkr/danpung/DanpungNav(?:Bridge)?[;$]")

    @staticmethod
    def code(path: Path) -> str:
        """주석과 문자열 리터럴을 지운 Java 본문."""
        text = path.read_text(encoding="utf-8")
        text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
        text = re.sub(r"//[^\n]*", "", text)
        return re.sub(r'"(?:\\.|[^"\\])*"', '""', text)

    def test_shared_lane_sources_reach_the_aa_parser_only_through_the_named_link(self):
        for name in self.SHARED_LANES:
            body = self.code(ROOT / "src/kr-lanes" / (name + ".java"))
            for member, call in re.findall(r"\bDanpungNav(?:Bridge)?\s*\.\s*(\w+)(\s*\()?", body):
                # 컴파일 시간 상수(ALL_CAPS, 호출 아님)는 javac가 인라인해 DEX 간선이 없다.
                self.assertFalse(call, f"{name}: DanpungNav* call {member}")
                self.assertRegex(member, r"^[A-Z][A-Z0-9_]*$", f"{name}: DanpungNav* member {member}")
        link_text = (ROOT / "src/kr-lanes/DanpungAaLink.java").read_text(encoding="utf-8")
        self.assertIn('BRIDGE = "kr.danpung.DanpungNavBridge"', link_text)
        self.assertIn("catch (ClassNotFoundException absent)", link_text)
        bridge = (ROOT / "src/kr-lanes/DanpungNavBridge.java").read_text(encoding="utf-8")
        port = re.search(r"interface Port \{(.*?)\n    \}", link_text, re.S)[1]
        link = bridge.split("class Link implements DanpungAaLink.Port {", 1)[1]
        for method in re.findall(r"\b(\w+)\(", port):
            impl = re.search(rf"@Override public \w+ {method}\([^)]*\)\s*\{{([^}}]*)\}}", link)
            self.assertIsNotNone(impl, method)
            if method == "turn":
                # Turn history is a receiver-local Rust operation. Only the GPM
                # port may delegate it to DAaBridge. Shared bytecode stays isolated.
                self.assertEqual(impl[1].strip(), "return DAaBridge.projection(op, state, null, now, aux);")
            else:
                self.assertIn(f"DanpungNavBridge.{method}(", impl[1], method)

    def test_compiled_shared_lane_smali_has_no_aa_parser_edge(self):
        try:
            from tools.build import built_smali_dir
            lanes = built_smali_dir("kr-lanes") / "kr/danpung"
        except (ImportError, FileNotFoundError, ValueError, OSError) as exc:
            self.skipTest(f"API 18 generated smali unavailable: {exc}")
        for name in self.SHARED_LANES:
            for path in sorted(lanes.glob(name + "*.smali")):
                if path.name.startswith(name + ".") or path.name.startswith(name + "$"):
                    text = path.read_text(encoding="utf-8")
                    self.assertIsNone(self.AA_PARSER.search(text), path.name)

    def test_existing_ap_names_the_pp_switch_only_by_string(self):
        body = self.code(ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java")
        self.assertIsNone(re.search(r"\b(?:DanpungPendingSwitch|SwitchCore|HolderTable|SppPreconditionModel)\s*[.(]",
                                    body))
        raw = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(encoding="utf-8")
        self.assertIn('PP_SWITCH="kr.danpung.usbexisting.DanpungPendingSwitch"', raw)
        for name in ("attachDevices", "detachDevices"):
            self.assertIn(f'ppDevices("{name}",owner)', raw)
        hooks = json.loads((ROOT / "src/kr-usbwifi-existing/hooks.json").read_text(encoding="utf-8"))["hooks"]
        self.assertEqual(len(hooks), 78)
        self.assertNotIn("map-aa-touch", [h["kind"] for h in hooks])
        self.assertNotIn("aaHostIp(", raw)
        self.assertNotIn("aaBssid(", raw)
        self.assertIn('s.bssid);', raw)
        self.assertIn('s.ipv4);', raw)

    def test_soft_edges_name_their_targets_by_literal(self):
        sources = {"Lkr/danpung/DanpungAaLink;": ROOT / "src/kr-lanes/DanpungAaLink.java",
                   "Lkr/danpung/usbexisting/DanpungExistingAp;":
                       ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java"}
        for owner, target in dc.SOFT_REFLECTION_EDGES:
            dotted = target[1:-1].replace("/", ".")
            self.assertIn('"' + dotted + '"', sources[owner].read_text(encoding="utf-8"))

    def test_app_sources_carry_no_release_label(self):
        # 앱에 들어가는 코드에 제품 버전이 있으면 버전만 올려도 규칙 파일이 모두 바뀐다.
        found = [path.relative_to(ROOT).as_posix() for folder in (ROOT / "src").glob("kr-*")
                 for path in folder.rglob("*") if path.suffix in (".java", ".smali", ".inc")
                 and re.search(r"danpung-\d+\.\d+\.\d+-r\d", path.read_text(encoding="utf-8"))]
        self.assertEqual(found, [])

    def test_isolated_classloader_latches_absent_and_broken_bridges_once(self):
        from tools.build import compile_java, host_library, jdk

        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            android = _android_classpath(work)
            base_classes = work / "base"
            lanes = ROOT / "src/kr-lanes"
            wifi = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            stubs = ROOT / "tests/lanes/stubs/android"
            omitted = {"DanpungAaClimateClient", "DanpungAutoProjection", "DanpungCarControl", "DanpungCcProto"}
            inputs = [p for p in lanes.glob("*.java") if p.stem not in omitted]
            inputs.append(lanes / "stubs/com/ev6/cpwl/DanpungProjectionOwner.java")
            inputs.append(ROOT / "src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java")
            inputs.extend([ROOT / "tests/lanes/HostLaneLibrary.java", ROOT / "tests/lanes/RuntimeFixture.java"])
            inputs += [wifi / (name + ".java") for name in
                       ("WirelessPolicy", "ApLease", "ExistingApClient", "DanpungExistingAp", "IapNativeHealth", "SwitchCore")]
            inputs += [stubs / name for name in
                       ("os/Process.java", "os/SystemClock.java", "os/SystemProperties.java", "util/Log.java")]
            activity = work / "ActivityThread.java"
            activity.write_text(
                'package android.app; public class ActivityThread { public static String currentPackageName() '
                '{ return "com.google.android.projection.sink"; } }', encoding="utf-8")
            compile_java([*inputs, activity], base_classes, [android])
            (base_classes / "com/ev6/cpwl/DanpungProjectionOwner.class").unlink()
            # Prove pure-JVM fallback stubs also compile all shared runtime inputs without android.jar/WSL.
            fallback_cp = _android_classpath(work / "fb-check", force_fallback=True)
            compile_java([*inputs, activity], work / "fb-base", [fallback_cp])

            # Mode 1: clinit LinkageError stubs
            clinit_broken = work / "clinit-broken"
            b_nav1 = work / "b1_nav/DanpungNavBridge.java"
            b_nav1.parent.mkdir()
            b_nav1.write_text(
                "package kr.danpung; final class DanpungNavBridge { "
                "static { if (true) throw new LinkageError(\"corrupt nav bridge\"); } }", encoding="utf-8")
            b_pp1 = work / "b1_pp/DanpungPendingSwitch.java"
            b_pp1.parent.mkdir()
            b_pp1.write_text(
                "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { "
                "static { if (true) throw new LinkageError(\"corrupt pp switch\"); } }", encoding="utf-8")
            compile_java([b_nav1, b_pp1], clinit_broken, [base_classes, android])

            # Mode 2: missing-method stubs (NoSuchMethodException)
            missing_method = work / "missing-method"
            b_nav2 = work / "b2_nav/DanpungNavBridge.java"
            b_nav2.parent.mkdir()
            b_nav2.write_text("package kr.danpung; final class DanpungNavBridge { }", encoding="utf-8")
            b_pp2 = work / "b2_pp/DanpungPendingSwitch.java"
            b_pp2.parent.mkdir()
            b_pp2.write_text("package kr.danpung.usbexisting; public final class DanpungPendingSwitch { }",
                              encoding="utf-8")
            compile_java([b_nav2, b_pp2], missing_method, [base_classes, android])

            # Mode 3: lazy invocation failure (real DanpungNavBridge with DanpungNav masked -> NoClassDefFoundError;
            # DanpungPendingSwitch touching masked downstream SwitchCore + counting calls)
            lazy_broken = work / "lazy-broken"
            b_pp3 = work / "b3_pp/DanpungPendingSwitch.java"
            b_pp3.parent.mkdir()
            b_pp3.write_text(
                "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { "
                "public static int calls; "
                "public static void attachDevices(Object o) { calls++; Object x = SwitchCore.class; throw new LinkageError(String.valueOf(x)); } "
                "public static void detachDevices(Object o) { calls++; throw new LinkageError(\"lazy detach failure\"); } "
                "public static String ppName(Object o, String d) { calls++; throw new LinkageError(\"lazy ppName failure\"); } }",
                encoding="utf-8")
            compile_java([b_pp3], lazy_broken, [base_classes, android])

            runner = work / "IsolatedBridgeMaskingTest.java"
            runner.write_text(self.ISOLATED_RUNNER, encoding="utf-8")
            runner_classes = work / "runner"
            compile_java([runner], runner_classes, [base_classes, android])

            result = subprocess.run(
                [jdk("java"), "-ea", "-cp", os.pathsep.join(map(str, [runner_classes, base_classes, android])),
                 "IsolatedBridgeMaskingTest",
                 str(base_classes), str(clinit_broken), str(missing_method), str(lazy_broken),
                 host_library("d-lanes", "DLanes")],
                cwd=work, capture_output=True, text=True, timeout=30)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("isolated_bridge_masking_loader=ok", result.stdout)

    ISOLATED_RUNNER = """
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class IsolatedBridgeMaskingTest {
    static final class IsolatedBridgeMaskingLoader extends ClassLoader {
        private final Path[] roots;
        private final Set<String> masked;
        private final Map<String, Integer> loadCounts = new HashMap<String, Integer>();

        IsolatedBridgeMaskingLoader(ClassLoader parent, Set<String> masked, Path... roots) {
            super(parent);
            this.masked = masked;
            this.roots = roots;
        }

        int loadCount(String name) {
            Integer v = loadCounts.get(name);
            return v == null ? 0 : v.intValue();
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("kr.danpung.")) {
                return super.loadClass(name, resolve);
            }
            Class<?> already = findLoadedClass(name);
            if (already != null) {
                if (resolve) resolveClass(already);
                return already;
            }
            loadCounts.put(name, Integer.valueOf(loadCount(name) + 1));
            if (masked.contains(name)) {
                throw new ClassNotFoundException("masked by IsolatedBridgeMaskingLoader: " + name);
            }
            String rel = name.replace('.', '/') + ".class";
            for (int i = 0; i < roots.length; i++) {
                Path p = roots[i].resolve(rel);
                if (Files.isRegularFile(p)) {
                    try {
                        byte[] bytes = Files.readAllBytes(p);
                        Class<?> c = defineClass(name, bytes, 0, bytes.length);
                        if (resolve) resolveClass(c);
                        return c;
                    } catch (Exception io) {
                        throw new ClassNotFoundException(name, io);
                    }
                }
            }
            throw new ClassNotFoundException(name);
        }
    }

    private static void exerciseAll(ClassLoader cl, String nativePath) throws Exception {
        // Exercise broken optional bridges with the real DLanes policy. The JVM
        // requires a distinct canonical path for each isolated class loader.
        Path libraryFile = Files.createTempDirectory(Paths.get("."), "loader-").resolve("libDLanes.so");
        Files.copy(Paths.get(nativePath), libraryFile);
        Class<?> lanePlatform = cl.loadClass("kr.danpung.dnative.HostLaneLibrary");
        Object library = lanePlatform.getConstructor(String.class).newInstance(libraryFile.toString());
        lanePlatform.getMethod("enable", boolean.class).invoke(library, true);
        Class<?> link = cl.loadClass("kr.danpung.DanpungAaLink");
        Class<?> turn = cl.loadClass("kr.danpung.DanpungTurn");
        Class<?> guide = cl.loadClass("kr.danpung.DanpungGuide");
        Class<?> resend = cl.loadClass("kr.danpung.DanpungResend");
        Class<?> existing = cl.loadClass("kr.danpung.usbexisting.DanpungExistingAp");
        Object owner = new Object();

        Method portM = link.getDeclaredMethod("port");
        Method beatM = link.getDeclaredMethod("beat", Long.TYPE);
        Method mainKeptM = link.getDeclaredMethod("mainKept");
        Method dropMainM = link.getDeclaredMethod("dropMain");
        Method liveMainM = link.getDeclaredMethod("liveMainCluster");
        Method pendingMainM = link.getDeclaredMethod("pendingMainCluster");
        Method liveLaneM = link.getDeclaredMethod("liveLaneCluster");
        Method endAllM = link.getDeclaredMethod("endAll");
        Method turnPassedM = link.getDeclaredMethod("turnPassed", Object.class, Integer.TYPE, Integer.TYPE);
        Method turnTypeM = link.getDeclaredMethod("turnType", Object.class, Integer.TYPE, Integer.TYPE);
        Method curMainM = link.getDeclaredMethod("currentMain", Object.class, Integer.TYPE, Integer.TYPE);
        Method curDistM = link.getDeclaredMethod("currentDistance", Object.class);
        Method distPassedM = link.getDeclaredMethod("distancePassed", Object.class, Integer.TYPE);
        for (Method m : new Method[]{portM, beatM, mainKeptM, dropMainM, liveMainM, pendingMainM, liveLaneM,
                endAllM, turnPassedM, turnTypeM, curMainM, curDistM, distPassedM}) {
            m.setAccessible(true);
        }

        Field emittedMeters = turn.getDeclaredField("emittedMeters");
        emittedMeters.setAccessible(true);
        Field aaPub = guide.getDeclaredField("AA");
        aaPub.setAccessible(true);
        Method f2Aa = resend.getDeclaredMethod("f2Aa", byte[].class);
        f2Aa.setAccessible(true);
        Method recorded = cl.loadClass("kr.danpung.test.RuntimeFixture").getMethod("recorded", Integer.TYPE, Integer.TYPE);
        recorded.setAccessible(true);

        Method ppDevices = existing.getDeclaredMethod("ppDevices", String.class, Object.class);
        ppDevices.setAccessible(true);
        Method ppResumeName = existing.getDeclaredMethod("ppResumeName", Object.class);
        ppResumeName.setAccessible(true);
        Field ppSwitchResolved = existing.getDeclaredField("ppSwitchResolved");
        ppSwitchResolved.setAccessible(true);
        Field ppSwitchClass = existing.getDeclaredField("ppSwitchClass");
        ppSwitchClass.setAccessible(true);

        // Repeat twice to prove permanent 1-shot latch (zero retries, zero propagated exceptions).
        for (int pass = 0; pass < 2; pass++) {
            f2Aa.invoke(null, (Object) new byte[]{(byte) 0xf2, 1, 2});
            assert ((Integer) recorded.invoke(null, 0, 1)).intValue() == 3 : "missing AA F2 before cleanup";

            endAllM.invoke(null);
            assert portM.invoke(null) == null : "port must be latched null";
            assert ((Integer) recorded.invoke(null, 0, 1)).intValue() == 0 : "neutral endAll cleanup must run";
            beatM.invoke(null, 100L);
            assert !((Boolean) mainKeptM.invoke(null)).booleanValue();
            dropMainM.invoke(null);
            assert liveMainM.invoke(null) == null;
            assert pendingMainM.invoke(null) == null;
            assert liveLaneM.invoke(null) == null;
            turnPassedM.invoke(null, owner, 1, 3);
            assert ((Integer) turnTypeM.invoke(null, owner, 3, 1)).intValue() == 0;
            assert !((Boolean) curMainM.invoke(null, owner, 3, 1)).booleanValue();
            assert !((Boolean) curDistM.invoke(null, owner)).booleanValue();
            emittedMeters.setInt(null, 42);
            distPassedM.invoke(null, owner, 512);
            assert emittedMeters.getInt(null) == 512;

            assert ppDevices.invoke(null, "attachDevices", owner) == null;
            assert ppSwitchResolved.getBoolean(null) && ppSwitchClass.get(null) == null
                    : "DanpungExistingAp must permanently latch ppSwitchClass=null after first failure";
            assert ppDevices.invoke(null, "detachDevices", owner) == null;
            assert "dg".equals(ppResumeName.invoke(null, owner));
        }
    }

    public static void main(String[] args) throws Exception {
        Path base = Paths.get(args[0]);
        Path clinitBroken = Paths.get(args[1]);
        Path missingMethod = Paths.get(args[2]);
        Path lazyBroken = Paths.get(args[3]);
        ClassLoader parent = IsolatedBridgeMaskingTest.class.getClassLoader();

        // 1. Masked (absent) bridges: neutral values + loadCount == 1
        IsolatedBridgeMaskingLoader absentLoader = new IsolatedBridgeMaskingLoader(
                parent,
                new HashSet<String>(Arrays.asList(
                        "kr.danpung.DanpungNavBridge",
                        "kr.danpung.usbexisting.DanpungPendingSwitch")),
                base);
        exerciseAll(absentLoader, args[4]);
        assert absentLoader.loadCount("kr.danpung.DanpungNavBridge") == 1
                : "expected loadCount==1, got " + absentLoader.loadCount("kr.danpung.DanpungNavBridge");
        assert absentLoader.loadCount("kr.danpung.usbexisting.DanpungPendingSwitch") == 1
                : "expected loadCount==1, got " + absentLoader.loadCount("kr.danpung.usbexisting.DanpungPendingSwitch");

        // 2a. Broken <clinit> LinkageError bridges: latched on first call, 0 retries, 0 exceptions
        IsolatedBridgeMaskingLoader clinitLoader = new IsolatedBridgeMaskingLoader(
                parent, new HashSet<String>(), clinitBroken, base);
        exerciseAll(clinitLoader, args[4]);
        assert clinitLoader.loadCount("kr.danpung.DanpungNavBridge") == 1;
        assert clinitLoader.loadCount("kr.danpung.usbexisting.DanpungPendingSwitch") == 1;

        // 2b. Missing-method stub bridges (NoSuchMethodException): latched on first call, 0 exceptions
        IsolatedBridgeMaskingLoader missingMethodLoader = new IsolatedBridgeMaskingLoader(
                parent, new HashSet<String>(), missingMethod, base);
        exerciseAll(missingMethodLoader, args[4]);
        assert missingMethodLoader.loadCount("kr.danpung.DanpungNavBridge") == 1;
        assert missingMethodLoader.loadCount("kr.danpung.usbexisting.DanpungPendingSwitch") == 1;

        // 2c. Lazy downstream LinkageError after real DanpungNavBridge.link() & DanpungPendingSwitch load succeeded
        android.os.SystemProperties.set("persist.danpung.log", "1");
        android.util.Log.LINES.clear();
        IsolatedBridgeMaskingLoader lazyLoader = new IsolatedBridgeMaskingLoader(
                parent,
                new HashSet<String>(Arrays.asList(
                        "kr.danpung.DanpungNav",
                        "kr.danpung.usbexisting.SwitchCore")),
                lazyBroken, base);
        exerciseAll(lazyLoader, args[4]);
        assert lazyLoader.loadCount("kr.danpung.DanpungNavBridge") == 1;
        assert lazyLoader.loadCount("kr.danpung.DanpungNav") == 1
                : "DanpungNav must be attempted once then latched broken, got "
                + lazyLoader.loadCount("kr.danpung.DanpungNav");
        assert lazyLoader.loadCount("kr.danpung.usbexisting.DanpungPendingSwitch") == 1;
        assert lazyLoader.loadCount("kr.danpung.usbexisting.SwitchCore") == 1
                : "SwitchCore must be attempted once then latched broken, got "
                + lazyLoader.loadCount("kr.danpung.usbexisting.SwitchCore");
        int swCalls = lazyLoader.loadClass("kr.danpung.usbexisting.DanpungPendingSwitch")
                .getField("calls").getInt(null);
        assert swCalls == 1 : "DanpungPendingSwitch must execute once before latchPpSwitchBroken(), got " + swCalls;
        int brokenNotes = 0;
        for (String line : android.util.Log.LINES) {
            if ("I/DanpungLane: aalink v=1 reason=broken".equals(line)) brokenNotes++;
        }
        assert brokenNotes == 1 : "expected exactly 1 lazy broken diagnostic, got " + brokenNotes;

        System.out.println("isolated_bridge_masking_loader=ok");
    }
}
"""


class MissingClassRuntimeTest(unittest.TestCase):
    """배포 소스의 공유 진입점을 가지친 JVM 클래스패스에서 실행한다."""

    def test_missing_and_broken_bridges(self):
        from tools.build import compile_java, host_library, jdk

        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            android = _android_classpath(work)
            classes = work / "classes"
            probe = work / "ClosureProbe.java"
            probe.write_text(self.PROBE, encoding="utf-8")
            activity = work / "ActivityThread.java"
            activity.write_text(
                'package android.app; public class ActivityThread { public static String currentPackageName() '
                '{ return System.getProperty("probe.package"); } }', encoding="utf-8")
            lanes = ROOT / "src/kr-lanes"
            wifi = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            stubs = ROOT / "tests/lanes/stubs/android"
            # 호스트에서 차량 전용 공조·자동 연결 구성 없이 실제 공유 런타임을 컴파일한다.
            omitted = {"DanpungAaClimateClient", "DanpungAutoProjection", "DanpungCarControl", "DanpungCcProto"}
            inputs = [p for p in lanes.glob("*.java") if p.stem not in omitted]
            inputs.append(lanes / "stubs/com/ev6/cpwl/DanpungProjectionOwner.java")
            inputs.append(ROOT / "src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java")
            inputs.extend([ROOT / "tests/lanes/HostLaneLibrary.java", ROOT / "tests/lanes/RuntimeFixture.java"])
            inputs += [wifi / (name + ".java") for name in
                       ("WirelessPolicy", "ApLease", "ExistingApClient", "DanpungExistingAp", "IapNativeHealth")]
            inputs += [stubs / name for name in
                       ("os/Process.java", "os/SystemClock.java", "os/SystemProperties.java", "util/Log.java")]
            compile_java([*inputs, activity, probe], classes, [android])
            (classes / "com/ev6/cpwl/DanpungProjectionOwner.class").unlink()
            # DanpungGuide 등이 참조하는 컴파일 시간 상수는 인라인된다. 중첩 클래스까지 모두 제외한다.
            for name in ("DanpungNav", "DanpungNavBridge"):
                folder = classes / "kr/danpung"
                (folder / (name + ".class")).unlink()
                for nested in folder.glob(name + "$*.class"):
                    nested.unlink()

            faulty = work / "faulty"
            bridge = work / "DanpungNavBridge.java"
            bridge.write_text("""
package kr.danpung;
final class DanpungNavBridge {
    static {
        if ("init".equals(System.getProperty("probe.fault"))) throw new LinkageError();
    }
    static DanpungAaLink.Port link() {
        if ("invoke".equals(System.getProperty("probe.fault"))) throw new IllegalStateException();
        return null;
    }
}
""", encoding="utf-8")
            compile_java([bridge], faulty, [classes])
            for fault, package, diagnostic in (
                    ("absent", "com.mnsoft.navi", ""), ("absent", "com.daudio.app.dipo", ""),
                    ("absent", "com.google.android.projection.sink", "absent"),
                    ("init", "com.daudio.app.dipo", "broken"), ("invoke", "com.mnsoft.navi", "broken"),
                    ("null", "com.google.android.projection.sink", "null")):
                with self.subTest(fault=fault, package=package):
                    paths = [classes, android] if fault == "absent" else [faulty, classes, android]
                    result = subprocess.run(
                        [jdk("java"), "-ea", "-Dprobe.fault=" + fault, "-Dprobe.package=" + package,
                         "-cp", os.pathsep.join(map(str, paths)), "kr.danpung.ClosureProbe", diagnostic,
                         host_library("d-lanes", "DLanes")],
                        cwd=work, capture_output=True, text=True, timeout=30)
                    self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    PROBE = """
package kr.danpung;
import android.os.SystemProperties;
import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import kr.danpung.usbexisting.DanpungExistingAp;

public class ClosureProbe {
    private static void absent(String name) throws Exception {
        try { Class.forName(name); } catch (ClassNotFoundException expected) { return; }
        throw new AssertionError(name + " is present");
    }

    public static void main(String[] args) throws Exception {
        absent("kr.danpung.DanpungNav");
        absent("kr.danpung.usbexisting.DanpungPendingSwitch");
        if ("absent".equals(System.getProperty("probe.fault"))) absent(DanpungAaLink.BRIDGE);
        new kr.danpung.dnative.HostLaneLibrary(args[1]).enable(true);
        SystemProperties.set(DanpungLog.KEY, "1");
        DanpungLane.root = "." + java.io.File.separator;
        Object owner = new Object();
        assert DanpungTurn.onGpmTurn(owner, "", 1, 3, 0, 0) : "OEM turn was dropped";
        assert !DanpungTurn.broken : "bridge resolution disabled the OEM turn hook";
        DanpungAaLink.beat(100);
        Field resolved = DanpungAaLink.class.getDeclaredField("resolved");
        resolved.setAccessible(true);
        assert resolved.getBoolean(null) && DanpungAaLink.port() == null : "resolution did not latch";
        assert !DanpungAaLink.mainKept();
        DanpungAaLink.dropMain();
        assert DanpungAaLink.liveMainCluster() == null;
        assert DanpungAaLink.pendingMainCluster() == null;
        assert DanpungAaLink.liveLaneCluster() == null;
        assert DanpungAaLink.turnType(owner, 3, 1) == 0;
        assert !DanpungAaLink.currentMain(owner, 3, 1);
        assert !DanpungAaLink.currentDistance(owner);
        DanpungTurn.emittedMeters = 71;
        DanpungAaLink.turnPassed(owner, 1, 3);
        assert DanpungTurn.emittedMeters == 71;
        DanpungAaLink.distancePassed(owner, 314);
        assert DanpungTurn.emittedMeters == 314;

        byte[] f2 = {(byte)0xf2, 1, 2};
        byte[] lane = {(byte)0xf1, 1};
        DanpungResend.f2Aa(f2);
        DanpungGuide.CP.cluster = owner;
        DanpungResend.f2Cp(f2);
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.CP, DanpungResend.K_F2) == 0 : "CP before OEM delivery";
        DanpungResend.returnedCp(owner, f2);
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.CP, DanpungResend.K_F2) == f2.length : "CP after OEM delivery";
        DanpungResend.lane(DanpungGuide.AA, owner, lane);
        DanpungResend.lane(DanpungGuide.CP, owner, lane);
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.AA, DanpungResend.K_F2) == f2.length;
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.AA, DanpungResend.K_LANE) == lane.length;
        DanpungAaLink.endAll();
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.AA, DanpungResend.K_F2) == 0;
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.AA, DanpungResend.K_LANE) == 0;
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.CP, DanpungResend.K_F2) == f2.length;
        assert kr.danpung.test.RuntimeFixture.recorded(DanpungResend.CP, DanpungResend.K_LANE) == lane.length;

        Method devices = DanpungExistingAp.class.getDeclaredMethod("ppDevices", String.class, Object.class);
        devices.setAccessible(true);
        assert devices.invoke(null, "attachDevices", owner) == null;
        assert devices.invoke(null, "detachDevices", owner) == null;
        Method resume = DanpungExistingAp.class.getDeclaredMethod("ppResumeName", Object.class);
        resume.setAccessible(true);
        assert "dg".equals(resume.invoke(null, owner));
        int notes = 0;
        for (String line : Log.LINES) {
            if (line.contains("aalink v=1")) {
                assert line.equals("I/DanpungLane: aalink v=1 reason=" + args[0]) : line;
                notes++;
            }
        }
        assert notes == (args[0].isEmpty() ? 0 : 1) : "expected reason=" + args[0] + ", notes=" + notes;
    }
}
"""


class Iap2DiagnosticFlagTest(unittest.TestCase):
    def setUp(self):
        import dex_stages
        self.ds = dex_stages
        self.mm = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/managed-methods.json").read_text(encoding="utf-8"))
        self.usb = [h for h in json.loads((ROOT / "src/kr-usbwifi-existing/hooks.json").read_text(encoding="utf-8"))["hooks"]
                    if h["app"] == "Iap2ServerApp"]

    def test_release_default_keeps_all_eight_iap2_hooks(self):
        self.assertFalse(self.ds.omit_iap2_cpdiag_requested(None, {}))
        kept = self.ds.select_managed_hooks("Iap2ServerApp", self.mm["Iap2ServerApp"])
        self.assertEqual(len(kept) + len(self.usb), 8)
        self.assertTrue(set(self.ds.IAP2_CPDIAG_HOOKS) <= {e["id"] for e in kept})
        self.assertEqual(sum(len(v) for v in self.mm.values() if isinstance(v, list)), 112)

    def test_dev_flag_omits_exactly_three_diagnostic_anchors(self):
        self.assertTrue(self.ds.omit_iap2_cpdiag_requested(None, {self.ds.DEV_OMIT_IAP2_CPDIAG_ENV: "1"}))
        kept = self.ds.select_managed_hooks("Iap2ServerApp", self.mm["Iap2ServerApp"], omit_iap2_cpdiag=True)
        self.assertEqual(len(kept) + len(self.usb), 5)
        self.assertEqual({e["id"] for e in self.mm["Iap2ServerApp"]} - {e["id"] for e in kept},
                         set(self.ds.IAP2_CPDIAG_HOOKS))
        for app in ("HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL"):
            self.assertEqual(self.ds.select_managed_hooks(app, self.mm[app], omit_iap2_cpdiag=True), self.mm[app])
        with self.assertRaises(RuntimeError):
            self.ds.omit_iap2_cpdiag_requested(None, {self.ds.DEV_OMIT_IAP2_CPDIAG_ENV: "yes"})


@unittest.skipUnless(os.environ.get("DANPUNG_CHAIN_OUT"), "DANPUNG_CHAIN_OUT(rebuild --out) not set")
class ChainOutputTest(unittest.TestCase):
    """리빌드 산출물: 최종 DEX마다 영수증의 폐포 계획이 바이트 수준 건전성을 다시 만족한다."""

    def test_phone_projection_all_timeout_paths_use_the_same_ticket(self):
        import rebuild
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        images = [rebuild._final_dex_map(out)["PhoneProjection"]]
        if (out / "neev040-port").is_dir():
            images.append(out / "neev040-port/dex/PhoneProjection.dex")
        images.extend(sorted((out / "porter-fp").glob("verify-*/PhoneProjection.rebuilt.dex")))
        for image in images:
            with self.subTest(image=image.relative_to(out)):
                self.check_timeout_calls(dv.DexImage(image.read_bytes(), verify_header=True))

    def check_timeout_calls(self, image):
        # The receiver calls the static synthetic body directly. Testing only
        # the private method misses the actual timeout broadcast.
        service = "Lcom/daudio/app/phoneprojection/wireless/service/"
        owner = service + "WirelessPhoneProjectionService;"
        helper = "Lkr/danpung/usbexisting/DanpungPendingSwitch;"
        final = (helper, "allowFinalTimeoutCancel", "(Ljava/lang/Object;Ljava/lang/String;I)Z")
        connected = (helper, "allowConnectedTimeoutCancel", "(Ljava/lang/Object;Ljava/lang/Object;I)Z")
        cancel = set()
        for sig in ("(Ljava/lang/String;IIZI)V", "(" + owner + "Ljava/lang/String;IIZI)V"):
            method, = [m for (_, proto), m in image.classes[owner].methods.items() if proto == sig]
            calls = dv._iter_method_ops(image, method.code_off)[1]
            i, = [j for j, op in enumerate(calls) if op[2] == final]
            pc, kind, target = calls[i + 1]
            cancel.add(target)
            self.assertEqual((target[0], target[2], kind), (owner, "(I)V", "virtual"))
            # move-result v0, if-nez, goto return, const/4 v0, 4
            guard = calls[i][0]
            seq = struct.unpack_from("<5H", image.data, method.code_off + 16 + 2 * (guard + 3))
            self.assertEqual((seq[:3], seq[3] & 255, seq[4], pc - guard),
                             ((0x0a, 0x39, 3), 0x28, 0x4012, 8))
            dest = guard + 6 + int.from_bytes(bytes([seq[3] >> 8]), "little", signed=True)
            self.assertGreaterEqual(dest, 0)
            self.assertEqual(image.data[method.code_off + 16 + 2 * dest], 0x0e)
        self.assertEqual(len(cancel), 1)

        callback = image.classes[service + "a;"].methods[
            "requestWLDeviceConnectStatusUpdate", "(Landroid/phoneprojection/WLDeviceInfo;I)V"]
        calls = dv._iter_method_ops(image, callback.code_off)[1]
        self.assertEqual(calls[0][2], (helper, "timeoutRevision", "()I"))
        self.assertEqual(calls[1][2][:2], (helper, "status"))
        base = callback.code_off + 16
        self.assertEqual(struct.unpack_from("<H", image.data, base + 6)[0], 0x040a)  # move-result v4
        i, = [j for j, op in enumerate(calls) if op[2] == connected]
        guard = calls[i][0]
        pc, kind, target = calls[i + 1]
        self.assertIn(target, cancel)
        self.assertEqual((kind, pc - guard), ("virtual", 7))
        # 35c {v0, p1=v11, v4}, result v1, if-eqz skips just const/4 4
        # and removeMessages(4), not the rest of the connected callback.
        self.assertEqual(struct.unpack_from("<5H", image.data, base + 2 * (guard + 2)),
                         (0x04b0, 0x010a, 0x0138, 6, 0x4112))

    def test_drop_host_reset_helpers_and_share_one_dipo_field_reader(self):
        import rebuild
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        reader = "Lkr/danpung/DanpungCpStandard;"
        turn = "Lkr/danpung/DanpungCpTurn;"
        shared = {(reader, "field", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;"),
                  (reader, "integer", "(Ljava/lang/Object;Ljava/lang/String;)I")}
        for app, base in rebuild._final_dex_map(out).items():
            images = [base]
            if (out / "neev040-port").is_dir():
                images.append(out / "neev040-port/dex" / (app + ".dex"))
            for path in images:
                with self.subTest(image=path.relative_to(out)):
                    dex = dv.DexImage(path.read_bytes(), verify_header=True)
                    self.assertNotIn("Lkr/danpung/test/RuntimeFixture;", dex.types)
                    self.assertEqual([(owner, name) for owner, name, _ in dex.method_ids
                                      if owner.startswith("Lkr/danpung/") and name.endswith("ForTest")], [])
                    if app == "HKMC_DiPO":
                        cp = dex.classes[turn]
                        self.assertNotIn(("clockForTest", "Ljava/lang/Long;"), cp.fields)
                        self.assertFalse({"field", "integer"} & {name for name, _ in cp.methods})
                        actual = {target for method in cp.methods.values() if method.code_off
                                  for _, _, target in dv._iter_method_ops(dex, method.code_off)[1]}
                        self.assertTrue(shared <= actual, shared - actual)

    def test_native_file_helpers_reach_only_bridge_processes(self):
        import rebuild
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        helper = "Lkr/danpung/dnative/NativeFiles;"
        consumers = {"HKMC_GPM": {"DAaBridge", "DLanesBridge"},
                     "HKMC_DiPO": {"DCarPlayBridge", "DLanesBridge"},
                     "Iap2ServerApp": {"DIap2Bridge"}, "HKMC_Navi_ExSL": {"DLanesBridge"}}
        for app, v039 in rebuild._final_dex_map(out).items():
            images = [v039]
            if (out / "neev040-port").is_dir():
                images.append(out / "neev040-port/dex" / (app + ".dex"))
            for path in images:
                with self.subTest(image=path.relative_to(out)):
                    dex = dv.DexImage(path.read_bytes(), verify_header=True)
                    worker = "Lkr/danpung/dnative/NativeFiles$Health;"
                    store = "Lkr/danpung/dnative/NativeFiles$Store;"
                    if app not in consumers:
                        self.assertNotIn(helper, dex.types)
                        self.assertNotIn(worker, dex.types)
                        self.assertNotIn(store, dex.types)
                        continue
                    self.assertIn(helper, dex.classes)
                    self.assertIn(worker, dex.classes)
                    self.assertIn(store, dex.classes)
                    self.assertEqual(len(dex.classes[store].fields),0)
                    self.assertIn(("write","(Ljava/io/File;[BZ)V"), dex.classes[store].methods)
                    self.assertFalse(any(field.is_static for field in dex.classes[worker].fields.values()))
                    for bridge in consumers[app]:
                        root = "Lkr/danpung/dnative/" + bridge
                        self.assertNotIn(root + "$1;", dex.types)
                        watcher = dex.classes[root + ";"].fields["HEALTH", worker]
                        self.assertEqual(watcher.access_flags, dv.ACC_PRIVATE | dv.ACC_STATIC | dv.ACC_FINAL)
                    fields = dex.classes[helper].fields
                    # Only immutable timing and ABI result codes are shared.
                    # Guard files, directories and loading epochs are per bridge.
                    timings = {("HEALTHY_MS", "J"), ("LOAD_WINDOW_MS", "J")}
                    outcomes = {(name, "I") for name in ("FUSED", "BAD_ABI", "BAD_BIND", "READY")}
                    constants = timings | outcomes
                    self.assertEqual({k for k, f in fields.items() if f.is_static}, constants)
                    for key in constants:
                        visibility = dv.ACC_PRIVATE if key in timings else 0
                        self.assertEqual(fields[key].access_flags, visibility | dv.ACC_STATIC | dv.ACC_FINAL)
                    self.assertEqual(set(fields) - constants, {
                        ("prefix", "Ljava/lang/String;"), ("control", "Ljava/io/File;"),
                        ("proc", "Ljava/io/File;"), ("files", "Ljava/io/File;"),
                        ("outstanding", "Ljava/lang/String;"), ("started", "J"),
                        ("directory", "Ljava/io/File;")})
                    self.assertTrue(fields["outstanding", "Ljava/lang/String;"].access_flags & 0x0040)  # volatile
                    self.assertTrue(fields["prefix", "Ljava/lang/String;"].access_flags & dv.ACC_FINAL)
                    self.assertEqual({desc for desc, cls in dex.classes.items() if cls.super_desc == helper},
                                     {"Lkr/danpung/dnative/" + bridge + "$Platform;" for bridge in consumers[app]})
                    self.assertIn(("token", "(Ljava/io/File;I)Ljava/lang/String;"), dex.classes[helper].methods)

    def test_turn_entry_and_lane_output_belong_to_their_app(self):
        import rebuild
        root = Path(os.environ["DANPUNG_CHAIN_OUT"])
        apps = ("HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL")
        prefix = "Lkr/danpung/Danpung"
        turn = (prefix + "Turn;", "onGpmTurn", "(Ljava/lang/Object;Ljava/lang/String;IIII)Z")
        lanes = (prefix + "Lane;", "packCarPlayLanes", "([B[I[I[I[I)V")
        gate = (lanes[0], "cpGate", "(Ljava/lang/Object;[B)[B")
        primary = rebuild._final_dex_map(root)
        for app in apps:
            paths = [primary[app]]
            if (root / "neev040-port").is_dir():
                paths.append(root / "neev040-port/dex" / (app + ".dex"))
            for path in paths:
                with self.subTest(path=str(path)):
                    img = dv.DexImage(path.read_bytes(), verify_header=True)
                    aa, cp = app == apps[0], app == apps[1]
                    bridge = "Lkr/danpung/dnative/DLanesBridge;"
                    self.assertEqual((bridge, "aaFrame", "([IIIII)[B") in img.method_ids, aa)
                    self.assertNotIn((bridge, "aaFrame", "([BIZZ)[B"), img.method_ids)
                    self.assertEqual(turn in img.method_ids, aa)
                    self.assertEqual(lanes in img.method_ids, cp)
                    self.assertEqual(prefix + "Turn$Callback;" in img.types, aa)
                    for target, method, keep in (
                            ("Guide", "recordLaneOutput", aa or cp),
                            ("Guide", "endPhoneOutput", aa or cp),
                            ("Standard", "rememberSentBar", aa or cp),
                            ("Tunnel", "projectionState", aa or cp),
                            ("LaneEstimate", "matchStockLayout", not (aa or cp)),
                            ("TrapBar", "applyBarReceipt", not (aa or cp))):
                        self.assertEqual(any(d == prefix + target + ";" and n == method
                                             for d, n, _ in img.method_ids), keep, (target, method))
                    if aa:
                        owner = "Lcom/google/android/projection/sink/navigation/GpmNaviTBTManager;"
                        caller = img.classes[owner].methods["onNextTurn", "(Ljava/lang/String;IIII)V"]
                        targets = [key for _, _, key in dv._iter_method_ops(img, caller.code_off)[1]]
                        self.assertEqual(targets[:2], [(prefix + "NavBridge;", "in", turn[2]), turn])
                        self.assertEqual(targets.count(turn), 1)
                    elif cp:
                        owner = "Lcom/daudio/app/dipo/e/u;"
                        caller = img.classes[owner].methods["applyLanes", "(Ljava/lang/Object;)V"]
                        targets = [key for _, _, key in dv._iter_method_ops(img, caller.code_off)[1]]
                        self.assertEqual([key for key in targets if key in (lanes, gate)], [lanes, gate])

    def test_shared_map_theme_cache_and_navigation_boot_registration(self):
        import rebuild
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        cache = "Lkr/danpung/DanpungMapTheme;"
        bar = "Lkr/danpung/DanpungTrapBar;"
        attach = (cache, "attachNaviTheme", "(Landroid/content/Context;Landroid/os/Handler;)V")
        publisher = cache[:-1] + "$Publisher;"
        start = (bar, "attachNaviBar", "(Landroid/content/Context;)V")
        for app, v039 in rebuild._final_dex_map(out).items():
            images = [v039]
            if (out / "neev040-port").is_dir():
                images.append(out / "neev040-port/dex" / (app + ".dex"))
            for path in images:
                with self.subTest(image=path.relative_to(out)):
                    image = dv.DexImage(path.read_bytes(), verify_header=True)
                    if app not in ("HKMC_Navi_ExSL", "HKMC_GPM", "HKMC_DiPO"):
                        self.assertNotIn(cache, image.types)
                        continue
                    self.assertIn(cache, image.classes)
                    self.assertIn("sys.danpung.maptheme", image.strings)
                    session = "Lkr/danpung/DanpungProjectionNight$Session;"
                    if app != "HKMC_Navi_ExSL":
                        self.assertEqual(image.classes[session].super_desc, "Landroid/content/BroadcastReceiver;")
                        self.assertIn(("onReceive", "(Landroid/content/Context;Landroid/content/Intent;)V"),
                                      image.classes[session].methods)
                        self.assertIn("sys.danpung.mtaa" if app == "HKMC_GPM" else "sys.danpung.mtcp", image.strings)
                        self.assertNotIn(publisher, image.types)
                        self.assertNotIn(start, image.method_ids)
                        self.assertNotIn(attach, image.method_ids)
                        continue
                    self.assertNotIn(session, image.types)
                    boot = image.classes["Lcom/mnsoft/navi/NAVIGATION;"].methods["onCreate", "()V"]
                    boot_calls = dv._iter_method_ops(image, boot.code_off)[1]
                    self.assertEqual([v for _, _, v in boot_calls if v == start], [start])
                    entry = image.classes[bar].methods[start[1:]]
                    calls = dv._iter_method_ops(image, entry.code_off)[1]
                    self.assertEqual([target for _, _, target in calls if target == attach], [attach])
                    self.assertIn(("onReceive", "(Landroid/content/Context;Landroid/content/Intent;)V"),
                                  image.classes[publisher].methods)
                    self.assertEqual(image.classes[publisher].super_desc, "Landroid/content/BroadcastReceiver;")

    def test_ap_fixture_is_absent_from_managed_dex(self):
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        pkg = "Lkr/danpung/usbexisting/"
        owner = pkg + "DanpungExistingAp"
        client = pkg + "ExistingApClient"
        switch = pkg + "DanpungPendingSwitch"
        # Exact former test signatures only. Leave the production listener and
        # the firmware-specific AP reflection paths under their own contracts.
        removed = {
            (owner + ";", "useStockHooksForTest", "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/Class;)V"),
            (owner + ";", "resetForTest", "()V"),
            (owner + "$PendingWake;", "reset", "()V"),
            (owner + "$GpmWake;", "reset", "()V"),
            (client + ";", "installForTest", f"({client}$Runtime;I{client}$Listener;)V"),
            (switch + ";", "useProbe", f"({switch}$Probe;)V"),
            (switch + ";", "useRuntime", f"({switch}$Runtime;)V"),
            (switch + ";", "resetDevices", "()V"),
        }
        removed_fields = {(owner + ";", name, "Ljava/util/List;")
                          for name in ("testLogSink", "testApLogSink")}
        for app in ("PhoneProjection", "HKMC_GPM", "HKMC_DiPO", "Iap2ServerApp"):
            paths = [out / "usbwifi-existing" / app / (app + ".dex")]
            if (out / "neev040-port").is_dir():
                paths.append(out / "neev040-port/dex" / (app + ".dex"))
            for path in paths:
                with self.subTest(image=path.relative_to(out)):
                    image = dv.DexImage(path.read_bytes(), verify_header=True)
                    self.assertFalse(removed.intersection(image.method_ids))
                    self.assertFalse(removed_fields.intersection(image.field_ids))
                    self.assertNotIn(pkg + "ApFixture;", image.types)
                    self.assertNotIn(pkg + "SwitchFixture;", image.types)
                    self.assertIn(("start", "(I)V"), image.classes[client + ";"].methods)
                    self.assertIn(("stop", "()V"), image.classes[client + ";"].methods)
                    if app in ("HKMC_DiPO", "Iap2ServerApp"):
                        methods = image.classes[client + ";"].methods
                        entry = methods["pollOnce", "()V"]
                        calls = dv._iter_method_ops(image, entry.code_off)[1]
                        self.assertEqual([m for _, _, m in calls], [(client + ";", "pollOnce", "(J)V")])
                    self.assertIn(("detached", "()V"), image.classes[owner + "$PendingWake;"].methods)

    def test_hud_host_controls_absent_and_outputs_present(self):
        import rebuild
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        pkg = "Lkr/danpung/"
        std, bar = (pkg + name + ";" for name in ("DanpungStandard", "DanpungTrapBar"))
        retired = {
            std: {"speedForTest", "noThreadForTest", "sourceForTest", "hudClockForTest"},
            bar: {"clockForTest", "noThreadForTest", "broadcastsForTest", "sentForTest",
                  "clusterForTest", "beforeSendForTest", "renewalForTest"},
            pkg + "DanpungLane;": {"gateFailForTest", "testFault"},
            pkg + "DanpungJunction;": {"failForTest", "setForTest", "useSetForTest"},
            pkg + "DanpungStockCluster;": {"clockForTest", "noScheduleForTest", "replayForTest"},
        }
        removed = {(bar, "resetForTest", "()V"), (bar, "senderStep", "(J)[I"),
                   (std, "hudResetForTest", "()V"),
                   (pkg + "DanpungJunction;", "resetForTest", "()V"),
                   (pkg + "DanpungJunctionLog;", "resetForTest", "()V"),
                   (pkg + "DanpungStockCluster;", "resetForTest", "()V"),
                   (pkg + "DanpungStockCluster;", "receiverForTest", "()Landroid/content/BroadcastReceiver;"),
                   (pkg + "DanpungStockCluster;", "watchingForTest", "()Z"),
                   (pkg + "DanpungStockCluster;", "restoreAtForTest", "()J")}
        roots = {"HKMC_GPM": ("hudTurnAa", "([B)V"),
                 "HKMC_DiPO": ("hudTurnCp", "([B)V"),
                 "HKMC_Navi_ExSL": ("hudTrapStock", "(Ljava/lang/Object;)V")}
        for app, entry in roots.items():
            paths = [rebuild._final_dex_map(out)[app]]
            if (out / "neev040-port").is_dir():
                paths.append(out / "neev040-port/dex" / (app + ".dex"))
            for path in paths:
                with self.subTest(image=path.relative_to(out)):
                    image = dv.DexImage(path.read_bytes(), verify_header=True)
                    self.assertFalse([(cls, field) for cls, field, _ in image.field_ids
                                      if cls in retired and field in retired[cls]])
                    self.assertFalse(removed.intersection(image.method_ids))
                    self.assertNotIn(pkg + "HostHudTest;", image.types)
                    self.assertIn(entry, image.classes[std].methods)
                    resend = pkg + "DanpungResend;"
                    arrival = ("arrivalFrame", "(I)[B")
                    codec = image.classes[pkg + "dnative/DLanesCodec;"]
                    self.assertEqual(arrival in codec.methods, app != "HKMC_DiPO")
                    if app == "HKMC_Navi_ExSL":
                        self.assertNotIn(resend, image.types)
                    else:
                        self.assertIn(("run", "()V"), image.classes[resend].methods)
                    receiver = bar[:-1] + "$StockReceiver;"
                    warning = bar[:-1] + "$Warning;"
                    receive = ("onReceive", "(Landroid/content/Context;Landroid/content/Intent;)V")
                    self.assertNotIn(receive, image.classes[bar].methods)
                    if app == "HKMC_Navi_ExSL":
                        self.assertIn(warning, image.classes)
                        self.assertIn(receive, image.classes[receiver].methods)
                        self.assertIn(("run", "()V"), image.classes[receiver].methods)
                        self.assertEqual(image.classes[receiver].super_desc, "Landroid/content/BroadcastReceiver;")
                        self.assertIn("android.permission.WRITE_SECURE_SETTINGS", image.strings)
                    else:
                        self.assertNotIn(receiver, image.types)
                        self.assertNotIn(warning, image.types)
                        self.assertIn(receive, image.classes[bar[:-1] + "$WarnBar;"].methods)
                        self.assertIn(("ours", "(III)V"), image.classes[bar].methods)
                        self.assertIn(("run", "()V"), image.classes[bar].methods)

    def test_no_parallel_aa_turn_writer(self):
        import dex_stages as ds
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        raw = (out / "usbwifi-existing/HKMC_GPM/HKMC_GPM.dex").read_bytes()
        img = dv.DexImage(raw, verify_header=True)
        ds.check_gpm_turn_dispatch(img)
        bridge = img.classes["Lkr/danpung/dnative/DAaBridge;"]
        self.assertIn(("nativeTurnCorrection", "(III)I"), bridge.methods)
        delegate = img.classes[ds._GPM_TBT].methods["danpungUpdateTBTInfoOwned", "()V"]
        calls = dv._iter_method_ops(img, delegate.code_off)[1]
        (pc, kind, target), = [item for item in calls if item[2][1] == "turnCorrection"]
        self.assertEqual((pc, kind, target[2]), (8, "static", "(III)I"))
        # DEX 35c method index at the second code unit. Redirecting this
        # single call to the private native function must fail the route audit.
        bad = bytearray(raw)
        index = img.method_ids.index((target[0], "nativeTurnCorrection", "(III)I"))
        start = delegate.code_off + 16 + (pc + 1) * 2
        bad[start:start+2] = index.to_bytes(2, "little")
        with self.assertRaisesRegex(RuntimeError, "GPM turn correction"):
            ds.check_gpm_turn_dispatch(dv.DexImage(bytes(bad), verify_header=False))

    def check_cp_distance_dispatch(self, img, app):
        route = "Lkr/danpung/DanpungCpRoute;"
        decide, evaluate = "(IIIIIJJ)I", "(IIII[IJJ)J"
        pair = "(Ljava/lang/Object;Ljava/lang/Object;III)Z"
        fields = "(Ljava/lang/Object;II[I)Ljava/lang/String;"
        decimal = "(Ljava/lang/String;)J"

        def calls(cls, name, proto):
            method = img.classes[cls].methods[name, proto]
            return [op for _, _, op in dv._iter_method_ops(img, method.code_off)[1]
                    if op[0] in (dc.WIRELESS, route)]

        for name, proto in (("decide", decide), ("evaluate", evaluate)):
            native = "native" + name.capitalize()
            self.assertIn((dc.WIRELESS, native, proto), calls(dc.WIRELESS, name, proto))
            self.assertIn((native, proto), img.classes[dc.WIRELESS].methods)
        # Retain the full-width transitive JNI path for every packed decimal.
        self.assertEqual(calls(route, "decimal", decimal), [(dc.WIRELESS, "evaluate", evaluate)])
        self.assertEqual(calls(route, "displayPair", pair),
                         [(route, "fields", fields), (route, "decimal", decimal), (dc.WIRELESS, "decide", decide)])
        self.assertEqual(calls(route, "hasConsistentDisplay", "(Ljava/lang/Object;ILjava/lang/Object;I)Z"),
                         [(route, "displayPair", pair)])
        self.assertEqual(calls(route, "hasFreshDisplayDistance", "(Ljava/lang/Object;Ljava/lang/Object;)Z"),
                         [(route, "freshDisplayDecimal", "(Ljava/lang/Object;Ljava/lang/Object;)J")])
        self.assertEqual(calls(route, "freshDisplayDecimal", "(Ljava/lang/Object;Ljava/lang/Object;)J"),
                         [(route, "fields", fields), (route, "decimal", decimal)])
        # Rust compiles all legal item tags when the access table is first
        # requested. Each live field and truncated traversal still calls the
        # consuming JNI operation; no naked integer getter is a substitute.
        self.assertEqual(calls(route, "readers", "()[I"), [(dc.WIRELESS, "evaluate", evaluate)])
        scan = calls(route, "fields", fields)
        access = {(route, "readers", "()[I"), (route, "reader", "([III)I"),
                  (route, "accepts", "(II)Z")}
        self.assertEqual([t for t in scan if t[0] == dc.WIRELESS or t in access],
                         [(route, "readers", "()[I"), (route, "reader", "([III)I"),
                          (route, "accepts", "(II)Z")] + [(dc.WIRELESS, "evaluate", evaluate)] * 2)
        self.assertLess(scan.index((route, "readers", "()[I")),
                        scan.index((route, "item", "(Ljava/lang/Object;I)Ljava/lang/Object;")))
        if app == "HKMC_DiPO":
            self.assertEqual(calls(route, "displayFacts", "(IJI)I"), [(dc.WIRELESS, "evaluate", evaluate)])
            self.assertIn((route, "displayFacts", "(IJI)I"),
                          calls(route, "isConsistentValueAndUnit", "(ILjava/lang/String;I)Z"))
        else:
            self.assertNotIn(("displayFacts", "(IJI)I"), img.classes[route].methods)

    def test_final_dexes_reference_no_pruned_class(self):
        out = Path(os.environ["DANPUNG_CHAIN_OUT"])
        receipt = json.loads((out / "chain-receipt.json").read_text(encoding="utf-8"))["stages"]
        finals = {"HKMC_Navi_ExSL": (receipt["lanes"]["apps"]["HKMC_Navi_ExSL"]["closure"], out / "lanes/ported"),
                  "HKMC_BtSettings": (receipt["delete"]["closure"], out / "delete")}
        for app in ("HKMC_GPM", "HKMC_DiPO", "Iap2ServerApp", "PhoneProjection"):
            finals[app] = (receipt["usbwifi-existing"]["apps"][app]["closure"], out / "usbwifi-existing" / app)
        for app, (closure, folder) in finals.items():
            img = dv.DexImage((folder / f"{app}.dex").read_bytes())
            pruned = set(closure["pruned_classes"])
            self.assertFalse(pruned & set(img.classes), app)
            self.assertFalse(pruned & {t.lstrip("[") for t in img.types}, app)
            self.assertTrue(closure["soundness"]["pass"], app)
            dropped_fields = set(closure["pruned_fields"])
            self.assertEqual(closure["soundness"]["pruned_field_refs"], 0, app)
            self.assertFalse(dropped_fields & {f"{d}->{n}:{t}" for d, n, t in img.field_ids}, app)
            dropped_methods = set(closure["pruned_methods"])
            self.assertEqual(closure["soundness"]["pruned_method_refs"], 0, app)
            self.assertFalse(dropped_methods & {f"{d}->{n}{p}" for d, n, p in img.method_ids}, app)
            if app in dc.STATIC_HELPERS:
                self.assertTrue(dropped_methods, app)
            if app in ("HKMC_GPM", "HKMC_DiPO"):
                hooks = img.classes["Lkr/danpung/usbexisting/MapActions;"].methods
                for name, signature, role in (
                        ("service", "(Ljava/lang/Object;)V", "HKMC_GPM"),
                        ("registerGpmInput", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Class;[I)[I", "HKMC_GPM"),
                        ("attachCarPlayInput", "(Ljava/lang/Object;Ljava/lang/Class;Ljava/lang/Object;)V", "HKMC_DiPO"),
                        ("knob", "(Ljava/lang/Object;)I", "HKMC_DiPO"),
                        ("cpEnded", "(Ljava/lang/Object;)V", "HKMC_DiPO")):
                    self.assertEqual((name, signature) in hooks, app == role, (app, name))
                self.assertIn(("stop", "(Ljava/lang/Object;)V"), hooks)
                self.assertIn(("key", "(Ljava/lang/Object;IIIZ)Z"), hooks)
                prefix = "Lkr/danpung/usbexisting/MapActions$"
                local, foreign = ("Gpm", "Dipo") if app == "HKMC_GPM" else ("Dipo", "Gpm")
                self.assertIn(prefix + "Link;", img.classes)
                self.assertIn(prefix + local + ";", img.classes)
                self.assertFalse([d for d in img.types if d.startswith(prefix + foreign)], app)
            if app in ("HKMC_GPM", "HKMC_DiPO", "PhoneProjection", "Iap2ServerApp"):
                policy = img.classes[dc.WIRELESS].methods
                short = [method for (name, signature), method in policy.items()
                         if name == "decide" and signature in ("(II)I", "(III)I", "(IIII)I", "(IIIII)I")]
                self.assertTrue(short, app)
                for method in short:
                    dispatch = [ref for _, _, ref in dv._iter_method_ops(img, method.code_off)[1]]
                    self.assertEqual(dispatch, [(dc.WIRELESS, "decide", "(IIIIIJJ)I")], app)
                prefix = "Lkr/danpung/usbexisting/DanpungExistingAp"
                ap = img.classes[prefix + ";"]
                names = {name for name, _ in ap.methods}
                local = {"HKMC_GPM": "Gpm", "PhoneProjection": "Pp",
                         "HKMC_DiPO": "Dipo", "Iap2ServerApp": "Iap"}[app]
                wakes = {t for t in img.types if t.startswith(prefix + "$") and t.endswith("Wake;")}
                self.assertEqual(wakes, {prefix + "$PendingWake;", prefix + "$" + local + "Wake;"})
                self.assertNotIn(("attach", "(Ljava/lang/Object;I)V"), ap.methods)
                self.assertIn(("dispatch", "(Ljava/lang/Object;JJ)V"),
                              img.classes[prefix + "$" + local + "Wake;"].methods)
                for suffix in ("AaWork", "PendingAa", "SendFrame"):
                    self.assertEqual(prefix + "$" + suffix + ";" in img.types, app == "HKMC_GPM")
                memory = {"AA_PENDING", "REPLAY_DEADLINE", "SEND_STACK", "EXPLORERS"}
                found = {(owner, field) for owner, cls in img.classes.items() if owner.startswith(prefix)
                         for field, _ in cls.fields if field in memory}
                expected = {(prefix + "$GpmWake;", field) for field in memory} if app == "HKMC_GPM" else set()
                self.assertEqual(found, expected)
                for role, method in (("HKMC_GPM", "aaSendSuccess"), ("HKMC_DiPO", "attachDipo"),
                                     ("PhoneProjection", "attachPp"), ("Iap2ServerApp", "attachIap2")):
                    self.assertEqual(method in names, app == role, (app, method))
                entries = {"PhoneProjection": "ppTurnOn", "Iap2ServerApp": "iap2Send", "HKMC_DiPO": "dipoOwn"}
                local_entry = {entries[app]} if app in entries else set()
                self.assertEqual(set(entries.values()) & names, local_entry, app)
                if app in entries:
                    self.assertIn("snapshotBinding", names)
                for method in ("sendIapSettings", "builtInIap2", "builtInCredentials", "builtInChannel"):
                    self.assertEqual(method in names, app == "Iap2ServerApp", (app, method))
                for method in ("ppDevices", "ppResumeName", "resolvePpSwitch", "latchPpSwitchBroken"):
                    self.assertEqual(method in names, app == "PhoneProjection", (app, method))
                for method in ("builtInConnectivity", "dipoWifiIdle"):
                    self.assertEqual(method in names, app == "HKMC_DiPO", (app, method))
                self.assertEqual("Lkr/danpung/usbexisting/IapNativeHealth;" in img.types,
                                 app == "Iap2ServerApp", app)
                if app == "Iap2ServerApp":
                    from port_neev040_reflection import _strings
                    hook = ap.methods["iap2Send", "(Ljava/lang/Object;)Z"]
                    self.assertEqual([s for s, _, _ in _strings(img, hook)], ["getmLock", "getmHandleIap2"])
                    wake = img.classes[prefix + "$IapWake;"]
                    send, = [m for (n, _), m in wake.methods.items() if n == "send"]
                    dispatch = prefix + "$PendingWake;"
                    calls = dv._iter_method_ops(img, hook.code_off)[1]
                    self.assertIn((dispatch, "send", send.proto_desc), [target for _, _, target in calls])
                    # javac 7 wraps calls from a nested class to a private static helper.
                    methods = dv._iter_method_ops(img, send.code_off)[1]
                    target, = [op for _, _, op in methods if op[0] == prefix + ";"]
                    if target[1].startswith("access$"):
                        accessor = ap.methods[target[1:]]
                        target, = [op for _, _, op in dv._iter_method_ops(img, accessor.code_off)[1]]
                    self.assertEqual(target, (prefix + ";", "sendIapSettings", send.proto_desc))
                    native = ap.methods[target[1:]]
                    output = [op for _, _, op in dv._iter_method_ops(img, native.code_off)[1]]
                    self.assertTrue(any(t[:2] == ("Lkr/danpung/usbexisting/IapNativeHealth;", "begin") for t in output))
                    self.assertFalse(any(t[0] == "Lkr/danpung/usbexisting/IapNativeHealth;" for _, _, t in calls))
            if app in ("HKMC_DiPO", "Iap2ServerApp"):
                # Both APKs check paired fields from one message. Only DiPO
                # also renders standalone values, so iAP2 drops displayFacts.
                images = [img]
                if (out / "neev040-port").is_dir():
                    images.append(dv.DexImage((out / "neev040-port/dex" / (app + ".dex")).read_bytes()))
                for generation, image in enumerate(images, start=39):
                    with self.subTest(application=app, generation=generation):
                        self.check_cp_distance_dispatch(image, app)
            self.assertNotIn("Lkr/danpung/DanpungTbtClient;", img.types)
            carriers = {c for c, cls in img.classes.items() if ("nativePrimaryTbt", "(IIIIIIIII)I") in cls.methods}
            bridge = {"HKMC_GPM": "DAaBridge", "HKMC_DiPO": "DCarPlayBridge"}.get(app)
            self.assertEqual(carriers, {f"Lkr/danpung/dnative/{bridge};"} if bridge else set())
            for c in carriers:
                self.assertIn(("canSubmitPrimaryTbt", "()Z"), img.classes[c].methods)
                self.assertIn(("clearTbt", "(Ljava/lang/Object;)I"), img.classes[c].methods)
                self.assertIn(("submitTbt", "(Ljava/lang/Object;IIFFIIIII)I"), img.classes[c].methods)
            if app in ("HKMC_GPM", "HKMC_Navi_ExSL"):
                self.assertFalse(dc._CP & set(img.types))
                lane_stage = receipt["lanes"]["apps"][app]
                if app == "HKMC_GPM":
                    self.assertFalse(dc._CP & set(lane_stage["injected_classes"]))
                else:
                    # Navigation is closed in this stage. Check removed as
                    # well as retained types to catch early injection.
                    self.assertFalse(dc._CP & set(lane_stage["closure"]["pruned_classes"]))
            if app == "HKMC_GPM":
                self.assertFalse(set(dc._V040_HELPERS) & set(img.types))
                lane_inputs = set(receipt["lanes"]["apps"][app]["injected_classes"])
                self.assertFalse(set(dc._V040_HELPERS) & lane_inputs)
            if app == "HKMC_DiPO":
                self.assertTrue(set(dc._V040_HELPERS) <= set(img.classes))
                self.assertNotIn("Lkr/danpung/cpc/DipoBinderPort;", img.classes)
                self.assertNotIn("Lkr/danpung/DanpungStockJunction;", img.classes)
                self.assertIn("Lkr/danpung/DanpungCpInput;", img.classes)
                self.assertIn("Lkr/danpung/cpc/DCoreClimateClient;", img.classes)
                self.assertIn("Lkr/danpung/cpc/ClimateAuthority;", img.classes)
            if app == "HKMC_Navi_ExSL":
                self.assertFalse(set(dc._V040_HELPERS) & set(img.classes))
                self.assertIn("Lkr/danpung/DanpungStockJunction;", img.classes)
                self.assertIn("Lkr/danpung/DanpungStockCluster;", img.classes)
            if app == "Iap2ServerApp":
                self.assertIn("Lkr/danpung/usbexisting/DanpungPendingSwitch;", pruned)
                self.assertIn("Lcom/tcc/iap2server/Ev6BtTrigger;", img.classes)
                self.assertTrue(set(dc.JNI_ROOTS[app]) <= set(img.classes))
                self.assertFalse(any("dnative/DLanes" in t for t in img.types))
                self.assertEqual({t for t in pruned if "dnative/DLanes" in t},
                                 {f"Lkr/danpung/dnative/DLanes{n};" for n in
                                  ("Bridge", "Bridge$Platform", "Codec")})


if __name__ == "__main__":
    unittest.main()
