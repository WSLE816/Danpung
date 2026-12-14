"""동일 JVM에서 실제 DiPO 구독 복구와 클러스터 출력 영수증을 함께 실행한다."""
import io
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import struct
import sys
import tempfile
import subprocess
import unittest
import zipfile

from tests.core.candidate_artifacts import restore_delta, verified_image
from tools.package_format import read_fast_delta
from tests.core.test_dipo_owner import STUBS, TEST_MAIN_JAVA, OWNER_SRC, DELETE_SRC, ROOT
from tests.core.test_cp_lifecycle_history import (
    _chain_matches_archive,
    _delta_method_block,
    _delta_new_class_block,
    _find_matching_stock_odex,
    _smali_method_block,
    v039_delta,
)
from tools.build import built_smali_dir, compile_java, jdk


_SMALI_RES_CONST_RE = re.compile(
    r"(?im)^\s*(?:const(?:/\w+)?\s+\w+,\s*0x7f[0-9a-f]{6}|const/high16\s+\w+,\s*0x7f[0-9a-f]{2,6})\b"
)


def _find_dex_resource_range_consts(dex, class_desc):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    cdef = dex.classes.get(class_desc)
    if cdef is None:
        return []
    hits = []
    data = dex.data
    for (mname, mproto), mdef in cdef.methods.items():
        if not mdef.code_off:
            continue
        insns_size = struct.unpack_from("<I", data, mdef.code_off + 12)[0]
        base = mdef.code_off + 16
        pc = 0
        while pc < insns_size:
            unit = struct.unpack_from("<H", data, base + 2 * pc)[0]
            op = unit & 0xFF
            if op == 0x00 and unit != 0x0000:
                if unit == 0x0100:
                    cnt = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                    pc += cnt * 2 + 4
                    continue
                if unit == 0x0200:
                    cnt = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                    pc += cnt * 4 + 2
                    continue
                if unit == 0x0300:
                    ew = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                    sz = struct.unpack_from("<I", data, base + 2 * (pc + 2))[0]
                    pc += (sz * ew + 1) // 2 + 4
                    continue
                break
            width = dv._INSN_WIDTH[op]
            if width == 0:
                break
            if op == 0x14:
                val = struct.unpack_from("<I", data, base + 2 * (pc + 1))[0]
                if 0x7F000000 <= val <= 0x7FFFFFFF:
                    hits.append(f"{mname}{mproto}@0x{pc:x}=0x{val:08x}")
            elif op == 0x15:
                hi = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                val = hi << 16
                if 0x7F000000 <= val <= 0x7FFFFFFF:
                    hits.append(f"{mname}{mproto}@0x{pc:x}=0x{val:08x}")
            pc += width
    return hits


def _verify_late_maneuver_ttl_in_dex(test, dex_bytes):

    dex = verified_image(dex_bytes)
    owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
    turn_cls = "Lkr/danpung/DanpungCpTurn;"
    test.assertIn(owner_cls, dex.classes)
    test.assertIn(turn_cls, dex.classes)
    for m_name, m_sig in (
        ("routeToken", "(Ljava/lang/Object;)Ljava/lang/Object;"),
        ("routeTokenValid", "(Ljava/lang/Object;Ljava/lang/Object;)Z"),
        ("routeRefresh", "(Ljava/lang/Object;)Z"),
    ):
        test.assertIn((m_name, m_sig), dex.classes[owner_cls].methods, f"Missing DanpungProjectionOwner.{m_name}")
    test.assertIn(("isPendingExpired", "(JJ)Z"), dex.classes[turn_cls].methods, "Missing DanpungCpTurn.isPendingExpired")
    test.assertIn("Lkr/danpung/DanpungCpTurn$PendingManeuver;", dex.classes)


def _verify_late_maneuver_hooks_in_dex(test, dex_bytes):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    dex = verified_image(dex_bytes)
    cls_desc = "Lcom/daudio/app/dipo/e/e;"
    test.assertIn(cls_desc, dex.classes)
    method = dex.classes[cls_desc].methods.get(("handleMessage", "(Landroid/os/Message;)V"))
    test.assertIsNotNone(method, "Missing e/e.handleMessage(Landroid/os/Message;)V")
    calls = dv._iter_method_ops(dex, method.code_off)[1]
    u_cls = "Lcom/daudio/app/dipo/e/u;"
    turn_cls = "Lkr/danpung/DanpungCpTurn;"
    c_pcs = [pc for pc, _, r in calls if r == (u_cls, "c", "(Ljava/lang/Object;)V")]
    d_pcs = [pc for pc, _, r in calls if r == (u_cls, "d", "(Ljava/lang/Object;)V")]
    route_pcs = [pc for pc, kind, r in calls if kind == "static" and r == (turn_cls, "routeUpdated", "(Ljava/lang/Object;Ljava/lang/Object;)V")]
    before_pcs = [pc for pc, kind, r in calls if kind == "static" and r == (turn_cls, "beforeManeuver", "(Ljava/lang/Object;Ljava/lang/Object;)V")]
    after_pcs = [pc for pc, kind, r in calls if kind == "static" and r == (turn_cls, "afterManeuver", "(Ljava/lang/Object;Ljava/lang/Object;)V")]
    direct_a = [pc for pc, _, r in calls if r == (u_cls, "a", "(Ljava/lang/Integer;Ljava/lang/Object;)V")]

    test.assertEqual(len(c_pcs), 1, "Expected 1 u.c call in e/e.handleMessage")
    test.assertEqual(len(d_pcs), 1, "Expected 1 u.d call in e/e.handleMessage")
    test.assertEqual(len(route_pcs), 1, "Missing DanpungCpTurn.routeUpdated hook in e/e.handleMessage")
    test.assertEqual(len(before_pcs), 1, "Missing DanpungCpTurn.beforeManeuver hook in e/e.handleMessage")
    test.assertEqual(len(after_pcs), 1, "Missing DanpungCpTurn.afterManeuver hook in e/e.handleMessage")
    test.assertGreater(route_pcs[0], c_pcs[0], "routeUpdated must run after u.c")
    test.assertLess(before_pcs[0], d_pcs[0], "beforeManeuver must run before u.d")
    test.assertGreater(after_pcs[0], d_pcs[0], "afterManeuver must run after u.d")
    test.assertEqual(direct_a, [], "e/e must never invoke private u.a directly (zero 0xed)")
    test.assertIn(turn_cls, dex.classes)
    for m_name in ("routeUpdated", "beforeManeuver", "afterManeuver"):
        test.assertIn((m_name, "(Ljava/lang/Object;Ljava/lang/Object;)V"), dex.classes[turn_cls].methods)


_OWNER = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
_PAIR = "(Ljava/lang/Object;Ljava/lang/Object;)"
_FENCE_CALLS = {
    _OWNER + "->maneuverInput(Landroid/os/Handler;Ljava/lang/Object;Ljava/lang/Object;Landroid/os/Message;)V": "input",
    _OWNER + "->maneuverApproved" + _PAIR + "Z": "approved",
    _OWNER + "->clearManeuverMessageToken" + _PAIR + "V": "clear",
    "Lkr/danpung/DanpungCpTurn;->beforeManeuver" + _PAIR + "V": "before",
    "Lcom/daudio/app/dipo/e/u;->d(Ljava/lang/Object;)V": "parse",
}
_ROUTE_FENCE_CALLS = {
    _OWNER + "->routeInput(Landroid/os/Handler;Ljava/lang/Object;Ljava/lang/Object;Landroid/os/Message;)V": "input",
    _OWNER + "->routeApproved" + _PAIR + "Z": "approved",
    _OWNER + "->clearRouteMessageToken" + _PAIR + "V": "clear",
    "Lcom/daudio/app/dipo/e/u;->c(Ljava/lang/Object;)V": "parse",
}


def _check_fence(inputs, instruction, *, route=False, require_nez=False):
    """Follow both dispatch edges and check which owner and message reach each call."""
    entry = "routeInput" if route else "maneuverInput"
    if len(inputs) != 1:
        raise AssertionError(f"expected one {entry}, found {len(inputs)}")

    def step(pc, expected):
        visited = set()
        while pc not in visited:
            visited.add(pc)
            name, register, target, after = instruction(pc)
            if name == "goto":
                pc = target
            elif name == "nop":
                pc = after
            elif name in expected:
                return name, register, target, after
            else:
                raise AssertionError(f"expected {'/'.join(expected)} at {pc}, found {name}")
        raise AssertionError(f"branch cycle at {pc}")

    _, args, _, pc = instruction(inputs[0])
    if len(args) != 4:
        raise AssertionError(f"{entry} must receive handler, owner, message and envelope")
    pair = args[1:3]

    def call(pc, expected):
        _, registers, _, after = step(pc, (expected,))
        if registers != pair:
            raise AssertionError(f"{expected} does not use the owner and message passed to {entry}")
        return after

    pc = call(pc, "approved")
    _, result, _, pc = step(pc, ("move-result",))
    branch, register, target, fallthrough = step(pc, ("if-nez",) if require_nez else ("if-eqz", "if-nez"))
    if result != register:
        raise AssertionError("branch does not test the approval result register")
    reject, accept = (target, fallthrough) if branch == "if-eqz" else (fallthrough, target)
    step(call(reject, "clear"), ("return-void",))
    call(accept if route else call(accept, "before"), "parse")


def _check_smali_fence(smali, *, hook=False, route=False, require_nez=False):
    signatures = _ROUTE_FENCE_CALLS if route else _FENCE_CALLS
    lines = []
    labels = {}
    for line in smali.splitlines():
        line = line.partition("#")[0].strip()
        if line.startswith(":"):
            labels[line] = len(lines)
        elif line and not line.startswith("."):
            lines.append(line)
    if hook:
        # The source snippet is inserted immediately before the OEM invocation.
        parser = "c" if route else "d"
        stock_call = f"Lcom/daudio/app/dipo/e/u;->{parser}(Ljava/lang/Object;)V"
        if any(line.startswith("invoke-") and line.endswith(stock_call) for line in lines):
            raise AssertionError("pre-parse insertion duplicates the retained OEM invocation")
        lines.append(f"invoke-virtual {{v0, v1}}, {stock_call}")

    def instruction(pc):
        if pc is None or not 0 <= pc < len(lines):
            raise AssertionError(f"missing instruction or branch target at {pc}")
        parts = lines[pc].split(None, 1)
        op = parts[0]
        arg = parts[1] if len(parts) == 2 else ""
        register, target = None, None
        if op.startswith("invoke-"):
            call = signatures.get(arg.rsplit(",", 1)[-1].strip())
            if call and op.split("/")[0] == ("invoke-virtual" if call == "parse" else "invoke-static"):
                op = call
                operands = arg.partition("{")[2].partition("}")[0]
                span = re.fullmatch(r"\s*([vp])(\d+)\s*\.\.\s*\1(\d+)\s*", operands)
                if span:
                    register = tuple(span[1] + str(i) for i in range(int(span[2]), int(span[3]) + 1))
                else:
                    register = tuple(r.strip() for r in operands.split(","))
        elif op in ("if-eqz", "if-nez"):
            register, label = (part.strip() for part in arg.split(","))
            target = labels.get(label)
        elif op.startswith("goto"):
            op, target = "goto", labels.get(arg)
        elif op == "move-result":
            register = arg
        return op, register, target, pc + 1

    inputs = [pc for pc, line in enumerate(lines) if line.startswith("invoke-static") and instruction(pc)[0] == "input"]
    _check_fence(inputs, instruction, route=route, require_nez=require_nez)


def _porter_method_hunks(block):
    lines = block.lstrip("\n").splitlines()
    meta = re.fullmatch(r"M [0-9a-fA-F]+ -?[0-9]+ ([0-9]+)", lines[1]) if len(lines) >= 2 else None
    if not meta:
        raise AssertionError("missing or malformed porter method header")
    hunks = []
    pos = 2  # K method signature, then M method metadata and hunk count
    for _ in range(int(meta[1])):
        header = re.fullmatch(r"H ([0-9]+) ([0-9]+) ([0-9]+) ([0-9]+) [0-9a-fA-F]+ ([0-9]+)",
                              lines[pos]) if pos < len(lines) else None
        if not header:
            raise AssertionError(f"missing or malformed porter hunk header at method line {pos + 1}")
        start, end, context_start, context_end, count = map(int, header.groups())
        if not context_start <= start <= end <= context_end or (hunks and start < hunks[-1][1]):
            raise AssertionError(f"invalid or unordered porter hunk interval {start}..{end}")
        pos += 1
        body = lines[pos:pos + count]
        if len(body) != count or any(re.match(r"^[A-Z](?:\s|$)", line) for line in body):
            raise AssertionError(f"truncated porter hunk at stock index {start} (expected {count} lines)")
        hunks.append((start, end, body))
        pos += count
    # E terminates the class if this is its last method. Otherwise the block ends at the next K.
    if lines[pos:] not in ([], ["E"]):
        raise AssertionError("unexpected data after declared porter hunks")
    return hunks


def _check_dex_fence(data, *, route=False):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    dex = verified_image(data)
    cls = dex.classes.get("Lcom/daudio/app/dipo/e/e;")
    method = cls.methods.get(("handleMessage", "(Landroid/os/Message;)V")) if cls else None
    if not method or not method.code_off:
        raise AssertionError("missing e/e.handleMessage(Landroid/os/Message;)V")
    calls = {}
    signatures = _ROUTE_FENCE_CALLS if route else _FENCE_CALLS
    for pc, kind, (owner, name, proto) in dv._iter_method_ops(dex, method.code_off)[1]:
        call = signatures.get(f"{owner}->{name}{proto}")
        if call and kind == ("virtual" if call == "parse" else "static"):
            calls[pc] = call
    size = struct.unpack_from("<I", dex.data, method.code_off + 12)[0]
    base = method.code_off + 16

    def instruction(pc):
        if not 0 <= pc < size:
            raise AssertionError(f"branch outside handleMessage at {pc}")
        off = base + 2 * pc
        word = struct.unpack_from("<H", dex.data, off)[0]
        op, register = word & 255, word >> 8
        name, target = calls.get(pc, f"opcode 0x{op:02x}"), None
        if pc in calls:
            args = struct.unpack_from("<H", dex.data, off + 4)[0]
            if 0x74 <= op <= 0x78:  # invoke-kind/range, format 3rc
                register = tuple(range(args, args + register))
            else:  # invoke-kind, format 35c: C, D, E, F, G
                registers = tuple((args >> shift) & 15 for shift in (0, 4, 8, 12)) + (register & 15,)
                register = registers[:register >> 4]
        elif op in (0x38, 0x39):
            name = "if-eqz" if op == 0x38 else "if-nez"
            target = pc + struct.unpack_from("<h", dex.data, off + 2)[0]
        elif op in (0x28, 0x29, 0x2a):
            fmt, delta = {0x28: ("<b", 1), 0x29: ("<h", 2), 0x2a: ("<i", 2)}[op]
            name, target = "goto", pc + struct.unpack_from(fmt, dex.data, off + delta)[0]
        elif word == 0:
            name = "nop"
        elif op == 0x0a:
            name = "move-result"
        elif op == 0x0e:
            name = "return-void"
        return name, register, target, pc + dv._INSN_WIDTH[op]

    _check_fence([pc for pc in calls if calls[pc] == "input"], instruction, route=route)


def compile_fixture(tmp, extra=(), screen_adapter=None):
    tmp = Path(tmp)
    excluded = {"DanpungAaClimateClient", "DanpungAutoProjection", "DanpungCarControl", "DanpungCcProto"}
    stubs = dict(STUBS)
    if screen_adapter:
        name = "com/daudio/app/dipo/telechips/CarPlayService.java"
        stubs[name] = screen_adapter(stubs[name])
    stubs["android/content/Context.java"] = stubs["android/content/Context.java"].replace(
        "public class Context {", """public class Context {
        public Intent registerReceiver(BroadcastReceiver r,IntentFilter f,String p,android.os.Handler h){
            registerReceiver(r,f); return null;
        }""")
    stubs["android/os/SystemProperties.java"] = stubs["android/os/SystemProperties.java"].replace(
        "public static void reset()", """
        public static String get(String k,String fallback){return props.getOrDefault(k,fallback);}
        public static int getInt(String k,int d){try{return Integer.parseInt(get(k));}catch(Exception e){return d;}}
        public static void reset()""")
    stubs["com/tcc/iap2/IIap2Service.java"] = stubs["com/tcc/iap2/IIap2Service.java"].replace(
        "boolean Iap2SvcNowPlayingStart();", """boolean Iap2SvcNowPlayingStart();
        default boolean Iap2SvcStartRouteGuidanceUpdate(String[] comps, boolean a, boolean b){return false;}""")
    stubs["com/ev6/cpwl/OwnerRegressionSuite.java"] = TEST_MAIN_JAVA
    src = []
    for name, body in stubs.items():
        p = tmp / name
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(body, encoding="utf-8")
        src.append(p)
    fixtures = ROOT / "tests/lanes/stubs"
    src.extend(p for p in fixtures.rglob("*.java") if p.relative_to(fixtures).as_posix() not in stubs)
    src.extend(p for p in (ROOT / "src/kr-lanes").glob("*.java") if p.stem not in excluded)
    src += [OWNER_SRC, DELETE_SRC, Path(__file__).with_name("RouteSilence.java"),
            ROOT / "src/kr-cpclimate/java/kr/danpung/dnative/DCarPlayBridge.java"]
    src.extend(extra)
    out = tmp / "classes"
    compile_java(src, out)
    return out


class RouteSilenceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        work = tempfile.TemporaryDirectory(prefix="route-silence-")
        cls.addClassCleanup(work.cleanup)
        cls.classes = compile_fixture(Path(work.name))

    def _java(self, case, *vm_options, timeout):
        return subprocess.run(
            [jdk("java"), *vm_options, "-cp", self.classes, "com.ev6.cpwl.RouteSilence", case],
            capture_output=True, text=True, timeout=timeout,
        )

    def run_case(self, case, *vm_options):
        proc = self._java(case, *vm_options, timeout=20)
        if proc.returncode:
            match = re.search(r'^Exception in thread "main" (java\.lang\.AssertionError[^\r\n]*)', proc.stderr, re.M)
            if match:
                self.fail(match.group(1))
            proc.check_returncode()
        return proc.stdout.splitlines()

    def test_cp29_accepted_route_stall_to_new_distance(self):
        self.assertTrue(any(s.startswith("CP silence:") for s in self.run_case("silent")))

    def test_f03_held_turn_probe_reply_silence_and_age_limit(self):
        self.assertIn("held-turn-watchdog=ok", self.run_case("held-turn-watchdog"))

    def test_f03_route_silence_or_explicit_stop(self):
        traces=self.run_case("stopped")
        print("\n".join(traces))
        self.assertTrue(any(x.startswith("stop_recovered recovery_ms=270 starts=1 stops=2 ") for x in traces))
        self.assertTrue(any(x.startswith("phone_end recovery_ms=-1 starts=0 stops=1 ") for x in traces))
        self.assertTrue(any(x.startswith("silent_no_reply recovery_ms=-1 starts=1 stops=0 ") for x in traces))

    def test_f03_late_maneuver_detail_immediate_render(self):
        traces = self.run_case("late-maneuver")
        self.assertTrue(any(x == "late_maneuver=ok scenarios=8" for x in traces), traces)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    block = _delta_method_block(
                        delta_text,
                        "Lcom/daudio/app/dipo/e/e;",
                        "handleMessage(Landroid/os/Message;)V",
                    )
                    self.assertIsNotNone(block, "Missing e/e.handleMessage in HKMC_DiPO.delta")
                    for hook_call in (
                        "invoke-static {v0, v1}, Lkr/danpung/DanpungCpTurn;->routeUpdated(Ljava/lang/Object;Ljava/lang/Object;)V",
                        "invoke-static {v0, v1}, Lkr/danpung/DanpungCpTurn;->beforeManeuver(Ljava/lang/Object;Ljava/lang/Object;)V",
                        "invoke-static {v0, v1}, Lkr/danpung/DanpungCpTurn;->afterManeuver(Ljava/lang/Object;Ljava/lang/Object;)V",
                    ):
                        self.assertIn(hook_call, block, f"Missing #101 hook in HKMC_DiPO.delta: {hook_call}")
                    self.assertNotIn("Lcom/daudio/app/dipo/e/u;->a(Ljava/lang/Integer;Ljava/lang/Object;)V", block)
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    self.assertTrue(lpd_names, "Candidate archive lacks HKMC_DiPO delta or LPD")
                    reconstructed = 0
                    for lpd_name in lpd_names:
                        lpd_bytes = read_fast_delta(inner, lpd_name)
                        stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                        if stock_odex is not None:
                            dex_bytes = restore_delta(stock_odex, lpd_bytes)
                            _verify_late_maneuver_hooks_in_dex(self, dex_bytes)
                            reconstructed += 1
                    if reconstructed == 0:
                        self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                    verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                _verify_late_maneuver_hooks_in_dex(self, dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            hooks_dir = ROOT / "src/kr-lanes/hooks"
            self.assertIn("DanpungCpTurn;->routeUpdated", (hooks_dir / "dipo-cp-lanes-route.smali.inc").read_text(encoding="utf-8"))
            self.assertIn("DanpungCpTurn;->beforeManeuver", (hooks_dir / "dipo-cp-route-maneuver.smali.inc").read_text(encoding="utf-8"))
            self.assertIn("DanpungCpTurn;->afterManeuver", (hooks_dir / "dipo-cp-maneuver-after.smali.inc").read_text(encoding="utf-8"))
            mm = json.loads((ROOT / "profiles/hyundai/neev/kor/260902/managed-methods.json").read_text(encoding="utf-8"))
            self.assertTrue(any(e["id"] == "lanes.dipo-cp-maneuver-after" for e in mm["HKMC_DiPO"]))

    def test_f03_late_maneuver_stale_ttl_and_initial_probe(self):
        traces = self.run_case("late-maneuver-ttl")
        self.assertTrue(any(x == "late_maneuver_ttl=ok scenarios=6" for x in traces), traces)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    owner_cls = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
                    turn_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpTurn;")
                    self.assertIsNotNone(owner_cls, "Missing DanpungProjectionOwner in HKMC_DiPO.delta")
                    self.assertIsNotNone(turn_cls, "Missing DanpungCpTurn in HKMC_DiPO.delta")
                    for m_sig in (
                        "routeToken(Ljava/lang/Object;)Ljava/lang/Object;",
                        "routeTokenValid(Ljava/lang/Object;Ljava/lang/Object;)Z",
                        "routeRefresh(Ljava/lang/Object;)Z",
                    ):
                        self.assertIsNotNone(
                            _smali_method_block(owner_cls, m_sig),
                            f"Missing DanpungProjectionOwner.{m_sig} in HKMC_DiPO.delta",
                        )
                    self.assertIsNotNone(
                        _smali_method_block(turn_cls, "isPendingExpired(JJ)Z"),
                        "Missing DanpungCpTurn.isPendingExpired(JJ)Z in HKMC_DiPO.delta",
                    )
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    self.assertTrue(lpd_names, "Candidate archive lacks HKMC_DiPO delta or LPD")
                    reconstructed = 0
                    for lpd_name in lpd_names:
                        lpd_bytes = read_fast_delta(inner, lpd_name)
                        stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                        if stock_odex is not None:
                            dex_bytes = restore_delta(stock_odex, lpd_bytes)
                            _verify_late_maneuver_ttl_in_dex(self, dex_bytes)
                            reconstructed += 1
                    if reconstructed == 0:
                        self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                    verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                _verify_late_maneuver_ttl_in_dex(self, dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            turn_src = (ROOT / "src/kr-lanes/DanpungCpTurn.java").read_text(encoding="utf-8")
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            self.assertIn("PENDING_MAX_AGE_MS", turn_src)
            self.assertIn("routeRefresh", owner_src)
            self.assertIn("routeTokenValid", owner_src)

    def test_f03_pre_approval_partial_distance_and_out_of_order_maneuver(self):
        traces = self.run_case("review-counterexamples")
        self.assertTrue(any(x == "review_counterexamples=ok cases=10" for x in traces), traces)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes):
            dex = verified_image(dex_bytes)
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            turn_cls = "Lkr/danpung/DanpungCpTurn;"
            self.assertIn(("routeMessageToken", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"),
                          dex.classes[owner_cls].methods)
            self.assertIn(("clearRouteMessageToken", "(Ljava/lang/Object;Ljava/lang/Object;)V"),
                          dex.classes[owner_cls].methods)
            self.assertIn("Lkr/danpung/DanpungCpTurn$RouteDistanceStamp;", dex.classes)
            self.assertIn(turn_cls, dex.classes)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    owner_cls = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
                    self.assertIsNotNone(owner_cls)
                    self.assertIsNotNone(
                        _smali_method_block(owner_cls, "routeMessageToken(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;")
                    )
                    self.assertIsNotNone(
                        _smali_method_block(owner_cls, "clearRouteMessageToken(Ljava/lang/Object;Ljava/lang/Object;)V")
                    )
                    self.assertIsNotNone(
                        _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpTurn$RouteDistanceStamp;")
                    )
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    self.assertTrue(lpd_names, "Candidate archive lacks HKMC_DiPO delta or LPD")
                    reconstructed = 0
                    for lpd_name in lpd_names:
                        lpd_bytes = read_fast_delta(inner, lpd_name)
                        stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                        if stock_odex is not None:
                            verify_dex(restore_delta(stock_odex, lpd_bytes))
                            reconstructed += 1
                    if reconstructed == 0:
                        self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                    verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            turn_src = (ROOT / "src/kr-lanes/DanpungCpTurn.java").read_text(encoding="utf-8")
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            self.assertIn("RouteDistanceStamp", turn_src)
            self.assertIn("routeMessageToken", owner_src)
            self.assertIn("clearRouteMessageToken", owner_src)

    def test_f03_renewed_ticket_and_cached_maneuver_require_item10_distance(self):
        traces = self.run_case("renewed-and-cached")
        self.assertTrue(any(x == "renewed_and_cached_item10=ok cases=5" for x in traces), traces)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes):
            dex = verified_image(dex_bytes)
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            turn_cls = "Lkr/danpung/DanpungCpTurn;"
            self.assertIn(
                ("routeDispatchMessage", "(Ljava/lang/Object;)Ljava/lang/Object;"),
                dex.classes[owner_cls].methods,
            )
            self.assertIn(("hasItem10", "(Ljava/lang/Object;)Z"), dex.classes[turn_cls].methods)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    owner_cls = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
                    turn_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpTurn;")
                    self.assertIsNotNone(owner_cls)
                    self.assertIsNotNone(turn_cls)
                    self.assertIsNotNone(
                        _smali_method_block(owner_cls, "routeDispatchMessage(Ljava/lang/Object;)Ljava/lang/Object;")
                    )
                    self.assertIsNotNone(_smali_method_block(turn_cls, "hasItem10(Ljava/lang/Object;)Z"))
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    self.assertTrue(lpd_names, "Candidate archive lacks HKMC_DiPO delta or LPD")
                    reconstructed = 0
                    for lpd_name in lpd_names:
                        lpd_bytes = read_fast_delta(inner, lpd_name)
                        stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                        if stock_odex is not None:
                            verify_dex(restore_delta(stock_odex, lpd_bytes))
                            reconstructed += 1
                    if reconstructed == 0:
                        self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                    verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            turn_src = (ROOT / "src/kr-lanes/DanpungCpTurn.java").read_text(encoding="utf-8")
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            self.assertIn("routeDispatchMessage", owner_src)
            self.assertIn("hasItem10", turn_src)
            self.assertNotIn("else if (hasItem1)", turn_src)

    def test_f03_derived_leg_distance_without_item10_and_refresh_guard(self):
        failures = []
        proc = self._java("derived-leg-no-item10", timeout=30)
        if proc.returncode != 0 or "derived_leg_no_item10=ok cases=4" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False
        logfilter_bytes = None
        common_bytes = None
        dcore_bytes = None

        def verify_dex(dex_bytes, label):
            dex = verified_image(dex_bytes)
            std_cls = "Lkr/danpung/DanpungCpStandard;"
            route_cls = "Lkr/danpung/DanpungCpRoute;"
            if std_cls not in dex.classes:
                failures.append(f"{label}: missing {std_cls}")
            else:
                std_names = {m[0] for m in dex.classes[std_cls].methods}
                for req in ("resolveDistanceForTurn", "clearOwnerProgress"):
                    if req not in std_names:
                        failures.append(f"{label}: DanpungCpStandard missing {req}")
            if route_cls not in dex.classes:
                failures.append(f"{label}: missing {route_cls}")
            else:
                route_names = {m[0] for m in dex.classes[route_cls].methods}
                for req in ("hasFreshDisplayDistance", "hasExplicitArrivedState"):
                    if req not in route_names:
                        failures.append(f"{label}: DanpungCpRoute missing {req}")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if "dp-manager/logfilter.sh" in names:
                    logfilter_bytes = inner.read("dp-manager/logfilter.sh")
                    if "dp-manager/common.sh" in names:
                        common_bytes = inner.read("dp-manager/common.sh")
                    else:
                        failures.append("archive: missing dp-manager/common.sh")
                elif "bin/DCore" in names:
                    dcore_bytes = inner.read("bin/DCore")
                else:
                    failures.append("archive: missing dp-manager/logfilter.sh and bin/DCore")

                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    std_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpStandard;")
                    route_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpRoute;")
                    if not std_cls:
                        failures.append("HKMC_DiPO.delta: missing DanpungCpStandard")
                    else:
                        for req in ("resolveDistanceForTurn", "clearOwnerProgress"):
                            if not re.search(rf"^\.method\b.*\b{req}\(", std_cls, re.M):
                                failures.append(f"HKMC_DiPO.delta: DanpungCpStandard missing {req}")
                    if not route_cls:
                        failures.append("HKMC_DiPO.delta: missing DanpungCpRoute")
                    else:
                        for req in ("hasFreshDisplayDistance", "hasExplicitArrivedState"):
                            if not re.search(rf"^\.method\b.*\b{req}\(", route_cls, re.M):
                                failures.append(f"HKMC_DiPO.delta: DanpungCpRoute missing {req}")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                        verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if not verified_candidate:
            std_src = (ROOT / "src/kr-lanes/DanpungCpStandard.java").read_text(encoding="utf-8")
            route_src = (ROOT / "src/kr-lanes/DanpungCpRoute.java").read_text(encoding="utf-8")
            for req in ("resolveDistanceForTurn", "clearOwnerProgress"):
                if req not in std_src:
                    failures.append(f"DanpungCpStandard.java missing {req}")
            for req in ("hasFreshDisplayDistance", "hasExplicitArrivedState"):
                if req not in route_src:
                    failures.append(f"DanpungCpRoute.java missing {req}")

        sample = (
            "01-01 09:22:00.100  111  222 I DanpungPPOwner: routesub v=1 gen=1 op=4 ok=1\n"
            "01-01 09:22:00.110  111  222 I DanpungPPOwner: routesub v=1 gen=1 op=5 ok=1\n"
            "01-01 09:22:00.120  111  222 I DanpungCpLanes: cpdiag v=1 seq=1 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=1\n"
            "01-01 09:22:00.130  111  222 I DanpungCpLanes: cpdiag v=1 seq=2 stage=15 comp=5 index=0 kind=3 in=67 out=67 why=0\n"
        )
        want_events = (
            "routesub v=1 gen=1 op=4 ok=1",
            "routesub v=1 gen=1 op=5 ok=1",
            "cpdiag v=1 seq=2 stage=15 comp=5 index=0 kind=3 in=67 out=67 why=0",
        )
        want_nav = "cpdiag v=1 seq=1 stage=14 comp=5 index=0 count=3 state=1 rem=3100 m=49 derived=1"

        legacy_lf = ROOT / "packaging/runtime/dp-manager/logfilter.sh"
        if logfilter_bytes is None and dcore_bytes is None and legacy_lf.is_file():
            logfilter_bytes = legacy_lf.read_bytes()
            common_bytes = (ROOT / "packaging/runtime/dp-manager/common.sh").read_bytes()

        if logfilter_bytes is not None:
            lf_text = logfilter_bytes.decode("utf-8", errors="replace")
            if not re.search(r"fixed_line\s+routesub\s+'[^']*op:1:5", lf_text):
                failures.append("logfilter.sh: routesub missing op:1:5")
            if not re.search(r"14\)\s+_keys='[^']*derived[^']*';\s*_expected=7", lf_text):
                failures.append("logfilter.sh: cpdiag stage=14 missing derived/_expected=7")
            if not re.search(r"15\)\s+_keys=", lf_text) or "stage=15" not in lf_text:
                failures.append("logfilter.sh: cpdiag missing stage=15")

            cached_mksh = Path.home() / ".cache/danpung/mksh-root/bin/mksh"
            shell = os.environ.get("MKSH") or shutil.which("mksh") or (str(cached_mksh) if cached_mksh.is_file() else None)
            if os.name == "posix" and shell and common_bytes is not None:
                with tempfile.TemporaryDirectory() as tmp:
                    pkg_dir = Path(tmp) / "dp-manager"
                    seg_dir = Path(tmp) / "seg"
                    pkg_dir.mkdir()
                    seg_dir.mkdir()
                    (pkg_dir / "logfilter.sh").write_bytes(logfilter_bytes)
                    (pkg_dir / "common.sh").write_bytes(common_bytes)
                    lf_proc = subprocess.run(
                        [shell, str(pkg_dir / "logfilter.sh"), str(seg_dir)],
                        input=sample,
                        capture_output=True,
                        text=True,
                        timeout=30,
                    )
                    if lf_proc.returncode != 0:
                        failures.append(f"logfilter.sh mksh rc={lf_proc.returncode}: {lf_proc.stderr.strip()}")
                    else:
                        ev_txt = (seg_dir / "events.txt").read_text(encoding="utf-8") if (seg_dir / "events.txt").is_file() else ""
                        nav_txt = (seg_dir / "navlog.txt").read_text(encoding="utf-8") if (seg_dir / "navlog.txt").is_file() else ""
                        for want in want_events:
                            if want not in ev_txt:
                                failures.append(f"logfilter.sh events.txt missing: {want}")
                        if want_nav not in nav_txt:
                            failures.append(f"logfilter.sh navlog.txt missing: {want_nav}")
        else:
            basic_rs = (ROOT / "src/d-native/crates/d-core/src/logd/basic.rs").read_text(encoding="utf-8")
            if 'const ROUTESUB: &[u8] = b"v:1:1 gen:0:99999999 op:1:5 ok:-1:1";' not in basic_rs:
                failures.append("basic.rs: ROUTESUB missing op:1:5")
            if 'b"14" => b"comp index count state rem m derived",' not in basic_rs:
                failures.append("basic.rs: cpdiag stage=14 missing derived")
            if 'b"15" => b"comp index kind in out why",' not in basic_rs or 'b" stage=15 "' not in basic_rs:
                failures.append("basic.rs: cpdiag missing stage=15")
            if os.name == "posix":
                qemu_candidates = (
                    os.getenv("DANPUNG_TEST_QEMU"),
                    os.getenv("QEMU_ARM"),
                    shutil.which("qemu-arm-static"),
                    Path.home() / "leafia-dev/toolchain/qemu-root/usr/bin/qemu-arm-static",
                    Path.home() / ".cache/danpung/qemu-root/usr/bin/qemu-arm-static",
                )
                qemu = next((str(p) for p in qemu_candidates if p and Path(p).is_file()), None)
                if qemu:
                    with tempfile.TemporaryDirectory() as tmp:
                        tmp_dir = Path(tmp)
                        seg_dir = tmp_dir / "seg"
                        seg_dir.mkdir()
                        if dcore_bytes is not None:
                            dcore_path = tmp_dir / "DCore"
                            dcore_path.write_bytes(dcore_bytes)
                            dcore_path.chmod(0o755)
                        else:
                            products = sorted((ROOT / "build/d-native").glob("*/bin/DCore"), key=lambda p: p.stat().st_mtime)
                            cand = os.environ.get("DANPUNG_DCORE_BIN") or (str(products[-1]) if products else None)
                            dcore_path = Path(cand) if cand and Path(cand).is_file() else None
                        if dcore_path is not None:
                            dc_proc = subprocess.run(
                                [qemu, str(dcore_path), "logd", "basic", str(seg_dir)],
                                input=sample,
                                capture_output=True,
                                text=True,
                                timeout=30,
                            )
                            if dc_proc.returncode != 0:
                                failures.append(f"DCore logd basic rc={dc_proc.returncode}: {dc_proc.stderr.strip()}")
                            else:
                                ev_txt = (seg_dir / "events.txt").read_text(encoding="utf-8") if (seg_dir / "events.txt").is_file() else ""
                                nav_txt = (seg_dir / "navlog.txt").read_text(encoding="utf-8") if (seg_dir / "navlog.txt").is_file() else ""
                                for want in want_events:
                                    if want not in ev_txt:
                                        failures.append(f"DCore events.txt missing: {want}")
                                if want_nav not in nav_txt:
                                    failures.append(f"DCore navlog.txt missing: {want_nav}")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_next_turn_stale_leg_clear_and_fresh_detail_reeval(self):
        failures = []
        proc = self._java("next-turn-stale-clear", timeout=30)
        if proc.returncode != 0 or "next_turn_stale_clear=ok cases=5" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes, label):
            dex = verified_image(dex_bytes)
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            ticket_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner$RouteTicket;"
            std_cls = "Lkr/danpung/DanpungCpStandard;"
            has_stamp = owner_cls in dex.classes and "currentWirelessRouteStamp" in {
                m[0] for m in dex.classes[owner_cls].methods
            }
            has_written = ticket_cls in dex.classes and "writtenMs" in {
                f[0] for f in dex.classes[ticket_cls].fields
            }
            if not (has_stamp or has_written):
                failures.append(
                    f"{label}: missing DanpungProjectionOwner.currentWirelessRouteStamp / RouteTicket.writtenMs"
                )
            if std_cls not in dex.classes or "clearExactDistance" not in {
                m[0] for m in dex.classes[std_cls].methods
            }:
                failures.append(f"{label}: DanpungCpStandard missing clearExactDistance")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    owner_cls = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
                    ticket_cls = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner$RouteTicket;")
                    std_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpStandard;")
                    has_stamp_or_written = bool(
                        (owner_cls and re.search(r"^\.method\b.*\bcurrentWirelessRouteStamp\(", owner_cls, re.M))
                        or (ticket_cls and re.search(r"^\.field\b.*\bwrittenMs:J\b", ticket_cls, re.M))
                    )
                    if not has_stamp_or_written:
                        failures.append(
                            "HKMC_DiPO.delta: missing DanpungProjectionOwner.currentWirelessRouteStamp / RouteTicket.writtenMs"
                        )
                    if not std_cls or not re.search(r"^\.method\b.*\bclearExactDistance\(", std_cls, re.M):
                        failures.append("HKMC_DiPO.delta: DanpungCpStandard missing clearExactDistance")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                        verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if not verified_candidate:
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            std_src = (ROOT / "src/kr-lanes/DanpungCpStandard.java").read_text(encoding="utf-8")
            if "currentWirelessRouteStamp" not in owner_src and "writtenMs" not in owner_src:
                failures.append("DanpungProjectionOwner.java missing currentWirelessRouteStamp / writtenMs")
            if "clearExactDistance" not in std_src:
                failures.append("DanpungCpStandard.java missing clearExactDistance")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_subscription_leg_isolation_and_display_consistency(self):
        failures = []
        proc = self._java("sub-leg-and-display", timeout=30)
        if proc.returncode != 0 or "sub_leg_and_display=ok cases=4" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes, label):
            dex = verified_image(dex_bytes)
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            std_cls = "Lkr/danpung/DanpungCpStandard;"
            route_cls = "Lkr/danpung/DanpungCpRoute;"
            if owner_cls not in dex.classes or "currentWirelessRouteStamp" not in {
                m[0] for m in dex.classes[owner_cls].methods
            }:
                failures.append(f"{label}: DanpungProjectionOwner missing currentWirelessRouteStamp")
            if std_cls not in dex.classes:
                failures.append(f"{label}: missing {std_cls}")
            else:
                std_names = {m[0] for m in dex.classes[std_cls].methods}
                for req in ("clearExactDistance", "noteCurrentDisplayValidity"):
                    if req not in std_names:
                        failures.append(f"{label}: DanpungCpStandard missing {req}")
            if route_cls not in dex.classes:
                failures.append(f"{label}: missing {route_cls}")
            else:
                route_names = {m[0] for m in dex.classes[route_cls].methods}
                for req in ("uniqueItemInt", "hasConsistentDisplay"):
                    if req not in route_names:
                        failures.append(f"{label}: DanpungCpRoute missing {req}")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    owner_cls = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
                    std_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpStandard;")
                    route_cls = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpRoute;")
                    if not owner_cls or not re.search(r"^\.method\b.*\bcurrentWirelessRouteStamp\(", owner_cls, re.M):
                        failures.append("HKMC_DiPO.delta: DanpungProjectionOwner missing currentWirelessRouteStamp")
                    if not std_cls:
                        failures.append("HKMC_DiPO.delta: missing DanpungCpStandard")
                    else:
                        for req in ("clearExactDistance", "noteCurrentDisplayValidity"):
                            if not re.search(rf"^\.method\b.*\b{req}\(", std_cls, re.M):
                                failures.append(f"HKMC_DiPO.delta: DanpungCpStandard missing {req}")
                    if not route_cls:
                        failures.append("HKMC_DiPO.delta: missing DanpungCpRoute")
                    else:
                        for req in ("uniqueItemInt", "hasConsistentDisplay"):
                            if not re.search(rf"^\.method\b.*\b{req}\(", route_cls, re.M):
                                failures.append(f"HKMC_DiPO.delta: DanpungCpRoute missing {req}")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                        verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if not verified_candidate:
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            std_src = (ROOT / "src/kr-lanes/DanpungCpStandard.java").read_text(encoding="utf-8")
            route_src = (ROOT / "src/kr-lanes/DanpungCpRoute.java").read_text(encoding="utf-8")
            if "currentWirelessRouteStamp" not in owner_src:
                failures.append("DanpungProjectionOwner.java missing currentWirelessRouteStamp")
            for req in ("clearExactDistance", "noteCurrentDisplayValidity"):
                if req not in std_src:
                    failures.append(f"DanpungCpStandard.java missing {req}")
            for req in ("uniqueItemInt", "hasConsistentDisplay"):
                if req not in route_src:
                    failures.append(f"DanpungCpRoute.java missing {req}")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_porter_nan_free_and_missing_detail_omitted_index_clear(self):
        route_smali_path = built_smali_dir("kr-lanes") / "kr/danpung/DanpungCpRoute.smali"
        route_smali = route_smali_path.read_text(encoding="utf-8")
        self.assertNotRegex(route_smali, _SMALI_RES_CONST_RE)
        self.assertNotIn("0x7fc00000", route_smali.lower())
        failures = []
        proc = self._java("missing-detail-turn-clear", timeout=30)
        if proc.returncode != 0 or "missing_detail_turn_clear=ok cases=10" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        # The porter cannot remap NaN as an APK resource ID.
        route_java_path = ROOT / "src/kr-lanes/DanpungCpRoute.java"
        route_java = route_java_path.read_text(encoding="utf-8")
        nan_matches = re.findall(r"\b(?:Float|Double)\.NaN\b", route_java)
        if nan_matches:
            failures.append(
                f"DanpungCpRoute.java contains forbidden NaN literal(s): {len(nan_matches)}x {nan_matches[0]}"
            )
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")

        def verify_route_dex(dex_bytes, label, required=True):
            dex = verified_image(dex_bytes)
            route_cls = "Lkr/danpung/DanpungCpRoute;"
            if route_cls not in dex.classes:
                if required:
                    failures.append(f"{label}: missing {route_cls}")
                return
            route_names = {m[0] for m in dex.classes[route_cls].methods}
            if "hasConsistentDisplay" not in route_names:
                failures.append(f"{label}: DanpungCpRoute missing hasConsistentDisplay")
            hits = _find_dex_resource_range_consts(dex, route_cls)
            if hits:
                failures.append(f"{label}: DanpungCpRoute has 0x7f resource-range const(s): {hits}")

        def verify_route_delta(delta_text, label, required=True):
            route_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpRoute;")
            if not route_blk:
                if required:
                    failures.append(f"{label}: missing DanpungCpRoute")
                return
            if not re.search(r"^\.method\b.*\bhasConsistentDisplay\(", route_blk, re.M):
                failures.append(f"{label}: DanpungCpRoute missing hasConsistentDisplay")
            m_res = _SMALI_RES_CONST_RE.search(route_blk)
            if m_res or "0x7fc00000" in route_blk.lower():
                failures.append(
                    f"{label}: DanpungCpRoute has 0x7f const: {(m_res.group(0).strip() if m_res else '0x7fc00000')}"
                )

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                prefixes = (("files/porter-v039/delta/", "files/porter-v040/delta/")
                            if "files/porter-packs.sha256" in names else ("files/porter/delta/",))
                delta_names = sorted(n for n in names if n.startswith(prefixes) and n.endswith(".delta"))
                if delta_names:
                    for prefix in prefixes:
                        if prefix + "HKMC_DiPO.delta" not in names:
                            failures.append("Universal archive missing " + prefix + "HKMC_DiPO.delta")
                    for dn in delta_names:
                        verify_route_delta(inner.read(dn).decode("utf-8"), dn, required=dn.endswith("/HKMC_DiPO.delta"))
                else:
                    lpd_apps = ("HKMC_DiPO", "HKMC_GPM", "HKMC_Navi_ExSL", "Iap2ServerApp")
                    dipo_reconstructed = 0
                    for app in lpd_apps:
                        lpd_names = sorted(n for n in names if n.startswith(f"patches/{app}.") and n.endswith(".lpd"))
                        if app == "HKMC_DiPO" and not lpd_names:
                            failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                            continue
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex(app, lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_route_dex(restore_delta(stock_odex, lpd_bytes), lpd_name, required=(app == "HKMC_DiPO"))
                                if app == "HKMC_DiPO":
                                    dipo_reconstructed += 1
                    if dipo_reconstructed == 0:
                        self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            for app in ("HKMC_DiPO", "HKMC_GPM", "HKMC_Navi_ExSL", "Iap2ServerApp"):
                dex_path = next((p for p in (
                    chain_dir / f"porter-fp/verify-neev/{app}.rebuilt.dex",
                    chain_dir / f"usbwifi-existing/{app}/{app}.dex",
                ) if p.is_file()), None)
                if dex_path is not None:
                    verify_route_dex(dex_path.read_bytes(), f"chain:{app}:{dex_path.name}", required=(app == "HKMC_DiPO"))

        if target_env and Path(target_env).is_dir():
            tdir = Path(target_env)
            for p in sorted(tdir.rglob("*.dex")):
                verify_route_dex(p.read_bytes(), f"target:{p.name}", required=False)
            for p in sorted(tdir.rglob("*.delta")):
                verify_route_delta(p.read_text(encoding="utf-8"), f"target:{p.name}", required=False)
            for p in sorted(tdir.rglob("DanpungCpRoute.smali")):
                txt = p.read_text(encoding="utf-8")
                m_res = _SMALI_RES_CONST_RE.search(txt)
                if m_res or "0x7fc00000" in txt.lower():
                    failures.append(f"target:{p.name}: forbidden 0x7f const")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_partial_distance_unit_display_and_param_type_strictness(self):
        failures = []
        proc = self._java("partial-distance-unit", timeout=30)
        if proc.returncode != 0 or "partial_distance_unit=ok cases=12" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")
        verified_candidate = False

        def verify_dex(dex_bytes, label):
            dex = verified_image(dex_bytes)
            route_cls = "Lkr/danpung/DanpungCpRoute;"
            std_cls = "Lkr/danpung/DanpungCpStandard;"
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            if route_cls not in dex.classes:
                failures.append(f"{label}: missing {route_cls}")
            else:
                route_names = {m[0] for m in dex.classes[route_cls].methods}
                for req in ("uniqueItemInt", "hasConsistentDisplay"):
                    if req not in route_names:
                        failures.append(f"{label}: DanpungCpRoute missing {req}")
                hits = _find_dex_resource_range_consts(dex, route_cls)
                if hits:
                    failures.append(f"{label}: DanpungCpRoute has 0x7f const(s): {hits}")
            if std_cls not in dex.classes:
                failures.append(f"{label}: missing {std_cls}")
            else:
                std_names = {m[0] for m in dex.classes[std_cls].methods}
                for req in ("prepareDistance", "noteCurrentDisplayValidity"):
                    if req not in std_names:
                        failures.append(f"{label}: DanpungCpStandard missing {req}")
            if owner_cls not in dex.classes or "routeInput" not in {m[0] for m in dex.classes[owner_cls].methods}:
                failures.append(f"{label}: DanpungProjectionOwner missing routeInput")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    delta_text = inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8")
                    route_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpRoute;")
                    std_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpStandard;")
                    owner_blk = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
                    if not route_blk:
                        failures.append("HKMC_DiPO.delta: missing DanpungCpRoute")
                    else:
                        for req in ("uniqueItemInt", "hasConsistentDisplay"):
                            if not re.search(rf"^\.method\b.*\b{req}\(", route_blk, re.M):
                                failures.append(f"HKMC_DiPO.delta: DanpungCpRoute missing {req}")
                        m_res = _SMALI_RES_CONST_RE.search(route_blk)
                        if m_res or "0x7fc00000" in route_blk.lower():
                            failures.append("HKMC_DiPO.delta: DanpungCpRoute contains forbidden 0x7f constant")
                    if not std_blk or not re.search(r"^\.method\b.*\bnoteCurrentDisplayValidity\(", std_blk, re.M):
                        failures.append("HKMC_DiPO.delta: DanpungCpStandard missing noteCurrentDisplayValidity")
                    if not owner_blk or not re.search(r"^\.method\b.*\brouteInput\(", owner_blk, re.M):
                        failures.append("HKMC_DiPO.delta: DanpungProjectionOwner missing routeInput")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                        verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if target_env and Path(target_env).is_dir():
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.dex")):
                verify_dex(p.read_bytes(), f"target:{p.name}")
                verified_candidate = True

        if not verified_candidate:
            route_src = (ROOT / "src/kr-lanes/DanpungCpRoute.java").read_text(encoding="utf-8")
            std_src = (ROOT / "src/kr-lanes/DanpungCpStandard.java").read_text(encoding="utf-8")
            for req in ("uniqueItemInt", "hasConsistentDisplay"):
                if req not in route_src:
                    failures.append(f"DanpungCpRoute.java missing {req}")
            if "noteCurrentDisplayValidity" not in std_src:
                failures.append("DanpungCpStandard.java missing noteCurrentDisplayValidity")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_monotonic_approach_and_initial_exact_leg_continuity(self):
        failures = []
        proc = self._java("monotonic-and-initial-exact", timeout=30)
        if proc.returncode != 0 or "monotonic_and_initial_exact=ok cases=6" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        route_java = (ROOT / "src/kr-lanes/DanpungCpRoute.java").read_text(encoding="utf-8")
        if re.search(r"\b(?:Float|Double)\.NaN\b", route_java):
            failures.append("DanpungCpRoute.java contains forbidden NaN literal")

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")
        verified_candidate = False

        def verify_dex(dex_bytes, label):
            dex = verified_image(dex_bytes)
            route_cls = "Lkr/danpung/DanpungCpRoute;"
            std_cls = "Lkr/danpung/DanpungCpStandard;"
            turn_cls = "Lkr/danpung/DanpungCpTurn;"
            if route_cls not in dex.classes:
                failures.append(f"{label}: missing {route_cls}")
            else:
                route_names = {m[0] for m in dex.classes[route_cls].methods}
                for req in ("uniqueItemInt", "hasConsistentDisplay"):
                    if req not in route_names:
                        failures.append(f"{label}: DanpungCpRoute missing {req}")
                hits = _find_dex_resource_range_consts(dex, route_cls)
                if hits:
                    failures.append(f"{label}: DanpungCpRoute has 0x7f const(s): {hits}")
            if std_cls not in dex.classes:
                failures.append(f"{label}: missing {std_cls}")
            else:
                std_names = {m[0] for m in dex.classes[std_cls].methods}
                for req in ("prepareDistance", "rawDistance", "rawLeg", "rawTrip"):
                    if req not in std_names:
                        failures.append(f"{label}: DanpungCpStandard missing {req}")
            if turn_cls not in dex.classes:
                failures.append(f"{label}: missing {turn_cls}")
            else:
                turn_names = {m[0] for m in dex.classes[turn_cls].methods}
                for req in ("projection", "routeUpdated"):
                    if req not in turn_names:
                        failures.append(f"{label}: DanpungCpTurn missing {req}")

        def verify_delta(delta_text, label):
            route_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpRoute;")
            std_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpStandard;")
            turn_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpTurn;")
            if not route_blk:
                failures.append(f"{label}: missing DanpungCpRoute")
            else:
                for req in ("uniqueItemInt", "hasConsistentDisplay"):
                    if not re.search(rf"^\.method\b.*\b{req}\(", route_blk, re.M):
                        failures.append(f"{label}: DanpungCpRoute missing {req}")
                m_res = _SMALI_RES_CONST_RE.search(route_blk)
                if m_res or "0x7fc00000" in route_blk.lower():
                    failures.append(f"{label}: DanpungCpRoute contains forbidden 0x7f constant")
            if not std_blk:
                failures.append(f"{label}: missing DanpungCpStandard")
            else:
                for req in ("prepareDistance", "rawDistance", "rawLeg", "rawTrip"):
                    if not re.search(rf"^\.method\b.*\b{req}\(", std_blk, re.M):
                        failures.append(f"{label}: DanpungCpStandard missing {req}")
            if not turn_blk:
                failures.append(f"{label}: missing DanpungCpTurn")
            else:
                for req in ("projection", "routeUpdated"):
                    if not re.search(rf"^\.method\b.*\b{req}\(", turn_blk, re.M):
                        failures.append(f"{label}: DanpungCpTurn missing {req}")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    verify_delta(inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8"), "HKMC_DiPO.delta")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                        verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if target_env and Path(target_env).is_dir():
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.dex")):
                verify_dex(p.read_bytes(), f"target:{p.name}")
                verified_candidate = True
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.delta")):
                verify_delta(p.read_text(encoding="utf-8"), f"target:{p.name}")
                verified_candidate = True

        if not verified_candidate:
            std_src = (ROOT / "src/kr-lanes/DanpungCpStandard.java").read_text(encoding="utf-8")
            turn_src = (ROOT / "src/kr-lanes/DanpungCpTurn.java").read_text(encoding="utf-8")
            for req in ("prepareDistance", "rawDistance", "rawLeg", "rawTrip"):
                if req not in std_src:
                    failures.append(f"DanpungCpStandard.java missing {req}")
            for req in ("projection", "routeUpdated"):
                if req not in turn_src:
                    failures.append(f"DanpungCpTurn.java missing {req}")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_single_packet_clear_fault_and_same_index_unsupported_hud(self):
        failures = []
        proc = self._java("single-packet-clear-and-same-index", timeout=30)
        if proc.returncode != 0 or "single_packet_clear_and_same_index=ok cases=3" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")
        verified_candidate = False

        def verify_dex(dex_bytes, label):
            dex = verified_image(dex_bytes)
            turn_cls = "Lkr/danpung/DanpungCpTurn;"
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            if turn_cls not in dex.classes:
                failures.append(f"{label}: missing {turn_cls}")
            else:
                turn_names = {m[0] for m in dex.classes[turn_cls].methods}
                for req in ("projection", "routeUpdated", "routeReceipt", "routeKeepalive"):
                    if req not in turn_names:
                        failures.append(f"{label}: DanpungCpTurn missing {req}")
            if owner_cls not in dex.classes:
                failures.append(f"{label}: missing {owner_cls}")
            else:
                owner_names = {m[0] for m in dex.classes[owner_cls].methods}
                for req in ("routeInput", "routeWritten"):
                    if req not in owner_names:
                        failures.append(f"{label}: DanpungProjectionOwner missing {req}")

        def verify_delta(delta_text, label):
            turn_blk = _delta_new_class_block(delta_text, "Lkr/danpung/DanpungCpTurn;")
            owner_blk = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
            if not turn_blk:
                failures.append(f"{label}: missing DanpungCpTurn")
            else:
                for req in ("projection", "routeUpdated", "routeReceipt", "routeKeepalive"):
                    if not re.search(rf"^\.method\b.*\b{req}\(", turn_blk, re.M):
                        failures.append(f"{label}: DanpungCpTurn missing {req}")
            if not owner_blk:
                failures.append(f"{label}: missing DanpungProjectionOwner")
            else:
                for req in ("routeInput", "routeWritten"):
                    if not re.search(rf"^\.method\b.*\b{req}\(", owner_blk, re.M):
                        failures.append(f"{label}: DanpungProjectionOwner missing {req}")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    verify_delta(inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8"), "HKMC_DiPO.delta")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            self.skipTest("INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요")
                        verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if target_env and Path(target_env).is_dir():
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.dex")):
                verify_dex(p.read_bytes(), f"target:{p.name}")
                verified_candidate = True
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.delta")):
                verify_delta(p.read_text(encoding="utf-8"), f"target:{p.name}")
                verified_candidate = True

        if not verified_candidate:
            turn_src = (ROOT / "src/kr-lanes/DanpungCpTurn.java").read_text(encoding="utf-8")
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            for req in ("projection", "routeUpdated", "routeReceipt", "routeKeepalive"):
                if req not in turn_src:
                    failures.append(f"DanpungCpTurn.java missing {req}")
            for req in ("routeInput", "routeWritten"):
                if req not in owner_src:
                    failures.append(f"DanpungProjectionOwner.java missing {req}")

        if failures:
            self.fail(" | ".join(failures))

    def test_f03_maneuver_5202_envelope_timestamp_and_queue_order(self):
        failures = []
        proc = self._java("maneuver-envelope-order", timeout=30)
        if proc.returncode != 0 or "maneuver_envelope_order=ok cases=4" not in proc.stdout:
            failures.append(
                "java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}")
            )

        mi_sig = "(Landroid/os/Handler;Ljava/lang/Object;Ljava/lang/Object;Landroid/os/Message;)V"
        mi_call_re = re.compile(
            r"invoke-static(?:/range)?\s+\{[^}]+\},\s*"
            r"Lcom/ev6/cpwl/DanpungProjectionOwner;->maneuverInput"
            r"\(Landroid/os/Handler;Ljava/lang/Object;Ljava/lang/Object;Landroid/os/Message;\)V"
        )
        man_hook_path = ROOT / "src/kr-lanes/hooks/dipo-cp-route-maneuver.smali.inc"
        man_hook_txt = man_hook_path.read_text(encoding="utf-8")
        if not mi_call_re.search(man_hook_txt):
            failures.append(
                f"dipo-cp-route-maneuver.smali.inc missing DanpungProjectionOwner->maneuverInput{mi_sig}"
            )

        def verify_dex(dex_bytes, label):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            import dalvik_verify as dv
            dex = verified_image(dex_bytes)
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            if owner_cls not in dex.classes or ("maneuverInput", mi_sig) not in dex.classes[owner_cls].methods:
                failures.append(f"{label}: missing DanpungProjectionOwner.maneuverInput{mi_sig}")
            e_cls = "Lcom/daudio/app/dipo/e/e;"
            if e_cls not in dex.classes:
                failures.append(f"{label}: missing {e_cls}")
                return
            method = dex.classes[e_cls].methods.get(("handleMessage", "(Landroid/os/Message;)V"))
            if method is None:
                failures.append(f"{label}: missing e/e.handleMessage(Landroid/os/Message;)V")
                return
            calls = dv._iter_method_ops(dex, method.code_off)[1]
            u_cls = "Lcom/daudio/app/dipo/e/u;"
            d_pcs = [pc for pc, _, r in calls if r == (u_cls, "d", "(Ljava/lang/Object;)V")]
            mi_pcs = [pc for pc, kind, r in calls if kind == "static" and r == (owner_cls, "maneuverInput", mi_sig)]
            if len(mi_pcs) != 1:
                failures.append(
                    f"{label}: expected 1 DanpungProjectionOwner.maneuverInput call in e/e.handleMessage, got {len(mi_pcs)}"
                )
            elif len(d_pcs) == 1 and mi_pcs[0] >= d_pcs[0]:
                failures.append(f"{label}: maneuverInput must run before u.d in e/e.handleMessage")

        def verify_delta(delta_text, label):
            owner_blk = _delta_new_class_block(delta_text, "Lcom/ev6/cpwl/DanpungProjectionOwner;")
            if not owner_blk or not _smali_method_block(owner_blk, f"maneuverInput{mi_sig}"):
                failures.append(f"{label}: missing DanpungProjectionOwner.maneuverInput{mi_sig}")
            hm_blk = _delta_method_block(
                delta_text,
                "Lcom/daudio/app/dipo/e/e;",
                "handleMessage(Landroid/os/Message;)V",
            )
            if not hm_blk:
                failures.append(f"{label}: missing e/e.handleMessage(Landroid/os/Message;)V")
            elif not mi_call_re.search(hm_blk):
                failures.append(f"{label}: e/e.handleMessage missing DanpungProjectionOwner->maneuverInput{mi_sig}")

        if not self._maneuver_targets(verify_dex, verify_delta, failures):
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            if "maneuverInput(" not in owner_src:
                failures.append("DanpungProjectionOwner.java missing maneuverInput")

        if failures:
            self.fail(" | ".join(failures))

    def _maneuver_targets(self, verify_dex, verify_delta, failures, *, require_supplied=False):
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")
        verified_candidate = False
        if require_supplied and archive and not Path(archive).is_file():
            failures.append("Candidate archive missing")
        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                if v039_delta(names, "HKMC_DiPO") in names:
                    verify_delta(inner.read(v039_delta(names, "HKMC_DiPO")).decode("utf-8"), "HKMC_DiPO.delta")
                    verified_candidate = True
                else:
                    lpd_names = sorted(n for n in names if n.startswith("patches/HKMC_DiPO.") and n.endswith(".lpd"))
                    if not lpd_names:
                        failures.append("Candidate archive lacks HKMC_DiPO delta or LPD")
                    else:
                        reconstructed = 0
                        for lpd_name in lpd_names:
                            lpd_bytes = read_fast_delta(inner, lpd_name)
                            stock_odex = _find_matching_stock_odex("HKMC_DiPO", lpd_bytes[8:24])
                            if stock_odex is not None:
                                verify_dex(restore_delta(stock_odex, lpd_bytes), lpd_name)
                                reconstructed += 1
                        if reconstructed == 0:
                            message = "INCOMPLETE Fast ZIP HKMC_DiPO.lpd 복원용 순정 HKMC_DiPO.odex 필요"
                            if require_supplied:
                                failures.append(message)
                            else:
                                self.skipTest(message)
                        verified_candidate = True

        checked_chain = False
        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True
                checked_chain = True
        if require_supplied and chain_env and not checked_chain:
            failures.append("Supplied chain lacks a matching HKMC_DiPO DEX")

        checked_target = False
        if target_env and Path(target_env).is_dir():
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.dex")):
                verify_dex(p.read_bytes(), f"target:{p.name}")
                verified_candidate = True
                checked_target = True
            for p in sorted(Path(target_env).rglob("HKMC_DiPO*.delta")):
                verify_delta(p.read_text(encoding="utf-8"), f"target:{p.name}")
                verified_candidate = True
                checked_target = True
        if require_supplied and target_env and not checked_target:
            failures.append("Supplied target directory lacks HKMC_DiPO DEX or delta")
        return verified_candidate

    def test_f03_rejected_5202_maneuver_fence_before_oem_parse(self):
        failures = []
        hook = ROOT / "src/kr-lanes/hooks/dipo-cp-route-maneuver.smali.inc"
        try:
            _check_smali_fence(hook.read_text(encoding="utf-8"), hook=True)
        except AssertionError as exc:
            failures.append(f"{hook.name}: {exc}")
        # Standalone draft-4 replay follows u.d after rejection. Model the early
        # return only when it is actually present in the source hook under test.
        options = [] if failures else ["-Ddanpung.test.maneuverFence=true"]
        try:
            self.assertIn("detail-fence=ok", self.run_case("detail-fence", *options))
        except AssertionError as exc:
            failures.insert(0, str(exc))

        self._check_dispatch_targets(failures)
        if failures:
            self.fail(" | ".join(failures))

    def _check_dispatch_targets(self, failures, *, route=False):
        archive_dex = False

        def verify_delta(delta, label):
            try:
                stem = "route" if route else "maneuver"
                approval = f"{stem}Approved{_PAIR}Z"
                owner = _delta_new_class_block(delta, _OWNER)
                definition = _smali_method_block(owner, approval)
                if not definition or not definition.endswith("\n.end method"):
                    raise AssertionError(f"missing definition of {_OWNER}->{approval}")
                block = _delta_method_block(delta, "Lcom/daudio/app/dipo/e/e;", "handleMessage(Landroid/os/Message;)V")
                if not block:
                    raise AssertionError("missing e/e.handleMessage(Landroid/os/Message;)V")
                hunks = _porter_method_hunks(block)
                entry = f"{_OWNER}->{stem}Input("
                matches = [i for i, (_, _, body) in enumerate(hunks)
                           if any(entry in line.partition("#")[0] for line in body)]
                if len(matches) != 1:
                    raise AssertionError(f"expected one {stem}Input hunk, found {len(matches)}")
                i = matches[0]
                start, end, body = hunks[i]
                if start != end:
                    raise AssertionError(f"{stem}Input hunk deletes stock instructions {start}..{end}")
                if i + 1 == len(hunks) or hunks[i + 1][:2] != (start + 1, start + 1):
                    raise AssertionError(f"expected post-parse insertion at stock index {start + 1}")
                post = "routeUpdated" if route else "afterManeuver"
                post_call = re.compile(r"invoke-static(?:\s+\{\s*v0,\s*v1\s*\}|/range\s+\{\s*v0\s*\.\.\s*v1\s*\}),\s*"
                                       + re.escape(f"Lkr/danpung/DanpungCpTurn;->{post}{_PAIR}V"))
                if not any(post_call.fullmatch(line.partition("#")[0].strip()) for line in hunks[i + 1][2]):
                    raise AssertionError(f"post-parse insertion missing {post} on the OEM owner and message")
                _check_smali_fence("\n".join(body), hook=True, route=route, require_nez=False)
            except (AssertionError, ValueError) as exc:
                failures.append(f"{label}: {exc}")

        def verify_dex(data, label):
            nonlocal archive_dex
            if label.endswith(".lpd") or label == "chain:HKMC_DiPO.rebuilt.dex":
                archive_dex = True
            try:
                _check_dex_fence(data, route=route)
            except AssertionError as exc:
                failures.append(f"{label}: {exc}")

        self._maneuver_targets(verify_dex, verify_delta, failures, require_supplied=True)
        if route and os.getenv("DANPUNG_CP_TEST_ARCHIVE") and not archive_dex:
            failures.append("0x5201 archive check requires reconstructed HKMC_DiPO DEX from the matching package")

    def test_f03_hud_resend_drop_and_burst_clear_retry_ownership(self):
        self.assertIn("resend-and-burst-clear=ok", self.run_case("resend-and-burst-clear"))

    def test_f03_trip_overrun_stamp_invalidation_and_derived_priority(self):
        self.assertIn("journey-and-extra-distance=ok", self.run_case("journey-and-extra-distance"))

    def test_f03_wired_token_rejected_5201_fence_and_rounding_continuity(self):
        failures = []
        try:
            self.assertIn("wired-fence-and-rounding=ok", self.run_case("wired-fence-and-rounding"))
        except AssertionError as exc:
            failures.append(str(exc))
        hook = ROOT / "src/kr-lanes/hooks/dipo-cp-route-update.smali.inc"
        try:
            _check_smali_fence(hook.read_text(encoding="utf-8"), hook=True, route=True, require_nez=True)
        except AssertionError as exc:
            failures.append(f"{hook.name}: routeApproved: {exc}")
        self._check_dispatch_targets(failures, route=True)
        if failures:
            self.fail(" | ".join(failures))

    def test_f03_lane_only_5201_passthrough_and_expiry_stamp_retention(self):
        self.assertIn("lane-passthrough-and-expiry-stamp=ok", self.run_case("lane-passthrough-and-expiry-stamp"))
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if archive:
            self.check_packaged_lane_bindings(archive)

    def check_packaged_lane_bindings(self, archive):
        from tools import package_format as fmt
        from tools.d_native.elf import JNI_ROWS
        from toolchain.chain import dalvik_verify as dv

        codec = "Lkr/danpung/dnative/DLanesCodec;"
        with zipfile.ZipFile(archive) as outer:
            members = fmt.read_zip(outer.read("packages/danpung.zip"))
        sections, _ = fmt.parse_ini_strict(members["NEMESIS.data"].decode("utf-8"))
        libraries = {"libDLanes.so": JNI_ROWS["libDLanes.so"]}
        if b"wave=r2-w2" not in members["BUILD"].split():
            libraries.update({name: JNI_ROWS[name] for name in ("libDCarPlay.so", "libDAA.so")})
            if not re.search(rb"(?m)^cp_theme=", members["files/settings-default.conf"]):
                libraries["libDCarPlay.so"] = sorted(dv._W3_CARPLAY_ROWS)
        elfs = {}
        for name, contract in libraries.items():
            source, = [sec["source"] for key, sec in sections.items()
                       if key.startswith("file.") and sec.get("target") == "/system/lib/" + name]
            elf = elfs[name] = members[source]
            self.assertEqual(source, fmt.d_lib_member(fmt.LABEL, name, elf))
            rows = dv.read_dpjni_table(elf, name)
            self.assertCountEqual(rows, contract)

        def check_report(report, specs, local_cp):
            for name in specs:
                rows = libraries[name]
                local = sorted(row for row in rows if name != "libDCarPlay.so" or row[0] == local_cp)
                self.assertEqual(report["matched_registrations"][name], local)
                self.assertCountEqual(report["unmatched_absent_owners"][name], set(rows) - set(local))

        native_tbt = dv._PRIMARY_TBT_ROW in libraries.get("libDCarPlay.so", ())
        for app, specs in dv.jni_specs_by_app(elfs).items():
            with self.subTest(app=app):
                has_lanes = app != "Iap2ServerApp" or not native_tbt
                self.assertEqual("libDLanes.so" in specs, has_lanes)
                if not has_lanes:
                    self.assertEqual(set(specs), {"libDCarPlay.so"})
                expected = sum(len(libraries[name]) for name in specs)
                local_cp = {"HKMC_DiPO": "Lkr/danpung/dnative/DCarPlayBridge;",
                            "Iap2ServerApp": "Lkr/danpung/dnative/DIap2Bridge;"}.get(app)
                if "files/porter-packs.sha256" in members:
                    deltas = [f"files/porter-{gen}/delta/{app}.delta" for gen in ("v039", "v040")]
                else:
                    legacy = f"files/porter/delta/{app}.delta"
                    deltas = [legacy] if legacy in members else []
                for delta_name in deltas:
                    self.assertIn(delta_name, members)
                    delta = members[delta_name].decode("utf-8")
                    if has_lanes:
                        self.assertIsNotNone(_delta_new_class_block(delta, codec))
                    else:
                        self.assertNotIn("dnative/DLanes", delta)
                        self.assertNotIn("libDLanes.so", delta)
                    for soname, elf in specs.items():
                        for owner, name, proto in dv.read_dpjni_table(elf, soname):
                            if soname == "libDCarPlay.so" and owner != local_cp:
                                self.assertIsNone(_delta_new_class_block(delta, owner))
                                continue
                            methods = _delta_new_class_block(delta, owner)
                            self.assertIsNotNone(methods)
                            self.assertRegex(methods, r"(?m)^\.method\b[^\n]*\bnative\s+" + re.escape(name + proto) + r"$")
                if deltas:
                    from .test_cp33_dclimate_rail import archive_dex
                    for model, data in archive_dex(archive, members, app):
                        if not has_lanes:
                            self.assertNotIn(b"DLanes", data, f"{model}/{app}")
                        report = dv.verify_jni_bindings(data, specs)
                        self.assertEqual(report["registrations"], expected, f"{model}/{app}")
                        check_report(report, specs, local_cp)
                    continue
                patches = [n for n in members if n.startswith(f"patches/{app}.") and n.endswith(".lpd")]
                self.assertTrue(patches, f"{app}: 차선 DEX 델타 누락")
                for patch in patches:
                    data = read_fast_delta(members, patch)
                    stock = _find_matching_stock_odex(app, data[8:24])
                    self.assertIsNotNone(stock, f"{patch}: 대응 순정 ODEX 필요")
                    dex = restore_delta(stock, data)
                    classes = verified_image(dex).classes
                    if has_lanes:
                        self.assertIn(codec, {re.sub(r"\$nms[1-8];$", ";", cls) for cls in classes})
                    else:
                        self.assertNotIn(b"DLanes", dex, patch)
                    self.assertEqual(stock[:4], b"dey\n", patch)
                    dex_offset, dex_length = struct.unpack_from("<II", stock, 8)
                    stock_dex = stock[dex_offset:dex_offset + dex_length]
                    self.assertEqual(len(stock_dex), dex_length, patch)
                    report = dv.verify_jni_bindings(dex, specs, stock_dex=stock_dex)
                    self.assertEqual(report["registrations"], expected, patch)
                    check_report(report, specs, local_cp)

    def test_f03_lane_only_strict_bounds_and_display_creep_guard(self):
        self.assertIn("lane-strict-and-creep=ok", self.run_case("lane-strict-and-creep"))

    def test_f03_stock_aux_route_items_mixed_lane_and_kind0_bound_retention(self):
        self.assertIn("aux-items-mixed-lane-and-kind0-bound=ok", self.run_case("aux-items-mixed-lane-and-kind0-bound"))

    def test_f03_kind0_bound_retention_preserves_same_distance_repeat(self):
        self.assertIn("kind0-same-distance-repeat=ok", self.run_case("kind0-same-distance-repeat"))

    def test_f03_exact_only_packet_preserves_rounded_km_display_headroom(self):
        self.assertIn("exact-only-rounded-km-headroom=ok", self.run_case("exact-only-rounded-km-headroom"))

    def test_f03_fine_decimal_km_and_exact_stepdown_rebound_guard(self):
        self.assertIn("fine-decimal-km-and-stepdown-rebound=ok", self.run_case("fine-decimal-km-and-stepdown-rebound"))

    def test_f03_quarter_mile_rounding_and_same_index_reroute_history_reset(self):
        self.assertIn("quarter-mile-and-same-index-reroute=ok", self.run_case("quarter-mile-and-same-index-reroute"))

    def test_f03_reroute_prior_rounded_display_and_inplace_maneuver_isolation(self):
        self.assertIn("reroute-prior-rounded-and-inplace-maneuver=ok", self.run_case("reroute-prior-rounded-and-inplace-maneuver"))

    def test_f03_mid_leg_maneuver_length_jitter_preserves_approach_bound(self):
        self.assertIn("mid-leg-maneuver-jitter-bound=ok", self.run_case("mid-leg-maneuver-jitter-bound"))

    def test_f03_reroute_5201_before_5202_and_peak_approach_bound(self):
        self.assertIn("reroute-5201-before-5202-and-peak-bound=ok", self.run_case("reroute-5201-before-5202-and-peak-bound"))
