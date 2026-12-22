# SPDX-License-Identifier: GPL-3.0-or-later
"""Optional S2 image archive. The native and JVM sides must describe the same page."""
import hashlib
import io
import json
from pathlib import Path
import plistlib
import struct
import subprocess
import sys
import unittest
from zipfile import ZipFile
import zlib


ROOT = Path(__file__).resolve().parents[2]
DEMO = ROOT / "src/d-native/crates/d-danpung-cp/src/vspi-demo.bplist"
BASE = ROOT / "src/kr-cptheme/data/vspi-theme.bplist"
IMAGES = ROOT / "src/d-native/crates/d-carplay/src/vehicle-images.zip"


def accessories(path):
    items = plistlib.loads(path.read_bytes())["pluginConfigs"][0]["accessories"]
    return {a["iid"]: a for a in items}


class DemoAssets(unittest.TestCase):
    def test_reproducible_resources(self):
        subprocess.run([sys.executable, "-I", "-B", str(ROOT / "toolchain/native-features/cp_demo.py")],
                       check=True, timeout=60)

    def test_only_vehicle_page_and_image_service_change(self):
        base, demo = accessories(BASE), accessories(DEMO)
        self.assertEqual(list(base), list(demo))
        self.assertEqual({k for k in base if base[k] != demo[k]}, {768, 1280})
        self.assertEqual(base[768]["services"], demo[768]["services"][:1])
        images = demo[768]["services"][1]
        self.assertEqual((images["iid"], images["type"]), (776, 0x20000002))
        self.assertEqual(images["controls"], [
            {"iid": 778, "type": 0x48000008, "sender": 0, "hasResponse": True,
             "responseParameters": [{"name": "imageArchive", "format": 11}]}])
        ids = []
        fields = {}
        for a in demo.values():
            ids.append(a["iid"])
            for s in a["services"]:
                ids.append(s["iid"])
                ids.extend(c["iid"] for c in s.get("controls", []))
                for c in s.get("characteristics", []):
                    ids.append(c["iid"])
                    if a["iid"] == 1280:
                        fields[c["iid"]] = c
        self.assertEqual(len(ids), len(set(ids)))
        self.assertEqual(fields[1283]["initialValue"], "IONIQ 5")
        self.assertEqual(fields[1284]["initialValue"], "2022 · Long Range")
        self.assertEqual(fields[1300]["initialValue"], "단풍 · IONIQ 5")
        self.assertEqual(fields[1292]["initialValue"], "테크데모입니다.")
        self.assertTrue(fields[1286]["mutable"])
        self.assertEqual(fields[1355]["initialValue"], "3D 보기 · 3D View")
        self.assertEqual([i for i, c in fields.items() if c["writable"]], [1316, 1324, 1332, 1356])
        for i in (1316, 1324, 1332, 1356):
            self.assertEqual((fields[i]["type"], fields[i]["initialValue"], fields[i]["maximumValue"]),
                             (0x36000010, 0, 1))

    def test_image_archive(self):
        data = IMAGES.read_bytes()
        self.assertLessEqual(len(data), 32768)
        digest = hashlib.sha256(data).hexdigest()[:16]
        self.assertEqual(accessories(DEMO)[768]["services"][1]["characteristics"][0]["initialValue"], digest)
        with ZipFile(io.BytesIO(data)) as z:
            descriptors = json.loads(z.read("Contents.json"))["images"]
            self.assertEqual(len(descriptors), 16)
            self.assertEqual(len(z.infolist()), 17)
            pictures = set()
            for i, item in enumerate(descriptors):
                label = "danpung.ioniq5." + str(i)
                self.assertEqual(item["symbolName"], label)
                self.assertEqual(item["properties"], [
                    {"fileName": label + ".png", "appearance": k} for k in range(3)])
                picture = z.read(label + ".png")
                source = ROOT / "toolchain/native-features/cp_demo_frames" / f"{i:02d}.png"
                self.assertEqual(picture, source.read_bytes(), "the phone must receive the approved viewing angle")
                self.assertEqual(picture[:8], b"\x89PNG\r\n\x1a\n")
                self.assertEqual(struct.unpack(">II", picture[16:24]), (128, 128))
                size = struct.unpack(">I", picture[picture.index(b"IDAT")-4:picture.index(b"IDAT")])[0]
                self.assertEqual(len(zlib.decompress(picture.split(b"IDAT")[1][:size])), 128*129)
                pictures.add(picture)
            self.assertEqual(len(pictures), 16)


if __name__ == "__main__":
    unittest.main()
