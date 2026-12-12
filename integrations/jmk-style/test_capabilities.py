import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from capabilities import DEFAULT_CATALOG, load_catalog, matching_features


class FirmwareFeatureTest(unittest.TestCase):
    def test_public_reference_row(self):
        table = load_catalog(DEFAULT_CATALOG)
        self.assertEqual(
            matching_features(table, "NEEV.KOR.0000.V039.001.260902"),
            ("phone_projection", "cluster_guidance", "climate_display"),
        )

    def test_model_revision_and_region_are_significant(self):
        table = {"MODEL.KOR.0000.A": ["screen"], "MODEL.KOR.0000.B": ["audio"]}
        self.assertEqual(matching_features(table, "MODEL.KOR.0000.B"), ("audio",))
        self.assertIsNone(matching_features(table, "OTHER.KOR.0000.A"))
        self.assertIsNone(matching_features(table, "MODEL.USA.0000.A"))

    def test_wildcard_is_not_firmware_evidence(self):
        self.assertIsNone(matching_features({"*": ["climate_display"]}, "NEW.KOR.0000.A"))
        self.assertIsNone(matching_features({"*": ["climate_display"]}, "*"))
        self.assertEqual(matching_features({"KNOWN": []}, "KNOWN"), ())

    def test_invalid_catalog(self):
        cases = ('{"K": ["a"], "K": ["b"]}', '{"K": [3]}', '{"K": ["a", "a"]}', '[]')
        with tempfile.TemporaryDirectory() as path:
            file = Path(path, "features.json")
            for data in cases:
                with self.subTest(data=data):
                    file.write_text(data, encoding="utf-8")
                    with self.assertRaises(ValueError):
                        load_catalog(file)


if __name__ == "__main__":
    unittest.main()
