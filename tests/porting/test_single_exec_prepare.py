"""Single-exec input checks with synthetic members only. No device or vault required."""
from pathlib import Path
import unittest
from unittest.mock import patch

from toolchain.single_exec import prepare as prep


class PrepareTest(unittest.TestCase):
    def test_wrong_receipt_or_zip_rejected_before_use(self):
        with patch.object(Path, "read_bytes", return_value=b"{}"):
            with self.assertRaisesRegex(ValueError, "receipt mismatch"):
                prep.inputs(Path.cwd())
            pkg = {"pass": True, "cp_history": "passed",
                   "fast_matches_universal": {k: list(prep.fmt.PORTER_APPS) for k in prep.R4_PROFILES}}
            chain = {"commit": prep.COMMIT, "universal_test": True, "with_fast_test": True,
                     "qemu_arm_verified": True, "stages": {"package": pkg}}
            with patch.object(prep, "proof", return_value=chain):
                with self.assertRaisesRegex(ValueError, "wrong r4 fast ZIP"):
                    prep.inputs(Path.cwd())
                self.assertEqual(len(prep.R4_PROFILES), 8)
                with patch.dict(pkg["fast_matches_universal"], ceev040=list(prep.fmt.PORTER_APPS)):
                    with self.assertRaisesRegex(ValueError, "incomplete paired chain"):
                        prep.inputs(Path.cwd())
                chain["commit"] = "0" * 40
                with self.assertRaisesRegex(ValueError, "incomplete paired chain"):
                    prep.inputs(Path.cwd())

    def test_both_packs_and_independent_chain_digests(self):
        archive, fp = {}, {}
        for generation, key in (("v039", "pack_files"), ("v040", "v040_pack_files")):
            fp[key] = {}
            for app in prep.fmt.PORTER_APPS:
                for rel in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
                    data = (generation + rel).encode()
                    archive[f"files/porter-{generation}/{rel}"] = data
                    fp[key][rel] = {"bytes": len(data), "sha256": prep.fmt.sha256(data)}
        archive[prep.fmt.PORTER_PACK_INDEX] = prep.fmt.porter_pack_index(archive)
        files = prep.packs(archive, fp)
        self.assertEqual(len(files), 56)
        self.assertEqual(files["pack/V040/fp/Bluetooth.ids"], b"v040fp/Bluetooth.ids")
        archive["files/porter-v040/fp/Bluetooth.ids"] += b"x"
        with self.assertRaisesRegex(ValueError, "index"):
            prep.packs(archive, fp)
        archive[prep.fmt.PORTER_PACK_INDEX] = prep.fmt.porter_pack_index(archive)
        with self.assertRaisesRegex(ValueError, "digest"):
            prep.packs(archive, fp)

    def test_alias_expanded_once_and_logical_digest_checked(self):
        app = prep.fmt.PORTER_APPS[0]
        archive, table = {}, []
        target = "ab" * 16
        owner = bytes(16)
        for i in range(41):
            source = i.to_bytes(4, "big") + bytes(12)
            name = f"patches/{app}.{source.hex()[:8]}.lpd"
            body = b"LPD1" + bytes(4) + source + bytes(4) + bytes.fromhex(target) + bytes(8)
            archive[name] = body if i == 0 else b"LPA1" + owner
            table.append("|".join(["odex", app, source.hex(), target, name, prep.fmt.sha256(body)]))
        for name in prep.fmt.LP_ROLES["danpung"]:
            archive[name] = b"fixture"
        with patch.object(prep.fmt, "lp_table_rows", return_value=table):
            indexed = prep.deltas(archive)
            self.assertEqual(len(indexed), 41)
            for (_, source), data in indexed.items():
                self.assertEqual(data[:4], b"LPD1")
                self.assertEqual(data[8:24].hex(), source)
            table[-1] = table[-1].rsplit("|", 1)[0] + "|" + "0" * 64
            with self.assertRaises(SystemExit):
                prep.deltas(archive)

    def test_output_must_be_new_and_outside_inputs(self):
        root = Path.cwd()
        with patch.object(prep, "components") as build:
            with self.assertRaises(FileExistsError):
                prep.prepare(root, root, root)
            with self.assertRaisesRegex(ValueError, "inside input"):
                prep.prepare(root, root, root / "nested-forbidden")
            build.assert_not_called()


if __name__ == "__main__":
    unittest.main()
