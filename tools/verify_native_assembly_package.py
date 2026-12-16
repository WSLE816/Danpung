"""실제 r5 USB의 다섯 NEMESIS 명령을 해당 프로필 순정 입력에 재생한다."""
import argparse
import hashlib
from io import BytesIO
import json
import shutil
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
from zipfile import ZipFile

if __name__ == "__main__" and sys.flags.isolated:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import ev6_codec
import outer_sources
import package_format as fmt
from cp_history_check import backend_digest, checkout_commit, verify_package_revision
from package_usb import template_engine
from vehicle_port import check_stock, delta_result, dump, read_json, relative_file


def expect(condition, message):
    if not condition:
        raise ValueError(message)


def comment_byte(image):
    """Find one non-loaded compiler comment for a controlled, different whole-file fingerprint."""
    sh = struct.unpack_from("<I", image, 32)[0]
    step, count, names = struct.unpack_from("<HHH", image, 46)
    sections = [struct.unpack_from("<10I", image, sh + i * step) for i in range(count)]
    off, size = sections[names][4:6]
    strings = image[off:off+size]
    for name, kind, flags, _, at, length, *_ in sections:
        if strings[name:].split(b"\0", 1)[0] == b".comment" and kind == 1 and not flags & 2 and length:
            return at + length - 1
    return None


def verify_checkout(builder, build, adapter):
    revision = checkout_commit()
    verify_package_revision(builder, build, revision)
    expect(builder.get("backend_sources_sha256") == backend_digest(), "checkout backend sources mismatch")
    # Check the corresponding native source, build inputs and license notices against
    # the Git tree identified by the receipt, including dirty edits and missing files.
    root = outer_sources.ROOT
    paths = set(outer_sources.outer_source_map(include_adapter=adapter).values())
    paths.update(("LICENSE", "NOTICE.md", "THIRD_PARTY.md", "LICENSES/AGPL-3.0.txt",
                  "third_party/diplay-derived/LICENSE", "third_party/diplay-derived/NOTICE.md"))
    commands = ["git"]
    if (root / ".git").is_file() and shutil.which("git.exe"):
        commands.append("git.exe")
    for command in commands:
        proc = subprocess.run([command, "ls-tree", "-r", "-z", revision], cwd=root, capture_output=True, timeout=60)
        if proc.returncode == 0:
            break
    expect(proc.returncode == 0, "cannot read the receipt Git tree")
    blobs = {}
    for row in proc.stdout.split(b"\0"):
        if row:
            meta, name = row.split(b"\t", 1)
            mode, kind, oid = meta.split()
            if kind == b"blob":
                blobs[name.decode("utf-8")] = oid.decode("ascii")
    for rel in sorted(paths):
        oid = blobs.get(rel)
        expect(oid is not None, f"corresponding source missing from receipt commit: {rel}")
        raw = (root / rel).read_bytes()
        digest = hashlib.new("sha1" if len(oid) == 40 else "sha256")
        digest.update(f"blob {len(raw)}\0".encode("ascii"))
        digest.update(raw)
        expect(digest.hexdigest() == oid, f"checkout differs from receipt commit: {rel}")
    for rel in ("NOTICE.md", "THIRD_PARTY.md", "third_party/diplay-derived/NOTICE.md"):
        notice = (root / rel).read_text(encoding="utf-8")
        expect(any("libDCarPlay.so" in line and "설치 USB ZIP" in line and "GPL-3.0-only" in line
                   for line in notice.splitlines()), "distribution license missing from " + rel)
    return len(paths)


def verify(usb_path, profile, stock, qemu):
    check_stock(profile, stock)
    raw = usb_path.read_bytes()
    with ZipFile(BytesIO(raw)) as usb:
        expect(usb.testzip() is None, "outer CRC")
        expect(len(usb.namelist()) == 3 and set(usb.namelist()) == fmt.OUTER_INSTALL_MEMBERS, "outer USB members")
        ini, _ = fmt.parse_ini_strict(usb.read("NEMESIS.data").decode("utf-8"))
        inner = usb.read(ini["nemesis"]["path"])
        builder = json.loads(usb.read("BUILD_RECEIPT.json"))
        expect(fmt.sha256(inner) == builder["package_sha256"], "inner checksum")
        expect(builder.get("outer_sources") == 0, "receipt outer_sources mismatch")
    with ZipFile(BytesIO(inner)) as pack:
        expect(pack.testzip() is None, "inner CRC")
        members = {n: pack.read(n) for n in pack.namelist()}
        expect(len(members) == len(pack.namelist()), "duplicate inner members")
        adapter = ev6_codec.profile_uses_adapter(profile)
        expect(adapter == (ev6_codec.HELPER in members), "EV6 adapter: profile and inner libev6aac.so disagree")
        checkout_files = verify_checkout(builder, members["BUILD"], adapter)
        expect({n: fmt.sha256(b) for n, b in members.items()} == builder["members"], "member checksums")
        meta_info = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
        expect(not [n for n in members if n.startswith("files/native-porter/")
                    and n.rsplit("/", 1)[-1] not in fmt.NATIVE_RUNTIME_NAMES],
               "inner package still carries native corresponding sources")
        dex_engine = meta_info["dex_engine"]
        expect(builder.get("dex_engine") in (None, dex_engine), "receipt dex_engine mismatch")
        # DANPUNG_LP_MANIFEST_V2 binds every Fast LPD and both official Universal packs.
        dex_rows = fmt.lp_table_rows(members, "danpung")
        expect(pack.getinfo("bin/lp-danpung").external_attr >> 16 & 0o111, "lp-danpung mode")
        if dex_engine == "dex":
            expect(not any(n.lower().endswith(".lpd") for n in members) and not dex_rows,
                   "unexpected LPD member or Universal odex row")
        else:
            if builder.get("test_build"):
                want_rows = {("neev040",): 7, ("neev",): 14, ("neev", "ax1"): 28}.get(tuple(builder.get("vehicles", ())))
            else:
                want_rows = fmt.OFFICIAL_FAST_DELTA_COUNT
            expect(meta_info["fast_delta_count"] == want_rows == len(dex_rows)
                   and builder.get("fast_delta_count") in (None, want_rows)
                   and not any(n.startswith(("files/porter/", "files/porter-")) for n in members),
                   "fast package odex delta contract")
            stamped = {}
            for line in dex_rows:
                kind, app_key, s_md5, o_md5, p_rel, _d_sha = line.split("|")
                expect(kind == "odex", "unexpected non-odex manifest row")
                stamped[(app_key, s_md5)] = (o_md5, p_rel)
            for row in profile["patches"]:
                if row["kind"] != "odex":
                    continue
                stock_odex = relative_file(stock, row["stock_rel"]).read_bytes()
                s_md5 = hashlib.md5(stock_odex).hexdigest()
                expect((row["key"], s_md5) in stamped, f"fast manifest missing {row['key']} ({s_md5})")
                o_md5, p_rel = stamped[(row["key"], s_md5)]
                restored = delta_result(stock_odex, fmt.read_fast_delta(members, p_rel))
                expect(restored.startswith(b"dex\n035\x00") and hashlib.md5(restored).hexdigest() == o_md5,
                       f"fast LPD1 restore mismatch for {row['key']}")
        meta, _ = fmt.parse_ini_strict(members["NEMESIS.data"].decode("utf-8"))
        expect(meta["nemesis"]["package-version"] == fmt.PACKAGE_VERSION, "package version")
        expect(pack.getinfo("bin/lp-native-porter").external_attr >> 16 & 0o111, "porter mode")
    results = []
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        for member, value in members.items():
            if (member == "bin/lp-native-porter" or member.startswith("files/native-porter/")
                    or member.startswith("files/lp/")):
                dest = relative_file(work, member)
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(value)
        exe = work / "bin/lp-native-porter"
        exe.chmod(0o755)
        src, dst = work / "chain-input", work / "chain-result"
        for index, (name, feature) in fmt.NATIVE_TARGETS.items():
            row = next(r for r in profile["patches"] if r["index"] == index and r["key"] == name)
            spec = meta[f"patch.{index}"]
            expect(spec["target"] == "/system/lib/" + name and
                   spec["args"] == "fragment " + feature and spec["tool"] == "bin/lp-native-porter", name)
            original = relative_file(stock, row["stock_rel"]).read_bytes()
            src.write_bytes(original)
            args = [str(qemu), str(exe), *spec["args"].split(), str(src), str(dst)]
            def run():
                return subprocess.run(args, cwd=work, capture_output=True, timeout=45)
            first = run()
            expect(first.returncode == 0, f"{name}: {first.stderr.decode(errors='replace')}")
            output = dst.read_bytes()
            expect(src.read_bytes() == original and row["output_sha256"] == fmt.sha256(output)
                   and row["out_md5"] == hashlib.md5(output).hexdigest(), name + ": output")
            src.write_bytes(output)
            expect(run().returncode == 0 and dst.read_bytes() == output, name + ": repeat")
            marker = comment_byte(original)
            shifted = None
            if marker is not None:
                candidate = bytearray(original)
                candidate[marker] ^= 1
                src.write_bytes(candidate)
                wanted = bytearray(output)
                wanted[marker] ^= 1
                expect(run().returncode == 0 and dst.read_bytes() == wanted and src.read_bytes() == candidate,
                       name + ": independent comment")
                shifted = fmt.sha256(candidate)
            src.write_bytes(original)
            fp = work / f"files/native-porter/{feature}/fragment.fp"
            valid = fp.read_bytes()
            previous = dst.read_bytes()
            fp.write_bytes(valid + b"x")
            expect(run().returncode != 0 and dst.read_bytes() == previous, name + ": rejected fingerprint")
            fp.write_bytes(valid)
            # V2 external table: one flipped byte must be refused with the previous output preserved.
            table = work / fmt.LP_ROLES["native-porter"][1]
            good_table = table.read_bytes()
            table.write_bytes(good_table[:-2] + bytes([good_table[-2] ^ 1]) + good_table[-1:])
            expect(run().returncode == 2 and dst.read_bytes() == previous, name + ": rejected table")
            table.write_bytes(good_table)
            results.append({"target": name, "feature": feature, "stock_sha256": fmt.sha256(original),
                            "output_sha256": fmt.sha256(output), "same_size": len(original) == len(output),
                            "different_input_sha256": shifted, "repeat_identical": True,
                            "damaged_fingerprint_preserves_output": True,
                            "damaged_table_preserves_output": True})
    return {"profile": profile["id"], "zip_sha256": fmt.sha256(raw), "zip_bytes": len(raw),
            "dex_engine": dex_engine, "fast_delta_count": meta_info["fast_delta_count"],
            "native_lpd_members": 0, "members": len(members), "features": results,
            "outer_sources": 0, "source_commit": builder["commit"], "checkout_files": checkout_files,
            "lp_tables": {role: fmt.sha256(members[table]) for role, (_, table) in fmt.LP_ROLES.items()}}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("package", "profile", "stock", "receipt"):
        parser.add_argument("--" + key, type=Path, required=True)
    parser.add_argument("--qemu", type=Path)
    args = parser.parse_args()
    data = verify(args.package, read_json(args.profile), args.stock,
                  args.qemu or template_engine().find_qemu(None))
    args.receipt.write_bytes(dump(data))
    print(data["profile"], len(data["features"]), data["zip_sha256"])
