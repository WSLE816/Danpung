"""공식 네이티브 조각의 소스 핀, 빈 슬롯과 종합 릴리스의 관계를 검증한다."""
import json
import os
from pathlib import Path
import shutil
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault
import package_native_asm as package
from vehicle_port import delta_result


class NativeRecipeReleaseTest(unittest.TestCase):
    def test_touched_source_is_refused_before_assembly(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            shutil.copytree(package.CATALOG.parent, directory, dirs_exist_ok=True,
                            ignore=shutil.ignore_patterns("*.lpd"))
            source = next(directory.rglob("*.S"))
            source.write_bytes(source.read_bytes() + b"\n")
            with patch.object(package, "CATALOG", directory / "catalog.json"):
                with self.assertRaisesRegex(ValueError, "소스 지문"):
                    package.features()

    def test_unknown_input_cannot_generate_a_release(self):
        with tempfile.TemporaryDirectory() as tmp:
            system = Path(tmp)
            (system / "lib").mkdir()
            _, features = package.features()
            for _, _, recipe, _, _ in features:
                (system / "lib" / recipe["soname"]).write_bytes(b"unqualified")
            with self.assertRaisesRegex(ValueError, "승인되지 않은 원본"):
                package.evaluate([system], Path(sys.executable))

    def test_packaged_sidecars_leave_every_approved_slot_blank(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        system = vault / "stock/hyundai/neev/kor/260902/system"
        if not system.is_dir():
            self.skipTest("V039 비공개 순정 파일 필요")
        release = json.loads(package.RELEASE.read_bytes())
        catalog_sha, features = package.features()
        self.assertEqual(release["catalog_sha256"], catalog_sha)
        for feature, _, recipe, variants, extension in features:
            with self.subTest(feature=feature):
                target = system / "lib" / recipe["soname"]
                if extension and not target.is_file():
                    continue
                stock = target.read_bytes()
                if extension and package.sha(stock) not in variants:
                    continue
                pin = variants[package.sha(stock)]
                row = next(r for r in release["recipes"] if r["id"] == feature and r["stock_md5"] == package.md5(stock))
                data = (package.CATALOG.parent / row["base_delta"]).read_bytes()
                self.assertEqual(package.sha(data), row["base_delta_sha256"])
                rebuilt = bytearray(delta_result(stock, data))
                self.assertEqual(package.md5(rebuilt), row["base_md5"])
                for slot in row["slots"]:
                    start = slot["file_offset"]
                    window = start - slot["offset"]
                    fragment = bytes.fromhex(slot["fragment_hex"])
                    self.assertEqual(rebuilt[start:start+len(fragment)], bytes(len(fragment)))
                    self.assertEqual(package.md5(rebuilt[window:window+slot["window_size"]]), slot["blank_md5"])
                    self.assertEqual(package.sha(rebuilt[window:window+slot["window_size"]]), slot["blank_sha256"])
                    rebuilt[start:start+len(fragment)] = fragment
                    self.assertEqual(package.md5(rebuilt[window:window+slot["window_size"]]), slot["after_md5"])
                    self.assertEqual(package.sha(rebuilt[window:window+slot["window_size"]]), slot["after_sha256"])
                self.assertEqual(package.sha(rebuilt), pin["release_output_sha256"])
                self.assertEqual(package.md5(rebuilt), row["out_md5"])


if __name__ == "__main__":
    unittest.main()
