from copy import deepcopy
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from hook_map import OWNER, PACKAGE, POINT, Unbound, read_map, resolve, unique_fields


class HookMapTest(unittest.TestCase):
    def setUp(self):
        self.catalog = {
            "app": "gpm", "package": PACKAGE,
            "points": [
                {"id": OWNER, "kind": "class", "find": {"name": "sample.Navigation"}},
                {"id": POINT, "kind": "method", "of": OWNER,
                 "find": {"name": "status", "params": ["int"], "ret": "void"}},
            ],
        }
        self.base = {OWNER: {"class": "sample.Navigation"},
                     POINT: {"method": "status", "params": ["int"], "ret": "void", "static": False}}
        self.car = {"apps": ["gpm"], "app_files": {"gpm": {"package": PACKAGE}}, "names": {}}

    def test_shared_base(self):
        self.assertEqual(resolve(self.catalog, self.base, self.car), "Lsample/Navigation;->status(I)V")

    def test_both_included_public_maps(self):
        root = Path(__file__).resolve().parents[1] / "navigation-maps"
        catalog = read_map(root / "core/hookpoints/gpm.json")
        base = read_map(root / "maps/base/gpm.json")
        expected = "Lcom/google/android/projection/protocol/NavigationStatus;->navigationStatusCallback(I)V"
        for model in ("neev", "ceev"):
            with self.subTest(model=model):
                car = read_map(root / "maps/hyundai" / model / "kor/260902/car.json")
                self.assertEqual(resolve(catalog, base, car), expected)

    def test_renamed_class_and_method(self):
        self.car["names"] = {OWNER: {"class": "sample.b.N"}, POINT: dict(self.base[POINT], method="x")}
        self.assertEqual(resolve(self.catalog, self.base, self.car), "Lsample/b/N;->x(I)V")

    def test_missing_or_unconfirmed_precedes_a_matching_name(self):
        for state in ({"missing": {POINT: "unavailable"}}, {"missing": {OWNER: "unavailable"}},
                      {"unconfirmed": [POINT]}, {"apps": []}, {"app_files": {}}):
            with self.subTest(state=state), self.assertRaises(Unbound):
                resolve(self.catalog, self.base, dict(self.car, **state))

    def test_contract_drift_or_multiple_targets_are_unbound(self):
        for change in ({"params": ["long"]}, {"ret": "int"}, {"static": True}, {"field": "other"}):
            self.car["names"] = {POINT: dict(self.base[POINT], **change)}
            with self.subTest(change=change), self.assertRaises(Unbound):
                resolve(self.catalog, self.base, self.car)
        self.car["names"] = {POINT: [self.base[POINT], self.base[POINT]]}
        with self.assertRaises(Unbound):
            resolve(self.catalog, self.base, self.car)

    def test_catalog_conflict_and_duplicate_json(self):
        conflict = deepcopy(self.catalog)
        conflict["points"].append(conflict["points"][-1])
        with self.assertRaises(Unbound):
            resolve(conflict, self.base, self.car)
        with self.assertRaises(Unbound):
            unique_fields([(POINT, {}), (POINT, {})])


if __name__ == "__main__":
    unittest.main()
