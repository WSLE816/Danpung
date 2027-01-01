"""릴리스와 같은 Java → DEX035 → smali 빌드의 결정론·클래스·포터 계약을 검사한다."""
import hashlib
import json
import re
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools import test_kit
from tools.build import (SMALI_STAGES, built_smali_dir, compile_smali, publish_smali,
                         published_smali_tree, smali_sources)


def fields(path):
    pattern = r"^\.field\b[^\n]*\b(\w+):[IJ]\s*=\s*(-?0x[0-9a-fA-F]+|-?\d+)L?\s*$"
    return {name: int(value, 0) for name, value in re.findall(pattern, path.read_text(encoding="utf-8"), re.M)}


class BuiltSmaliContractsTest(unittest.TestCase):
    def test_dlanes_bridge_and_retired_hooks(self):
        lanes = built_smali_dir("kr-lanes") / "kr/danpung"
        bridge = (lanes / "dnative/DLanesBridge.smali").read_text(encoding="utf-8")
        native = re.findall(r"^\.method private static native (\S+)$", bridge, re.M)
        self.assertCountEqual(native, [
            "nativeAbiVersion()I",
            "nativeFrames(I[B[B[IIIII)I",
            "nativeTiming(II[B[IIJJ)I",
            "nativeEncodeCpFrame([B[I[I[I[I)I",
            "nativeCpJunction([I[I)I",
            "nativeCpAngles(II[I[I[I)Z",
            "nativeGuidance(I[IJJ)I",
        ])
        self.assertTrue((lanes / "dnative/DLanesCodec.smali").is_file())
        for suffix in ("", "$Health", "$Store"):
            helper = "kr/danpung/dnative/NativeFiles" + suffix + ".smali"
            lane_code = (built_smali_dir("kr-lanes") / helper).read_bytes()
            owner_code = (built_smali_dir("kr-projection-owner") / helper).read_bytes()
            self.assertEqual(lane_code, owner_code)
            self.assertFalse((built_smali_dir("kr-projection-delete") / helper).exists())
        owner = built_smali_dir("kr-projection-owner") / "com/ev6/cpwl/DanpungProjectionOwner.smali"
        self.assertNotIn("persist.danpung.cp.skip_usb_reset", owner.read_text(encoding="utf-8"))

        profile = ROOT / "profiles/hyundai/neev/kor/260902"
        methods = json.loads((profile / "managed-methods.json").read_bytes())["HKMC_GPM"]
        anchors = json.loads((profile / "chain-specs/lanes-anchors.json").read_bytes())
        self.assertNotIn("lanes.gpm-sendLanes", {m["id"] for m in methods})
        self.assertNotIn("lanes.gpm-sendLanes", anchors["anchors"]["HKMC_GPM"])
        bt = json.loads((ROOT / "src/kr-bluetooth/hooks.json").read_bytes())["hooks"]
        self.assertFalse({"bt.relisten-spp-connect", "bt.relisten-spp-disconnect"} & {h["id"] for h in bt})
        self.assertIn("bt.relisten-ended-listener", {h["id"] for h in bt})

    def test_carplay_junction_name_fields_match_both_porter_generations(self):
        for generation, kind, desc in (("260902", "DM", "DL"), ("261103", "DP", "DO")):
            delta = ROOT / f"profiles/hyundai/neev/kor/{generation}/porter/delta/HKMC_DiPO.delta"
            text = delta.read_text(encoding="utf-8")
            name = "Lcom/daudio/app/dipo/e/v;"
            changes = text.split("\nC " + name + "\n", 1)[1].split("\nC ", 1)[0]
            hook = "Lkr/danpung/DanpungCpTurn;->junctionName(Ljava/lang/Object;ILjava/lang/String;Ljava/lang/String;)Ljava/lang/String;"
            self.assertEqual(changes.count(hook), 1, generation)
            self.assertIn(name + "->" + kind + ":I", changes, generation)
            self.assertIn(name + "->" + desc + ":Ljava/lang/String;", changes, generation)
            self.assertNotIn("iput", changes.split(hook, 1)[0].rsplit("\nM ", 1)[-1])

    def test_reflected_hud_cache_is_in_both_gpm_rules(self):
        # 순정 GPM에는 없는 필드다. 단풍 규칙이 두 세대에 같은 이름으로 추가하고 Java 코드는 이름으로 찾는다.
        java = (ROOT / "src/kr-lanes/DanpungNavBridge.java").read_text(encoding="utf-8")
        name, = re.findall(r'getDeclaredField\("(mHud\w+)"\)', java)
        for generation in ("260902", "261103"):
            rule = ROOT / f"profiles/hyundai/neev/kor/{generation}/porter/delta/HKMC_GPM.delta"
            text = rule.read_text(encoding="utf-8")
            self.assertEqual(text.count(f"\nF {name}:I 1\n.field private {name}:I\n"), 1, generation)
            hook = text.split("\n.method private sendHudList()V\n", 1)[1].split("\n.end method", 1)[0]
            self.assertIn(f";->{name}:I", hook, generation)

    def test_source_update_and_republish_after_corruption(self):
        # 작은 합성 영수증으로 캐시/재시도 경로를 재현한다. 실제 DEX·smali 동치는 아래에서 검사한다.
        def publish(repo, filename):
            with tempfile.TemporaryDirectory(dir=repo / "build") as temp:
                work = Path(temp)
                (work / "stubs").mkdir()
                for name in ("oem-signatures.jar", "oem-signatures-provenance.json"):
                    (work / "stubs" / name).write_bytes(b"pinned input")
                receipts = {}
                for mod, stage in SMALI_STAGES.items():
                    tree = work / stage
                    (tree / "smali").mkdir(parents=True)
                    (tree / "dex").mkdir()
                    bytecode = (repo / "src" / mod / filename).read_bytes()
                    fingerprint = hashlib.sha256(bytecode).hexdigest()
                    (tree / "smali/Test.smali").write_bytes(bytecode)
                    (tree / "dex/classes.dex").write_bytes(bytecode)
                    inputs = {src.name: hashlib.sha256(src.read_bytes()).hexdigest()
                              for src in smali_sources(mod, repo)}
                    receipt = {"pass": True, "program_classes": ["LTest;"], "dex_sha256": fingerprint,
                               "source_sha256": inputs, "smali_sha256": {"Test.smali": fingerprint}}
                    (tree / "compile-receipt.json").write_text(json.dumps(receipt), encoding="utf-8")
                    receipts[mod] = receipt
                return publish_smali(work, receipts, repo)

        (ROOT / "build").mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=ROOT / "build") as temp:
            repo = Path(temp)
            (repo / "build/generated-smali").mkdir(parents=True)
            for module in SMALI_STAGES:
                (repo / "src" / module).mkdir(parents=True)
                (repo / "src" / module / "Test.java").write_bytes(b"first")
            shared = repo / "src/kr-lanes/NativeFiles.java"
            shared.write_bytes(b"shared first")
            original = publish(repo, "Test.java")
            shared.write_bytes(b"shared second")
            for user in ("kr-lanes", "kr-projection-owner"):
                with self.assertRaisesRegex(ValueError, "Java"):
                    built_smali_dir(user, repo, chain_out=original)
            built_smali_dir("kr-projection-delete", repo, chain_out=original)
            before = publish(repo, "Test.java")
            self.assertNotEqual(original, before)
            mod = "kr-lanes"
            stage = Path(SMALI_STAGES[mod])
            (repo / "src" / mod / "Test.java").write_bytes(b"second")
            with self.assertRaisesRegex(ValueError, "Java"):
                built_smali_dir(mod, repo, chain_out=before)
            self.assertTrue((published_smali_tree(repo, verify=False) / "stubs/oem-signatures.jar").is_file())
            after = publish(repo, "Test.java")
            self.assertNotEqual(before, after)
            smali = after / stage / "smali/Test.smali"
            smali.write_bytes(b"changed")
            receipt = after / stage / "compile-receipt.json"
            data = json.loads(receipt.read_bytes())
            data["smali_sha256"]["Test.smali"] = hashlib.sha256(smali.read_bytes()).hexdigest()
            receipt.write_text(json.dumps(data), encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "CURRENT"):
                published_smali_tree(repo)
            fixed = publish(repo, "Test.java")
            self.assertNotEqual(fixed, after)
            (fixed / stage / "dex/classes.dex").unlink()
            with self.assertRaises(FileNotFoundError):
                built_smali_dir(mod, repo, chain_out=fixed)
            restored = publish(repo, "Test.java")
            self.assertEqual((restored / stage / "dex/classes.dex").read_bytes(), b"second")
            self.assertEqual(publish(repo, "Test.java"), restored)

    def test_java_workers_release_stub_jar_after_compile_error(self):
        # A failed owner build must release the same JAR before the temporary
        # directory is removed. On Windows the open handle also blocks rename.
        (ROOT / "build").mkdir(exist_ok=True)
        with patch.object(sys, "path", [str(ROOT / "toolchain/chain"), *sys.path]), \
                patch("dex_stages.run_java_lanes"), \
                patch("dex_stages.run_java_owner", side_effect=ValueError("owner compile interrupted")), \
                patch("common.ToolEnv") as env, tempfile.TemporaryDirectory(dir=ROOT / "build") as tmp:
            with self.assertRaisesRegex(ValueError, "owner compile interrupted"):
                compile_smali(Path(tmp), None)
            env.return_value.close.assert_called_once_with()

    def test_fresh_compile_reproduces_every_class(self):
        # 첫 번째는 실제 소비자가 읽는 산출물, 두 번째는 빈 디렉터리에서 독립 컴파일한다.
        first = {mod: built_smali_dir(mod) for mod in SMALI_STAGES}
        base = ROOT / "build"
        base.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=base) as tmp:
            second = Path(tmp)
            test_kit.second_smali(second)
            for mod, directory in first.items():
                with self.subTest(module=mod):
                    rebuilt = built_smali_dir(mod, chain_out=second)
                    files = {p.relative_to(directory) for p in directory.rglob("*.smali")}
                    self.assertEqual(files, {p.relative_to(rebuilt) for p in rebuilt.rglob("*.smali")})
                    for rel in files:
                        self.assertEqual((directory / rel).read_bytes(), (rebuilt / rel).read_bytes(), str(rel))
                    self.assertEqual((directory.parent / "dex/classes.dex").read_bytes(),
                                     (rebuilt.parent / "dex/classes.dex").read_bytes())

    def test_class_inventory_and_porter_resource_range(self):
        from toolchain.chain.common import dex_classes

        # The first form is the resource token of the porter (Names.TOK in toolchain/chain/porter), wherever it stands.
        forbidden = re.compile(r"(?im)(?<![a-z0-9_])0x7f[0-9a-f]{6}(?![a-z0-9_])|"
                               r"^\s*const/high16\s+\w+,\s*0x7f[0-9a-f]{2,6}\b")
        declaration = re.compile(r"^(?:(?:public|final|abstract)\s+)*(?:class|interface|enum)\s+(\w+)", re.M)
        for mod in SMALI_STAGES:
            with self.subTest(module=mod):
                directory = built_smali_dir(mod)
                classes = set()
                for path in directory.rglob("*.smali"):
                    raw = path.read_bytes()
                    self.assertNotIn(b"\r", raw, str(path))
                    self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), str(path))
                    body = raw.decode("utf-8")
                    name = path.relative_to(directory).with_suffix("").as_posix()
                    self.assertRegex(body, rf"(?m)^\.class (?:[^ \n]+ )*L{re.escape(name)};$")
                    self.assertNotRegex(body, forbidden, str(path))
                    classes.add("L" + name + ";")
                self.assertEqual(classes, dex_classes((directory.parent / "dex/classes.dex").read_bytes()))
                expected = set()
                for src in smali_sources(mod):
                    java = src.read_text(encoding="utf-8")
                    package = re.search(r"^package\s+([\w.]+);", java, re.M)[1].replace(".", "/")
                    expected.update(f"L{package}/{name};" for name in declaration.findall(java))
                self.assertEqual({cls for cls in classes if "$" not in cls}, expected)

    def test_dcc4_and_layout_contracts(self):
        lanes = built_smali_dir("kr-lanes") / "kr/danpung"
        cpc = built_smali_dir("kr-projection-owner") / "kr/danpung/cpc"
        contracts = ("REPLY_WORDS", "LAST_OP", "MOVING_OPS", "STEER_HEAT", "STEER_MAX", "SET_STEER_HEAT")
        for compiled, src, names in (
            (lanes, "src/kr-lanes/DanpungAaClimateClient.java", contracts),
            (cpc, "src/kr-cpclimate/java/kr/danpung/cpc/AaClimateMap.java", contracts),
            (lanes, "src/kr-lanes/DanpungCcProto.java",
             ("PAIR_UNITS", "PAIR_IGNITION", "MAX_LAYOUT_CONTROLS", "MAX_SPEC_LENGTH", "FLAG_FAN_COMPACT")),
        ):
            source = ROOT / src
            actual = fields(compiled / source.with_suffix(".smali").name)
            java = source.read_text(encoding="utf-8")
            for name in names:
                with self.subTest(source=src, field=name):
                    match = re.search(rf"\b{name}\s*=\s*(-?0x[0-9a-fA-F]+|-?\d+)L?\b", java)
                    self.assertIsNotNone(match)
                    self.assertEqual(actual[name], int(match[1], 0))
        proto = lanes / "DanpungCcProto.smali"
        self.assertEqual(fields(proto)["ALL"], 0x3ffff)
        self.assertEqual(fields(proto)["AUTO"], 0x1520050a)
        self.assertEqual(fields(proto)["POWER"], 0x15200510)
        self.assertEqual(fields(proto)["PAIR_AUTO"], 5)
        self.assertEqual(fields(proto)["PAIR_POWER"], 14)
        diag = (cpc / "CpLayoutDiag.smali").read_text(encoding="utf-8")
        def method(name):
            return next(body for body in diag.split(".end method")
                        if re.search(r"(?m)^\.method [^\n]+ " + name + r"\(", body))

        event = method("event")
        self.assertIn("0x306", event)  # 774, layout/session.rs
        self.assertIn("Lkr/danpung/usbexisting/WirelessPolicy;->evaluate(IIII[IJJ)J", event)
        for caller in ("markGuardTripped", "retryGuardWhenIdle"):
            self.assertIn("->event(IIIJJ)Z", method(caller), caller)

        # Pre-SETUP and ordinary session finishes share a single Rust
        # transaction. Check the call and event number in the built DEX.
        pre = method("recordPreSessionFailure")
        self.assertEqual(fields(cpc / "CpLayoutDiag.smali")["PRE_SETUP"], 4)
        self.assertIn("->sessionOut(ILkr/danpung/cpc/ThemeChannels;JIIJ)Z", pre)
        self.assertRegex(pre, r"const/4 (v\d+), 0x4\b(?s:.*?)invoke-static/range \{\1 \.\.")
        session = method("sessionOut")
        self.assertIn("0x373", session)  # 883, snapshot plan
        self.assertIn("Lkr/danpung/usbexisting/WirelessPolicy;->decide(IIII)I", session)
        self.assertIn("0x309", session)  # 777, layout/session.rs::observe
        self.assertIn("Lkr/danpung/usbexisting/WirelessPolicy;->evaluate(IIII[IJJ)J", session)


if __name__ == "__main__":
    unittest.main()
