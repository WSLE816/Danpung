"""NEMESIS의 공식 상태 파일 형식으로 DCore의 단독·공동 판정을 실행한다."""
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
if __name__ == "__main__":
    sys.path.insert(0, str(ROOT))
STOCK = "a" * 32
PIN = hashlib.md5(b"danpung output").hexdigest()


class PackageBinaryIntegrityTest(unittest.TestCase):
    def test_d_runtime_requires_registered_product_pins(self):
        sys.path.insert(0, str(ROOT / "tools"))
        self.addCleanup(sys.path.pop, 0)
        import package_format as fmt
        import package_usb

        core = b"\x7fELF-core"
        members = {"bin/DCore": core}
        product_keys = {"bin/DCore": "d-native/bin/DCore"}
        for name in ("libDLanes.so", "libDCarPlay.so", "libDAA.so"):
            data = b"\x7fELF-" + name.encode()
            member = fmt.d_lib_member(fmt.LABEL, name, data)
            members[member] = data
            product_keys[member] = "d-native/" + name
        pins = {key: fmt.sha256(members[member]) for member, key in product_keys.items()}
        package_usb.audit_binaries(members, pins)
        for member, pin in product_keys.items():
            with self.subTest(tampered=member), self.assertRaisesRegex(ValueError, "해시 불일치"):
                data = members[member]
                changed = data[:-1] + bytes([data[-1] ^ 1])
                package_usb.audit_binaries({**members, member: changed}, pins, overrides=(member,))
            with self.subTest(missing_pin=pin), self.assertRaisesRegex(ValueError, "배포 목록 밖"):
                # ZIP 멤버 이름으로 등록한 핀은 d-native 제품 핀을 대신할 수 없다.
                wrong_namespace = dict(pins)
                wrong_namespace[member] = wrong_namespace.pop(pin)
                package_usb.audit_binaries(members, wrong_namespace)

        extra = fmt.d_lib_member(fmt.LABEL, "libDUnknown.so", core)
        with self.assertRaisesRegex(ValueError, "배포 목록 밖"):
            package_usb.audit_binaries({**members, extra: core}, pins)


class NativeIntegrityTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        from tests.core.logd_archive_fixture import native_logd
        directory = cls.enterClassContext(tempfile.TemporaryDirectory())
        cls.engine = native_logd(Path(directory))

    def verify(self, *, stock=STOCK, hint=None, contents=b"danpung output", table=None,
               own="ok", peer=None, peer_target=None, own_detail="from cache",
               expect, shared=0, chain=0, out=0, full=False):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            target = "/system/lib/libCarPlayAudio.so"
            def local(name): return root / name.lstrip("/")
            def write(name, data):
                f = local(name)
                f.parent.mkdir(parents=True,exist_ok=True)
                f.write_bytes(data)
                return f
            write(target,contents)
            write("/data/nemesis/apps/danpung/BUILD", b"danpung-test\n")
            targets = write("/data/nemesis/apps/danpung/dp-manager/livepatch-targets.txt", b"")
            targets.write_text(f"mounted {target} {hint or f'audio:{STOCK}:{PIN}'}\n")
            output = "/data/nemesis/livepatch/out"
            mounted = output + target
            write(mounted,contents)
            table_file = local("/data/nemesis/livepatch/table")
            table_file.write_text(f"{target} {mounted} {stock} {table or hashlib.md5(contents).hexdigest()}\n")
            pkg = local("/data/nemesis/livepatch/pkg/danpung")
            pkg.mkdir(parents=True)
            active = pkg / "status"
            active.write_text(f"{target}\t{own}\t{own_detail}\n")
            if peer is not None:
                other = pkg.parent / "audio-peer"
                other.mkdir()
                (other / "status").write_text(f"{peer_target or target}\t{peer}\tfrom cache\n")
            nemesis = write("/system/xbin/nemesis", b"")
            status_lines = [f"{target} mounted"]
            if full:
                with targets.open("a") as goals, table_file.open("a") as ledger, active.open("a") as package_status:
                    libraries = ("libDLanes.so", "libDCarPlay.so", "libDAA.so")
                    for index in range(19):
                        goal = "/system/" + ("lib/" + libraries[index - 16] if index >= 16 else f"etc/component-{index}")
                        write(goal, b"danpung output")
                        built = output + goal
                        write(built, b"danpung output")
                        kind = "mounted" if index < 12 else "farmed"
                        goals.write(f"{kind} {goal} {PIN}\n")
                        ledger.write(f"{goal} {built} {STOCK} {PIN}\n")
                        package_status.write(f"{goal}\tok\tfrom cache\n")
                        status_lines.append(f"{goal} {kind}")
            nemesis.write_text("#!/bin/sh\necho 'wrapper=1 safe=0'\n" +
                               "".join(f"echo '{row}'\n" for row in status_lines))
            nemesis.chmod(0o755)
            md5 = write("/commands/md5", b'#!/bin/sh\nexec md5sum "$1"\n')
            md5.chmod(0o755)
            write("/props/ro.build.product", b"NEEV.KOR.0000.V039.001.260902")
            write("/props/sys.boot_completed", b"1")
            env = dict(os.environ,DANPUNG_ROOT=str(root),DANPUNG_PROP_MOCK_DIR=str(root/"props"),
                       PATH=str(md5.parent) + os.pathsep + os.environ["PATH"])
            prefix = ["unshare", "-Ur"] if os.geteuid() else []
            proc = subprocess.run([*prefix,*self.engine.prefix(),"ctl","diag","integrity"], env=env,
                                  capture_output=True, text=True,check=True,timeout=25)
            line = next(s.removeprefix("integrity=") for s in proc.stdout.splitlines() if s.startswith("integrity="))
            fields = dict(pair.split("=",1) for pair in line.split())
            self.assertEqual((fields["status"],fields["out"],fields["shared"],fields["chain_only"]),
                             (expect,f"{out + (19 if full else 0)}/{20 if full else 1}",str(shared),str(chain)),fields)
            if full:
                self.assertEqual((fields["live"], fields["mounted"], fields["farmed"]), ("20/20", "13/13", "7/7"))

    def test_original_single_package(self):
        self.verify(expect="ok",out=1)

    def test_qualified_external_profile(self):
        self.verify(stock="b"*32,hint=PIN,expect="ok",out=1)

    def test_other_stock_without_qualified_output(self):
        self.verify(stock="b"*32, expect="unavailable", chain=1)

    def test_single_wrong_output(self):
        self.verify(contents=b"bad",expect="mismatch")

    def test_shared_output_matches_original(self):
        self.verify(peer="ok",expect="unavailable",chain=1,shared=1)

    def test_shared_output_differs_from_original(self):
        self.verify(contents=b"combined audio",peer="ok",expect="unavailable",chain=1,shared=1)

    def test_shared_output_disagrees_with_table(self):
        self.verify(contents=b"broken",table=PIN,peer="ok",expect="mismatch",shared=1)

    def test_other_package_on_different_target(self):
        self.verify(peer="ok",peer_target="/system/lib/unrelated.so",expect="ok",out=1)

    def test_peer_pending_restart(self):
        self.verify(peer="pending restart",expect="unavailable",chain=1)

    def test_detail_text_cannot_prove_ownership(self):
        self.verify(own="pending restart",own_detail="active",expect="unavailable",chain=1)

    def test_shared_assembly_output_not_attributed(self):
        self.verify(hint=f"assembly:{STOCK}:{PIN}",peer="ok",expect="unavailable",chain=1,shared=1)

    def test_structural_port_with_a_different_stock_uses_local_chain(self):
        hint = f"assembly:{STOCK}:{PIN}"
        self.verify(stock="b"*32, hint=hint, expect="unavailable", chain=1)
        self.verify(stock="b"*32, hint=hint, table="c"*32, expect="mismatch")

    def test_multi_vehicle_assembly_counts_one_target_and_checks_the_pair(self):
        ceev = b"distinct receiver"
        other_stock = "b"*32
        other_pin = hashlib.md5(ceev).hexdigest()
        hint = f"assembly:{STOCK}:{PIN},{other_stock}:{other_pin}"
        self.verify(hint=hint, expect="ok", out=1, full=True)
        self.verify(stock=other_stock, hint=hint, contents=ceev, expect="ok", out=1, full=True)
        self.verify(stock=other_stock, hint=hint, expect="mismatch", full=True)
        self.verify(stock=STOCK, hint=hint, contents=ceev, expect="mismatch", full=True)
        self.verify(stock="c"*32, hint=hint, expect="unavailable", chain=1, full=True)
        # Conflicting pins for the same input invalidate the map, so even chain_only earns no credit.
        self.verify(hint=hint + f",{STOCK}:{other_pin}", expect="mismatch", chain=0)


def load_tests(loader, suite, pattern):
    if os.name == "nt":
        from tests.core.test_dpctl_parity import wsl_suite
        return wsl_suite(suite, __file__)
    return suite


if __name__ == "__main__":
    unittest.main()
