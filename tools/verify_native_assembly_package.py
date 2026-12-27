"""Native 설치 ZIP의 규칙 구성을 확인하고 네이티브 5종의 NEMESIS 명령을 해당 프로필 순정 입력에 재생한다."""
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
from cp_history_check import backend_digest, check_universal_build, checkout_commit, verify_package_revision
from package_usb import template_engine
from vehicle_port import check_stock, dump, read_json, relative_file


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
        expect(fmt.native_receipt(builder), "Native 설치 ZIP의 영수증이 아닙니다")
    with ZipFile(BytesIO(inner)) as pack:
        expect(pack.testzip() is None, "inner CRC")
        members = {n: pack.read(n) for n in pack.namelist()}
        expect(len(members) == len(pack.namelist()), "duplicate inner members")
        adapter = ev6_codec.profile_uses_adapter(profile)
        expect(adapter == (ev6_codec.HELPER in members), "EV6 adapter: profile and inner libev6aac.so disagree")
        checkout_files = verify_checkout(builder, members["BUILD"], adapter)
        expect({n: fmt.sha256(b) for n, b in members.items()} == builder["members"], "member checksums")
        check_universal_build(builder, members["BUILD"])
        expect(builder.get("payload_sha256") == fmt.payload_sha256(members), "payload checksum")
        meta_info = fmt.validate_nemesis_meta(members["NEMESIS.data"], members)
        expect(not [n for n in members if n.startswith("files/native-porter/")
                    and n.rsplit("/", 1)[-1] not in fmt.NATIVE_RUNTIME_NAMES],
               "inner package still carries native corresponding sources")
        # validate_nemesis_meta가 두 세대의 규칙 14개, 목록 지문과 포터 실행기를 대조했다. 여기서는 섞인 DEX 입력을 막는다.
        rules = {n for n in members if n.startswith("files/dex-native/")} - {fmt.DEX_NATIVE_INDEX}
        expect(meta_info["dex_engine"] == builder.get("dex_engine") == "exec"
               and rules == set(fmt.DEX_NATIVE_RULES) and len(rules) == 14
               and fmt.native_dex_index(members) == members[fmt.DEX_NATIVE_INDEX]
               and meta_info["fast_delta_count"] == builder.get("fast_delta_count") == 0
               and not fmt.lp_table_rows(members, "danpung")
               and not any(n.endswith(".lpd") or n.startswith("files/porter") for n in members),
               "Native DEX 규칙 구성이 아닙니다")
        for tool in ("bin/lp-danpung", fmt.DEX_NATIVE_TOOL):
            expect(pack.getinfo(tool).external_attr >> 16 & 0o111, tool + " mode")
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
            "dex_engine": meta_info["dex_engine"], "native_rules": len(rules),
            "members": len(members), "features": results,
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
