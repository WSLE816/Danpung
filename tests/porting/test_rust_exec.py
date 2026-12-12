"""Rust 실행기의 기존 cfg/LPD/odex 인터페이스를 실제 정적 Linux 호스트 실행기로 검증."""
import hashlib
import os
from pathlib import Path
import runpy
import shutil
import struct
import subprocess
import tempfile
import unittest
import zlib

ROOT = Path(__file__).resolve().parents[2]


def lpd(before, after, compressed):
    body = struct.pack("<IiiiII", 1, 0, len(after), 0, 0, len(after)) + after
    if compressed:
        compressor = zlib.compressobj(9, zlib.DEFLATED, -15)
        body = compressor.compress(body) + compressor.flush()
    return (b"LPD1" + struct.pack("<I", len(before)) + hashlib.md5(before).digest()
            + struct.pack("<I", len(after)) + hashlib.md5(after).digest()
            + struct.pack("<II", int(compressed), len(body)) + body)


class RustExecTest(unittest.TestCase):
    def test_cfg_delta_and_dexopt(self):
        template = os.environ.get("DANPUNG_RUST_HOST_TEMPLATE")
        rustc = os.environ.get("DANPUNG_RUSTC") or shutil.which("rustc")
        if not template or not rustc:
            self.skipTest("정적 Linux HOST 실행기와 i686 musl rustc 필요")
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for folder in ("system/bin", "data/local/tmp", "patches"):
                (root / folder).mkdir(parents=True)
            probe = root / "probe.rs"
            probe.write_text('''
use std::{env,fs};
fn main() {
    let a:Vec<String>=env::args().collect();
    assert_eq!(a.len(),5); assert_eq!(a[1],"--preopt"); assert_eq!(a[4],"v=a o=v m=y u=n");
    assert_eq!(env::var("ANDROID_ROOT").unwrap(),"/system");
    assert!(env::var("BOOTCLASSPATH").unwrap().ends_with("/automotive.jar"));
    let zip=fs::read(&a[2]).unwrap();
    assert_eq!(&zip[..4],b"PK\\x03\\x04"); assert_eq!(&zip[30..41],b"classes.dex");
    assert!(zip.windows(8).any(|w| w==b"dex\\n035\\0"));
    let pos=zip.len()-22;
    assert_eq!(&zip[pos..pos+4],b"PK\\x05\\x06");
    let cd=u32::from_le_bytes(zip[pos+16..pos+20].try_into().unwrap()) as usize;
    assert_eq!(&zip[cd..cd+4],b"PK\\x01\\x02");
    fs::write(&a[3], if fs::metadata("/invalid").is_ok(){b"bad!"}else{b"dey\\n"}).unwrap();
}''', encoding="utf-8")
            sysroot = Path(subprocess.check_output([rustc, "--print", "sysroot"], text=True).strip())
            version = subprocess.check_output([rustc, "-vV"], text=True)
            host = next(line.removeprefix("host: ") for line in version.splitlines() if line.startswith("host: "))
            linker = sysroot / "lib" / "rustlib" / host / "bin" / "rust-lld"
            subprocess.run([rustc, "--edition=2021", "--target=i686-unknown-linux-musl", f"-Clinker={linker}", "-Clinker-flavor=ld.lld",
                            "-Clink-self-contained=yes", "-Crelocation-model=static", "-Cpanic=abort",
                            str(probe), "-o", str(root / "system/bin/dexopt")], check=True)
            before, after = b"test-stock", b"dex\n035\0fixture"
            src = root / "input"
            src.write_bytes(before)
            builder = runpy.run_path(str(ROOT / "tools/build-lp-danpung.py"))
            def run(*args):
                return subprocess.run(["unshare", "-Ur", "chroot", root, "/lp", *args],
                                      capture_output=True, timeout=30)
            for compressed in (False, True):
                patch = lpd(before, after, compressed)
                (root / "patches/input.lpd").write_bytes(patch)
                row={"kind":"odex","key":"Model","stock_md5":hashlib.md5(before).hexdigest(),
                     "out_md5":hashlib.md5(after).hexdigest(),"pkg_delta":"patches/input.lpd",
                     "delta_sha256":hashlib.sha256(patch).hexdigest()}
                exe=root/"lp"
                stamped,table=builder["stamp_role"](Path(template).read_bytes(),builder["ROLE_DEX"],"rust-legacy",
                                                    "0.9.7.2",builder["dex_rows"]([row]),audit=False)
                exe.write_bytes(stamped)
                (root/"files/lp").mkdir(parents=True,exist_ok=True)
                (root/"files/lp/manifest-dex.txt").write_bytes(table)
                exe.chmod(0o755)
                r=run("odex","Model","/input","/out")
                self.assertEqual(r.returncode,0,r.stderr)
                self.assertEqual((root/"out").read_bytes(),b"dey\n")
                (root/"invalid").touch()
                self.assertNotEqual(run("odex","Model","/input","/out").returncode,0)
                self.assertEqual((root/"out").read_bytes(),b"dey\n")
                (root/"invalid").unlink()
                self.assertEqual(list((root/"data/local/tmp").iterdir()),[])
            name=b"-/system/etc/permissions/com.hkmc.software.wifihotspot.xml"
            src.write_bytes(b"keep\r\n  "+name+b"\r\n"+name)
            self.assertEqual(run("cfg","featurexml","/input","/out").returncode,0)
            self.assertEqual((root/"out").read_bytes(),b"keep\r\n#  "+name+b"\r\n#"+name)
            src.write_bytes(b"keep")
            self.assertEqual(run("cfg","featurexml","/input","/out").returncode,10)
            self.assertFalse((root/"out").exists())


if __name__=="__main__":
    unittest.main()
