"""Fast LPA1은 같은 앱의 승인된 LPD1 본문만 공유한다."""
import io
from pathlib import Path
import runpy
import unittest
import zipfile

from tests.porting.test_rust_exec import lpd
from tools import package_format as fmt
from tools.vehicle_port import delta_result


ROOT = Path(__file__).resolve().parents[2]


def stamped(rows, members):
    builder = runpy.run_path(str(ROOT / "tools/build-lp-danpung.py"))
    template = builder["TEMPLATE_PATH"].read_bytes()
    exe, table = builder["stamp_role"](template, "danpung", fmt.LABEL, fmt.PACKAGE_VERSION,
                                       builder["dex_rows"](rows), audit=False)
    return {**members, "bin/lp-danpung": exe, "files/lp/manifest-dex.txt": table}


def case(app, stock, output):
    key = fmt.md5(stock)
    name = f"patches/{app}.{key[:8]}.lpd"
    patch = lpd(stock, output, True)
    return dict(kind="odex", key=app, stock_md5=key, out_md5=fmt.md5(output),
                pkg_delta=name, delta_sha256=fmt.sha256(patch)), patch


class FastAliasTest(unittest.TestCase):
    def setUp(self):
        self.output = b"dex\n035\0test"
        self.stocks = sorted((b"aaa", b"bbb", b"ccc"), key=fmt.md5)
        self.cases = [case("HKMC_GPM", stock, self.output) for stock in self.stocks]
        self.rows = [row for row, _ in self.cases]
        self.deltas = {r["pkg_delta"]: b for r, b in self.cases}
        self.owner, self.a, self.b = self.deltas
        self.packed = fmt.share_fast_deltas(self.deltas)

    def test_logical_digests_and_physical_members(self):
        self.assertEqual(self.packed, fmt.share_fast_deltas(dict(reversed(list(self.deltas.items())))))
        ref = b"LPA1" + bytes.fromhex(fmt.md5(self.stocks[0]))
        self.assertEqual(self.packed, {self.owner: self.deltas[self.owner], self.a: ref, self.b: ref})
        self.assertNotEqual(fmt.payload_sha256(self.packed), fmt.payload_sha256(self.deltas))
        members = stamped(self.rows, self.packed)
        with zipfile.ZipFile(io.BytesIO(fmt.make_zip(members))) as z:
            for stock, row in zip(self.stocks, self.rows):
                name = row["pkg_delta"]
                d = fmt.read_fast_delta(z, name)
                self.assertEqual(d, self.deltas[name])
                self.assertEqual(fmt.read_fast_delta(members, name), d)
                self.assertEqual(fmt.sha256(d), row["delta_sha256"])
                self.assertEqual(delta_result(stock, d), self.output)

    def test_distinct_body_app_or_size_not_shared(self):
        own = {self.owner: self.deltas[self.owner]}
        self.assertEqual(fmt.share_fast_deltas(own), own)
        for app, stock, output in [("HKMC_DiPO", self.stocks[1], self.output),
                                   ("HKMC_GPM", self.stocks[1], self.output + b"!"),
                                   ("HKMC_GPM", b"four", self.output)]:
            r, data = case(app, stock, output)
            entries = {**own, r["pkg_delta"]: data}
            self.assertEqual(fmt.share_fast_deltas(entries), entries)

    def test_bad_reference_chain_and_digests_fail(self):
        members = stamped(self.rows, self.packed)
        ref = members[self.a]
        for key, value in (
            (self.a, ref + b"x"), (self.a, ref[:-1]), (self.a, b"LPA1" + bytes(16)),
            (self.a, b"LPA1" + self.deltas[self.a][8:24]),
            (self.a, b"LPA1" + self.deltas[self.b][8:24]),
            (self.b, b"LPA1" + self.deltas[self.a][8:24]),
            (self.owner, self.deltas[self.owner][:-1]), (self.owner, None),
            ("files/lp/manifest-dex.txt", b"bad"),
        ):
            tampered = members.copy()
            if value is None:
                del tampered[key]
            else:
                tampered[key] = value
            with self.subTest(key=key, value=value), self.assertRaises(SystemExit):
                fmt.read_fast_delta(tampered, self.b if key == self.b else self.a)
        for pos, field, value in ((0, "delta_sha256", "a"*64), (1, "delta_sha256", "b"*64),
                                  (0, "key", "HKMC_DiPO"), (0, "out_md5", "a"*32)):
            rows = [r.copy() for r in self.rows]
            rows[pos][field] = value
            mutated = stamped(rows, self.packed)
            with self.subTest(pos=pos, field=field), self.assertRaises(SystemExit):
                fmt.read_fast_delta(mutated, self.a)
