"""실제 오너와 프레임 리더에서 통화·첫 영상·반복 재접속의 결과를 관찰한다."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

from tests.core.candidate_artifacts import native_outputs, verified_image
from tests.core.carplay_host_fixture import compile_host

import zipfile

from . import test_dipo_owner as owner
from tools.build import javac, jdk

HERE = Path(__file__).resolve().parent
ROOT = owner.ROOT


def _delta_method_block(delta_text, class_desc, method_sig):
    cls_marker = f"\nC {class_desc}\n"
    idx = delta_text.find(cls_marker)
    if idx < 0 and delta_text.startswith(f"C {class_desc}\n"):
        idx = 0
    if idx < 0:
        return None
    end_cls = len(delta_text)
    for prefix in ("\nC ", "\nN "):
        pos = delta_text.find(prefix, idx + len(cls_marker))
        if pos >= 0:
            end_cls = min(end_cls, pos)
    cls_block = delta_text[idx:end_cls]
    m_marker = f"\nK {method_sig}\n"
    m_idx = cls_block.find(m_marker)
    if m_idx < 0:
        return None
    m_end = cls_block.find("\nK ", m_idx + len(m_marker))
    return cls_block[m_idx:len(cls_block) if m_end < 0 else m_end]


def _delta_new_class_block(delta_text, class_desc):
    prefix = f"\nN {class_desc} "
    idx = delta_text.find(prefix)
    if idx < 0:
        if delta_text.startswith(f"N {class_desc} "):
            idx = 0
        else:
            return None
    else:
        idx += 1
    nl = delta_text.find("\n", idx)
    if nl < 0:
        return None
    parts = delta_text[idx:nl].split()
    if len(parts) < 4:
        return None
    line_count = int(parts[3])
    return "\n".join(delta_text[nl + 1:].splitlines()[:line_count])


def _smali_method_block(class_smali, method_sig):
    if not class_smali:
        return None
    marker = f" {method_sig}\n"
    pos = 0
    while True:
        idx = class_smali.find(marker, pos)
        if idx < 0:
            return None
        line_start = class_smali.rfind("\n", 0, idx) + 1
        if class_smali[line_start:].startswith(".method "):
            end = class_smali.find("\n.end method", idx)
            return class_smali[line_start:len(class_smali) if end < 0 else end + len("\n.end method")]
        pos = idx + len(marker)


def _projection_queries(dex, method, dv):
    """Read op from the actual first argument register of each AA status query."""
    if method is None or not method.code_off:
        return []
    ref = ("Lkr/danpung/usbexisting/WirelessPolicy;", "decide", "(IIIIIJJ)I")
    count = struct.unpack_from("<I", dex.data, method.code_off + 12)[0]
    code = struct.unpack_from(f"<{count}H", dex.data, method.code_off + 16)
    ops = []
    for pc, kind, called in dv._iter_method_ops(dex, method.code_off)[1]:
        if called != ref:
            continue
        # Nine argument words force invoke-static/range. Only the zero
        # constants for later arguments may separate const/16 from the call.
        if kind != "static" or code[pc] != 0x0977:
            return []
        first = code[pc+2]
        end = pc
        while end > 0 and code[end-1] & 255 == 0x12 and first < code[end-1] >> 8 <= first+8:
            end -= 1
        if end < 2 or code[end-2] != (first << 8 | 0x13):
            return []
        ops.append(code[end-1])
    return ops


def _verify_gpm_stale_bypass_in_dex(dex_bytes, label, failures, require_aaver=False):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    dex = verified_image(dex_bytes)
    ap_cls = "Lkr/danpung/usbexisting/DanpungExistingAp;"
    if ap_cls not in dex.classes:
        failures.append(f"{label}: missing DanpungExistingAp")
        return
    methods = dex.classes[ap_cls].methods
    conn_m = methods.get(("connection", "(Ljava/lang/Object;Ljava/lang/String;I)Ljava/lang/Object;"))
    cfv_sig = ("connectionForVersion", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Z)Ljava/lang/Object;")
    cfv_m = methods.get(cfv_sig)
    idle_sig = ("isConfirmedIdleForStaleBypass", "(Ljava/lang/Object;)Z")
    policy = "Lkr/danpung/usbexisting/WirelessPolicy;"
    native = ("projection", "(Ljava/lang/Object;Z)Z")
    shared = native in methods
    if shared:
        idle_sig = native
    idle_m = methods.get(idle_sig)

    def requires(method, ref, opcode):
        # Check the call and the concrete operation number in this method,
        # not constants present somewhere in the DEX string pool.
        if method and method.code_off:
            calls = dv._iter_method_ops(dex, method.code_off)[1]
            n = struct.unpack_from("<I", dex.data, method.code_off + 12)[0]
            units = struct.unpack_from(f"<{n}H", dex.data, method.code_off + 16)
            pc = 0
            while pc < n:
                op = units[pc] & 255
                if op == 0x13 and units[pc+1] == opcode:
                    if any(pos > pc and target == ref for pos, _, target in calls):
                        return
                width = dv._INSN_WIDTH[op]
                if not width or op == 0 and units[pc] != 0:
                    break
                pc += width
        failures.append(f"{label}: missing policy call {opcode} to {ref[1]} in {getattr(method, 'name', '?')}")

    if shared:
        requires(idle_m, (policy, "decide", "(IIIIIJJ)I"), 860)
        requires(cfv_m, (policy, "decide", "(IIIIIJJ)I"), 723)
        link = methods.get(("versionLink", "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)Z"))
        if _projection_queries(dex, link, dv) != [871]:
            failures.append(f"{label}: versionLink must require GPM idle and peer evidence (871)")
        if require_aaver:
            requires(methods.get(("aaverLog", "(IZI)V")), (policy, "line", "(I[I)Ljava/lang/String;"), 36)

    if conn_m is None:
        failures.append(f"{label}: missing DanpungExistingAp.connection")
    else:
        calls = dv._iter_method_ops(dex, conn_m.code_off)[1]
        if not any(r == (ap_cls, cfv_sig[0], cfv_sig[1]) for _, _, r in calls):
            failures.append(f"{label}: DanpungExistingAp.connection missing call to connectionForVersion")

    if cfv_m is None:
        failures.append(f"{label}: missing DanpungExistingAp.connectionForVersion")
    else:
        calls = dv._iter_method_ops(dex, cfv_m.code_off)[1]
        if not any(r == (ap_cls, idle_sig[0], idle_sig[1]) for _, _, r in calls):
            failures.append(f"{label}: DanpungExistingAp.connectionForVersion missing call to isConfirmedIdleForStaleBypass")

    if idle_m is None or not idle_m.code_off:
        failures.append(f"{label}: missing DanpungExistingAp.isConfirmedIdleForStaleBypass")
    else:
        data = dex.data
        insns_size = struct.unpack_from("<I", data, idle_m.code_off + 12)[0]
        base = idle_m.code_off + 16
        pc = 0
        saw_dipo_str = False
        saw_int_val = False
        branch_op = None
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
            if op == 0x1A:
                s_idx = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                if dex.strings[s_idx] == "getCurrentDiPOStat":
                    saw_dipo_str = True
            elif op == 0x1B:
                s_idx = struct.unpack_from("<I", data, base + 2 * (pc + 1))[0]
                if dex.strings[s_idx] == "getCurrentDiPOStat":
                    saw_dipo_str = True
            elif saw_dipo_str and not saw_int_val and op in (0x6E, 0x74):
                m_idx = struct.unpack_from("<H", data, base + 2 * (pc + 1))[0]
                if dex.method_ids[m_idx] == ("Ljava/lang/Integer;", "intValue", "()I"):
                    saw_int_val = True
            elif saw_int_val and 0x32 <= op <= 0x3D:
                branch_op = op
                break
            pc += width
        if not saw_dipo_str or not saw_int_val or branch_op is None:
            failures.append(f"{label}: isConfirmedIdleForStaleBypass missing getCurrentDiPOStat intValue branch")
        elif branch_op not in (0x32, 0x33, 0x38, 0x39):
            failures.append(
                f"{label}: isConfirmedIdleForStaleBypass uses ordering branch opcode 0x{branch_op:02x} instead of ==0/!=0"
            )

    if require_aaver and not shared and not any("aaver v=1" in s for s in dex.strings):
        failures.append(f"{label}: DanpungExistingAp missing aaver v=1 telemetry string")


def _verify_gpm_stale_bypass_in_delta(delta_text, label, failures, require_aaver=False):
    ap_blk = _delta_new_class_block(delta_text, "Lkr/danpung/usbexisting/DanpungExistingAp;")
    if not ap_blk:
        failures.append(f"{label}: missing DanpungExistingAp")
        return
    conn_blk = _smali_method_block(ap_blk, "connection(Ljava/lang/Object;Ljava/lang/String;I)Ljava/lang/Object;")
    cfv_sig = "connectionForVersion(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;Z)Ljava/lang/Object;"
    if not conn_blk or cfv_sig not in conn_blk:
        failures.append(f"{label}: connection missing call to connectionForVersion")
    cfv_blk = _smali_method_block(ap_blk, cfv_sig)
    if not cfv_blk or "isConfirmedIdleForStaleBypass(Ljava/lang/Object;)Z" not in cfv_blk:
        failures.append(f"{label}: connectionForVersion missing call to isConfirmedIdleForStaleBypass")
    idle_blk = _smali_method_block(ap_blk, "isConfirmedIdleForStaleBypass(Ljava/lang/Object;)Z")
    if not idle_blk:
        failures.append(f"{label}: missing isConfirmedIdleForStaleBypass")
    else:
        pos_str = idle_blk.find('"getCurrentDiPOStat"')
        pos_int = idle_blk.find("Ljava/lang/Integer;->intValue()I", pos_str) if pos_str >= 0 else -1
        m_br = re.search(r"(?m)^\s*(if-(?:eq|ne|lt|ge|gt|le)z?)\b", idle_blk[pos_int:]) if pos_int >= 0 else None
        if not m_br:
            failures.append(f"{label}: isConfirmedIdleForStaleBypass missing getCurrentDiPOStat intValue branch")
        elif m_br.group(1) not in ("if-eq", "if-ne", "if-eqz", "if-nez"):
            failures.append(
                f"{label}: isConfirmedIdleForStaleBypass uses {m_br.group(1)} instead of if-eqz/if-nez"
            )
    if require_aaver and "aaver v=1" not in ap_blk:
        failures.append(f"{label}: DanpungExistingAp missing aaver v=1 telemetry")


def _verify_cold_boot_first_frame_in_dex(test, dex_bytes):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    dex = verified_image(dex_bytes)
    sc_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner$ScreenChannel;"
    ac_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlay;"
    test.assertIn(sc_cls, dex.classes)
    test.assertIn(ac_cls, dex.classes)

    read_m = dex.classes[sc_cls].methods.get(
        ("read", "()Lcom/ev6/cpwl/DanpungProjectionOwner$ScreenSample;")
    )
    test.assertIsNotNone(read_m, "Missing ScreenChannel.read")
    read_calls = dv._iter_method_ops(dex, read_m.code_off)[1]
    test.assertTrue(
        any(r == ("Ljava/lang/Thread;", "yield", "()V") for _, _, r in read_calls),
        "ScreenChannel.read must retry seqlock mismatch via Thread.yield()",
    )

    act_m = dex.classes[ac_cls].methods.get(("onActivated", "(Ljava/lang/Object;I)V"))
    test.assertIsNotNone(act_m, "Missing AutoCarPlay.onActivated")
    def calls(method):
        return [ref for _, _, ref in dv._iter_method_ops(dex, method.code_off)[1]]
    def writes(method):
        off = method.code_off
        count = struct.unpack_from("<I", dex.data, off + 12)[0]
        units = struct.unpack_from(f"<{count}H", dex.data, off + 16)
        pc = 0
        while pc < count:
            op = units[pc] & 0xff
            if op == 0x67 and dex.field_ids[units[pc+1]] == (ac_cls, "frameTicket", "I"):
                return True
            pc += dv._INSN_WIDTH[op]
        return False
    ac = dex.classes[ac_cls].methods
    enter = ("runEnter", "(Ljava/lang/Object;JZ)V")
    wait = ("waitForFrame", "(Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlayOps;Ljava/lang/Object;JII)V")
    task = dex.classes["Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlayTask;"].methods[("run","()V")]
    test.assertIn((ac_cls,*enter), calls(task))
    test.assertEqual(calls(ac[enter]).count((ac_cls,*wait)), 2,
                     "both initial and confirmation reads must reserve the same ticket")
    test.assertEqual(sum(ref[1]=="video" for ref in calls(ac[enter])), 2)
    test.assertIn("postDelayed", [ref[1] for ref in calls(ac[wait])])
    decide = ("Lkr/danpung/usbexisting/WirelessPolicy;", "decide", "(IIIIIJJ)I")
    for method in (act_m, ac[enter], ac[wait]):
        test.assertIn(decide, calls(method))
        test.assertTrue(writes(method))
    test.assertTrue(writes(ac[("onScreenInterrupted","()V")]))


# V040 can rename the stock method. Identify the caller by its owner, type
# and direct call at entry, then check the actual helper in every restored DEX.
_AP_TARGET = {
    "PhoneProjection": ("ppTurnOn", "Lcom/daudio/app/phoneprojection/wireless/a/f;", "(Landroid/content/Context;)V"),
    "Iap2ServerApp": ("iap2Send", "Lcom/tcc/iap2server/Iap2Service;", "()V"),
    "HKMC_DiPO": ("dipoOwn", "Lcom/ev6/cpwl/Bridge;", "(Landroid/content/Context;)V"),
}


def _verify_phone_rearm(test, dex, dv, arm):
    """The initial request and the accepted-remote path share one confirmed tail."""
    owner = arm[0]
    off = dex.classes[owner].methods["publish", "(JZ)V"].code_off
    calls = dv._iter_method_ops(dex, off)[1]
    sent, = [p for p, _, ref in calls if ref[1] == "requestWLDeviceConnectStatusUpdate"]
    remote, = [p for p, _, ref in calls if ref[:2] == (owner, "queryCpConnectedAddress") and p < sent]
    confirm, = [p for p, _, ref in calls if ref[:2] == (owner, "confirmStart")]
    rearm, = [p for p, _, ref in calls if ref == arm]
    test.assertTrue(remote < sent < confirm < rearm)
    count = struct.unpack_from("<I", dex.data, off + 12)[0]
    code = struct.unpack_from(f"<{count}H", dex.data, off + 16)

    def signed(n, width):
        return n - (1 << width) if n >> (width - 1) else n

    # Normal control flow only. A Binder exception must not prove success.
    edges = {}
    pc = 0
    while pc < count:
        op = code[pc] & 255
        test.assertNotIn(op, (0x2b, 0x2c), "inspect new switch in publish")
        width = dv._INSN_WIDTH[op]
        test.assertGreater(width, 0)
        if op in (0x0e, 0x27):
            dest = ()  # return-void / throw
        elif op == 0x28:
            dest = (pc + signed(code[pc] >> 8, 8),)
        elif op in (0x29, 0x2a):
            offset = code[pc + 1] if op == 0x29 else code[pc + 1] | code[pc + 2] << 16
            dest = (pc + signed(offset, 16 if op == 0x29 else 32),)
        elif 0x32 <= op <= 0x3d:
            dest = (pc + width, pc + signed(code[pc + 1], 16))
        else:
            dest = (pc + width,)
        edges[pc] = dest
        pc += width
    test.assertTrue(all(p in edges for targets in edges.values() for p in targets))

    def reaches(start, goal, exclude=None):
        work, seen = [start], {exclude}
        while work:
            at = work.pop()
            if at not in seen:
                if at == goal:
                    return True
                seen.add(at)
                work.extend(edges[at])
        return False

    for entry, blocked in ((remote, sent), (sent, remote)):
        test.assertTrue(reaches(0, entry, blocked), "missing publication path")
        test.assertTrue(reaches(entry, confirm, blocked), "publication lost its confirmation")
    test.assertFalse(reaches(0, rearm, confirm), "unconfirmed rearm")
    result, = edges[confirm]
    test.assertEqual(code[result] & 255, 0x0a)  # move-result
    branch, = edges[result]
    test.assertIn(code[branch] & 255, (0x38, 0x39))  # if-eqz / if-nez
    test.assertEqual(code[result] >> 8, code[branch] >> 8)
    yes, no = edges[branch] if code[branch] & 255 == 0x38 else reversed(edges[branch])
    test.assertTrue(reaches(yes, rearm))
    test.assertFalse(reaches(no, rearm), "failed confirmation rearmed phone services")
    # Both sides of the logging branch must reach the same subscription call.
    work, seen = [yes], set()
    while work:
        at = work.pop()
        if at not in seen and at != rearm:
            seen.add(at)
            test.assertTrue(edges[at] and reaches(at, rearm), "success can skip subscriptions")
            work.extend(edges[at])


def _verify_queued_timer(test, dex, dv):
    # V039 ah and V040 ad have different names. Identify the remover
    # by its actual call to Handler.removeMessages, not by spelling.
    service = "Lcom/daudio/app/phoneprojection/wireless/service/WirelessPhoneProjectionService;"
    marker = ("Lkr/danpung/usbexisting/DanpungPendingSwitch;", "queued",
              "(Ljava/lang/Object;Landroid/os/Message;)V")
    copy = ("Landroid/os/Message;", "copyFrom", "(Landroid/os/Message;)V")
    owner = dex.classes[service]
    checked = 0
    for method in owner.methods.values():
        if method.proto_desc != "(Landroid/os/Message;J)V" or not method.code_off:
            continue
        off = method.code_off
        calls = dv._iter_method_ops(dex, off)[1]
        hooks = [p for p, kind, ref in calls if ref == marker and kind == "static"]
        if not hooks:
            continue
        test.assertEqual(len(hooks), 1)
        hook = hooks[0]
        copies = [p for p, _, ref in calls if ref == copy]
        test.assertEqual(len(copies), 1)
        sent = [p for p, _, ref in calls if ref[1] in ("sendMessage", "sendMessageDelayed")]
        test.assertEqual(len(sent), 2)
        removals = []
        for pc, _, (cls, name, sig) in calls:
            if cls == service and sig == "(I)V":
                remove = owner.methods[name, sig]
                if any(ref[1:] == ("removeMessages", "(I)V") for _, _, ref in
                       dv._iter_method_ops(dex, remove.code_off)[1]):
                    removals.append(pc)
        test.assertEqual(len(removals), 1)
        test.assertTrue(copies[0] < removals[0] < hook < min(sent),
                        "PP must bind the queued copy after removing older messages and before scheduling")
        registers, args = struct.unpack_from("<2H", dex.data, off)
        size = struct.unpack_from("<I", dex.data, off + 12)[0]
        insns = struct.unpack_from(f"<{size}H", dex.data, off + 16)
        test.assertEqual((insns[hook] & 255, insns[hook] >> 12), (0x71, 2))
        test.assertEqual(insns[hook+2] & 15, registers - args)
        message = (insns[hook+2] >> 4) & 15
        test.assertEqual(message, insns[copies[0]+2] & 15)
        for pos in sent:
            test.assertEqual(message, (insns[pos+2] >> 4) & 15)
        checked += 1
    test.assertEqual(checked, 1)


def _verify_existing_ap_race_in_dex(test, dex_bytes, app_label):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    dex = verified_image(dex_bytes)
    if app_label == "PhoneProjection":
        _verify_queued_timer(test, dex, dv)
    elif app_label == "HKMC_DiPO":
        owner = dex.classes["Lcom/ev6/cpwl/DanpungProjectionOwner;"]
        method = owner.methods.get(("isAaProjectionActive", "()Z"))
        test.assertEqual(_projection_queries(dex, method, dv), [767, 767],
                         "DiPO must read AA-active on both status paths, independently of GPM idle")
    cls_desc = "Lkr/danpung/usbexisting/DanpungExistingAp;"
    test.assertIn(cls_desc, dex.classes, f"{app_label}: missing DanpungExistingAp")
    state_ref = ("Lkr/danpung/usbexisting/ExistingApClient;", "state", "()I")
    sig_ref = (cls_desc, "signalPending", "()V")
    entry, caller, proto = _AP_TARGET[app_label]
    test.assertIn(caller, dex.classes, f"{app_label}: missing AP caller")
    for name, sig, min_state, min_sig in (
        ("ppTurnOn", "()Z", 2, 1),
        ("iap2Send", "(Ljava/lang/Object;)Z", 2, 1),
        ("dipoOwn", "()Z", 2, 1),
    ):
        m = dex.classes[cls_desc].methods.get((name, sig))
        if name == entry:
            calls = [(pc, kind) for method in dex.classes[caller].methods.values()
                     if method.code_off and method.proto_desc == proto
                     for pc, kind, ref in dv._iter_method_ops(dex, method.code_off)[1]
                     if ref == (cls_desc, name, sig)]
            test.assertEqual(calls, [(0, "static")], f"{app_label}: missing or ambiguous AP entry hook")
        elif m is None:
            # Earlier candidates carried the two other roles. Check them
            # as well if present. They must have no consumers if removed.
            test.assertNotIn((cls_desc, name, sig), dex.method_ids)
            continue
        test.assertIsNotNone(m, f"{app_label}: missing DanpungExistingAp.{name}{sig}")
        calls = dv._iter_method_ops(dex, m.code_off)[1]
        # The three hooks share a recheck, but only in DEXes that actually
        # reach it. Walk this exact chain, never count unreachable helpers.
        def targets(method):
            return [r for _, _, r in dv._iter_method_ops(dex, method.code_off)[1]]

        ap = dex.classes[cls_desc].methods
        wait = ("waitForAp", "(Lkr/danpung/usbexisting/DanpungExistingAp$ServiceBinding;I)Z")
        if wait in ap:
            if name != "iap2Send":
                route = ("requestAp", "(I)Z")
                test.assertEqual(targets(m).count((cls_desc, *route)), 1, (app_label, name))
                m = ap[route]
            source = targets(m)
            test.assertEqual(source.count((cls_desc, *wait)), 1)
            test.assertLess(source.index(state_ref), source.index((cls_desc, *wait)))
            locked = ap[wait]
            test.assertTrue(locked.access_flags & (0x20 | 0x20000), "missing AP state monitor")
            wake = cls_desc[:-1] + "$PendingWake;"
            protected = targets(locked)
            steps = [(wake, "step", "(IJ)Z"), state_ref, (wake, "valid", "(Ljava/lang/Object;JJ)Z"), sig_ref]
            positions = [protected.index(x) for x in steps]
            test.assertEqual(positions, sorted(positions), (app_label, name, "AP recheck order"))
            calls = [*calls, *dv._iter_method_ops(dex, locked.code_off)[1]]
            if name != "iap2Send":
                calls.extend(dv._iter_method_ops(dex, m.code_off)[1])
        n_state = sum(1 for _, _, r in calls if r == state_ref)
        n_sig = sum(1 for _, _, r in calls if r == sig_ref)
        test.assertGreaterEqual(n_state, min_state, f"{app_label}: {name} must re-check ExistingApClient.state() inside lock")
        test.assertGreaterEqual(n_sig, min_sig, f"{app_label}: {name} must call signalPending() on concurrent READY/STOCK")


def _verify_decode_failure_hook_in_dex(test, dex_bytes):
    if str(ROOT / "toolchain/chain") not in sys.path:
        sys.path.insert(0, str(ROOT / "toolchain/chain"))
    import dalvik_verify as dv

    dex = verified_image(dex_bytes)
    cls_desc = "Lcom/daudio/app/dipo/telechips/CarPlayService;"
    test.assertIn(cls_desc, dex.classes)
    method = dex.classes[cls_desc].methods.get(("onNotifyDecodeFailure", "(I)V"))
    test.assertIsNotNone(method, "Missing CarPlayService.onNotifyDecodeFailure(I)V")
    off = method.code_off
    nreg, narg = struct.unpack_from("<2H", dex.data, off)
    count = struct.unpack_from("<I", dex.data, off + 12)[0]
    units = struct.unpack_from(f"<{count}H", dex.data, off + 16)
    test.assertEqual(narg, 2, "Expected (CarPlayService this, int error)")
    p0, p1 = nreg - 2, nreg - 1

    calls = dv._iter_method_ops(dex, off)[1]
    want = (
        "Lcom/ev6/cpwl/DanpungProjectionOwner;",
        "screenDecodeFailure",
        "(Lcom/daudio/app/dipo/telechips/CarPlayService;I)V",
    )
    old = (
        "Lcom/ev6/cpwl/DanpungProjectionOwner;",
        "screenDecodeFailure",
        "(Lcom/daudio/app/dipo/telechips/CarPlayService;)V",
    )
    matched = []
    for pc, kind, ref in calls:
        test.assertNotEqual(ref, old, "Legacy 1-arg screenDecodeFailure hook still present in candidate DEX")
        if ref == want:
            test.assertEqual(kind, "static", "Expected invoke-static for screenDecodeFailure")
            test.assertEqual(units[pc] & 0xFF, 0x71, "Expected 4-bit invoke-static (0x71) for screenDecodeFailure")
            arg_cnt = (units[pc] >> 12) & 0xF
            reg_c = units[pc + 2] & 0xF
            reg_d = (units[pc + 2] >> 4) & 0xF
            test.assertEqual(arg_cnt, 2)
            test.assertEqual((reg_c, reg_d), (p0, p1), "Expected invoke-static {p0, p1}")
            matched.append(pc)
    test.assertEqual(len(matched), 1, f"Expected exactly 1 2-arg screenDecodeFailure call, found {matched}")


def _chain_matches_archive(chain_dir, archive_path):
    if not archive_path:
        return True
    receipt_path = chain_dir / "chain-receipt.json"
    if not receipt_path.is_file():
        return False
    archive_sha = hashlib.sha256(Path(archive_path).read_bytes()).hexdigest()
    pkg = json.loads(receipt_path.read_bytes()).get("stages", {}).get("package", {})
    if pkg.get("install_zip_sha256") == archive_sha:
        return True
    for info in pkg.get("install_zips", {}).values():
        if isinstance(info, dict) and info.get("sha256") == archive_sha:
            return True
    return False


def screen_service(stub):
    return stub.replace("public CarPlayReturn connectCarPlay(", """
            public android.os.Handler mSendCommandHandler = new android.os.Handler();
            public int take, ui, keyFrame, result, untake;
            private int TccCarPlayNativeMethod_ChangeModeUntakeScreen(){untake++;return result;}
            private int TccCarPlayNativeMethod_ChangeModeTakeScreen(int priority,int a,int b){
                if(priority!=2 || a!=2 || b!=1)throw new AssertionError();
                take++;return result;
            }
            private int TccCarPlayNativeMethod_RequestUI(String url){
                if(!"".equals(url))throw new AssertionError();ui++;return result;
            }
            private int TccCarPlayNativeMethod_ForceKeyFrame(){keyFrame++;return result;}
            public CarPlayReturn connectCarPlay(""")


def check_hud_detail_filter(case):
    from .test_hud_media_observation import run_cluster_hud_tp_diagnostic_split_and_budget
    from .logd_archive_fixture import native_logd

    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        if archive:
            with zipfile.ZipFile(archive) as outer, zipfile.ZipFile(io.BytesIO(outer.read("packages/danpung.zip"))) as pkg:
                if "dp-manager/detailfilter.sh" in pkg.namelist():
                    for name in ("detailfilter.sh", "common.sh"):
                        (root / name).write_bytes(pkg.read("dp-manager/" + name))
                    shell = os.environ.get("MKSH") or shutil.which("mksh")
                    case.assertIsNotNone(shell, "이전 출고 필터를 실행할 mksh 필요")
                    run_cluster_hud_tp_diagnostic_split_and_budget(case, root / "detailfilter.sh", shell)
                    return
        run_cluster_hud_tp_diagnostic_split_and_budget(case, None, native_logd(root).prefix())


class CpLifecycleHistory(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from tools.build import ensure_wireless_host
        ensure_wireless_host()
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        # Driver javac calls use only the already compiled runtime classes. Keeping
        # fixture sources off their classpath prevents implicit stub recompilation.
        cls.out = Path(tmp.name) / "classes"
        cls.out.mkdir()
        source_dir = Path(tmp.name) / "src"
        stubs = dict(owner.STUBS)
        # These isolated media tests do not install a navigation writer.
        # MediaPopupTest exercises the real AA and CP receipt path.
        stubs["kr/danpung/DanpungStandard.java"] = (
            "package kr.danpung; final class DanpungStandard {"
            " static boolean mediaFocus(int role,long now){return false;} }"
        )
        stubs["com/ev6/cpwl/OwnerRegressionSuite.java"] = owner.TEST_MAIN_JAVA
        key = "com/tcc/iap2/IIap2Service.java"
        stubs[key] = stubs[key].replace("boolean Iap2SvcNowPlayingStart();", """boolean Iap2SvcNowPlayingStart();
            default boolean Iap2SvcTelephonyStartCallState(){return false;}
            default boolean Iap2SvcTelephonyStartUpdates(){return false;}""")
        key = "com/daudio/app/dipo/telechips/CarPlayService.java"
        stubs[key] = screen_service(stubs[key])
        paths = [owner.ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java", owner.OWNER_SRC, owner.DELETE_SRC, HERE / "CpLifecycleHistory.java", HERE / "CpScreenRecovery.java"]
        for name, body in stubs.items():
            path = source_dir / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(body, encoding="utf-8")
            paths.append(path)
        javac(["-encoding", "UTF-8", "-Xlint:none", "-d", cls.out, *paths],
                       check=True, timeout=90)

    def java(self, *args):
        # Parallel workers have private PID namespaces but share /tmp. Two
        # HotSpot VMs can otherwise lock the same hsperfdata/<pid> and write
        # a warning into the protocol on stdout. Keep exact output assertions.
        return subprocess.check_output([jdk("java"), "-XX:-UsePerfData", "-cp", self.out,
                                        "com.ev6.cpwl.CpLifecycleHistory", *args],
                                       text=True, timeout=30).strip()

    def build(self, test):
        out = self.out / (test + (".exe" if os.name == "nt" else ""))
        compile_host(HERE / (test + ".c"), out, screen=True)
        return out

    def test_cp20_two_phones_and_call_media_return(self):
        self.assertIn("observed resumed media passed", self.java("calls"))

    def test_cp22_no_frame_and_background_with_frame(self):
        reader = self.build("cp_first_frames")
        results = {}
        for case in ("complete", "stalled", "absent"):
            frames = subprocess.check_output([reader, case], text=True, timeout=10).strip()
            results[case] = self.java(case, frames)
        self.assertEqual(results["complete"], "frames=1 enter=1")
        self.assertEqual(results["stalled"], "frames=1 enter=0")
        self.assertEqual(results["absent"], "frames=0 enter=0",
                         "첫 영상이 전혀 수신되지 않은 경우 Activity 복구 요청을 보내면 안 된다")

    def test_cp25_two_automatic_stream_reopens(self):
        # The simulated sender does not resume without both real JNI dispatches.
        reader = self.build("cp_first_frames")
        response = subprocess.check_output(
            [jdk("java"), "-cp", self.out, "com.ev6.cpwl.CpScreenRecovery",
             str(self.out), str(reader)], text=True, timeout=30)
        self.assertIn("reopen=2 manual=0 key=0 audio=0", response)

    def test_cp32_repeated_attach_cancel_without_resource_growth(self):
        quiet, detail = (self.java("churn", setting) for setting in ("false", "true"))
        self.assertEqual(quiet, detail)
        self.assertIn("A=48 B=16 pending=0", quiet)
        if not sys.platform.startswith("linux"):
            self.skipTest("INCOMPLETE 네이티브 FD 추세에 Linux /proc/self/fd 필요")
        native = self.build("cp_history_trace")
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run([native, "churn"], cwd=tmp, check=True, timeout=20)

    def test_f01_decode_failure_error_code_filter(self):
        response = subprocess.check_output(
            [jdk("java"), "-cp", self.out, "com.ev6.cpwl.CpScreenRecovery",
             str(self.out), "decode-filter"],
            text=True,
            timeout=30,
        ).strip()
        self.assertIn("decode_filter=ok valid=1,2,3 rejected=0,-1,4,min,max", response)

        # Verify candidate HKMC_DiPO hook passes {p0, p1} -> screenDecodeFailure(CarPlayService, int).
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    _verify_decode_failure_hook_in_dex(self, dex_bytes)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                _verify_decode_failure_hook_in_dex(self, dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            # Standalone source-tree verification when no candidate archive/chain is provided.
            stage_src = (ROOT / "toolchain/chain/dex_stages.py").read_text(encoding="utf-8")
            self.assertIn('invoke("{p0, p1}", f"screenDecodeFailure({service}I)V")', stage_src)

    def test_f01_cold_boot_late_first_frame_auto_enter(self):
        response = subprocess.check_output(
            [jdk("java"), "-cp", self.out, "com.ev6.cpwl.CpScreenRecovery",
             str(self.out), "cold-boot-first-frame"],
            text=True,
            timeout=30,
        ).strip()
        self.assertIn("cold_boot_first_frame=ok cases=9", response)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    _verify_cold_boot_first_frame_in_dex(self, dex_bytes)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                _verify_cold_boot_first_frame_in_dex(self, dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            self.assertIn("frameTicket=WirelessPolicy.decide(763,0,0,0,0,0,0);", owner_src)
            self.assertEqual(owner_src.count("waitForFrame(o,svc,gen,facts,"), 2)
            self.assertIn("const FRAME_BUDGET: i32 = 36;",
                          (ROOT / "src/d-native/crates/d-wireless/src/cp_screen.rs").read_text(encoding="utf-8"))
            self.assertIn("Thread.yield();", owner_src)

    def test_f01_first_frame_retry_vehicle_interrupt_and_ownership_guard(self):
        response = subprocess.check_output(
            [jdk("java"), "-cp", self.out, "com.ev6.cpwl.CpScreenRecovery",
             str(self.out), "first-frame-retry-guard"],
            text=True,
            timeout=30,
        ).strip()
        self.assertIn("cold_boot_first_frame=ok cases=9", response)
        self.assertIn("first_frame_retry_guard=ok", response)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            ac_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlay;"
            self.assertIn(ac_cls, dex.classes)
            self.assertIn(("runEnter", "(Ljava/lang/Object;JZ)V"), dex.classes[ac_cls].methods)
            self.assertIn(("onScreenInterrupted", "()V"), dex.classes[ac_cls].methods)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    verify_dex(dex_bytes)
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
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            # It can share a declaration with the next stage.
            self.assertRegex(owner_src, r"(?m)^\s*static\s+final\s+int\s+STAGE_FIRST_FRAME_RETRY\s*=\s*5\s*[,;]")
            self.assertIn("AutoCarPlay.runEnter(service,gen,stage==AutoCarPlay.STAGE_FIRST_FRAME_RETRY);", owner_src)
            self.assertIn("AutoCarPlay.onScreenInterrupted();", owner_src)

    def test_f05_existing_ap_ready_race_wakeup(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                ROOT / "tests/wifi/android/ExistingApReadyRaceTest.java",
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), *([str(android_jar)] if android_jar else [])])
            out = subprocess.check_output(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.ExistingApReadyRaceTest"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("existing_ap_ready_race=ok roles=2,3,4", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for app_name in ("PhoneProjection", "Iap2ServerApp", "HKMC_DiPO"):
                    for _, dex_bytes in native_outputs(archive, inner, app_name):
                        _verify_existing_ap_race_in_dex(self, dex_bytes, app_name)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            for app_name in ("PhoneProjection", "Iap2ServerApp", "HKMC_DiPO"):
                dex_candidates = [
                    chain_dir / f"porter-fp/verify-neev/{app_name}.rebuilt.dex",
                    chain_dir / f"usbwifi-existing/{app_name}/{app_name}.dex",
                ]
                dex_path = next((p for p in dex_candidates if p.is_file()), None)
                if dex_path is not None:
                    _verify_existing_ap_race_in_dex(self, dex_path.read_bytes(), app_name)
                    verified_candidate = True

        if not verified_candidate:
            ap_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(
                encoding="utf-8"
            )
            for role, entry in ((2, "ppTurnOn"), (4, "dipoOwn")):
                self.assertIn(f"boolean {entry}(){{return requestAp({role});}}", ap_src)
            for name in ("requestAp", "iap2Send"):
                body = ap_src.split("boolean " + name + "(", 1)[1].split("\n    }", 1)[0]
                self.assertLess(body.index("ExistingApClient.state()"), body.index("return waitForAp(b,"))
            locked = ap_src.split("synchronized boolean waitForAp(", 1)[1].split("\n    }", 1)[0]
            positions = [locked.index(word) for word in (
                "wake.step(1,", "ExistingApClient.state()", "wake.valid(", "signalPending()")]
            self.assertEqual(positions, sorted(positions))

    def test_f05_existing_ap_service_swap_generation_isolation(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                ROOT / "tests/wifi/android/ExistingApReadyRaceTest.java",
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), *([str(android_jar)] if android_jar else [])])
            out = subprocess.check_output(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.ExistingApReadyRaceTest", "service-swap"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("existing_ap_service_swap=ok roles=2,3,4", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_swap_dex(dex_bytes, app_label):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            cls_desc = "Lkr/danpung/usbexisting/DanpungExistingAp;"
            self.assertIn(cls_desc, dex.classes, f"{app_label}: missing DanpungExistingAp")
            self.assertIn("Lkr/danpung/usbexisting/DanpungExistingAp$ServiceBinding;", dex.classes,
                          f"{app_label}: missing ServiceBinding")
            self.assertIn(
                ("snapshotBinding", "(ILjava/lang/Object;)Lkr/danpung/usbexisting/DanpungExistingAp$ServiceBinding;"),
                dex.classes[cls_desc].methods,
                f"{app_label}: missing snapshotBinding",
            )

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for app_name in ("PhoneProjection", "Iap2ServerApp", "HKMC_DiPO"):
                    for _, dex_bytes in native_outputs(archive, inner, app_name):
                        verify_swap_dex(dex_bytes, app_name)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            for app_name in ("PhoneProjection", "Iap2ServerApp", "HKMC_DiPO"):
                dex_candidates = [
                    chain_dir / f"porter-fp/verify-neev/{app_name}.rebuilt.dex",
                    chain_dir / f"usbwifi-existing/{app_name}/{app_name}.dex",
                ]
                dex_path = next((p for p in dex_candidates if p.is_file()), None)
                if dex_path is not None:
                    verify_swap_dex(dex_path.read_bytes(), app_name)
                    verified_candidate = True

        if not verified_candidate:
            ap_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(
                encoding="utf-8"
            )
            self.assertIn("snapshotBinding(", ap_src)
            self.assertIn("bindingCurrentLocked(", ap_src)

    def test_cp20_comp5_rearm_and_post_loop_call_state_hangup(self):
        driver = """\
package com.ev6.cpwl;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

public final class U1CallStateTest {
    static final class TrackingIap2 implements com.tcc.iap2.IIap2Service {
        int callState, callUpdates, nowPlaying;
        int lose;
        public boolean Iap2SvcTelephonyStartCallState() {
            callState++;
            if (lose == 1) Bridge.sUsb = true;
            if (lose == 2) DanpungProjectionOwner.current = null;
            if (lose == 3) Bridge.sIap2 = new TrackingIap2();
            return true;
        }
        public boolean Iap2SvcTelephonyStartUpdates() { callUpdates++; return true; }
        public boolean Iap2SvcNowPlayingStart() { nowPlaying++; return true; }
    }
    /** Mirrors stock HKMC_DiPO service/q + CallerList (q/a) + DipoService.a(KEYCODE_CALL) routing. */
    static final class StockCallerListHandler {
        final Map<String, Integer> callerStatus = new HashMap<String, Integer>();
        final List<String> events = new ArrayList<String>();
        String currentUuid = "";
        public void a(String num, String uuid) {
            events.add("id:" + num + ":" + uuid);
            currentUuid = uuid == null ? "" : uuid;
            if (!currentUuid.isEmpty() && !callerStatus.containsKey(currentUuid)) {
                callerStatus.put(currentUuid, Integer.valueOf(0));
            }
        }
        public void m(String name) { events.add("name:" + name); }
        public void s(int iap2Status) {
            events.add("status:" + iap2Status);
            if (currentUuid.isEmpty()) return;
            if (iap2Status == 0) {
                callerStatus.remove(currentUuid);
                currentUuid = "";
            } else if (iap2Status == 4) {
                callerStatus.put(currentUuid, Integer.valueOf(1)); // Active -> Drop
            } else if (iap2Status == 5) {
                callerStatus.put(currentUuid, Integer.valueOf(2)); // Holding -> HookSwitch
            }
        }
        public void aM(int dir) { events.add("dir:" + dir); }
        String callButtonAction() {
            Integer st = currentUuid.isEmpty() ? null : callerStatus.get(currentUuid);
            return (st != null && st.intValue() == 1) ? "Drop" : "HookSwitch";
        }
    }
    public static void main(String[] args) {
        // The first Binder call can replace the service or retire its owner.
        String stale = "";
        for (int lose = 1; lose <= 3; ++lose) {
            reset(false);
            TrackingIap2 old = new TrackingIap2();
            old.lose = lose;
            Bridge.sIap2 = old;
            Bridge.sSession = true;
            Bridge.sAddr = A;
            publishSession(A, IDA);
            advance(500L);
            check(old.callState == 1, "did not enter Binder " + lose);
            if (old.callUpdates != 0) stale += " " + lose;
            if (lose == 3) {
                TrackingIap2 replacement = (TrackingIap2) Bridge.sIap2;
                advance(1000L);
                check(replacement.callState == 1 && replacement.callUpdates == 1,
                        "new Binder must receive both subscriptions exactly once");
                check(old.callUpdates == 0, "retry used replaced Binder");
            }
        }
        check(stale.isEmpty(), "retired phone subscribed to updates after state" + stale);
        // Both branches of publish must subscribe once after confirmation.
        // Include remote acceptance with a lost reply and the retry after a
        // refusal. A repeated tap must never post duplicate subscriptions.
        for (boolean accepted : new boolean[]{false, true}) {
            reset(true);
            TrackingIap2 listener = new TrackingIap2();
            Bridge.sIap2 = listener;
            Bridge.sSession = true;
            Bridge.sAddr = A;
            startUnactivated(A, IDA);
            pp.failNextStatus3 = true;
            pp.acceptBeforeFailStatus3 = accepted;
            dipo.active = true;
            DanpungProjectionOwner.status(cp, 1);
            drain();
            advance(500L);
            check(!owner().status3Confirmed() && pp.status3Calls == 1, "missing uncertain publish");
            check(listener.callState == 0 && listener.callUpdates == 0 && listener.nowPlaying == 0,
                    "unconfirmed publication armed phone services");
            DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
            drain();
            check(owner().status3Confirmed() && pp.status3Calls == (accepted ? 1 : 2)
                    && pp.readyCalls == 1 && countEvent("A/0=3") == 1, "confirmation branch " + accepted);
            DanpungProjectionOwner.actions.connectPP(1, A, IDA, 1);
            drain();
            advance(500L);
            check(listener.callState == 1 && listener.callUpdates == 1 && listener.nowPlaying == 1,
                    "subscription after reconciliation " + accepted);
        }
        // 1. Wireless comp=4 -> comp=5 callIdentified(0) re-arms CallState, CallUpdates, and NowPlaying.
        reset(false);
        TrackingIap2 iap2 = new TrackingIap2();
        Bridge.sIap2 = iap2;
        Bridge.sSession = true;
        Bridge.sAddr = A;
        Bridge.sCpClient = false;
        publishSession(A, IDA);
        advance(500L);
        check(iap2.callState == 1 && iap2.callUpdates == 1 && iap2.nowPlaying == 1,
                "comp=4 initial phone subscriptions");
        // Phone title arrived on comp=4 (sets nowTitleGen=gen); comp=5 MUST still re-subscribe!
        DanpungProjectionOwner.hudPhoneTitle(new Object(), "comp4-song", 2);
        Bridge.sCpClient = true;
        Bridge.sSession = false; // comp=4 BT SPP closed after comp=5 Wi-Fi TCP connected
        DanpungProjectionOwner.callIdentified(0);
        advance(500L);
        check(iap2.callState == 2 && iap2.callUpdates == 2 && iap2.nowPlaying == 2,
                "comp=5 callIdentified(0) must re-arm Call + NowPlaying in same ownerGen");

        // 2. Post-loop CallStateUpdate: CallUUID (id=4) before Status=4 (id=2) while prior status was 0.
        StockCallerListHandler h = new StockCallerListHandler();
        DanpungProjectionOwner.onCpCallStateNoti(h, "01012345678", "Caller1", 4, 1, "uuid-1", 0x1f);
        check("Drop".equals(h.callButtonAction()), "active 1:1 call must route Call button to Drop (hangup)");
        check(h.events.size() == 4 && "id:01012345678:uuid-1".equals(h.events.get(0))
                && "status:4".equals(h.events.get(2)), "exact post-loop stock callback order");

        // 3. Status-only delta (Status=5 Holding -> HookSwitch, then Status=4 Active -> Drop, then Status=0 Disconnected).
        h.events.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h, "01012345678", "Caller1", 5, 1, "uuid-1", 0x04);
        check("HookSwitch".equals(h.callButtonAction()), "held call keeps stock HookSwitch resume");
        check(h.events.size() == 2 && "id:01012345678:uuid-1".equals(h.events.get(0))
                && "status:5".equals(h.events.get(1)), "single-call delta re-selects sole call and dispatches only changed field");

        h.events.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h, "01012345678", "Caller1", 4, 1, "uuid-1", 0x04);
        check("Drop".equals(h.callButtonAction()), "resumed active call routes Call button to Drop");

        h.events.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h, "01012345678", "Caller1", 0, 1, "uuid-1", 0x04);
        check(h.callerStatus.isEmpty() && h.currentUuid.isEmpty(), "delta status=0 clears CallerList on hangup");

        // 4. Second call after hangup (previous bD=0): post-loop dispatch receives Status=4, NOT premature s(0)!
        h.events.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h, "01099998888", "Caller2", 4, 0, "uuid-2", 0x1f);
        check("Drop".equals(h.callButtonAction()), "new call after prior status=0 must stay Active -> Drop");
        System.out.println("u1_call_state_hangup=ok");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            src = work / "com/ev6/cpwl/U1CallStateTest.java"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text(driver, encoding="utf-8", newline="\n")
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", "-cp", str(self.out), "-d", str(work), str(src)],
                check=True,
                timeout=60,
            )
            cp = os.pathsep.join([str(work), str(self.out)])
            out = subprocess.check_output(
                [jdk("java"), "-cp", cp, "com.ev6.cpwl.U1CallStateTest"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("u1_call_state_hangup=ok", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_u1_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            import dalvik_verify as dv
            dex = verified_image(dex_bytes)
            ed_cls = "Lcom/daudio/app/dipo/e/d;"
            self.assertIn(ed_cls, dex.classes)
            m = dex.classes[ed_cls].methods.get(("a", "(ILcom/tcc/iap2/Iap2NotiMsg;)V"))
            self.assertIsNotNone(m, "Missing e/d.a(I, Iap2NotiMsg)V")
            calls = dv._iter_method_ops(dex, m.code_off)[1]
            want = (
                "Lcom/ev6/cpwl/DanpungProjectionOwner;",
                "onCpCallStateNoti",
                "(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;IILjava/lang/String;I)V",
            )
            self.assertTrue(any(r == want for _, _, r in calls), "Missing post-loop onCpCallStateNoti call in e/d.a")
            self.assertFalse(
                any(r == ("Lcom/daudio/app/dipo/e/q;", "s", "(I)V") for _, _, r in calls),
                "Legacy mid-loop e/q.s(I)V call must be removed from e/d.a",
            )
            owner_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner;"
            # The generation-bound CP rearm replaced the no-argument helper.
            # Verify both entry paths and the actual resubscription worker.
            watch = owner_cls[:-1] + "$PhoneWatch;"

            def references(owner, name, proto):
                method = dex.classes[owner].methods[(name, proto)]
                self.assertGreater(method.code_off, 0)
                return [ref for _, _, ref in dv._iter_method_ops(dex, method.code_off)[1]]

            arm = (owner_cls, "armPhoneServices", "(J)V")
            self.assertIn(arm, references(owner_cls, "callIdentified", "(I)V"))
            _verify_phone_rearm(self, dex, dv, arm)
            armed = references(*arm)
            self.assertIn(("Lkr/danpung/usbexisting/WirelessPolicy;", "decide", "(IIIIIJJ)I"), armed)
            self.assertEqual(armed.count((watch, "post", "(III)V")), 2)
            self.assertIn(("Landroid/os/Handler;", "postDelayed", "(Ljava/lang/Runnable;J)Z"),
                          references(watch, "post", "(III)V"))
            run = references(watch, "run", "()V")
            self.assertIn((owner_cls, "subscribe", "(Ljava/lang/Object;Ljava/lang/String;)I"), run)
            self.assertGreaterEqual(run.count((watch, "result", "(IILjava/lang/Object;)I")), 2)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    verify_u1_dex(dex_bytes)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_u1_dex(dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            stage_src = (ROOT / "toolchain/chain/dex_stages.py").read_text(encoding="utf-8")
            self.assertIn("patch_call_state_post_loop", stage_src)
            self.assertIn("onCpCallStateNoti(", stage_src)

    def test_cp20_empty_intermediate_title_preserves_manual_skip_popup(self):
        driver = """\
package com.ev6.cpwl;
import android.os.SystemClock;
import android.os.SystemProperties;
import kr.danpung.DanpungMediaPopup;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

public final class U2MediaSkipTest {
    public static void main(String[] args) {
        reset(true);
        publishSession(A, IDA);
        Object dipoSvc = new Object();
        SystemProperties.set("persist.danpung.media.autopopup", "0");
        SystemClock.T = 50000L;
        DanpungMediaPopup.cpReset();

        // Baseline first track -> no popup.
        check(!DanpungMediaPopup.cpTitle("song1", 2, false, true, 1), "initial baseline");

        // 1. Remote NEXT -> transient empty "" -> "song2": both hudPhoneTitle and cpTitle succeed!
        DanpungProjectionOwner.hudRemoteBegin(dipoSvc, "song1", 3);
        Thread[] w = bindHudWorkers();
        DanpungProjectionOwner.hudNextEnd(dipoSvc, true);
        hudResults(w, 0, 0);
        SystemClock.T += 50;
        boolean confBlank = DanpungProjectionOwner.hudPhoneTitle(dipoSvc, "", 2);
        check(!confBlank, "transient empty must not confirm yet");
        check(!DanpungMediaPopup.cpTitle("", 2, confBlank, true, 1), "transient empty suppresses popup");
        SystemClock.T += 100;
        boolean confNext = DanpungProjectionOwner.hudPhoneTitle(dipoSvc, "song2", 2);
        check(confNext, "hudPhoneTitle must remain armed across transient empty");
        check(DanpungMediaPopup.cpTitle("song2", 2, confNext, true, 1), "cluster popup fires on song2");

        // 2. Physical SWRC NEXT -> transient empty "" -> "song3" (even if confirmed=false).
        DanpungMediaPopup.cpPhysicalKey(false);
        SystemClock.T += 50;
        check(!DanpungMediaPopup.cpTitle("", 2, false, true, 1), "empty after physical key");
        SystemClock.T += 100;
        check(DanpungMediaPopup.cpTitle("song3", 2, false, true, 1), "physical key preserved across empty");

        // 3. Rapid double-skip while DipoService.mTitleName is transiently "".
        DanpungProjectionOwner.hudRemoteBegin(dipoSvc, "song3", 3);
        hudResults(bindHudWorkers(), 0, 0);
        DanpungProjectionOwner.hudNextEnd(dipoSvc, true);
        check(!DanpungProjectionOwner.hudPhoneTitle(dipoSvc, "", 2), "first blank");
        DanpungProjectionOwner.hudRemoteBegin(dipoSvc, "", 3);
        Thread[] w2 = bindHudWorkers();
        DanpungProjectionOwner.hudNextEnd(dipoSvc, true);
        hudResults(w2, 0, 0);
        check(DanpungProjectionOwner.hudPhoneTitle(dipoSvc, "song4", 2), "rapid double-skip keeps prior baseline");
        check(DanpungMediaPopup.cpTitle("song4", 2, true, true, 1), "popup fires on song4");

        // 4. Pause/resume "song4" -> "" -> "song4" without key stays false.
        SystemClock.T += 100;
        check(!DanpungMediaPopup.cpTitle("", 2, false, true, 2), "pause blank");
        SystemClock.T += 100;
        check(!DanpungMediaPopup.cpTitle("song4", 2, false, true, 1), "resume same song stays silent");

        // 5. Physical key when CP.title == null -> first real track shows popup!
        DanpungMediaPopup.cpReset();
        SystemClock.T += 500;
        DanpungMediaPopup.cpPhysicalKey(false);
        SystemClock.T += 100;
        check(DanpungMediaPopup.cpTitle("song5", 2, false, true, 1), "physical key works even when CP.title == null");

        System.out.println("u2_empty_title_skip_popup=ok");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            # Extend SystemProperties stub with getInt(String, int) for DanpungMediaPopup & DanpungLog.
            sp = work / "android/os/SystemProperties.java"
            sp.parent.mkdir(parents=True, exist_ok=True)
            sp.write_text(
                owner.STUBS["android/os/SystemProperties.java"].replace(
                    "public static void reset()",
                    "public static String get(String k, String d) { String v = props.get(k); return v == null ? d : v; }\n"
                    "    public static int getInt(String k, int d) { try { return Integer.parseInt(get(k)); } catch (Exception e) { return d; } }\n"
                    "    public static void reset()",
                ),
                encoding="utf-8",
                newline="\n",
            )
            src = work / "com/ev6/cpwl/U2MediaSkipTest.java"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text(driver, encoding="utf-8", newline="\n")
            javac(
                [
                    "-encoding", "UTF-8", "-Xlint:none", "-cp", str(self.out),
                    "-d", str(work),
                    str(sp),
                    str(ROOT / "tests/lanes/stubs/android/os/FileObserver.java"),
                    str(ROOT / "src/kr-lanes/NativeFiles.java"),
                    str(ROOT / "src/kr-lanes/DLanesBridge.java"),
                    str(ROOT / "src/kr-lanes/DanpungLog.java"),
                    str(ROOT / "src/kr-lanes/DanpungSnapshot.java"),
                    str(ROOT / "src/kr-lanes/DanpungMediaPopup.java"),
                    str(src),
                ],
                check=True,
                timeout=60,
            )
            cp = os.pathsep.join([str(work), str(self.out)])
            out = subprocess.check_output(
                [jdk("java"), "-cp", cp, "com.ev6.cpwl.U2MediaSkipTest"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("u2_empty_title_skip_popup=ok", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_u2_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            mp_cls = "Lkr/danpung/DanpungMediaPopup;"
            self.assertIn(mp_cls, dex.classes)
            self.assertIn(("isSameTitle", "(Ljava/lang/String;)Z"), dex.classes[mp_cls].methods)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    verify_u2_dex(dex_bytes)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/HKMC_DiPO.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_DiPO/HKMC_DiPO.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_u2_dex(dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            mp_src = (ROOT / "src/kr-lanes/DanpungMediaPopup.java").read_text(encoding="utf-8")
            self.assertIn("lastNonEmptyTitle", mp_src)
            self.assertIn("isSameTitle(", mp_src)

    def test_cp20_multi_call_uuid_isolation_and_post_drop_end_guard(self):
        driver = """\
package com.ev6.cpwl;
import java.util.*;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

public final class CallCrossIsolationTest {
    public static final class CrossHandler {
        final LinkedHashMap<String, Integer> calls = new LinkedHashMap<String, Integer>();
        final LinkedHashMap<String, String> numbers = new LinkedHashMap<String, String>();
        final LinkedHashMap<String, String> names = new LinkedHashMap<String, String>();
        final ArrayList<String> log = new ArrayList<String>();
        String target = "";

        Runnable afterSelect;
        public void a(String number, String id) {
            target = id;
            numbers.put(id, number);
            log.add("a:" + id + ":" + number);
            Runnable next = afterSelect;
            afterSelect = null;
            if (next != null) next.run();
        }
        public void m(String name) {
            names.put(target, name);
            log.add("m:" + target + ":" + name);
        }
        public void s(int state) {
            log.add("s:" + target + ":" + state);
            if (state == 0 || state == 6) {
                calls.remove(target);
                target = calls.isEmpty() ? "" : calls.keySet().iterator().next();
            } else {
                calls.put(target, Integer.valueOf(state));
            }
        }
        public void aM(int dir) { log.add("d:" + target + ":" + dir); }
    }

    public static void main(String[] args) {
        // Case 1: A active -> B held -> A name-only update (stale B num/status) must NOT leak B's number or Held(5) to A!
        CrossHandler h1 = new CrossHandler();
        DanpungProjectionOwner.onCpCallStateNoti(h1, "010-1111", "Alice", 4, 1, "A", 0x1f);
        DanpungProjectionOwner.onCpCallStateNoti(h1, "010-2222", "Bob", 5, 1, "B", 0x1f);
        h1.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h1, "010-2222", "AliceNew", 5, 1, "A", 0x12);
        check(Integer.valueOf(4).equals(h1.calls.get("A")), "A must stay Active(4), not Held(5)");
        check("010-1111".equals(h1.numbers.get("A")), "A must keep its own number, not B's");
        check("AliceNew".equals(h1.names.get("A")), "A name updated");
        check(h1.log.size() == 2 && "a:A:010-1111".equals(h1.log.get(0)) && "m:A:AliceNew".equals(h1.log.get(1)),
                "name-only delta must not dispatch status/dir: " + h1.log);

        // Case 2: A active -> B held -> A status-only update (stale B num/name) must NOT leak B's name/number!
        h1.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h1, "010-2222", "Bob", 4, 0, "A", 0x14);
        check("010-1111".equals(h1.numbers.get("A")) && "AliceNew".equals(h1.names.get("A")),
                "status-only delta must keep A's own number/name");
        check(h1.log.size() == 2 && "a:A:010-1111".equals(h1.log.get(0)) && "s:A:4".equals(h1.log.get(1)),
                "status-only delta must not dispatch name/dir: " + h1.log);

        // Case 3: B held -> A active -> A ends (uuid=A, status=6) -> UUID-less End repeat MUST NOT drop held B!
        CrossHandler h2 = new CrossHandler();
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-2222", "Bob", 5, 1, "B", 0x1f);
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-1111", "Alice", 4, 1, "A", 0x1f);
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-1111", "Alice", 6, 1, "A", 0x14);
        check(!h2.calls.containsKey("A") && Integer.valueOf(5).equals(h2.calls.get("B")), "A ended, B remains held");
        h2.log.clear();
        // Stock parser bE still holds stale "A" when UUID-less Status=6 repeats!
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-1111", "Alice", 6, 1, "A", 0x04);
        check(h2.log.isEmpty() && Integer.valueOf(5).equals(h2.calls.get("B")),
                "post-drop UUID-less end repeat must emit 0 callbacks and preserve held B");

        // Case 4: Once B explicitly resumes with uuid=B, a single-call UUID-less Status=6 cleanly ends B,
        // and a duplicate UUID-less Status=6 emits 0 callbacks.
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-1111", "Alice", 4, 1, "B", 0x14);
        check("010-2222".equals(h2.numbers.get("B")) && Integer.valueOf(4).equals(h2.calls.get("B")),
                "B resumes cleanly with its own number");
        h2.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-9999", "Stale", 6, 1, "StaleId", 0x04);
        check(h2.calls.isEmpty() && h2.log.size() == 2 && "a:B:010-2222".equals(h2.log.get(0)) && "s:B:6".equals(h2.log.get(1)),
                "unambiguous sole-call UUID-less end cleanly drops B: " + h2.log);
        h2.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h2, "010-9999", "Stale", 6, 1, "B", 0x04);
        check(h2.log.isEmpty(), "duplicate UUID-less end after empty liveCalls emits 0 callbacks");

        // Case 5: Two live calls + UUID-less update -> ambiguous -> 0 callbacks!
        CrossHandler h3 = new CrossHandler();
        DanpungProjectionOwner.onCpCallStateNoti(h3, "010-1111", "A", 4, 1, "A", 0x1f);
        DanpungProjectionOwner.onCpCallStateNoti(h3, "010-2222", "B", 5, 1, "B", 0x1f);
        h3.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h3, "010-2222", "B", 6, 1, "B", 0x04);
        check(h3.log.isEmpty() && h3.calls.size() == 2, "ambiguous multi-call UUID-less update emits 0 callbacks");

        // Case 6: New UUID never given 0x1 remoteId uses "" (never another call's stale bC).
        h3.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h3, "010-2222", "Bob", 4, 1, "C", 0x14);
        check("".equals(h3.numbers.get("C")) && h3.log.size() == 2 && "a:C:".equals(h3.log.get(0)),
                "new UUID without 0x1 must not inherit stale remoteId: " + h3.log);

        // Case 7: Session end clears per-UUID cache.
        CrossHandler h4 = new CrossHandler();
        DanpungProjectionOwner.onCpCallStateNoti(h4, "010-1111", "A", 4, 1, "A", 0x1f);
        DanpungProjectionOwner.resetCallStateCache();
        h4.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(h4, "010-1111", "A", 6, 1, "A", 0x04);
        check(h4.log.isEmpty(), "resetCallStateCache clears live call cache across session end");

        // Ending A may immediately select B in the stock handler. Do not write A's direction to B.
        CrossHandler paired = new CrossHandler();
        DanpungProjectionOwner.onCpCallStateNoti(paired, "1", "held", 5, 0, "B", 31);
        DanpungProjectionOwner.onCpCallStateNoti(paired, "2", "live", 4, 1, "A", 31);
        paired.log.clear();
        DanpungProjectionOwner.onCpCallStateNoti(paired, null, null, 6, 1, "A", 28);
        boolean endOk = !paired.log.contains("d:B:1");
        // The stock selector can synchronously publish a different call or clear the session.
        final CrossHandler nested = new CrossHandler();
        nested.afterSelect = new Runnable() {
            public void run() {
                DanpungProjectionOwner.onCpCallStateNoti(nested, "2", "second", 5, 0, "B", 31);
            }
        };
        DanpungProjectionOwner.onCpCallStateNoti(nested, "1", "first", 4, 1, "A", 31);
        boolean nestedOk = "first".equals(nested.names.get("A")) && "second".equals(nested.names.get("B"))
                && Integer.valueOf(4).equals(nested.calls.get("A")) && Integer.valueOf(5).equals(nested.calls.get("B"));
        CrossHandler closed = new CrossHandler();
        closed.afterSelect = new Runnable() {
            public void run() { DanpungProjectionOwner.resetCallStateCache(); }
        };
        DanpungProjectionOwner.onCpCallStateNoti(closed, "1", "late", 4, 1, "A", 31);
        check(endOk && nestedOk && closed.log.size()==1, "end="+paired.log+" nested="+nested.log+" reset="+closed.log);
        System.out.println("p1_1_call_cross_isolation=ok cases=10");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            src = work / "com/ev6/cpwl/CallCrossIsolationTest.java"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text(driver, encoding="utf-8", newline="\n")
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", "-cp", str(self.out), "-d", str(work), str(src)],
                check=True,
                timeout=60,
            )
            cp = os.pathsep.join([str(work), str(self.out)])
            out = subprocess.check_output(
                [jdk("java"), "-cp", cp, "com.ev6.cpwl.CallCrossIsolationTest"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("p1_1_call_cross_isolation=ok cases=10", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            self.assertIn("Lcom/ev6/cpwl/DanpungProjectionOwner$CallEntry;", dex.classes)
            self.assertIn(("resetCallStateCache", "()V"), dex.classes["Lcom/ev6/cpwl/DanpungProjectionOwner;"].methods)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    verify_dex(dex_bytes)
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
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            self.assertIn("class CallEntry", owner_src)
            self.assertIn("resetCallStateCache()", owner_src)

    def test_cp20_media_popup_focus_return_and_blank_auto_advance_guard(self):
        driver = """\
package com.ev6.cpwl;
import android.os.SystemClock;
import android.os.SystemProperties;
import kr.danpung.DanpungMediaPopup;
import static com.ev6.cpwl.OwnerRegressionSuite.*;

public final class P21MediaPopupGuardTest {
    public static void main(String[] args) {
        // 1. Focus-return one-shot for auto=0 and auto=1, with and without transient blank.
        for (int autoFlag = 0; autoFlag <= 1; autoFlag++) {
            SystemProperties.set("persist.danpung.media.autopopup", String.valueOf(autoFlag));
            for (boolean withBlank : new boolean[]{false, true}) {
                DanpungMediaPopup.cpReset();
                SystemClock.T = 10000L;
                check(!DanpungMediaPopup.cpTitle("songA", 2, false, true, 1), "baseline");
                DanpungMediaPopup.cpPhysicalKey(false);
                SystemClock.T += 30L;
                if (withBlank) {
                    check(!DanpungMediaPopup.cpTitle("", 2, false, false, 1), "blank while inactive");
                    SystemClock.T += 20L;
                }
                check(!DanpungMediaPopup.cpTitle("songB", 2, false, false, 1), "new title while focus lost");
                SystemClock.T += 100L;
                check(DanpungMediaPopup.cpTitle("songB", 2, false, true, 1), "one-shot popup on focus return");
                SystemClock.T += 50L;
                check(!DanpungMediaPopup.cpTitle("songB", 2, false, true, 1), "second delivery stays silent");
            }
        }
        // 2. Auto-advance across transient "" (99.9s -> 0s -> "" -> songB): auto=0 -> false, auto=1 -> true.
        for (int autoFlag = 0; autoFlag <= 1; autoFlag++) {
            SystemProperties.set("persist.danpung.media.autopopup", String.valueOf(autoFlag));
            DanpungMediaPopup.cpReset();
            SystemClock.T = 50000L;
            check(!DanpungMediaPopup.cpTitle("autoA", 2, false, true, 1), "auto baseline");
            DanpungMediaPopup.cpDuration(100000);
            DanpungMediaPopup.cpPosition(99900);
            SystemClock.T += 100L;
            DanpungMediaPopup.cpPosition(0);
            SystemClock.T += 50L;
            check(!DanpungMediaPopup.cpTitle("", 2, false, true, 1), "transient blank");
            SystemClock.T += 50L;
            boolean fired = DanpungMediaPopup.cpTitle("autoB", 2, false, true, 1);
            check(fired == (autoFlag == 1), "blank auto-advance auto=" + autoFlag + " fired=" + fired);
        }
        System.out.println("p2_1_media_focus_and_blank_auto=ok");
    }
}
"""
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            sp = work / "android/os/SystemProperties.java"
            sp.parent.mkdir(parents=True, exist_ok=True)
            sp.write_text(
                owner.STUBS["android/os/SystemProperties.java"].replace(
                    "public static void reset()",
                    "public static String get(String k, String d) { String v = props.get(k); return v == null ? d : v; }\n"
                    "    public static int getInt(String k, int d) { try { return Integer.parseInt(get(k)); } catch (Exception e) { return d; } }\n"
                    "    public static void reset()",
                ),
                encoding="utf-8",
                newline="\n",
            )
            src = work / "com/ev6/cpwl/P21MediaPopupGuardTest.java"
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_text(driver, encoding="utf-8", newline="\n")
            javac(
                [
                    "-encoding", "UTF-8", "-Xlint:none", "-cp", str(self.out),
                    "-d", str(work),
                    str(sp),
                    str(ROOT / "tests/lanes/stubs/android/os/FileObserver.java"),
                    str(ROOT / "src/kr-lanes/NativeFiles.java"),
                    str(ROOT / "src/kr-lanes/DLanesBridge.java"),
                    str(ROOT / "src/kr-lanes/DanpungLog.java"),
                    str(ROOT / "src/kr-lanes/DanpungSnapshot.java"),
                    str(ROOT / "src/kr-lanes/DanpungMediaPopup.java"),
                    str(src),
                ],
                check=True,
                timeout=60,
            )
            cp = os.pathsep.join([str(work), str(self.out)])
            out = subprocess.check_output(
                [jdk("java"), "-cp", cp, "com.ev6.cpwl.P21MediaPopupGuardTest"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("p2_1_media_focus_and_blank_auto=ok", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False
        def verify_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            mp_cls = "Lkr/danpung/DanpungMediaPopup;"
            self.assertIn(mp_cls, dex.classes)
            self.assertIn(("mediaState", "[I"), dex.classes[mp_cls].fields)
            import dalvik_verify as dv
            policy = "Lkr/danpung/usbexisting/WirelessPolicy;"
            # Check both the title handler and the exact delegate in the restored DEX.
            def calls(cls, name, proto):
                body = dex.classes[cls].methods[(name, proto)]
                return [ref for _, _, ref in dv._iter_method_ops(dex, body.code_off)[1]]

            step = "(IIIIJJ)I"
            signature = "(IIII[IJJ)J"
            self.assertIn((mp_cls, "step", step), calls(mp_cls, "onTitle", "(ILjava/lang/String;IIIJJ)I"))
            self.assertIn((policy, "evaluate", signature), calls(mp_cls, "step", step))
            self.assertIn((policy, "nativeEvaluate", signature), calls(policy, "evaluate", signature))
            self.assertTrue(dex.classes[policy].methods[("nativeEvaluate", signature)].access_flags & 0x100)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    verify_dex(dex_bytes)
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
            mp_src = (ROOT / "src/kr-lanes/DanpungMediaPopup.java").read_text(encoding="utf-8")
            self.assertIn("WirelessPolicy.evaluate(", mp_src)
            self.assertIn("mediaState", mp_src)

        check_hud_detail_filter(self)

    def test_f01_wireless_initial_enter_owner_switch_guard(self):
        response = subprocess.check_output(
            [jdk("java"), "-cp", self.out, "com.ev6.cpwl.CpScreenRecovery",
             str(self.out), "owner-switch-enter-guard"],
            text=True,
            timeout=30,
        ).strip()
        self.assertIn("wireless_initial_enter_owner_switch=ok screens=0,1,2", response)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            import dalvik_verify as dv
            dex = verified_image(dex_bytes)
            ac_cls = "Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlay;"
            m = dex.classes[ac_cls].methods.get(("runEnter", "(Ljava/lang/Object;JZ)V"))
            self.assertIsNotNone(m)
            calls = dv._iter_method_ops(dex, m.code_off)[1]
            owner_gen_calls = [pc for pc, _, r in calls if r == ("Lcom/ev6/cpwl/DanpungProjectionOwner$AutoCarPlay;", "ownerGeneration", "()J")]
            self.assertGreaterEqual(len(owner_gen_calls), 2, "runEnter must verify ownerGeneration before ownsScreen AND inside lock")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "HKMC_DiPO"):
                    verify_dex(dex_bytes)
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
            owner_src = (ROOT / "src/kr-projection-owner/DanpungProjectionOwner.java").read_text(encoding="utf-8")
            self.assertIn("decide(763,1,frameTicket,facts,0,ownerGeneration(),ownerGen)", owner_src)
            self.assertIn("decide(763,3,frameTicket,facts,mode,ownerGeneration(),ownerGen)", owner_src)

    def test_f05_existing_ap_iap2_full_queue_bounded_retry(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                ROOT / "tests/wifi/android/ExistingApReadyRaceTest.java",
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / "stubs" / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=60,
            )
            run_cp = os.pathsep.join([str(classes), str(android_jar)]) if android_jar is not None else str(classes)
            out = subprocess.check_output(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.ExistingApReadyRaceTest", "iap2-full-queue"],
                text=True,
                timeout=30,
            ).strip()
            self.assertIn("existing_ap_iap2_full_queue=ok", out)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_dex(dex_bytes):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            cls_desc = "Lkr/danpung/usbexisting/DanpungExistingAp;"
            self.assertIn(cls_desc, dex.classes)
            self.assertIn(("scheduleIapRetryLocked", "(Ljava/lang/Object;JJI)V"), dex.classes[cls_desc].methods)
            self.assertIn(("tryOfferIap12", "(Ljava/lang/Object;)Z"), dex.classes[cls_desc].methods)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for _, dex_bytes in native_outputs(archive, inner, "Iap2ServerApp"):
                    verify_dex(dex_bytes)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_candidates = [
                chain_dir / "porter-fp/verify-neev/Iap2ServerApp.rebuilt.dex",
                chain_dir / "usbwifi-existing/Iap2ServerApp/Iap2ServerApp.dex",
            ]
            dex_path = next((p for p in dex_candidates if p.is_file()), None)
            if dex_path is not None:
                verify_dex(dex_path.read_bytes())
                verified_candidate = True

        if not verified_candidate:
            ap_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(encoding="utf-8")
            self.assertIn("scheduleIapRetryLocked", ap_src)
            self.assertIn("tryOfferIap12", ap_src)

    def test_cp15_live_aa_empty_slot_wireless_cp_switch(self):
        sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
        jar_candidates = [
            os.environ.get("DANPUNG_ANDROID_JAR"),
            str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
            str(Path.home() / ".cache/danpung/android/android.jar"),
        ]
        android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
        if android_jar is None:
            self.skipTest("INCOMPLETE 무선 전환 시험에 Android API 18 JAR 필요")

        driver = """\
package kr.danpung.usbexisting;

import android.os.Message;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class LiveAaEmptySlotCpSwitchTest {
    static final SwitchCore.Peer CP1 = new SwitchCore.Peer("AA:BB:CC:DD:EE:01", "cp1", 1, 1, 0);
    static final SwitchCore.Peer CP2 = new SwitchCore.Peer("AA:BB:CC:DD:EE:02", "cp2", 1, 1, 0);
    static final SwitchCore.Peer AA1 = new SwitchCore.Peer("AA:BB:CC:DD:EE:11", "aa1", 2, 1, 0);
    static final SwitchCore.Peer EMPTY = new SwitchCore.Peer("", "", 0, 0, 0);

    static final class Env implements DanpungPendingSwitch.Runtime, DanpungPendingSwitch.Probe {
        final Object service = new Object();
        final Object callback = new Object();
        final Object handler = new Object();
        long now = 1000L;
        int user = 0;
        SwitchCore.Peer current = EMPTY;
        int currentStatus = 0;
        SwitchCore.Peer requested = EMPTY;
        SwitchCore.Peer lookupPeer;
        boolean paired = true;
        int holdersMask = 2;
        int gpmStatus = 6;
        int gpmMode = 2;
        int endCalls, aaShows, cpShows;
        SwitchCore.Peer lastEnded;
        final Map<String, int[]> records = new HashMap<String, int[]>();
        final List<Message> queue = new ArrayList<Message>();
        final List<Long> delays = new ArrayList<Long>();

        public long now() { return now; }
        public int user(Object s) { return user; }
        public SwitchCore.Peer current(Object s) { return current; }
        public int currentStatus(Object s) { return currentStatus; }
        public SwitchCore.Peer requested(Object s) { return requested; }
        public SwitchCore.Peer device(Object v) { return (SwitchCore.Peer) v; }
        public SwitchCore.Peer lookup(Object s, SwitchCore.Peer t) { return lookupPeer != null ? lookupPeer : t; }
        public boolean paired(Object s, SwitchCore.Peer t) { return paired; }
        public Object callbackOwner(Object c) { return service; }
        public Object handlerOwner(Object h) { return service; }
        public boolean enqueue(Object s, Message m, long d) { queue.add(m); delays.add(d); return true; }
        public void remove(Object s, Object token) {
            for (int i = queue.size() - 1; i >= 0; i--) {
                if (queue.get(i).obj == token) { queue.remove(i); delays.remove(i); }
            }
        }
        public boolean logEnabled() { return false; }
        public boolean endProtocol(Object s, SwitchCore.Peer p) { endCalls++; lastEnded = p; return true; }
        public int[] oemRecord(Object s, SwitchCore.Peer p) { return records.get(p.address); }
        public boolean dropTimeout(Object s, String a) { return true; }
        public void showActiveAa(Object s) { aaShows++; }
        public int switchKeep() { return 1; }
        public void showActiveCp(Object s) { cpShows++; }
        public void requestSpp(Object s, SwitchCore.Peer p) { }
        public boolean cpStopping() { return false; }

        public int holders(Object s) { return holdersMask; }
        public int gpmStatus(Object s) { return gpmStatus; }
        public int gpmMode(Object s) { return gpmMode; }
        public int caller() { return 1; }
        public int[] front(Object s) { return new int[]{0, 0}; }
        public int hfp(Object s, String c, String a) { return 0; }
        public int reason(Object s) { return 0; }
        public int timers(Object s) { return 0; }
        public int btcmSppAction(Object s, String a) { return 0; }
        public int wiredCp(Object s) { return 0; }

        Message popLast() {
            int idx = queue.size() - 1;
            delays.remove(idx);
            return queue.remove(idx);
        }
    }

    static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError(name);
    }

    static Env field1Env() {
        Env env = new Env();
        SwitchFixture.useRuntime(env);
        SwitchFixture.useProbe(env);
        env.holdersMask = 2;
        env.gpmStatus = 6;
        env.gpmMode = 2;
        env.records.put(AA1.address, new int[]{2, 1}); // field1: oem=2 (CONNECTING), never reached 3
        env.records.put(CP1.address, new int[]{0, 0}); // CarPlay SPP closed while AA active (ready[1]==0)
        DanpungPendingSwitch.status(env.callback, AA1, 2);
        // 65s what=4 connection timeout wipes OEM slot lP (previous.type=0, status=0) while AA stays live.
        DanpungPendingSwitch.connectionTimedOut(env.service, AA1.address, 2);
        env.current = EMPTY;
        env.currentStatus = 0;
        env.requested = EMPTY;
        return env;
    }

    public static void main(String[] args) {
        try {
            // 1. Field1 repro: 1st CP tap during live wireless AA (mask=2, gpm=6, oem=2) + empty OEM slot
            //    must queue immediate 0ms retry, end AA on busy (NOT loop why=9), and dispatch CP at +20ms after AA END.
            Env env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            boolean skip = DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            check("field1-not-skipped", !skip);
            check("field1-immediate-0ms-retry-delay=" + env.delays,
                    env.queue.size() == 1 && env.delays.get(0).longValue() == 0L);
            Message m0 = env.popLast();
            check("field1-m0-delivers-while-aa-live", DanpungPendingSwitch.beforeMessage(env.handler, m0));
            DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
            check("field1-1st-cp-tap-ends-aa-endCalls=" + env.endCalls,
                    env.endCalls == 1 && env.lastEnded != null && env.lastEnded.same(AA1));

            // AA ends -> queues CP connect at CP_AFTER_AA_END_MS (20ms), delivers cleanly on beforeMessage.
            env.now = 1500L;
            env.holdersMask = 0;
            env.gpmStatus = 0;
            env.records.put(AA1.address, new int[]{0, 1});
            DanpungPendingSwitch.status(env.callback, AA1, 4);
            check("field1-cp-handover-queued-20ms-delays=" + env.delays,
                    env.queue.size() == 1 && env.delays.get(env.delays.size() - 1).longValue() == 20L);
            Message mGo = env.popLast();
            env.now = 1520L;
            check("field1-cp-connect-dispatches", DanpungPendingSwitch.beforeMessage(env.handler, mGo));
            DanpungPendingSwitch.idleDispatch(env.service, CP1.address, CP1.serial);

            // 2. beforeMessage/hold symmetry: AA mask bit 2 clears BEFORE status(AA1, 4) -> holds once for 20ms.
            env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            Message mEarly = env.popLast();
            env.holdersMask = 0; // AA holder bit (mask & 2) already cleared before END callback!
            check("symmetry-hold-defers-once", !DanpungPendingSwitch.beforeMessage(env.handler, mEarly));
            check("symmetry-hold-requeues-20ms-delays=" + env.delays,
                    env.queue.size() == 1 && env.delays.get(0).longValue() == 20L);
            Message mHeld = env.popLast();
            env.now += 20L;
            check("symmetry-held-message-delivers", DanpungPendingSwitch.beforeMessage(env.handler, mHeld));

            // 3. Guard: wired CP / dual holders (mask==3) must NOT end AA (why=13).
            env = field1Env();
            env.holdersMask = 3;
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            if (!env.queue.isEmpty()) {
                Message m = env.popLast();
                env.now += 500L;
                if (DanpungPendingSwitch.beforeMessage(env.handler, m)) {
                    DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
                }
            }
            check("guard-dual-mask3-at-select-0-ends", env.endCalls == 0);

            env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            Message mMask = env.popLast();
            env.holdersMask = 3; // dual/wired CP appeared before busy()!
            DanpungPendingSwitch.beforeMessage(env.handler, mMask);
            DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
            check("guard-dual-mask3-at-busy-0-ends", env.endCalls == 0);

            // 4. Guard: unpaired CP target blocks endOther (why=7).
            env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            Message mUnp = env.popLast();
            DanpungPendingSwitch.beforeMessage(env.handler, mUnp);
            env.paired = false;
            DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
            check("guard-unpaired-cp-0-ends", env.endCalls == 0);

            // 5. Guard: deleted / mismatched lookup CP target blocks endOther (why=7).
            env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            Message mDel = env.popLast();
            DanpungPendingSwitch.beforeMessage(env.handler, mDel);
            env.lookupPeer = CP2;
            DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
            check("guard-deleted-cp-0-ends", env.endCalls == 0);

            // 6. Guard: wrong user blocks endOther.
            env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, CP1, CP1.address);
            Message mUsr = env.popLast();
            DanpungPendingSwitch.beforeMessage(env.handler, mUsr);
            env.user = 1;
            DanpungPendingSwitch.busy(env.service, CP1.address, CP1.serial);
            check("guard-wrong-user-0-ends", env.endCalls == 0);

            // 7. Guard: re-tapping live AA with empty slot does NOT self-terminate AA.
            env = field1Env();
            DanpungPendingSwitch.selectionStart(env.service);
            DanpungPendingSwitch.selected(env.service, AA1, AA1.address);
            check("guard-retap-aa-oem2-no-self-end", env.endCalls == 0 && env.queue.isEmpty());

            env = field1Env();
            env.records.put(AA1.address, new int[]{3, 1});
            DanpungPendingSwitch.status(env.callback, AA1, 3);
            DanpungPendingSwitch.selectionStart(env.service);
            check("guard-retap-aa-oem3-shows-aa-no-end",
                    DanpungPendingSwitch.selected(env.service, AA1, AA1.address) && env.aaShows == 1 && env.endCalls == 0);

            System.out.println("cp15_live_aa_empty_slot_wireless_cp_switch=ok");
        } finally {
            SwitchFixture.useRuntime(null);
            SwitchFixture.useProbe(null);
        }
    }
}
"""
        failures = []
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            drv = work / "kr/danpung/usbexisting/LiveAaEmptySlotCpSwitchTest.java"
            drv.parent.mkdir(parents=True, exist_ok=True)
            drv.write_text(driver, encoding="utf-8", newline="\n")
            sources = [
                *sorted((ROOT / "src/kr-usbwifi-existing").rglob("*.java")),
                ROOT / "docs/technical/examples/connection/Message.java",
                ROOT / "tests/wifi/android/SwitchFixture.java",
                drv,
            ]
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", "-cp", str(android_jar),
                 "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), str(android_jar)])
            proc = subprocess.run(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.LiveAaEmptySlotCpSwitchTest"],
                capture_output=True,
                text=True,
                timeout=30,
            )
            if proc.returncode != 0 or "cp15_live_aa_empty_slot_wireless_cp_switch=ok" not in proc.stdout:
                failures.append("java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}"))

            # Only the driver, its state fixture and the Android Message double accompany restored DEX.
            harness = {p.relative_to(classes): p.read_bytes() for p in classes.rglob("*.class")
                       if p.name.startswith("LiveAaEmptySlotCpSwitchTest") or p.name == "SwitchFixture.class"
                       or p.parent.name == "os"}

        # The delay now lives in the shipped Rust policy. Keep the two behavioral 20 ms assertions
        # above and run them again on every distinct restored PP DEX, without any source app classes.
        replayed = set()

        def replay_hold(data, label):
            from tests.core.candidate_artifacts import translate_rail
            digest = hashlib.sha256(data).digest()
            if digest in replayed:
                return
            with tempfile.TemporaryDirectory() as tmp:
                work = Path(tmp)
                jar = work / "restored.jar"
                translate_rail(data, "PhoneProjection", jar, roots=("kr/danpung/usbexisting/",))
                for rel, binary in harness.items():
                    dst = work / rel
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(binary)
                cp = os.pathsep.join(map(str, [jar, work, android_jar]))
                result = subprocess.run([jdk("java"), "-Xverify:all", "-cp", cp,
                    "kr.danpung.usbexisting.LiveAaEmptySlotCpSwitchTest"],
                    capture_output=True, text=True, timeout=30)
                if result.returncode or "cp15_live_aa_empty_slot_wireless_cp_switch=ok" not in result.stdout:
                    failures.append(f"{label}: restored handover " + (result.stderr or result.stdout))
                replayed.add(digest)

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_pp_dex(dex_bytes, label):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            import dalvik_verify as dv
            dex = verified_image(dex_bytes)
            dps_cls = "Lkr/danpung/usbexisting/DanpungPendingSwitch;"
            if dps_cls not in dex.classes:
                failures.append(f"{label}: missing DanpungPendingSwitch")
                return
            end_m = dex.classes[dps_cls].methods.get(("endOther", "(Lkr/danpung/usbexisting/DanpungPendingSwitch$Ticket;)V"))
            if end_m is None:
                failures.append(f"{label}: missing DanpungPendingSwitch.endOther")
                return
            end_calls = {r[1] for _, _, r in dv._iter_method_ops(dex, end_m.code_off)[1]}
            if not ({"paired", "lookup"} <= end_calls):
                failures.append(f"{label}: DanpungPendingSwitch.endOther missing aaFirst paired/lookup guard (has {sorted(end_calls)})")
            bm_m = dex.classes[dps_cls].methods.get(("beforeMessage", "(Ljava/lang/Object;Landroid/os/Message;)Z"))
            if bm_m is None:
                failures.append(f"{label}: missing DanpungPendingSwitch.beforeMessage")
            else:
                off = bm_m.code_off
                cnt = struct.unpack_from("<I", dex.data, off + 12)[0]
                u = struct.unpack_from(f"<{cnt}H", dex.data, off + 16)
                pc = 0
                reads_other = False
                while pc < cnt:
                    op = u[pc] & 0xFF
                    if op == 0x54 and pc + 1 < cnt:
                        if dex.field_ids[u[pc + 1]] == ("Lkr/danpung/usbexisting/DanpungPendingSwitch$Ticket;", "other", "Lkr/danpung/usbexisting/SwitchCore$Peer;"):
                            reads_other = True
                    pc += dv._INSN_WIDTH[op]
                if not reads_other:
                    failures.append(f"{label}: beforeMessage hardcodes (mask & 1) instead of checking Ticket.other.type")
            hold_m = dex.classes[dps_cls].methods.get(("hold", "(Lkr/danpung/usbexisting/DanpungPendingSwitch$Ticket;Ljava/lang/Object;)V"))
            if hold_m is None:
                failures.append(f"{label}: missing DanpungPendingSwitch.hold")
            else:
                switch = "Lkr/danpung/usbexisting/SwitchCore;"
                policy = "Lkr/danpung/usbexisting/WirelessPolicy;"
                handover = ("handover", "(I)I")
                delay = ("delay", "(IIJ)I")
                for method, callee in (
                    (hold_m, (switch, *handover)),
                    (dex.classes[switch].methods[handover], (switch, *delay)),
                    (dex.classes[switch].methods[delay], (policy, "decide", "(IIIIIJJ)I")),
                ):
                    if callee not in {ref for _, _, ref in dv._iter_method_ops(dex, method.code_off)[1]}:
                        failures.append(f"{label}: missing handover call {callee}")
                replay_hold(dex_bytes, label)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                names = set(inner.namelist())
                libs = [n for n in names if n.startswith("files/lib/") and n.endswith("/libDWireless.so")]
                pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
                if len(libs) != 1 or hashlib.sha256(inner.read(libs[0])).hexdigest() != pins["d-native/libDWireless.so"]:
                    failures.append("CP15 wireless native policy differs from the tested build")
                for label, dex_bytes in native_outputs(archive, inner, "PhoneProjection"):
                    verify_pp_dex(dex_bytes, label)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/PhoneProjection.rebuilt.dex",
                chain_dir / "usbwifi-existing/PhoneProjection/PhoneProjection.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_pp_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if not verified_candidate:
            sc_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/SwitchCore.java").read_text(encoding="utf-8")
            if "WirelessPolicy.decide(51," not in sc_src:
                failures.append("SwitchCore.java missing Rust delay decision")

        if failures:
            self.fail(" | ".join(failures))

    def test_cp16_aa_version_request_local_spp_write_retry_once(self):
        driver = """\
package kr.danpung.usbexisting;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class AaVersionSppWriteRetryTest {
    static final class FakeRt implements ExistingApClient.Runtime {
        long now = 10000L;
        String discovery = "1;1;1;1;0"; // STATE_STOCK
        final List<Runnable> posted = new ArrayList<Runnable>();
        public long now() { return now; }
        public String discovery() { return discovery; }
        public ApLease fetch(int role) { return null; }
        public void post(Runnable r) { synchronized (posted) { posted.add(r); } }
        public void cancel() { }
        void drain() {
            while (true) {
                Runnable r;
                synchronized (posted) {
                    if (posted.isEmpty()) return;
                    r = posted.remove(0);
                }
                r.run();
            }
        }
    }

    static final class FakeBtDevice {
        final String addr;
        FakeBtDevice(String addr) { this.addr = addr; }
        public String getAddress() { return addr; }
    }

    static final class FakeGpmService {
        int status = 2;
        public int getGpmStatus(boolean flag) { return status; }
    }

    static final class FakeDipoManager {
        int stat = 0;
        public int getCurrentDiPOStat() { return stat; }
    }

    static final class FakeExplorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = "";
        final Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        final FakeGpmService mService = new FakeGpmService();
        final FakeDipoManager mDipoManager = new FakeDipoManager();
        final List<String> calls = new ArrayList<String>();
        public String getStartRequestDevice() { return selected; }
        void sendVersionRequestMessage(String peer, boolean compat) {
            synchronized (calls) { calls.add("ver:" + peer + ":" + compat); }
        }
        int callCount() { synchronized (calls) { return calls.size(); } }
        String firstCall() { synchronized (calls) { return calls.isEmpty() ? null : calls.get(0); } }
        void clearCalls() { synchronized (calls) { calls.clear(); } }
    }

    static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError(name);
    }

    static Method findMethod(String name, Class<?>... params) {
        try {
            return DanpungExistingAp.class.getMethod(name, params);
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    static Method findVersionAnswered() {
        for (Method m : DanpungExistingAp.class.getMethods()) {
            if ("aaVersionAnswered".equals(m.getName()) && m.getParameterTypes().length == 2) {
                return m;
            }
        }
        return null;
    }

    static void invokeAnswered(Method m, Object ex, String addr) throws Exception {
        Class<?> p1 = m.getParameterTypes()[1];
        if (p1 == String.class) m.invoke(null, ex, addr);
        else m.invoke(null, ex, new FakeBtDevice(addr));
    }

    public static void main(String[] args) throws Exception {
        Method mBegin = findMethod("aaVersionBegin", Object.class, String.class, Boolean.TYPE);
        Method mAttempt = findMethod("aaSppWriteAttempt", String.class);
        Method mResult = findMethod("aaSppWriteResult", String.class, Boolean.TYPE);
        Method mAnswered = findVersionAnswered();
        List<String> missing = new ArrayList<String>();
        if (mBegin == null) missing.add("aaVersionBegin(Object,String,boolean)");
        if (mAttempt == null) missing.add("aaSppWriteAttempt(String)");
        if (mResult == null) missing.add("aaSppWriteResult(String,boolean)");
        if (mAnswered == null) missing.add("aaVersionAnswered(Object,Object|String)");
        if (!missing.isEmpty()) {
            System.err.println("FAIL: missing DanpungExistingAp local SPP write retry methods: " + missing);
            System.exit(1);
            return;
        }

        FakeRt rt = new FakeRt();
        Object svc = new Object();
        ApFixture.reset();
        ApFixture.install(rt, 1);
        DanpungExistingAp.attachGpm(svc);
        ExistingApClient.pollOnce();

        // A. Normal IbtcmSppOutPutStreamWrite==true -> aaSendSuccess==true, 0 retries, 0 delay.
        FakeExplorer ex = new FakeExplorer();
        ex.mALConnectedThread.put("A", new Object());
        mBegin.invoke(null, ex, "A", Boolean.FALSE);
        mAttempt.invoke(null, "A");
        mResult.invoke(null, "A", Boolean.TRUE);
        DanpungExistingAp.aaSendWritten(ex, "A");
        check("normal-write-true-returns-true", DanpungExistingAp.aaSendSuccess(ex, "A", 1));
        Thread.sleep(220L);
        rt.drain();
        check("normal-write-true-0-retries", ex.callCount() == 0);

        // B. Local SPP write failure (false) -> aaSendSuccess==false, schedules exactly 1 bounded retry
        //    preserving compat flag on same DeviceInfo; 2nd failure on same DeviceInfo triggers 0 more retries.
        Object connB = new Object();
        ex.mALConnectedThread.put("B", connB);
        mBegin.invoke(null, ex, "B", Boolean.TRUE);
        mAttempt.invoke(null, "B");
        mResult.invoke(null, "B", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(ex, "B");
        check("failed-write-returns-false", !DanpungExistingAp.aaSendSuccess(ex, "B", 1));
        long deadline = System.currentTimeMillis() + 1500L;
        while (System.currentTimeMillis() < deadline && ex.callCount() == 0) {
            rt.drain();
            if (ex.callCount() > 0) break;
            Thread.sleep(20L);
        }
        check("failed-write-retries-once-with-compat", ex.callCount() == 1 && "ver:B:true".equals(ex.firstCall()));
        // Second failure on SAME DeviceInfo -> cap=1 means 0 further retries!
        mBegin.invoke(null, ex, "B", Boolean.TRUE);
        mAttempt.invoke(null, "B");
        mResult.invoke(null, "B", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(ex, "B");
        check("second-fail-returns-false", !DanpungExistingAp.aaSendSuccess(ex, "B", 1));
        Thread.sleep(250L);
        rt.drain();
        check("same-deviceinfo-strictly-capped-at-1", ex.callCount() == 1);

        // C. 0 retries after rfcommDisconnect (removed from mALConnectedThread) or new DeviceInfo swap.
        ex.clearCalls();
        ex.mALConnectedThread.put("C", new Object());
        mBegin.invoke(null, ex, "C", Boolean.FALSE);
        mAttempt.invoke(null, "C");
        mResult.invoke(null, "C", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(ex, "C");
        check("disconnect-fail-false", !DanpungExistingAp.aaSendSuccess(ex, "C", 1));
        ex.mALConnectedThread.remove("C");
        Thread.sleep(250L);
        rt.drain();
        check("disconnect-0-retries", ex.callCount() == 0);

        ex.mALConnectedThread.put("C2", new Object());
        mBegin.invoke(null, ex, "C2", Boolean.FALSE);
        mAttempt.invoke(null, "C2");
        mResult.invoke(null, "C2", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(ex, "C2");
        check("swap-fail-false", !DanpungExistingAp.aaSendSuccess(ex, "C2", 1));
        ex.mALConnectedThread.put("C2", new Object()); // new RFCOMM session!
        Thread.sleep(250L);
        rt.drain();
        check("deviceinfo-swap-0-retries", ex.callCount() == 0);

        // D. 0 retries after handleVersionResponse (aaVersionAnswered).
        ex.mALConnectedThread.put("D", new Object());
        mBegin.invoke(null, ex, "D", Boolean.FALSE);
        mAttempt.invoke(null, "D");
        mResult.invoke(null, "D", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(ex, "D");
        check("answered-fail-false", !DanpungExistingAp.aaSendSuccess(ex, "D", 1));
        invokeAnswered(mAnswered, ex, "D");
        Thread.sleep(250L);
        rt.drain();
        check("answered-0-retries", ex.callCount() == 0);

        // E. 0 retries after aaCancel(explorer, true).
        ex.mALConnectedThread.put("E", new Object());
        mBegin.invoke(null, ex, "E", Boolean.FALSE);
        mAttempt.invoke(null, "E");
        mResult.invoke(null, "E", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(ex, "E");
        check("cancel-fail-false", !DanpungExistingAp.aaSendSuccess(ex, "E", 1));
        DanpungExistingAp.aaCancel(ex, true);
        Thread.sleep(250L);
        rt.drain();
        check("cancel-0-retries", ex.callCount() == 0);

        // F. 0 retries when already connected (getGpmStatus(false) >= 6).
        FakeExplorer exF = new FakeExplorer();
        exF.mALConnectedThread.put("F", new Object());
        exF.mService.status = 6;
        mBegin.invoke(null, exF, "F", Boolean.FALSE);
        mAttempt.invoke(null, "F");
        mResult.invoke(null, "F", Boolean.FALSE);
        DanpungExistingAp.aaSendWritten(exF, "F");
        check("connected-fail-false", !DanpungExistingAp.aaSendSuccess(exF, "F", 1));
        Thread.sleep(250L);
        rt.drain();
        check("connected-0-retries", exF.callCount() == 0);

        // G. Backward compatibility: pure-Java aaSendBegin + aaSendWritten without aaSppWriteAttempt returns true.
        DanpungExistingAp.aaSendBegin(ex, "G", 1);
        DanpungExistingAp.aaSendWritten(ex, "G");
        check("mock-compat-unattempted-true", DanpungExistingAp.aaSendSuccess(ex, "G", 1));

        DanpungExistingAp.detach(svc);
        ApFixture.reset();
        System.out.println("cp16_aa_version_spp_retry=ok");
    }
}
"""
        failures = []
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            drv = work / "kr/danpung/usbexisting/AaVersionSppWriteRetryTest.java"
            drv.parent.mkdir(parents=True, exist_ok=True)
            drv.write_text(driver, encoding="utf-8", newline="\n")
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                drv,
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / "stubs" / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), *([str(android_jar)] if android_jar else [])])
            proc = subprocess.run(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.AaVersionSppWriteRetryTest"],
                capture_output=True,
                text=True,
                timeout=30,
            )
            if proc.returncode != 0 or "cp16_aa_version_spp_retry=ok" not in proc.stdout:
                failures.append("java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}"))

        # Evaluate candidate HKMC_GPM.dex / HKMC_GPM.delta hooks so stale ZIPs fail.
        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_gpm_dex(dex_bytes, label):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            import dalvik_verify as dv
            dex = verified_image(dex_bytes)
            ap_cls = "Lkr/danpung/usbexisting/DanpungExistingAp;"
            if ap_cls not in dex.classes:
                failures.append(f"{label}: missing DanpungExistingAp")
                return
            ap_names = {m[0] for m in dex.classes[ap_cls].methods}
            for req in ("aaSppWriteAttempt", "aaSppWriteResult", "aaVersionBegin", "aaVersionAnswered"):
                if req not in ap_names:
                    failures.append(f"{label}: DanpungExistingAp missing {req}")
            checks = [
                ("Lcom/google/android/projection/sink/e/a;", "a", "(Ljava/lang/String;[B)V",
                 (ap_cls, "aaSppWriteResult", "(Ljava/lang/String;Z)V")),
                ("Lcom/google/android/projection/service/GalReceiverService;", "writeSPPOutPutStream", "(Ljava/lang/String;[B)V",
                 (ap_cls, "aaSppWriteAttempt", "(Ljava/lang/String;)V")),
                ("Lcom/google/android/projection/protocol/WirelessExplorer;", "sendVersionRequestMessage", "(Ljava/lang/String;Z)V",
                 (ap_cls, "aaVersionBegin", "(Ljava/lang/Object;Ljava/lang/String;Z)V")),
            ]
            for cdesc, mname, mproto, want_ref in checks:
                mobj = dex.classes.get(cdesc) and dex.classes[cdesc].methods.get((mname, mproto))
                if mobj is None:
                    failures.append(f"{label}: missing {cdesc}->{mname}{mproto}")
                    continue
                calls = dv._iter_method_ops(dex, mobj.code_off)[1]
                if not any(r == want_ref for _, _, r in calls):
                    failures.append(f"{label}: {cdesc}->{mname} missing call to {want_ref[1]}{want_ref[2]}")
                if mname == "a" and cdesc.endswith("/e/a;"):
                    write_pcs = [pc for pc, _, r in calls if r[1] == "IbtcmSppOutPutStreamWrite"]
                    res_pcs = [pc for pc, _, r in calls if r == want_ref]
                    if write_pcs and res_pcs and not (write_pcs[0] < res_pcs[0]):
                        failures.append(f"{label}: e/a.a calls aaSppWriteResult before IbtcmSppOutPutStreamWrite")
            we_cls = "Lcom/google/android/projection/protocol/WirelessExplorer;"
            vr_m = dex.classes.get(we_cls) and dex.classes[we_cls].methods.get(
                ("handleVersionResponse", "(Landroid/bluetooth/BluetoothDevice;Ljava/nio/ByteBuffer;)V")
            )
            if vr_m is None:
                failures.append(f"{label}: missing WirelessExplorer.handleVersionResponse")
            else:
                vr_calls = dv._iter_method_ops(dex, vr_m.code_off)[1]
                if not any(r[0] == ap_cls and r[1] == "aaVersionAnswered" for _, _, r in vr_calls):
                    failures.append(f"{label}: WirelessExplorer.handleVersionResponse missing aaVersionAnswered hook")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for label, dex_bytes in native_outputs(archive, inner, "HKMC_GPM"):
                    verify_gpm_dex(dex_bytes, label)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_GPM.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_GPM/HKMC_GPM.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_gpm_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if not verified_candidate:
            hooks_src = (ROOT / "src/kr-usbwifi-existing/hooks.json").read_text(encoding="utf-8")
            for frag in ("gpm-spp-write-attempt.smali.inc", "gpm-spp-write-result.smali.inc", "gpm-version-answered.smali.inc"):
                if frag not in hooks_src:
                    failures.append(f"src/kr-usbwifi-existing/hooks.json missing {frag}")

        if failures:
            self.fail(" | ".join(failures))

    def test_cp20_cluster_hud_tp_diagnostic_split_and_budget(self):
        check_hud_detail_filter(self)

    def test_cp16_aa_version_stale_selected_peer_and_observability(self):
        driver = """\
package kr.danpung.usbexisting;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public final class AaVersionStaleSelectedPeerTest {
    static final class FakeRt implements ExistingApClient.Runtime {
        long now = 10000L;
        String discovery = "1;1;1;1;0"; // STATE_STOCK
        final List<Runnable> posted = new ArrayList<Runnable>();
        public long now() { return now; }
        public String discovery() { return discovery; }
        public ApLease fetch(int role) { return null; }
        public void post(Runnable r) { synchronized (posted) { posted.add(r); } }
        public void cancel() { }
        void drain() {
            while (true) {
                Runnable r;
                synchronized (posted) {
                    if (posted.isEmpty()) return;
                    r = posted.remove(0);
                }
                r.run();
            }
        }
    }

    static final class FakeGpmService {
        int mode = 2;
        int status = 2;
        public int getGpmConnectMode() { return mode; }
        public int getGpmStatus(boolean flag) { return status; }
    }

    static final class FakeDipoManager {
        int stat = 0;
        public int getCurrentDiPOStat() { return stat; }
    }

    static final class FakeExplorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = "";
        final Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        final FakeGpmService mService = new FakeGpmService();
        final FakeDipoManager mDipoManager = new FakeDipoManager();
        final List<String> calls = new ArrayList<String>();
        final List<String> disconnects = new ArrayList<String>();
        public String getStartRequestDevice() { return selected; }
        void sendVersionRequestMessage(String peer, boolean compat) {
            synchronized (calls) { calls.add("ver:" + peer + ":" + compat); }
        }
        void rfcommDisconnect(String peer) {
            synchronized (disconnects) { disconnects.add(peer); }
            mALConnectedThread.remove(peer);
        }
        int callCount() { synchronized (calls) { return calls.size(); } }
        String firstCall() { synchronized (calls) { return calls.isEmpty() ? null : calls.get(0); } }
        int disconnectCount() { synchronized (disconnects) { return disconnects.size(); } }
        String firstDisconnect() { synchronized (disconnects) { return disconnects.isEmpty() ? null : disconnects.get(0); } }
    }

    static void check(String name, boolean ok) {
        if (!ok) throw new AssertionError(name);
    }

    static Object callConnection(Method mConn, Object explorer, String peer, int kind) throws Exception {
        return mConn.invoke(null, explorer, peer, Integer.valueOf(kind));
    }

    public static void main(String[] args) throws Exception {
        Method mConn = DanpungExistingAp.class.getDeclaredMethod("connection", Object.class, String.class, Integer.TYPE);
        mConn.setAccessible(true);

        List<String> sink = Collections.synchronizedList(new ArrayList<String>());
        FakeRt rt = new FakeRt();
        Object svc = new Object();
        try {
            ApFixture.reset();
            ApFixture.install(rt, 1);
            DanpungExistingAp.attachGpm(svc);
            ExistingApClient.pollOnce();
            ApFixture.captureAaver(sink);

            String p1 = "AA:BB:CC:DD:EE:01";
            String p2 = "AA:BB:CC:DD:EE:02";

            // 1. Stale selected Phone 1 absent from mALConnectedThread, projection idle -> Phone 2 kind==4 allowed & retries +100ms.
            FakeExplorer ex = new FakeExplorer();
            ex.selected = p1;
            Object conn2 = new Object();
            ex.mALConnectedThread.put(p2, conn2);
            ex.mService.mode = 2;
            ex.mService.status = 2;

            check("stale-p1-kind4-returns-p2-conn", callConnection(mConn, ex, p2, 4) == conn2);
            check("stale-p1-kind1-still-rejected", callConnection(mConn, ex, p2, 1) == null);
            check("stale-p1-kind2-still-rejected", callConnection(mConn, ex, p2, 2) == null);
            check("stale-p1-kind5-still-rejected", callConnection(mConn, ex, p2, 5) == null);

            DanpungExistingAp.aaVersionBegin(ex, p2, true);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(ex, p2);
            check("stale-p1-write-fail-returns-false", !DanpungExistingAp.aaSendSuccess(ex, p2, 1));
            long deadline = System.currentTimeMillis() + 1500L;
            while (System.currentTimeMillis() < deadline && ex.callCount() == 0) {
                rt.drain();
                if (ex.callCount() > 0) break;
                Thread.sleep(20L);
            }
            check("stale-p1-p2-retries-once-with-compat",
                    ex.callCount() == 1 && ("ver:" + p2 + ":true").equals(ex.firstCall()));

            // 2nd failure on same DeviceInfo invokes rfcommDisconnect(p2) once without another retry.
            DanpungExistingAp.aaVersionBegin(ex, p2, true);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(ex, p2);
            check("stale-p1-second-fail-returns-false", !DanpungExistingAp.aaSendSuccess(ex, p2, 1));
            rt.drain();
            check("stale-p1-second-fail-disconnects-once",
                    ex.disconnectCount() == 1 && p2.equals(ex.firstDisconnect()) && ex.callCount() == 1);

            // 2. Negative guard: Phone 1 IS active in mALConnectedThread -> Phone 2 kind==4 and kind==1 rejected, 0 retries.
            FakeExplorer exActive = new FakeExplorer();
            exActive.selected = p1;
            exActive.mALConnectedThread.put(p1, new Object());
            exActive.mALConnectedThread.put(p2, new Object());
            exActive.mService.mode = 2;
            exActive.mService.status = 2;
            check("active-p1-kind4-rejected", callConnection(mConn, exActive, p2, 4) == null);
            check("active-p1-kind1-rejected", callConnection(mConn, exActive, p2, 1) == null);
            DanpungExistingAp.aaVersionBegin(exActive, p2, false);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(exActive, p2);
            check("active-p1-fail-false", !DanpungExistingAp.aaSendSuccess(exActive, p2, 1));
            Thread.sleep(220L);
            rt.drain();
            check("active-p1-0-retries", exActive.callCount() == 0);

            // 3. Negative guard: projection busy (getGpmStatus >= 3) even if Phone 1 absent -> Phone 2 kind==4 & kind==1 rejected, 0 retries.
            FakeExplorer exBusy = new FakeExplorer();
            exBusy.selected = p1;
            exBusy.mALConnectedThread.put(p2, new Object());
            exBusy.mService.mode = 2;
            exBusy.mService.status = 3;
            check("busy-status3-kind4-rejected", callConnection(mConn, exBusy, p2, 4) == null);
            check("busy-status3-kind1-rejected", callConnection(mConn, exBusy, p2, 1) == null);
            DanpungExistingAp.aaVersionBegin(exBusy, p2, false);
            DanpungExistingAp.aaSppWriteAttempt(p2);
            DanpungExistingAp.aaSppWriteResult(p2, false);
            DanpungExistingAp.aaSendWritten(exBusy, p2);
            check("busy-status3-fail-false", !DanpungExistingAp.aaSendSuccess(exBusy, p2, 1));
            Thread.sleep(220L);
            rt.drain();
            check("busy-status3-0-retries", exBusy.callCount() == 0);

            // 4. Capture the call to Log.i, then verify that the real log switch stops further output.
            ApFixture.disableAaverLog();
            Method emit = DanpungExistingAp.class.getDeclaredMethod("aaverLog", Integer.TYPE, Boolean.TYPE, Integer.TYPE);
            emit.setAccessible(true);
            int beforeOff = sink.size();
            emit.invoke(null, 1, false, 1);
            check("aaver-disabled-must-be-silent", sink.size() == beforeOff);
            List<String> captured;
            synchronized (sink) { captured = new ArrayList<String>(sink); }
            check("aaver-telemetry-non-empty", !captured.isEmpty());
            Pattern schema = Pattern.compile(
                    "^aaver v=1 seq=[1-9][0-9]{0,7} ev=[1-6] compat=[01] state=(-1|[0-4]) why=[0-7]$");
            boolean hasEv1 = false, hasEv2 = false, hasEv3 = false, hasEv4 = false, hasEv6 = false;
            for (String line : captured) {
                check("aaver-schema-mismatch:" + line, schema.matcher(line).matches());
                check("aaver-pii-leak:" + line,
                        !line.contains(":") && !line.contains("AA") && !line.contains("EE") && !line.contains("SSID"));
                if (line.contains(" ev=1 ")) hasEv1 = true;
                if (line.contains(" ev=2 ")) hasEv2 = true;
                if (line.contains(" ev=3 ")) hasEv3 = true;
                if (line.contains(" ev=4 ")) hasEv4 = true;
                if (line.contains(" ev=6 ")) hasEv6 = true;
                System.out.println("AAVER_LINE:" + line);
            }
            check("aaver-events-present:" + captured, hasEv1 && hasEv2 && hasEv3 && hasEv4 && hasEv6);
            System.out.println("cp16_aa_version_stale_selected_peer=ok");
        } finally {
            ApFixture.captureAaver(null);
            DanpungExistingAp.detach(svc);
            ApFixture.reset();
        }
    }
}
"""
        failures = []
        emitted_aaver = []
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            drv = work / "kr/danpung/usbexisting/AaVersionStaleSelectedPeerTest.java"
            drv.parent.mkdir(parents=True, exist_ok=True)
            drv.write_text(driver, encoding="utf-8", newline="\n")
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                drv,
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / "stubs" / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), *([str(android_jar)] if android_jar else [])])
            proc = subprocess.run(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.AaVersionStaleSelectedPeerTest"],
                capture_output=True,
                text=True,
                timeout=30,
            )
            for line in proc.stdout.splitlines():
                if line.startswith("AAVER_LINE:"):
                    emitted_aaver.append(line.removeprefix("AAVER_LINE:"))
            if proc.returncode != 0 or "cp16_aa_version_stale_selected_peer=ok" not in proc.stdout:
                failures.append("java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}"))

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")
        verified_candidate = False

        def verify_gpm_r4_dex(dex_bytes, label):
            _verify_gpm_stale_bypass_in_dex(dex_bytes, label, failures, require_aaver=True)

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                libs = [n for n in inner.namelist() if n.startswith("files/lib/") and n.endswith("/libDWireless.so")]
                pins = json.loads((ROOT / "packaging/binary-pins.json").read_bytes())
                if len(libs) != 1 or hashlib.sha256(inner.read(libs[0])).hexdigest() != pins["d-native/libDWireless.so"]:
                    failures.append("CP16 wireless native policy differs from the tested build")
                elif b"aaver v=1|seq ev compat state why" not in inner.read(libs[0]):
                    failures.append("CP16 missing deployed version trace schema")
                for label, dex_bytes in native_outputs(archive, inner, "HKMC_GPM"):
                    verify_gpm_r4_dex(dex_bytes, label)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_GPM.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_GPM/HKMC_GPM.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_gpm_r4_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if target_env and Path(target_env).is_dir():
            for p in sorted(Path(target_env).rglob("HKMC_GPM*.dex")):
                verify_gpm_r4_dex(p.read_bytes(), f"target:{p.name}")
                verified_candidate = True
            for p in sorted(Path(target_env).rglob("HKMC_GPM.delta")):
                _verify_gpm_stale_bypass_in_delta(p.read_text(encoding="utf-8"), f"target:{p.name}", failures, require_aaver=True)
                verified_candidate = True

        if not verified_candidate:
            ap_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(
                encoding="utf-8"
            )
            renderer = (ROOT / "src/d-native/crates/d-wireless/src/owner_log.rs").read_text(encoding="utf-8")
            if "aaver v=1|seq ev compat state why" not in renderer or "aaverLogEnabled()" not in ap_src:
                failures.append("missing Rust aaver v=1 schema or its log switch")
            for req in ("connectionForVersion", "projection(explorer,true)", "WirelessPolicy.line(36,"):
                if req not in ap_src:
                    failures.append(f"DanpungExistingAp.java missing {req}")

        from tests.core.logd_archive_fixture import native_logd
        with tempfile.TemporaryDirectory() as tmp:
            engine = native_logd(Path(tmp))
            lf_seg = Path(tmp) / "basic"
            df_seg = Path(tmp) / "detail"
            lf_seg.mkdir()
            df_seg.mkdir()
            valid_aaver = emitted_aaver if emitted_aaver else ["aaver v=1 seq=1 ev=1 compat=1 state=2 why=4"]
            lf_lines = []
            for idx, body in enumerate(valid_aaver):
                lf_lines.append(f"01-01 09:22:00.{100 + idx:03d}  111  222 I DanpungPPSwitch: {body}")
            lf_lines.append("01-01 09:22:00.500  111  222 I DanpungPPSwitch: aaver v=1 seq=99 ev=1 compat=1 state=2 why=4 AA:BB:CC:DD:EE:01")
            lf_lines.append("01-01 09:22:00.510  111  222 I DanpungPPSwitch: aaver v=1 seq=100 ev=9 compat=0 state=0 why=0")
            lf_proc = subprocess.run(
                [*engine.prefix(), "logd", "basic", str(lf_seg)],
                input="\n".join(lf_lines) + "\n",
                capture_output=True,
                text=True,
                timeout=30,
            )
            if lf_proc.returncode != 0:
                failures.append(f"DCore logd basic aaver rc={lf_proc.returncode}: {lf_proc.stderr.strip()}")
            else:
                ev_txt = (lf_seg / "events.txt").read_text(encoding="utf-8") if (lf_seg / "events.txt").is_file() else ""
                for body in valid_aaver:
                    if body not in ev_txt:
                        failures.append(f"DCore logd basic events.txt missing valid aaver: {body}")
                for out_file in lf_seg.iterdir():
                    if out_file.is_file():
                        raw_bytes = out_file.read_bytes()
                        if b"AA:BB:CC:DD:EE:01" in raw_bytes or b"ev=9" in raw_bytes:
                            failures.append(f"DCore logd basic leaked invalid/PII aaver in {out_file.name}")

            df_input = (
                "01-01 09:22:00.100  111  222 I TccCarPlay: [TccCarPlayAudioTinyALSA] AudioStreamEventWait() : streamType(101) 12345 usec with 0/0x0\n"
                "01-01 09:23:00.200  111  222 E TccCarPlay: [TccCarPlayAudioTinyALSA] AudioStreamEventWait() : streamType(101) 50000 usec with -6722/0xffffe5be\n"
                + ("01-01 09:24:00.001  111  222 D CarPlay_: ordinary tbt burst\n" * 3100)
                + ("01-01 09:24:00.500  111  222 I CarPlay_: [ DipoService ] startAudio : NaviSound - DIPOALT\n" * 20)
            )
            df_proc = subprocess.run(
                [*engine.prefix(), "logd", "detail", str(df_seg)],
                input=df_input,
                capture_output=True,
                text=True,
                timeout=30,
            )
            if df_proc.returncode != 0:
                failures.append(f"DCore logd detail rc={df_proc.returncode}: {df_proc.stderr.strip()}")
            else:
                sess_txt = (df_seg / "sessions.txt").read_text(encoding="utf-8") if (df_seg / "sessions.txt").is_file() else ""
                det_txt = (df_seg / "detail.txt").read_text(encoding="utf-8") if (df_seg / "detail.txt").is_file() else ""
                if "proto=cp ev=pcm why=wait_usec a=12345 b=101" not in sess_txt:
                    failures.append("DCore logd detail sessions.txt missing status-0 wait_usec(101)")
                if "proto=cp ev=audio why=wait_status a=-6722 b=101" not in sess_txt:
                    failures.append("DCore logd detail sessions.txt missing error wait_status(101)")
                dipoalt_count = det_txt.count("NaviSound - DIPOALT")
                if dipoalt_count != 16:
                    failures.append(f"DCore logd detail ALT_EXEMPT_SEC preserved {dipoalt_count}/16 DIPOALT lines under burst")

        if failures:
            self.fail(" | ".join(failures))

    def test_cp16_aa_version_reselection_abort_and_delayed_cleanup(self):
        driver = """\
package kr.danpung.usbexisting;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class AaVersionReselectionAndDelayedCleanupTest {
    static final String PEER = "B";

    static final class Rt implements ExistingApClient.Runtime {
        long time = 10000L;
        final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<Runnable>();
        public String discovery() { return "1;1;1;1;0"; }
        public ApLease fetch(int role) { return null; }
        public void post(Runnable r) { queue.add(r); }
        public void cancel() { }
        public long now() { return time; }
    }

    static final class Service {
        boolean fail;
        int mode = 2;
        int status = 2;
        public int getGpmStatus(boolean b) {
            if (fail) throw new IllegalStateException("gpm status unavailable");
            return status;
        }
        public int getGpmConnectMode() {
            if (fail) throw new IllegalStateException("gpm mode unavailable");
            return mode;
        }
    }

    static final class Dipo {
        int value;
        public int getCurrentDiPOStat() {
            if (value == -1) throw new IllegalStateException("dipo stat unavailable");
            return value;
        }
    }

    static final class Explorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = PEER;
        final Service mService = new Service();
        final Dipo mDipoManager = new Dipo();
        final Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        final Object first = new Object();
        int sends, disconnects, other;
        public String getStartRequestDevice() { return selected; }
        synchronized void sendVersionRequestMessage(String peer, boolean compat) {
            sends++;
            if (first != mALConnectedThread.get(peer)) other++;
        }
        public void rfcommDisconnect(String peer) {
            disconnects++;
            if (first != mALConnectedThread.remove(peer)) other++;
        }
    }

    static void failWrite(Explorer ex) {
        DanpungExistingAp.aaVersionBegin(ex, PEER, false);
        DanpungExistingAp.aaSppWriteAttempt(PEER);
        DanpungExistingAp.aaSppWriteResult(PEER, false);
        DanpungExistingAp.aaSendWritten(ex, PEER);
        if (DanpungExistingAp.aaSendSuccess(ex, PEER, 1)) {
            throw new AssertionError("expected aaSendSuccess==false");
        }
    }

    static void expect(List<String> errs, String label, Explorer ex, int wantSends, int wantCleanup) {
        if (ex.sends != wantSends || ex.disconnects != wantCleanup || ex.other != 0) {
            errs.add(label + " sends=" + ex.sends + "/" + wantSends
                    + " cleanup=" + ex.disconnects + "/" + wantCleanup
                    + " wrong=" + ex.other);
        }
    }

    static void runCase(List<String> errs, String name) throws Exception {
        Rt rt = new Rt();
        Explorer ex = new Explorer();
        ex.mALConnectedThread.put(PEER, ex.first);
        ApFixture.reset();
        ApFixture.install(rt, 1);
        DanpungExistingAp.attachGpm(ex.mService);
        ExistingApClient.pollOnce();
        try {
            if ("stale-A-dipo-throws-at-begin".equals(name)) {
                ex.selected = "A";
                ex.mDipoManager.value = -1;
                failWrite(ex);
                Runnable r = rt.queue.poll(250, TimeUnit.MILLISECONDS);
                if (r != null) r.run();
                expect(errs, name, ex, 0, 0);
                return;
            }
            if ("stale-A-service-throws-at-begin".equals(name)) {
                ex.selected = "A";
                ex.mService.fail = true;
                failWrite(ex);
                Runnable r = rt.queue.poll(250, TimeUnit.MILLISECONDS);
                if (r != null) r.run();
                expect(errs, name, ex, 0, 0);
                return;
            }
            if (name.startsWith("stale-A-")) {
                ex.selected = "A";
            }
            failWrite(ex);
            Runnable r = rt.queue.poll(3, TimeUnit.SECONDS);
            if (r == null) {
                errs.add(name + " retry-not-posted");
                return;
            }
            if ("reselect-C-no-socket".equals(name)) {
                ex.selected = "C";
            } else if ("reselect-C-with-socket".equals(name)) {
                ex.selected = "C";
                ex.mALConnectedThread.put("C", new Object());
            } else if ("reselect-C-dipo-1".equals(name)) {
                ex.selected = "C";
                ex.mDipoManager.value = 1;
            } else if ("reselect-C-dipo-throws".equals(name)) {
                ex.selected = "C";
                ex.mDipoManager.value = -1;
            } else if ("socket-replaced-before-retry".equals(name)) {
                ex.mALConnectedThread.put(PEER, new Object());
            } else if ("first-fail-delayed-2001ms".equals(name)) {
                rt.time += 2001L;
            } else if ("stale-A-dipo-throws-before-retry".equals(name)) {
                ex.mDipoManager.value = -1;
            } else if ("stale-A-service-throws-before-retry".equals(name)) {
                ex.mService.fail = true;
            }
            r.run();

            if ("normal-1st-fail".equals(name) || "stale-A-confirmed-idle-control".equals(name)) {
                expect(errs, name, ex, 1, 0);
                return;
            }
            if ("reselect-C-no-socket".equals(name)
                    || "reselect-C-with-socket".equals(name)
                    || "reselect-C-dipo-1".equals(name)
                    || "reselect-C-dipo-throws".equals(name)
                    || "socket-replaced-before-retry".equals(name)
                    || "stale-A-dipo-throws-before-retry".equals(name)
                    || "stale-A-service-throws-before-retry".equals(name)) {
                expect(errs, name, ex, 0, 0);
                return;
            }
            if ("first-fail-delayed-2001ms".equals(name)) {
                expect(errs, name, ex, 0, 1);
                return;
            }

            // Second consecutive failure cases.
            failWrite(ex);
            Runnable cleanup = rt.queue.poll(3, TimeUnit.SECONDS);
            if (cleanup == null) {
                errs.add(name + " cleanup-not-posted");
                return;
            }
            if ("socket-replaced-before-2nd-cleanup".equals(name)) {
                ex.mALConnectedThread.put(PEER, new Object());
            } else if ("second-fail-cleanup-delayed-2001ms".equals(name)) {
                rt.time += 2001L;
            } else if ("reselect-C-before-2nd-cleanup".equals(name)) {
                ex.selected = "C";
            }
            cleanup.run();

            if ("normal-2nd-fail".equals(name) || "second-fail-cleanup-delayed-2001ms".equals(name)) {
                expect(errs, name, ex, 1, 1);
            } else {
                expect(errs, name, ex, 1, 0);
            }
        } finally {
            DanpungExistingAp.detach(ex.mService);
            ApFixture.reset();
        }
    }

    public static void main(String[] args) throws Exception {
        String[] cases = {
            "normal-1st-fail",
            "reselect-C-no-socket",
            "reselect-C-with-socket",
            "reselect-C-dipo-1",
            "reselect-C-dipo-throws",
            "socket-replaced-before-retry",
            "first-fail-delayed-2001ms",
            "normal-2nd-fail",
            "socket-replaced-before-2nd-cleanup",
            "second-fail-cleanup-delayed-2001ms",
            "reselect-C-before-2nd-cleanup",
            "stale-A-confirmed-idle-control",
            "stale-A-dipo-throws-at-begin",
            "stale-A-service-throws-at-begin",
            "stale-A-dipo-throws-before-retry",
            "stale-A-service-throws-before-retry",
        };
        List<String> errs = new ArrayList<String>();
        for (String name : cases) {
            runCase(errs, name);
        }
        if (!errs.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < errs.size(); i++) {
                if (i > 0) sb.append("; ");
                sb.append(errs.get(i));
            }
            throw new AssertionError(sb.toString());
        }
        System.out.println("cp16_aa_version_reselection_and_delayed_cleanup=ok cases=" + cases.length);
    }
}
"""
        failures = []
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            drv = work / "kr/danpung/usbexisting/AaVersionReselectionAndDelayedCleanupTest.java"
            drv.parent.mkdir(parents=True, exist_ok=True)
            drv.write_text(driver, encoding="utf-8", newline="\n")
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                drv,
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / "stubs" / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), *([str(android_jar)] if android_jar else [])])
            proc = subprocess.run(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.AaVersionReselectionAndDelayedCleanupTest"],
                capture_output=True,
                text=True,
                timeout=30,
            )
            if proc.returncode != 0 or "cp16_aa_version_reselection_and_delayed_cleanup=ok cases=16" not in proc.stdout:
                failures.append("java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}"))

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        verified_candidate = False

        def verify_gpm_r2_dex(dex_bytes, label):
            if str(ROOT / "toolchain/chain") not in sys.path:
                sys.path.insert(0, str(ROOT / "toolchain/chain"))
            dex = verified_image(dex_bytes)
            ap_cls = "Lkr/danpung/usbexisting/DanpungExistingAp;"
            if ap_cls not in dex.classes:
                failures.append(f"{label}: missing DanpungExistingAp")
                return
            _verify_gpm_stale_bypass_in_dex(dex_bytes, label, failures)
            ap_names = {m[0] for m in dex.classes[ap_cls].methods}
            for req in ("canCleanupFailedVersionLocked",):
                if req not in ap_names:
                    failures.append(f"{label}: DanpungExistingAp missing {req}")

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for label, dex_bytes in native_outputs(archive, inner, "HKMC_GPM"):
                    verify_gpm_r2_dex(dex_bytes, label)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_GPM.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_GPM/HKMC_GPM.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                verify_gpm_r2_dex(dex_path.read_bytes(), f"chain:{dex_path.name}")
                verified_candidate = True

        if not verified_candidate:
            ap_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(
                encoding="utf-8"
            )
            for req in ("projection(explorer,true)", "canCleanupFailedVersionLocked", "versionLink("):
                if req not in ap_src:
                    failures.append(f"DanpungExistingAp.java missing {req}")

        if failures:
            self.fail(" | ".join(failures))

    def test_cp16_dipo_negative_error_and_null_manager_fail_closed(self):
        driver = """\
package kr.danpung.usbexisting;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

public final class DipoNegativeAndNullManagerFailClosedTest {
    static final String PEER = "B";

    static final class Rt implements ExistingApClient.Runtime {
        long time = 10000L;
        int checks;
        Runnable interleave;
        final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<Runnable>();
        public String discovery() { return "1;1;1;1;0"; }
        public ApLease fetch(int role) { return null; }
        public void post(Runnable r) { queue.add(r); }
        public void cancel() { }
        public long now() {
            if (interleave != null && ++checks == 2) {
                Thread t = new Thread(interleave);
                t.start();
                try { t.join(1000L); } catch (Exception e) { throw new AssertionError(e); }
                if (t.isAlive()) throw new AssertionError("interleave thread hung");
            }
            return time;
        }
    }

    static final class Service {
        public int getGpmStatus(boolean b) { return 2; }
        public int getGpmConnectMode() { return 2; }
    }

    static final class Dipo {
        int value;
        public int getCurrentDiPOStat() {
            if (value == -2) throw new IllegalStateException("dipo stat threw");
            return value;
        }
    }

    static final class Explorer {
        boolean mEnabledWireless = true;
        boolean mDoCancelProcess = false;
        String selected = PEER;
        final Service mService = new Service();
        Dipo mDipoManager = new Dipo();
        final Map<String, Object> mALConnectedThread = new HashMap<String, Object>();
        final Object first = new Object();
        int sends, disconnects, other;
        public String getStartRequestDevice() { return selected; }
        synchronized void sendVersionRequestMessage(String peer, boolean compat) {
            sends++;
            if (first != mALConnectedThread.get(peer)) other++;
        }
        public void rfcommDisconnect(String peer) {
            disconnects++;
            if (first != mALConnectedThread.remove(peer)) other++;
        }
    }

    static void failWrite(Explorer ex) {
        DanpungExistingAp.aaVersionBegin(ex, PEER, false);
        DanpungExistingAp.aaSppWriteAttempt(PEER);
        DanpungExistingAp.aaSppWriteResult(PEER, false);
        DanpungExistingAp.aaSendWritten(ex, PEER);
        if (DanpungExistingAp.aaSendSuccess(ex, PEER, 1)) {
            throw new AssertionError("expected aaSendSuccess==false");
        }
    }

    static void checkExpect(List<String> errs, int test, Explorer ex, int wantSends, int wantCleanup) {
        if (ex.sends != wantSends || ex.disconnects != wantCleanup || ex.other != 0) {
            errs.add("test" + test + " sends=" + ex.sends + "/" + wantSends
                    + " cleanup=" + ex.disconnects + "/" + wantCleanup
                    + " wrong=" + ex.other);
        }
    }

    static void runOne(List<String> errs, int test) throws Exception {
        Rt rt = new Rt();
        final Explorer ex = new Explorer();
        ex.mALConnectedThread.put(PEER, ex.first);
        ApFixture.reset();
        ApFixture.install(rt, 1);
        DanpungExistingAp.attachGpm(ex.mService);
        ExistingApClient.pollOnce();
        try {
            if (test >= 12 && test <= 18) ex.selected = "C";
            if (test == 18) ex.mDipoManager.value = -1;
            failWrite(ex);
            Runnable r = rt.queue.poll(test == 18 ? 300L : 3000L, TimeUnit.MILLISECONDS);
            if (test != 18 && r == null) {
                errs.add("test" + test + " retry-not-posted");
                return;
            }
            Runnable swap = new Runnable() {
                public void run() { ex.mALConnectedThread.put(PEER, new Object()); }
            };
            if (test == 1 || test == 2 || test == 3 || test == 4) ex.selected = "C";
            if (test == 2) ex.mALConnectedThread.put("C", new Object());
            if (test == 3) ex.mDipoManager.value = 1;
            if (test == 4) ex.mDipoManager.value = -1;
            if (test == 5) swap.run();
            if (test == 6) rt.interleave = swap;
            if (test == 7) rt.time += 2001L;
            if (test == 12) ex.mDipoManager.value = 0;
            if (test == 13) ex.mDipoManager.value = 1;
            if (test == 14) ex.mDipoManager.value = -2;
            if (test == 15) ex.mDipoManager.value = -1;
            if (test == 16) ex.mDipoManager = null;
            if (test == 17) ex.selected = "D";
            if (r != null) r.run();

            if ((test >= 8 && test <= 11) || test == 18 || test == 19) {
                failWrite(ex);
                Runnable cleanup = rt.queue.poll(test == 18 ? 300L : 3000L, TimeUnit.MILLISECONDS);
                if (test != 18 && cleanup == null) {
                    errs.add("test" + test + " cleanup-not-posted");
                    return;
                }
                if (test == 9) swap.run();
                if (test == 10) rt.interleave = swap;
                if (test == 11) rt.time += 2001L;
                if (test == 19) ex.selected = "C";
                if (cleanup != null) cleanup.run();
                if (test == 19) {
                    ex.selected = PEER;
                    failWrite(ex);
                    Runnable later = rt.queue.poll(300L, TimeUnit.MILLISECONDS);
                    if (later != null) later.run();
                }
            }

            switch (test) {
                case 0: case 12:
                    checkExpect(errs, test, ex, 1, 0);
                    break;
                case 1: case 2: case 3: case 4: case 5:
                case 13: case 14: case 15: case 16: case 17: case 18:
                    checkExpect(errs, test, ex, 0, 0);
                    break;
                case 6:
                    checkExpect(errs, test, ex, 0, 0);
                    break;
                case 7:
                    checkExpect(errs, test, ex, 0, 1);
                    break;
                case 8: case 11: case 19:
                    checkExpect(errs, test, ex, 1, 1);
                    break;
                case 9:
                    checkExpect(errs, test, ex, 1, 0);
                    break;
                case 10:
                    checkExpect(errs, test, ex, 1, 0);
                    break;
                default:
                    errs.add("unexpected test " + test);
            }
        } finally {
            DanpungExistingAp.detach(ex.mService);
            ApFixture.reset();
        }
    }

    public static void main(String[] args) throws Exception {
        List<String> errs = new ArrayList<String>();
        for (int i = 0; i < 20; i++) {
            runOne(errs, i);
        }
        if (!errs.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < errs.size(); i++) {
                if (i > 0) sb.append("; ");
                sb.append(errs.get(i));
            }
            throw new AssertionError(sb.toString());
        }
        System.out.println("cp16_dipo_negative_error_and_null_manager=ok cases=20");
    }
}
"""
        failures = []
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            classes = work / "classes"
            classes.mkdir()
            sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
            jar_candidates = [
                os.environ.get("DANPUNG_ANDROID_JAR"),
                str(Path(sdk) / "platforms/android-18/android.jar") if sdk else None,
                str(Path.home() / ".cache/danpung/android/android.jar"),
            ]
            android_jar = next((Path(p).resolve() for p in jar_candidates if p and Path(p).is_file()), None)
            src_dir = ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting"
            drv = work / "kr/danpung/usbexisting/DipoNegativeAndNullManagerFailClosedTest.java"
            drv.parent.mkdir(parents=True, exist_ok=True)
            drv.write_text(driver, encoding="utf-8", newline="\n")
            sources = [
                src_dir / "WirelessPolicy.java",
                src_dir / "ApLease.java",
                src_dir / "DanpungExistingAp.java",
                src_dir / "ExistingApClient.java",
                ROOT / "tests/wifi/android/ApFixture.java",
                src_dir / "IapNativeHealth.java",
                ROOT / "docs/technical/examples/connection/Message.java",
                drv,
            ]
            cp = []
            if android_jar is not None:
                sources.extend([
                    src_dir / "DanpungPendingSwitch.java",
                    src_dir / "HolderTable.java",
                    src_dir / "SwitchCore.java",
                ])
                cp = ["-cp", str(android_jar)]
            else:
                stub_map = {
                    "android/content/Context.java": "package android.content; import java.io.File; public class Context { public File getFilesDir(){return null;} }\n",
                    "android/os/Parcel.java": "package android.os; public class Parcel { public static Parcel obtain(){return new Parcel();} public void recycle(){} }\n",
                    "android/os/Handler.java": "package android.os; public class Handler { public Handler(Looper l){} public boolean post(Runnable r){r.run();return true;} }\n",
                    "android/os/Looper.java": "package android.os; public class Looper { public static Looper getMainLooper(){return new Looper();} }\n",
                    "android/os/SystemClock.java": "package android.os; public class SystemClock { public static long elapsedRealtime(){return 0L;} }\n",
                    "android/util/Log.java": "package android.util; public class Log { public static int d(String t, String m){return 0;} public static int i(String t, String m){return 0;} public static int w(String t, String m){return 0;} public static int e(String t, String m){return 0;} public static int w(String t, String m, Throwable e){return 0;} }\n",
                    "android/net/Credentials.java": "package android.net; public class Credentials { public int getUid(){return 0;} }\n",
                    "android/net/LocalSocketAddress.java": "package android.net; public class LocalSocketAddress { public enum Namespace { ABSTRACT } public LocalSocketAddress(String n, Namespace ns){} }\n",
                    "android/net/LocalSocket.java": "package android.net; import java.io.*; public class LocalSocket { public void connect(LocalSocketAddress a) throws IOException{} public void setSoTimeout(int t) throws IOException{} public Credentials getPeerCredentials() throws IOException{return null;} public OutputStream getOutputStream() throws IOException{return null;} public InputStream getInputStream() throws IOException{return null;} public FileDescriptor getFileDescriptor(){return null;} public void close() throws IOException{} }\n",
                    "kr/danpung/usbexisting/DanpungPendingSwitch.java": "package kr.danpung.usbexisting; public final class DanpungPendingSwitch { public static void attachDevices(Object owner){} public static void detachDevices(Object owner){} }\n",
                }
                for rel, body in stub_map.items():
                    p = work / "stubs" / rel
                    p.parent.mkdir(parents=True, exist_ok=True)
                    p.write_text(body, encoding="utf-8", newline="\n")
                    sources.append(p)
            javac(
                ["-encoding", "UTF-8", "-Xlint:none", *cp, "-d", str(classes), *map(str, sources)],
                check=True,
                timeout=90,
            )
            run_cp = os.pathsep.join([str(classes), *([str(android_jar)] if android_jar else [])])
            proc = subprocess.run(
                [jdk("java"), "-cp", run_cp, "kr.danpung.usbexisting.DipoNegativeAndNullManagerFailClosedTest"],
                capture_output=True,
                text=True,
                timeout=60,
            )
            if proc.returncode != 0 or "cp16_dipo_negative_error_and_null_manager=ok cases=20" not in proc.stdout:
                failures.append("java: " + (proc.stderr.strip() or proc.stdout.strip() or f"rc={proc.returncode}"))

        archive = os.getenv("DANPUNG_CP_TEST_ARCHIVE")
        chain_env = os.getenv("DANPUNG_HISTORY_CHAIN_OUT")
        target_env = os.getenv("DANPUNG_TARGET_DIR")
        verified_candidate = False

        if archive and Path(archive).is_file():
            with zipfile.ZipFile(archive) as outer:
                inner_bytes = outer.read("packages/danpung.zip")
            with zipfile.ZipFile(io.BytesIO(inner_bytes)) as inner:
                for label, dex_bytes in native_outputs(archive, inner, "HKMC_GPM"):
                    _verify_gpm_stale_bypass_in_dex(dex_bytes, label, failures)
                verified_candidate = True

        if chain_env and Path(chain_env).is_dir() and _chain_matches_archive(Path(chain_env), archive):
            chain_dir = Path(chain_env)
            dex_path = next((p for p in (
                chain_dir / "porter-fp/verify-neev/HKMC_GPM.rebuilt.dex",
                chain_dir / "usbwifi-existing/HKMC_GPM/HKMC_GPM.dex",
            ) if p.is_file()), None)
            if dex_path is not None:
                _verify_gpm_stale_bypass_in_dex(dex_path.read_bytes(), f"chain:{dex_path.name}", failures)
                verified_candidate = True

        if target_env and Path(target_env).is_dir():
            for p in sorted(Path(target_env).rglob("HKMC_GPM*.dex")):
                _verify_gpm_stale_bypass_in_dex(p.read_bytes(), f"target:{p.name}", failures)
                verified_candidate = True
            for p in sorted(Path(target_env).rglob("HKMC_GPM.delta")):
                _verify_gpm_stale_bypass_in_delta(p.read_text(encoding="utf-8"), f"target:{p.name}", failures)
                verified_candidate = True

        if not verified_candidate:
            ap_src = (ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/DanpungExistingAp.java").read_text(
                encoding="utf-8"
            )
            sample = ap_src.split("private static boolean projection(", 1)[-1].split("\n    }", 1)[0]
            for req in ("status=-1", "getCurrentDiPOStat", "decide(860,gpm,status,idle?1:0"):
                if req not in sample:
                    failures.append("DiPO idle sample lacks " + req)
            if "projection(explorer,true)" not in ap_src:
                failures.append("missing GPM idle proof")
            # Null managers, exceptions and negative statuses also run through
            # the same Rust selector as the positive control in the JVM above.

        if failures:
            self.fail(" | ".join(failures))
