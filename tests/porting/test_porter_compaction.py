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

    def test_single_carplay_transfer_requires_all_original_field_slots(self):
        import collections
        import port_neev040_apps as pna

        selector = (".method private static transfer(Lkr/danpung/DanpungCpStandard$Progress;"
                    "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;II)Z")
        names = collections.Counter(DU=3, Am=3, aR=3, aX=2, bb=2, bd=4, DK=1,
                                    DO=1, DQ=1, DP=1, DM=2, ba=1, DR=1, DS=1)
        aliases = {key: value for text in pna.REFLECTION.values()
                   for key, value in zip(text.split()[::2], text.split()[1::2])}
        once = collections.Counter(bd=1, aR=1, aX=1, bb=1)
        def fields(c):
            return "".join(f'    const-string v0, "{name}"\n' for name in c.elements())
        sample = selector + "\n" + fields(once) + ".end method\n" + fields(names - once)
        self.assertEqual(pna.handoff_references(sample, aliases), -4)
        angle = (".method static declared-synchronized commitDisplay(Ljava/lang/Object;II)V\n.end method\n"
                 ".method static declared-synchronized maneuverAngleSign(Ljava/lang/Object;)I\n"
                 'const-string v2, "DU"\n'
                 "invoke-static {p0, v2}, Lkr/danpung/DanpungCpStandard;->integer(Ljava/lang/Object;Ljava/lang/String;)I\n"
                 "move-result v4\n"
                 "invoke-static {p0, v4}, Lkr/danpung/DanpungCpStandard;->observed(Ljava/lang/Object;I)I\n.end method\n")
        r7 = sample.replace(fields(collections.Counter(DU=2)), angle)
        self.assertEqual(pna.handoff_references(r7, aliases), -5)
        for invalid in (r7.replace("p0, v4", "p0, v5"), r7.replace("p0, v2", "p0, v1"),
                        r7 + fields(collections.Counter(DU=1)), r7.replace("observed(", "other(")):
            with self.assertRaises(ValueError):
                pna.handoff_references(invalid, aliases)
        with self.assertRaises(ValueError):
            pna.handoff_references(r7, dict(aliases, DU="DU"))
        self.assertEqual(pna.handoff_references(".method old\n.end method", aliases), 0)
        for n in names:
            with self.assertRaises(ValueError):
                pna.handoff_references(sample.replace(f'"{n}"', '"unknown"', 1), aliases)
        for n in once:
            with self.assertRaises(ValueError):
                pna.handoff_references(sample, dict(aliases, **{n: "wrong"}))

    def test_turn_readers_and_field_key_register_are_bound(self):
        import port_neev040_apps as pna
        import re
        suffix = ("field(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;",
                  "integer(Ljava/lang/Object;Ljava/lang/String;)I",
                  "safeIntField(Ljava/lang/Object;Ljava/lang/String;I)I")
        std = pna._SHARED_DECL + "\n" + "".join(".method static " + s + "\n" for s in suffix)
        def calls(counts):
            return "".join(("invoke-static {p0, v3}, Lkr/danpung/DanpungCpStandard;->" + name + "\n") * n
                           for n, name in zip(counts, suffix))
        inputs = dict(DanpungCpTurn=calls((24, 8, 8)), DanpungCpLaneSet=calls((1, 0, 0)),
                      DanpungJunction=calls((4, 4, 2)))
        pna.shared_field_reads(std, inputs)
        legacy = ".method private static " + suffix[0] + "\n"
        pna.shared_field_reads(pna._SHARED_DECL, dict(DanpungCpTurn=legacy))
        for key, src in inputs.items():
            for bad in (src.replace("CpStandard;", "CpTurn;", 1), src + calls((1, 0, 0)),
                        src.replace("->field(", "->f(", 1)):
                with self.assertRaises(ValueError):
                    pna.shared_field_reads(std, dict(inputs, **{key: bad}))
        for bad in (pna._SHARED_DECL, std.replace("safeIntField(", "missing("), std.replace("declared(", "other(")):
            with self.assertRaises(ValueError):
                pna.shared_field_reads(bad, inputs)
        for key in ("bd", "Ak"):
            line = 'const-string/jumbo v3, "' + key + '"\n' + calls((1, 0, 0))
            shared = pna.turn_field_call(inputs["DanpungCpTurn"], key)
            old = pna.turn_field_call(legacy, key)
            self.assertRegex(line, shared)
            self.assertRegex(line.replace("CpStandard;", "CpTurn;"), old)
            for bad in (line.replace('"'+key+'"', '"Am"'), line.replace("p0, v3", "p0, v2"),
                        line.replace("CpStandard;", "CpTurn;")):
                self.assertIsNone(re.search(shared, bad))

    def test_preview_reader_is_shared_and_uses_the_exact_v040_fields(self):
        import port_neev040_apps as pna
        aliases = {key: value for text in pna.REFLECTION.values()
                   for key, value in zip(text.split()[::2], text.split()[1::2])}
        name = "maneuverFacts(Ljava/lang/Object;)Lkr/danpung/DanpungCpStandard$Facts;"
        call = "invoke-static {p1}, Lkr/danpung/DanpungCpStandard;->" + name + "\n"
        turn = (".method public static aheadIcon(Ljava/lang/Object;Ljava/lang/Object;I)I\n"
                + call + "->decide(IIIIIJJ)I\n.end method")
        standard = call + ".method static " + name + "\n" + "".join(
            f'const-string v0, "{key}"\n->integer(\n' for key in ("DM", "DR", "DS", "DU")
        ) + "->observed(\n.end method"
        pna.preview_references(turn, standard, aliases)
        pna.preview_references("", "", aliases)
        for field in ("DM", "DR", "DS", "DU"):
            with self.assertRaises(ValueError):
                pna.preview_references(turn, standard, dict(aliases, **{field: "wrong"}))
        for invalid in ("", standard.replace("->observed(", ""), standard.replace(call, ""),
                        standard.replace('"DS"', '"DR"'), standard.replace('->integer(', '', 1)):
            with self.assertRaises(ValueError):
                pna.preview_references(turn, invalid, aliases)
        with self.assertRaises(ValueError):
            pna.preview_references(turn.replace(call, ""), standard, aliases)

    def test_junction_releases_only_the_original_cluster_reference(self):
        import port_neev040_apps as pna
        aliases = {k: v for text in pna.REFLECTION.values() for k, v in zip(text.split()[::2], text.split()[1::2])}

        def stub(name, keys):
            return ".method " + name + "\n" + "".join(
                f'const-string v0, "{k}"\n' for k in keys) + ".end method\n"

        route = stub("static route(Ljava/lang/Object;J[I)V", "Ak aR bd Am DM DR DS DM".split())
        ctx = stub("static context(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", ["Ak"])
        get = "invoke-virtual {v2}, Ljava/lang/ref/WeakReference;->get()Ljava/lang/Object;\n"
        clear = (".method private static clearOwn(Ljava/lang/Object;I)V\n" + get
                 + "sget-object v2, Lkr/danpung/DanpungJunction;->shownCluster:Ljava/lang/ref/WeakReference;\n"
                 + get + ".end method\n")
        src = route + ctx + clear + stub("static laneGuidanceIndex(Ljava/lang/Object;)I", ["DV"])
        self.assertEqual(pna.junction_references(src, aliases), -1)
        self.assertEqual(pna.junction_references(".method static route(Ljava/lang/Object;)V", aliases), 0)
        for k in "Ak aR bd Am DM DR DS DV".split():
            with self.assertRaises(ValueError):
                pna.junction_references(src, dict(aliases, **{k: "wrong"}))
            with self.assertRaises(ValueError):
                pna.junction_references(src.replace(f'"{k}"', '"Al"', 1), aliases)
        for bad in [src + ctx, src.replace("shownCluster", "owner"), src.replace(get, "", 1),
                    src.replace(get, 'const-string v3, "Ak"\n' + get, 1), src.replace(clear, "")]:
            with self.assertRaises(ValueError):
                pna.junction_references(bad, aliases)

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
