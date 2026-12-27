# SPDX-License-Identifier: GPL-3.0-or-later
"""Compile Danpung's textual edits to relocatable native input on the build host.

Only the native normalizer, the two reference stock systems and source patches
are inputs. The smali tools are host assemblers, independent of porter.Main.
Source-annotated method fragments are transient and never installed.
"""
from __future__ import annotations
import concurrent.futures
import hashlib
from pathlib import Path
import re
import subprocess
import tempfile

APPS = ("HKMC_GPM", "HKMC_DiPO", "HKMC_Navi_ExSL", "Iap2ServerApp",
        "PhoneProjection", "Bluetooth", "HKMC_BtSettings")
LABEL = re.compile(r":(?:cond|goto|try_start|try_end|catch|catchall|pswitch|pswitch_data|sswitch|sswitch_data|array)_[0-9a-f]+(?![a-zA-Z0-9_])")
MARK = re.compile(r"\x02(\d+)\x03")
DEBUG = (".line ", ".local ", ".end local", ".restart local", ".prologue", ".param ", ".source ")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def fingerprint(lines):
    return hashlib.sha1("\n".join(lines).encode("utf8")).hexdigest()[:16]


def edits(source: Path):
    """Read the reviewed class additions, declarations and K/H method edits."""
    lines = iter(source.read_text(encoding="utf-8").split("\n"))
    records = {}
    current = None

    def block(count):
        require(0 <= count <= 200000, "edit length")
        return [next(lines) for _ in range(count)]

    for line in lines:
        if not line or line.startswith(("R ", "D ")):
            continue
        tag, _, key = line.partition(" ")
        if tag in ("C", "N"):
            cls = key.split()[0]
            require(cls not in records and current is None, "duplicate or nested class")
            if tag == "N":
                records[cls] = {"new": block(int(key.split()[-1]))}
            else:
                current = records[cls] = {"K": {}, "extra": []}
        elif tag == "E":
            require(current is not None, "invalid method list")
            current = None
        elif tag in ("F", "A"):
            require(current is not None, "member outside class")
            current["extra"] += block(int(key.split()[-1]))
        elif tag == "K":
            require(current is not None and key not in current["K"], "invalid edit target")
            marker, shape, regs, count = next(lines).split()
            require(marker == "M", "missing method")
            ops = []
            for _ in range(int(count)):
                tag, first, last, start, stop, check, size = next(lines).split()
                require(tag == "H", "missing hunk")
                ops.append((*map(int, (first, last, start, stop)), check, block(int(size))))
            current["K"][key] = shape, int(regs), ops
        else:
            raise ValueError("unsupported source record " + tag)
    require(current is None and records, "incomplete source")
    return records


def canonical(method):
    """Retain original instruction addresses as temporary .line markers."""
    code = []
    pc = None
    for raw in method:
        row = raw.strip()
        if row.startswith("#@"):
            pc = int(row[2:], 16)
        if not row or row.startswith(("#", *DEBUG)):
            continue
        instruction = pc is not None and (not row.startswith((".", ":")) or
                                         row.startswith((".array-data", ".packed-switch", ".sparse-switch")))
        code.append((row, pc if instruction else None))
        if instruction:
            pc = None
    return code


def splice(method, edit, label):
    shape, delta, changes = edit
    code = canonical(method)
    require(fingerprint([LABEL.sub(":L", line) for line, _ in code]) == shape, "shape mismatch " + label)
    regs, = [i for i, (line, _) in enumerate(code) if line.startswith(".registers ")]
    count = int(code.pop(regs)[0].split()[1]) + delta
    targets = {s: f"\x02{i}\x03" for i, (s, _) in enumerate(code) if LABEL.fullmatch(s)}
    norm = [LABEL.sub(lambda m: targets.get(m[0], m[0]), s) for s, _ in code]
    result = code.copy()
    limit = len(code)
    for first, last, start, stop, check, lines in reversed(changes):
        require(0 <= start <= first <= last <= stop <= len(code) and last <= limit, "invalid hunk " + label)
        require(fingerprint(norm[start:stop]) == check, "edit context mismatch " + label)
        def replace(m):
            dest = code[int(m[1])][0]
            require(LABEL.fullmatch(dest), "unresolved label " + label)
            return dest
        result[first:last] = [(MARK.sub(replace, line), None) for line in lines]
        limit = first
    result.insert(regs, (".registers " + str(count), None))
    out = []
    for line, pc in result:
        if pc is not None:
            out.append(f".line {pc + 1}")
        out.append(line)
    return out


def assemble(source, original, temp, java, classpath):
    """Assemble new classes and edited method skeletons. Nothing else is exported."""
    from common import ensure_case_sensitive_dir
    raw, asm = ensure_case_sensitive_dir(temp / "ref"), temp / "asm"
    asm.mkdir()
    ref = {}
    names = sorted(k for k, v in source.items() if "K" in v)
    subprocess.run([java, "-XX:ActiveProcessorCount=2", "-cp", classpath, "org.jf.baksmali.Main",
                    "d", "-a", "17", "-j", "2", "--code-offsets", "--classes", ",".join(names),
                    "-o", raw, original], check=True, timeout=180)
    for path in raw.rglob("*.smali"):
        text = path.read_text(encoding="utf8").split("\n")
        name = text[0].split()[-1]
        ref[name] = {}
        start = None
        for line, row in enumerate(text):
            if row.startswith(".method "):
                start = line
            elif row == ".end method":
                require(start is not None, "missing method")
                ref[name][text[start].split()[-1]] = text[start:line+1]
                start = None
    require(set(ref) == set(names), "missing reference classes")
    for idx, (name, st) in enumerate(source.items()):
        if "new" in st:
            body = st["new"]
        else:
            body = [".class public " + name, ".super Ljava/lang/Object;", *st["extra"]]
            for key, op in st["K"].items():
                body.extend(splice(ref[name][key], op, name + "->" + key))
        (asm / f"class{idx}.smali").write_text("\n".join(body) + "\n", encoding="utf8", newline="\n")
    out = temp / "fragments.dex"
    subprocess.run([java, "-XX:ActiveProcessorCount=2", "-cp", classpath, "org.jf.smali.Main",
                    "a", "-a", "18", "-j", "2", "-o", out, asm], check=True, timeout=180)
    require(out.is_file(), "assembly failed")
    return out


def compile_rules(tool: Path, stocks: dict, packs: dict, output: Path, java: str, classpath: str):
    """Produce fourteen rules, using only two stock systems and Danpung edits."""
    require(stocks.keys() == packs.keys() == {"V039", "V040"}, "two generations required")

    def build(task):
        generation, app = task
        stock = stocks[generation]
        records = edits(packs[generation] / "delta" / f"{app}.delta")
        spec = "".join(
            f"N {name}\n" if "new" in record else
            f"C {name}\n" + "".join(f"K {key}\n" for key in record["K"])
            for name, record in records.items()
        )
        dest = output / generation / f"{app}.dnp"
        with tempfile.TemporaryDirectory(prefix="native-asm-") as folder:
            work = Path(folder)
            base = work / "original.dex"
            keys = work / "edits.txt"
            keys.write_text(spec, encoding="utf-8", newline="\n")
            subprocess.run([tool, "normalize", stock / "app" / f"{app}.odex",
                            stock / "framework", base], check=True, timeout=180)
            fragment = assemble(records, base, work, java, classpath)
            subprocess.run([tool, "compile", base, fragment, keys, dest],
                           check=True, stdout=subprocess.PIPE, timeout=180)
        return (generation, app, sum(len(v.get("K", ())) for v in records.values()))

    for gen in stocks:
        (output / gen).mkdir(parents=True, exist_ok=False)
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        results = list(pool.map(build, [(g, app) for g in stocks for app in APPS]))
    return {g: {app: n for gen, app, n in results if gen == g} for g in stocks}
