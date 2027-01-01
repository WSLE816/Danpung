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
LIBRARIES = ("libDLanes.so", "libDCarPlay.so", "libDAA.so", "libDWireless.so")


class PackageBinaryIntegrityTest(unittest.TestCase):
    def test_d_runtime_requires_registered_product_pins(self):
        sys.path.insert(0, str(ROOT / "tools"))
        self.addCleanup(sys.path.pop, 0)
        import package_format as fmt
        import package_usb

        core = b"\x7fELF-core"
        members = {"bin/DCore": core}
        product_keys = {"bin/DCore": "d-native/bin/DCore"}
        for name in LIBRARIES:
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
               expect, shared=0, chain=0, out=0, full=False,
               reported="mounted", visible=None, detail=None, repeat_table=False,
               repeat_target=False, repeat_report=False, package_extra="", pkg_state=None,
               output_name=None, table_tail="", hide_key=None, version="1.17.4",
               entries=None, keep_status=True, removing=False, share_entry=None):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            target = "/system/lib/libCarPlayAudio.so"
            def local(name): return root / name.lstrip("/")
            def write(name, data):
                f = local(name)
                f.parent.mkdir(parents=True,exist_ok=True)
                f.write_bytes(data)
                return f
            write(target,contents if visible is None else visible)
            write("/data/nemesis/apps/danpung/BUILD", b"danpung-test\n")
            targets = write("/data/nemesis/apps/danpung/dp-manager/livepatch-targets.txt", b"")
            targets.write_text(f"mounted {target} {hint or f'audio:{STOCK}:{PIN}'}\n")
            output = "/data/nemesis/livepatch/out"
            mounted = output + target
            write(mounted,contents)
            table_file = local("/data/nemesis/livepatch/table")
            table_file.write_text(f"{target} {output_name or mounted} {stock} "
                                  f"{table or hashlib.md5(contents).hexdigest()}{table_tail}\n")
            pkg = local("/data/nemesis/livepatch/pkg/danpung")
            pkg.mkdir(parents=True)
            active = pkg / "status"
            active.write_text(f"{target}\t{own}\t{own_detail}\n")
            if peer is not None:
                other = pkg.parent / "audio-peer"
                other.mkdir()
                (other / "status").write_text(f"{peer_target or target}\t{peer}\tfrom cache\n")
            nemesis = write("/system/xbin/nemesis", b"")
            status_lines = [] if reported is None else [f"{target} {reported}"]
            if full:
                with targets.open("a") as goals, table_file.open("a") as ledger, active.open("a") as package_status:
                    for index in range(16 + len(LIBRARIES)):
                        goal = "/system/" + ("lib/" + LIBRARIES[index - 16] if index >= 16 else f"etc/component-{index}")
                        write(goal, b"danpung output")
                        built = output + goal
                        write(built, b"danpung output")
                        kind = "mounted" if index < 12 else "farmed"
                        goals.write(f"{kind} {goal} {PIN}\n")
                        ledger.write(f"{goal} {built} {STOCK} {PIN}\n")
                        package_status.write(f"{goal}\tok\tfrom cache\n")
                        status_lines.append(f"{goal} {kind}")
            if repeat_table:
                table_file.write_text(f"{target} {mounted} {stock} {'f'*32}\n" + table_file.read_text())
            if repeat_target:
                targets.write_text(targets.read_text()*2)
            if repeat_report:
                status_lines.append(f"{target} unmounted")
            if package_extra:
                with active.open("a") as fp:
                    fp.write(package_extra)
            if entries is not None:
                names = [row.split()[1] for row in targets.read_text().splitlines()]
                if entries == "incomplete":
                    names.pop()
                if entries == "duplicate":
                    names += names[:1]
                manifest = "[livepatch]\nid=danpung\nseq=1\nversion=1.0.4.6\nname=Danpung\n"
                for i, name in enumerate(names):
                    if i < 13:
                        manifest += f"\n[patch.{i+1}]\ntarget={name}\nengine=exec\ninput=\ntool=tools/bin/lp-native-porter\n"
                    else:
                        manifest += f"\n[file.{i-12}]\ntarget={name}\nsource=files/data\n"
                if entries == "broken":
                    manifest += "\n[file.9]\nsource=files/extra\n"
                if entries == "invalid_step":
                    manifest = manifest.replace("[patch.1]", "[patch.0]")
                if entries == "wrong_id":
                    manifest = manifest.replace("id=danpung", "id=other")
                entry = pkg / "entries"
                entry.write_text(manifest)
                if entries == "linked":
                    entry.rename(pkg / "elsewhere")
                    entry.symlink_to("elsewhere")
            if share_entry:
                other = pkg.parent / "audio-peer"
                other.mkdir()
                (other / "entries").write_text("[livepatch]\nid=audio-peer\nseq=2\nversion=1\nname=Other\n"
                                               f"\n[patch.1]\ntarget={share_entry}\nengine=exec\ntool=tools/a\n")
            if not keep_status:
                active.unlink()
            if removing:
                (pkg / "removing").write_text("off\n")
            nemesis.write_text(f'#!/bin/sh\nif [ "$1" = version ]; then echo "{version}"; exit; fi\n'
                               "echo 'wrapper=1 safe=0'\n" +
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
            if hide_key is not None:
                self.assertNotIn(hide_key, proc.stdout)
                self.assertNotIn(hide_key, proc.stderr)
            if pkg_state:
                self.assertEqual(fields["pkg_status"],pkg_state)
            self.assertEqual((fields["status"],fields["out"],fields["shared"],fields["chain_only"]),
                             (expect,f"{out + (20 if full else 0)}/{21 if full else 1}",str(shared),str(chain)),fields)
            if full:
                self.assertEqual((fields["live"], fields["mounted"], fields["farmed"]), ("21/21", "13/13", "8/8"))

            if detail is not None:
                self.assertIn("integrity_scope=collector", proc.stdout.splitlines())
                self.assertIn("integrity_item_1=CarPlayAudio," + detail, proc.stdout.splitlines())
            elif expect == "ok":
                self.assertNotIn("integrity_detail=", proc.stdout)

    def test_other_package_maintenance_needs_an_inactive_inventory(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            tool = root / "system/xbin/nemesis"
            tool.parent.mkdir(parents=True)
            tool.write_text('#!/bin/sh\n[ "$*" = "livepatch status" ] && cat "$DANPUNG_ROOT/live"\n')
            tool.chmod(0o755)
            app = root / "data/nemesis/apps/danpung/dp-manager"
            app.mkdir(parents=True)
            lib = "/system/lib/libDLanes.so"
            xml = "/system/etc/permissions/android.hardware.wifi.xml"
            (app / "livepatch-targets.txt").write_text(f"farmed {lib} {PIN}\nfarmed {xml} {PIN}\n")
            (app.parent / "BUILD").write_text("danpung-test\n")
            (root / "props").mkdir()
            # A compatibility-mode identity needs an active model. This is a
            # synthetic selector for the test, not a new registered profile.
            (root / "props/ro.build.product").write_text("MQ422HEV.KOR.0000.V039.001.260902")
            (root / "props/ro.mobis.targetdir").write_text("/system/onebin/mq422hev_kr")
            (root / "props/sys.boot_completed").write_text("1")
            env = dict(os.environ, DANPUNG_ROOT=folder, DANPUNG_PROP_MOCK_DIR=str(root / "props"))
            prefix = ["unshare", "-Ur"] if os.geteuid() else []
            for flag, applied, more, expected in [
                (0, "farmed", "", "both"), (1, "farmed", "", "both"),
                (1, "unmounted", "", "paused"),
                (1, "unmounted", "/system/lib/peer.so farmed\n", "lib"),
                (1, "unmounted", "/system/app/peer.odex mounted\n", "active"),
                (1, "unmounted", f"{xml} unmounted\n", "unknown"),
            ]:
                with self.subTest(flag=flag, applied=applied, more=more):
                    (root / "live").write_text(f"wrapper=1 safe={flag}\n{lib} {applied}\n{xml} {applied}\n{more}")
                    for action, key in (("livepatch-status", ""), ("ui-state", "lp_")):
                        reply = subprocess.run([*prefix, *self.engine.prefix(), "ctl", action], env=env,
                                               text=True, capture_output=True, timeout=20)
                        self.assertEqual(reply.returncode, 0, reply.stdout[:120] + reply.stderr[:120])
                        self.assertIn(f"{key}maintenance={expected}", reply.stdout.splitlines())

    def test_livepatch_118_retains_only_verified_stock_utils(self):
        """1.18 drops an unchanged output and keeps the package entry."""
        from private_vault import find_private_vault
        vault = find_private_vault(test=True)
        stock = Path("stock/hyundai/neev/kor/261103/system/lib/libCarPlayUtils.so")
        if vault is None or not (vault / stock).is_file():
            # The package test always supplies a mirror. Public tests still exercise the negative case.
            if os.environ.get("DANPUNG_CP_TEST_ARCHIVE"):
                self.fail("missing original CarPlayUtils input")
            self.skipTest("V040 original CarPlayUtils required")
        data = (vault / stock).read_bytes()
        original = hashlib.md5(data).hexdigest()
        target = "/system/lib/libCarPlayUtils.so"
        spec = f"assembly:{original}:{original}"
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            def put(name, value, executable=False):
                dest = root / name.lstrip("/")
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(value if isinstance(value, bytes) else value.encode())
                if executable:
                    dest.chmod(0o755)
                return dest
            put("system/xbin/nemesis", '#!/bin/sh\ncase "$1" in\n'
                         'version) echo "$VERSION";;\nlivepatch) cat "$DANPUNG_ROOT/live";;\n'
                         '*) exit 1;;\nesac\n', True)
            md5 = put("commands/md5", '#!/bin/sh\nexec md5sum "$1"\n', True)
            put("props/ro.build.product", "NEEV.KOR.0000.V040.001.261103")
            put("props/ro.mobis.targetdir", "/system/onebin/neev_kr")
            put("props/sys.boot_completed", "1")
            app = "data/nemesis/apps/danpung/"
            put(app + "BUILD", "danpung-test\n")
            lp = "/data/nemesis/livepatch/"
            reg = lp + "pkg/danpung/"
            reference = put(lp + "stock" + target, data)
            visible = put(target, data)
            prefix = (["unshare", "-Ur"] if os.geteuid() else []) + self.engine.prefix() + ["ctl"]
            env = dict(os.environ, DANPUNG_ROOT=folder, DANPUNG_PROP_MOCK_DIR=str(root/"props"),
                       PATH=str(md5.parent)+os.pathsep+os.environ["PATH"])
            support = "/system/etc/other"
            out = lp + "out" + support
            put(out, b"danpung output")
            put(support, b"danpung output")
            entries = ("[livepatch]\nid=danpung\nseq=1\nversion=1.0.5.2\nname=Danpung\n"
                       f"\n[patch.13]\ntarget={target}\nengine=exec\ninput=\n"
                       "tool=tools/bin/lp-native-porter\nargs=fragment carplay-utils-converter\n"
                       f"\n[file.1]\ntarget={support}\nsource=files/test\n")
            entry = put(reg + "entries", entries)
            put(reg + "status", f"{target}\tok\told\n{support}\tok\told\n")
            def check(name, ok=False, *, version="1.18.0", link=None, table="", state="",
                      hint=spec, content=data, safe="0", quick=True):
                with self.subTest(name=name):
                    visible.unlink(missing_ok=True)
                    if link is not None:
                        visible.symlink_to(link)
                    elif content is not None:
                        visible.write_bytes(content)
                    put(app+"dp-manager/livepatch-targets.txt",
                        f"mounted {target} {hint}\nfarmed {support} {PIN}\n")
                    put("live", f"wrapper=1 safe={safe}\n{support} farmed\n"+state)
                    put(lp+"table", f"{support} {out} - {PIN}\n"+table)
                    def invoke(*args):
                        run = subprocess.run([*prefix, *args], env=dict(env, VERSION=version),
                                             text=True, capture_output=True, timeout=20, check=True)
                        return dict(line.split("=", 1) for line in run.stdout.splitlines() if "=" in line)
                    diag = invoke("diag", "integrity")
                    fields = dict(kv.split("=",1) for kv in diag["integrity"].split())
                    self.assertEqual(fields["status"] == "ok", ok, fields)
                    self.assertEqual(diag.get("stock_kept"), "CarPlayUtils" if ok else None, fields)
                    if ok:
                        self.assertEqual((fields["live"],fields["out"],fields["mounted"]),("1/1","1/1","0/0"))
                        self.assertIn("NEEV.V040", diag["stock_cp_utils"].split(","))
                        self.assertNotIn("integrity_item_1",diag)
                    elif safe == "0":
                        self.assertEqual(fields["live"],"1/2")
                    if quick:
                        brief = invoke("livepatch-status")
                        self.assertEqual(brief.get("stock_kept"), "CarPlayUtils" if ok else None)
                        self.assertEqual(brief["unmounted"], "0" if ok else "1")
            check("unmodified", True)
            check("farm", True, link=reference)
            check("different byte", content=data[:-1]+bytes([data[-1]^1]))
            check("absent", content=None)
            check("older engine", version="1.17.4")
            check("declared edit", hint=f"assembly:{original}:{PIN}")
            check("unknown pin", hint=f"assembly:{PIN}:{PIN}")
            check("symlink outside farm", link=put("other", data))
            check("reported unmounted", state=f"{target} unmounted\n")
            check("stale row", table=f"{target} {lp}out{target} {original} {original}\n")
            check("bad row", table=f"{target} ?\n")
            check("safe", safe="1")
            saved = put(lp+"out"+target,data)
            check("stale output")
            saved.unlink()
            peer = put(lp+"pkg/peer/entries", f"[livepatch]\nid=peer\n[patch.1]\ntarget={target}\n")
            check("another owner")
            peer.unlink()
            peer.parent.rmdir()
            entry.write_text(entries.replace("target="+target,"target=/system/lib/absent.so"))
            check("entry missing")

    def test_missing_or_broken_inventory_cannot_credit_unrelated_patches(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            nm = root / "system/xbin/nemesis"
            nm.parent.mkdir(parents=True)
            nm.write_text("#!/bin/sh\necho 'wrapper=1 safe=0'\n"
                          "echo '/system/app/unrelated.odex mounted'\n"
                          "echo '/system/lib/unrelated.so farmed'\n")
            nm.chmod(0o755)
            goals = root / "data/nemesis/apps/danpung/dp-manager/livepatch-targets.txt"
            goals.parent.mkdir(parents=True)
            (goals.parent.parent/"BUILD").write_text("danpung-test\n")
            (root/"props").mkdir()
            (root/"props/ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902")
            (root/"props/sys.boot_completed").write_text("1")
            env = dict(os.environ,DANPUNG_ROOT=folder,DANPUNG_PROP_MOCK_DIR=str(root/"props"))
            prefix = ["unshare", "-Ur"] if os.geteuid() else []
            row = "mounted /system/app/unrelated.odex -\n"
            for contents in (None, "", "  \n", row+"broken\n", row*2, row+"mounted /system/x\n"):
                with self.subTest(contents=contents):
                    if contents is not None:
                        goals.write_text(contents)
                    for action, key in (("livepatch-status", ""), ("ui-state", "lp_")):
                        proc = subprocess.run([*prefix,*self.engine.prefix(),"ctl",action], env=env,
                                              capture_output=True,text=True,timeout=20)
                        self.assertEqual(proc.returncode, 0, proc.stdout[:120]+proc.stderr[:120])
                        fields = dict(line.split("=",1) for line in proc.stdout.splitlines() if "=" in line)
                        self.assertEqual((fields[key+"wrapper"],fields[key+"safe"]),("1","0"))
                        for name in ("mounted_ok", "mounted_total", "farmed_ok", "farmed_total"):
                            self.assertEqual(fields[key+name],"0",action+" "+name)

    def test_conflicting_records_never_report_complete(self):
        self.verify(expect="unavailable", repeat_table=True, detail="mounted,unavailable,unknown")
        self.verify(expect="mismatch", out=1, repeat_report=True, detail="unknown,verified,equal")
        self.verify(expect="mismatch", out=1, repeat_target=True)

    def test_status_column_controls_package_health(self):
        # A diagnostic detail can contain a word that looks like a state.
        self.verify(own="pending restart",own_detail="active",expect="unavailable",chain=1,pkg_state="pending")
        self.verify(own="inactive",own_detail="ok",expect="unavailable",chain=1,pkg_state="unavailable")
        self.verify(own="failed",own_detail="ok",expect="mismatch",chain=1,pkg_state="bad")
        self.verify(own="ok",expect="unavailable",out=1,pkg_state="pending",
                    package_extra="/system/app/Other.odex\tpending restart\tfrom cache\n")

    def test_livepatch_118_requires_the_active_entries_not_obsolete_status(self):
        current = dict(version="1.18.0", entries="all", keep_status=False)
        self.verify(**current, expect="ok", pkg_state="ok", out=1, full=True, table_tail=" " + "a3"*20)
        self.verify(version="1.18.0", entries="all", own="failed", expect="ok", out=1)
        self.verify(version="1.18.0", expect="unavailable", chain=1)
        self.verify(version="1.17.4", entries="all", keep_status=False, expect="unavailable", chain=1)
        self.verify(**current, contents=b"damaged", expect="mismatch")
        self.verify(**current, reported="unmounted", expect="mismatch", out=1)
        self.verify(**current, removing=True, expect="unavailable", chain=1)
        for mode in ("incomplete", "duplicate", "broken", "wrong_id", "linked", "invalid_step"):
            with self.subTest(mode):
                self.verify(version="1.18.0", entries=mode, expect="unavailable", chain=1)
        for target in ("/system/lib/libCarPlayAudio.so", "/system/lib/lib*.so"):
            with self.subTest(target):
                self.verify(**current, share_entry=target, expect="unavailable", chain=1, shared=1, hide_key="audio-peer")
        self.verify(**current, share_entry="/system/lib/other.so", expect="ok", out=1)
        self.verify(**current, share_entry="/system/*.so", expect="ok", out=1)
        self.verify(version="unknown", entries="all", expect="unavailable", out=1)

    def test_mount_reporting_and_actual_file_are_independent(self):
        self.verify(expect="mismatch", out=1, reported="unmounted", detail="unmounted,verified,equal")
        self.verify(expect="mismatch", out=1, reported=None, detail="absent,verified,equal")
        self.verify(expect="mismatch", out=1, reported="unmounted", visible=b"other system",
                    detail="unmounted,verified,different")
        self.verify(expect="mismatch", reported="unmounted", contents=b"other output",
                    detail="unmounted,failed,unknown")

    def test_bounded_compare_checks_the_last_byte(self):
        data = b"a" * 16384 + b"x"
        self.verify(expect="mismatch", out=1, reported="unmounted", contents=data,
                    hint=hashlib.md5(data).hexdigest(), visible=data[:-1] + b"y",
                    detail="unmounted,verified,different")

    def test_livepatch_table_versions_and_target_binding(self):
        key = "a3" * 20
        self.verify(expect="ok", out=1, table_tail=" " + key, hide_key=key)
        self.verify(expect="ok", out=1, full=True, table_tail=" " + key, hide_key=key)
        # The patcher consumes the saved output column. A valid file found
        # elsewhere cannot establish that the named object is the same.
        for name in ("-", "/data/nemesis/livepatch/out/system/lib/elsewhere.so",
                     "/data/nemesis/livepatch/out/../out/system/lib/libCarPlayAudio.so"):
            with self.subTest(output=name):
                self.verify(output_name=name, expect="unavailable", detail="mounted,unavailable,unknown")
        for tail in (" " + key + " 7", " " + key + "7"):
            with self.subTest(tail=tail):
                self.verify(table_tail=tail, hide_key=key, expect="unavailable",
                            detail="mounted,unavailable,unknown")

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
