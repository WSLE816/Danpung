"""조각을 비운 LPD1을 엔진의 독립 복원기로 검증한다."""
import hashlib
import json
import os
from pathlib import Path
import struct
import sys
import unittest
import zlib


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault
from asm_companion import blank_slots
from native_asm import Elf
from vehicle_port import delta_result


def md5(blob):
    return hashlib.md5(blob).hexdigest()


def lpd(src, output, controls, diff, extra, compressed=True):
    raw = (struct.pack("<I", len(controls)) + b"".join(struct.pack("<iii", *row) for row in controls)
           + struct.pack("<I", len(diff)) + diff + struct.pack("<I", len(extra)) + extra)
    encoder = zlib.compressobj(9, zlib.DEFLATED, -15)
    packed = encoder.compress(raw) + encoder.flush() if compressed else raw
    return (b"LPD1" + struct.pack("<I", len(src)) + hashlib.md5(src).digest()
            + struct.pack("<I", len(output)) + hashlib.md5(output).digest()
            + struct.pack("<II", int(compressed), len(packed)) + packed)


class CompanionTest(unittest.TestCase):
    def test_crosses_diff_extra_and_control_boundaries(self):
        source = b"abcde"
        # Control row 2 and row 3 both start at source offset 3 (backward seek).
        expected = b"bcXYfgabcg"
        rows = [(2, 2, 1), (2, 3, -2), (1, 0, 0)]
        slots = [{"file_offset": 8, "fragment_hex": expected[8:].hex()},
                 {"file_offset": 1, "fragment_hex": expected[1:7].hex()}]
        base = b"b" + bytes(6) + b"b" + bytes(2)
        for compressed in (False, True):
            delta = lpd(source, expected, rows, bytes([1, 1, 2, 2, 3]), b"XYabc", compressed)
            self.assertEqual(delta_result(source, delta), expected)
            result = blank_slots(delta, slots, md5(base))
            self.assertEqual(delta_result(source, result), base)
            self.assertEqual(struct.unpack_from("<I", result, 44)[0], 1)

    def test_refuses_bad_inputs(self):
        source, target = b"", b"ABC"
        delta = lpd(source, target, [(0, 3, 0)], b"", target)
        sample = {"file_offset": 0, "fragment_hex": "41"}
        h = md5(b"\0BC")
        def rejected(data=delta, slots=None, digest=h):
            with self.assertRaises(ValueError):
                blank_slots(data, [sample] if slots is None else slots, digest)
        rejected(delta[:51])
        rejected(delta[:-1])
        rejected(delta[:44] + struct.pack("<I", 8) + delta[48:])
        rejected(delta[:48] + struct.pack("<I", len(delta) - 51) + delta[52:] + b"X")
        rejected(lpd(source, target, [(0, 2, 0)], b"", target))
        rejected(lpd(source, target, [(-1, 3, 0)], b"", target))
        rejected(lpd(source, target, [(3, 0, 0)], b"ZZZ", b""))
        for slots in ([], [None], [sample, sample], [dict(sample, file_offset=True)],
                      [dict(sample, file_offset=-1)], [dict(sample, file_offset=3)],
                      [dict(sample, fragment_hex="4 1")], [dict(sample, fragment_hex="00")]):
            rejected(slots=slots)
        rejected(digest="a" * 31)

    def test_real_reference_libraries(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        recipes = ROOT / "toolchain/native-recipes"
        catalog = {row["id"]: row for row in json.loads((recipes / "catalog.json").read_text())["features"]}
        for model in ("neev", "ax1"):
            lib = vault / "stock/hyundai" / model / "kor/260902/system/lib"
            if not lib.is_dir():
                self.skipTest("두 V039 모델의 순정 입력 필요")
            for feature in ("aa-version-priority", "iap2-lane-value"):
                recipe = json.loads((recipes / feature / "recipe.json").read_text())
                with self.subTest(model=model, feature=feature):
                    name = recipe["soname"]
                    source = (lib / name).read_bytes()
                    # Exercise the archived r4 companion at its own pinned input and output.
                    variant = next(v for v in catalog[feature]["variants"]
                                   if v["stock_sha256"] == hashlib.sha256(source).hexdigest())
                    delta = (ROOT / variant["companion_delta"]).read_bytes()
                    self.assertEqual(hashlib.sha256(delta).hexdigest(), variant["companion_delta_sha256"])
                    output = delta_result(source, delta)
                    self.assertEqual(hashlib.sha256(output).hexdigest(), variant["release_output_sha256"])
                    elf = Elf(output, 3)
                    base, slots = bytearray(output), []
                    for spec in recipe["slots"]:
                        step, width = spec["alignment"], spec["anchor_size"]
                        start = (-elf.text.address - spec["offset"]) % step
                        hits = [i for i in range(start, len(elf.code) - width + 1, step)
                                if hashlib.sha256(elf.code[i:i+width]).hexdigest() == spec["patched_anchor_sha256"]]
                        self.assertEqual(len(hits), 1)
                        offset = elf.text.offset + hits[0] + spec["offset"]
                        size = spec["size"]
                        fragment = output[offset:offset+size]
                        self.assertEqual(hashlib.sha256(fragment).hexdigest(), spec["output_sha256"])
                        slots.append({"file_offset": offset, "fragment_hex": fragment.hex()})
                        base[offset:offset+size] = bytes(size)
                    self.assertNotEqual(base, output)
                    self.assertEqual(delta_result(source, blank_slots(delta, slots, md5(base))), base)


if __name__ == "__main__":
    unittest.main()
