"""규칙 팩의 델타 압축. N 행의 공백만 변경하고 순정·조합·참조 데이터는 불변이다."""
from pathlib import Path
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
for directory in (ROOT, ROOT / "tools", ROOT / "toolchain/chain"):
    sys.path.insert(0, str(directory))

import porter_stage as ps


def new_class(body, name=b"pkg/Extra"):
    return b"N L%s; %s.smali %d\n" % (name, name, len(body)) + b"".join(s + b"\n" for s in body)


class PorterCompactionTest(unittest.TestCase):
    def test_instructions_and_whole_lines_only(self):
        top = [
            b".class public final Lpkg/Extra;", b".super Ljava/lang/Object;",
            b".field private f:I", b"    .annotation runtime Lpkg/Note;",
            b'        value = "  # test\\n   "', b"    .end annotation", b".end field",
            b".method public static run()V", b"    .registers 2",
        ]
        code = [
            b'    const-string v0, "   hi #  \\n .end method "',
            b"    :again", b"    invoke-static {v0}, Lpkg/Log;->add(Ljava/lang/String;)V",
            b"    return-void",
        ]
        inp = new_class(top + [b"", b"   ", *code, b"", b".end method", b""])
        expected = new_class(top + [s[4:] for s in code] + [b".end method"])
        self.assertEqual(ps.compact_injected_smali(inp), expected)
        self.assertEqual(ps.compact_injected_smali(expected), expected)

    def test_reference_pack_carries_compacted_deltas(self):
        import port_neev040_apps as pna

        raw = new_class([b".class public Lpkg/Extra;", b".method public static run()V", b"    .registers 1",
                         b"", b"    return-void", b".end method"])
        compact = ps.compact_injected_smali(raw)
        self.assertNotEqual(raw, compact)

        def write_pack(command, **_):
            pack = next(Path(c) for c in command if Path(c).name == "pack")
            for app in ps.PORTER_APPS:
                for name in (f"fp/{app}.zip", f"fp/{app}.ids", f"delta/{app}.delta", f"ref/{app}.res"):
                    (pack / name).write_bytes(raw if name.startswith("delta/") else b"x")

        with tempfile.TemporaryDirectory() as td, mock.patch.object(ps, "run_cmd", side_effect=write_pack), \
                mock.patch.object(ps, "compile_porter"), mock.patch.object(ps, "normalize_and_audit_fp_zip"), \
                mock.patch.object(ps, "_audit_delta_classes"), mock.patch.object(pna, "compile_neev040_classes"):
            tools = SimpleNamespace(java="java", smali_cp="cp", cache=None)
            out = Path(td) / "out"
            _, _, files, _, _ = ps.build_reference_pack(tools, Path(td), dict.fromkeys(ps.PORTER_APPS, "dex"), out, {},
                                                        firmware="261103")
            for app in ps.PORTER_APPS:
                self.assertEqual((out / f"pack/delta/{app}.delta").read_bytes(), compact)
                self.assertEqual(files[f"delta/{app}.delta"]["bytes"], len(compact))

    def test_edits_hash_reference_and_annotation_boundaries(self):
        # A/F/G and H counts refer to unmodified input blocks, including blank lines.
        stock = (b"C Lpkg/Oem;\nK test()V\nM abcd 0 1\nH 0 0 0 1 abc 2\n"
                 b"    return-void\n\nA added()V 3\n.method public added()V\n"
                 b"    return-void\n.end method\nF added:I 1\n.field public added:I\nE\n")
        footer = b"D Lpkg/Oem;\nR Lpkg/Oem; test()V\n"
        block = [b".class Lpkg/A;", b"", b".super Ljava/lang/Object;", b""]
        other = [b".class Lpkg/B;", b".super Lpkg/A;", b"    .annotation runtime Lpkg/Note;",
                 b'        value = "N Lpkg/A; pkg/A.smali 3"', b"    .end annotation"]
        a = new_class(block, b"pkg/A")
        b = new_class(other, b"pkg/B")
        out = ps.compact_injected_smali(stock + a + b + footer)
        self.assertEqual(out, stock + new_class(block[::2], b"pkg/A") + b + footer)
        self.assertEqual(ps.compact_injected_smali(stock + footer), stock + footer)

    def test_keep_whole_stock_edits_opaque(self):
        # No token inside an A/F/G or a replacement hunk is an N header.
        record = b"C Lpkg/Stock;\nA extra()V 1\nN from another context\nE\n"
        self.assertEqual(ps.compact_injected_smali(record), record)

    def test_reject_invalid_new_class(self):
        prefix = b"N Lpkg/A; pkg/A.smali "
        for raw in (prefix + b"0\n", prefix + b"-1\n", prefix + b"bad\n",
                    prefix + b"2\n.class Lpkg/A;\n", prefix + b"1\n.class Lpkg/B;\n",
                    prefix + b"1\n.class Lpkg/A;",
                    prefix + b"1\n.class Lpkg/A;\n.super Ljava/lang/Object;\n",
                    prefix + b"2\n.class Lpkg/A;\nK do()V\n", prefix + b"2\n.class Lpkg/A;\nE\n",
                    prefix + b"2\n.class Lpkg/A;\n.method public x()V\n",
                    b"N Lpkg/A; pkg/B.smali 1\n.class Lpkg/A;\n"):
            with self.subTest(raw=raw), self.assertRaises(ValueError):
                ps.compact_injected_smali(raw)


if __name__ == "__main__":
    unittest.main()
