"""관리 앱 collect 진입점과 분리된 USB 저장 작업을 실제 DCore에서 재생한다."""
import json
import os
from pathlib import Path
import shlex
import signal
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
import zipfile


ROOT = Path(__file__).resolve().parents[2]


class StorageSnapshotInputTest(unittest.TestCase):
    def test_compare_reads_legacy_directory_and_zip_without_extracting(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            old = root / "DANPUNG-LOG-1"
            old.mkdir()
            snapshot = old / "storage-tree.tsv"
            snapshot.write_bytes(b"H\t1\t" + b"1" * 32 + b"\nV\t1:2\t/data\t1000\t0\t1000\nZ\tcomplete\t1\t0\t0\n")
            archive = root / "DANPUNG-LOG-2.zip"
            command = [sys.executable, "-I", "-B", "-X", "utf8", str(ROOT / "tools/compare_storage.py")]

            def run(*paths):
                return subprocess.run([*command, *paths], capture_output=True, check=False)

            expected = run(old, old)
            self.assertEqual(expected.returncode, 0, expected.stderr)
            with zipfile.ZipFile(archive, "w") as out:
                out.write(snapshot, "storage-tree.tsv")
            for pair in ((old, archive), (archive, old), (archive, archive)):
                actual = run(*pair)
                self.assertEqual((actual.returncode, actual.stdout), (0, expected.stdout), actual.stderr)

            with zipfile.ZipFile(archive, "w") as out:
                out.writestr("REPORT.txt", "storage_tree=disabled\n")
                out.write(snapshot, "storage-tree.tsv.partial")
                out.write(snapshot, "seg/storage-tree.tsv")
            missing = run(old, archive)
            self.assertNotEqual(missing.returncode, 0)
            self.assertIn("스냅숏이 없습니다".encode(), missing.stderr)

            with zipfile.ZipFile(archive, "w") as out:
                out.write(snapshot, "storage-tree.tsv")
                out.write(snapshot, "STORAGE-TREE.TSV")
            ambiguous = run(old, archive)
            self.assertNotEqual(ambiguous.returncode, 0)
            self.assertIn("스냅숏이 중복됩니다".encode(), ambiguous.stderr)

            with zipfile.ZipFile(archive, "w") as out:
                out.write(snapshot, "storage-tree.tsv")
            damaged = archive.read_bytes().replace(b"1000\t0\t1000", b"1000\t1\t1000", 1)
            archive.write_bytes(damaged)
            invalid = run(old, archive)
            self.assertNotEqual(invalid.returncode, 0)
            self.assertIn(b"Bad CRC-32", invalid.stderr)
            self.assertEqual(sorted(p.name for p in root.iterdir()), [old.name, archive.name])


class StorageExportTest(unittest.TestCase):
    def setUp(self):
        if os.name != "posix":
            self.skipTest("Linux DCore 필요")
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        binary = getattr(self, "binary", None) or os.getenv("DANPUNG_DCORE_BIN")
        if not binary:
            binary = ROOT / "src/d-native/target/debug/DCore"
        binary = Path(binary)
        if not binary.is_file():
            self.fail("검증할 DCore 경로를 DANPUNG_DCORE_BIN으로 지정하세요.")
        self.usb = self.root / "storage/usb0"
        self.usb.mkdir(parents=True)
        self.nemesis = self.root / "data/nemesis"
        self.app = self.nemesis / "apps/danpung"
        self.bin = self.app / "dp-manager"
        self.bin.mkdir(parents=True)
        self.commands = self.root / "commands"
        self.commands.mkdir()
        self.run = self.nemesis / "danpung-log/run"
        self.key = self.nemesis / "danpung-storage.key"
        self.scan_attempt = self.root / "scan-attempt"
        self.props = self.root / "props"
        self.props.mkdir()
        for name,value in (("ro.build.product","NEEV.KOR.0000.V039.001.260902"),("sys.boot_completed","1")):
            (self.props / name).write_text(value)
        (self.root / "data/property").mkdir()
        self.mounts = self.root / "proc/mounts"
        self.mountinfo = self.root / "proc/self/mountinfo"
        self.mountinfo.parent.mkdir(parents=True)
        self.mounts.write_text("fixture /storage/usb0 vfat rw 0 0\n")
        self.mountinfo.write_text("12 1 8:9 / /storage/usb0 rw - vfat /dev/block/fixture rw\n")
        self.executable(self.commands / "df", 'echo "/data 512M 320M 192M 4096"')
        self.helper = self.app / "bin/lp-danpung"
        self.helper.parent.mkdir()
        self.executable(self.helper, f'if [ "$1" = storage-tree ]; then touch "{self.scan_attempt}"; exit 91; fi')
        self.core = self.app / "bin/DCore"
        shutil.copyfile(binary, self.core)
        self.core.chmod(0o755)
        with self.core.open("rb") as f:
            header = f.read(20)
        arm = int.from_bytes(header[18:20], "little")==40
        self.command = [os.getenv("QEMU_ARM") or shutil.which("qemu-arm-static") or "qemu-arm", self.core] if arm else [self.core]
        if os.geteuid() != 0:
            self.command = ["unshare", "-Ur", *self.command]
        self.env = {**os.environ, "DANPUNG_ROOT":str(self.root), "DANPUNG_PROP_MOCK_DIR":str(self.props),
                    "PATH":str(self.commands)+":/usr/bin:/bin"}

    def tearDown(self):
        if hasattr(self, "scan_attempt"):
            self.assertFalse(self.scan_attempt.exists(), "automatic USB export invoked storage-tree")
            self.assertFalse(list(self.root.rglob("storage-tree.tsv*")))

    @staticmethod
    def executable(file, script):
        file.write_text("#!/bin/sh\n" + script + "\n")
        file.chmod(0o755)

    def action(self, *args):
        return subprocess.run([*self.command, "ctl", *args], env=self.env,
                              capture_output=True, text=True, timeout=15)

    def wait_for(self, check):
        until = time.monotonic() + 18
        while time.monotonic() < until:
            if check():
                return
            time.sleep(.03)
        output = self.run / "job.out"
        self.fail("USB 저장 작업 대기 시간 초과 " + (output.read_text() if output.exists() else ""))

    def test_repair_separates_command_from_postcheck(self):
        # The rebuild command can return success even if the single bind did
        # not become visible. Exercise the detached job and its persisted result.
        import hashlib
        data = b"expected image"
        target = "/system/lib/libCarPlayAudio.so"
        digest = hashlib.md5(data).hexdigest()
        system = self.root / target[1:]
        system.parent.mkdir(parents=True)
        system.write_bytes(data)
        (self.app / "BUILD").write_text("danpung-test\n")
        (self.bin / "livepatch-targets.txt").write_text(f"mounted {target} {digest}\n")
        tree = self.nemesis / "livepatch"
        dest = tree / "out" / target[1:]
        dest.parent.mkdir(parents=True)
        dest.write_bytes(data)
        (tree / "table").write_text(f"{target} /data/nemesis/livepatch/out{target} {'a'*32} {digest}\n")
        pkg = tree / "pkg/danpung"
        pkg.mkdir(parents=True)
        (pkg / "status").write_text(f"{target}\tok\tfrom cache\n")
        self.executable(self.commands / "md5", 'exec md5sum "$1"')
        nemesis = self.root / "system/xbin/nemesis"
        nemesis.parent.mkdir()
        self.executable(nemesis, """
echo "$*" >> "$DANPUNG_ROOT/calls"
case "$*" in
  'version') cat "$DANPUNG_ROOT/version" ;;
  'livepatch status') cat "$DANPUNG_ROOT/view" ;;
  'livepatch repair danpung --all')
    echo 'repair_status=ok'
    cp "$DANPUNG_ROOT/next" "$DANPUNG_ROOT/view"
    exit "$(cat "$DANPUNG_ROOT/rc")" ;;
  *) exit 75 ;;
esac""")
        initial = f"wrapper=1 safe=0\n{target} unmounted\n"
        visible = f"wrapper=1 safe=0\n{target} mounted\n"
        marks = self.nemesis / "danpung-log/marks.txt"
        job = self.run / "job.state"
        scenarios = [
            (initial, 0, "mismatch", "0/1", data),
            (visible, 0, "ok", "1/1", data),
            (visible, 0, "mismatch", "1/1", b"different"),
            (visible.replace("safe=0", "safe=1"), 0, "safe_mode", "1/1", data),
            ("", 0, "unavailable", "0/1", data),
            (visible, 26, None, None, data),
        ]
        # A successful repair queries the installed version before reading
        # the package status on 1.17.4 or the staged entries on 1.18.
        for version in ("1.17.4", "1.18.0"):
            (self.root / "version").write_text(version + "\n")
            if version == "1.18.0":
                (pkg / "status").unlink()
                (pkg / "entries").write_text(
                    "[livepatch]\nid=danpung\nseq=1\nversion=1.0.4.6\nname=Danpung\n"
                    f"\n[patch.1]\ntarget={target}\nengine=exec\ninput=\ntool=tools/bin/lp-native-porter\n"
                )
            for after, rc, verdict, count, content in scenarios:
                with self.subTest(version=version, verdict=verdict, count=count, rc=rc):
                    dest.write_bytes(content)
                    (self.root / "rc").write_text(str(rc))
                    (self.root / "view").write_text(initial)
                    (self.root / "next").write_text(after)
                    calls = self.root / "calls"
                    calls.write_text("")
                    nmarks = len(marks.read_text().splitlines()) if marks.exists() else 0
                    proc = self.action("livepatch-repair")
                    self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
                    self.wait_for(lambda: job.exists() and " done " in job.read_text()
                                  and not (self.run / "job.pid").exists())
                    out = self.action("job-status").stdout.splitlines()
                    self.assertIn("job=done", out)
                    self.assertIn("kind=livepatch-repair", out)
                    self.assertIn("rc=0" if rc == 0 else "rc=1", out)
                    self.assertIn("out=repair_status=ok", out)
                    new = marks.read_text().splitlines()[nmarks:]
                    self.assertIn(f"ok={int(rc == 0)} rc={rc}", new[0])
                    self.assertIn("before=0/1", new[0])
                    expected = ["livepatch status", "livepatch repair danpung --all"]
                    if rc == 0:
                        expected.extend(["livepatch status", "version"])
                        self.assertEqual([x for x in out if x.startswith("repair_status=")],
                                         ["repair_status=" + verdict], out)
                        self.assertIn("repair_live=" + count, out)
                        self.assertIn("kind=livepatch_check ", new[1])
                        self.assertIn("status=" + verdict + " live=" + count, new[1])
                    else:
                        self.assertFalse(any(x.startswith("repair_") for x in out))
                        self.assertEqual(len(new), 1)
                    self.assertEqual(calls.read_text().splitlines(), expected)

    def test_repair_receipts_are_bound_to_the_current_boot_and_job(self):
        boot_file = self.root / "proc/sys/kernel/random/boot_id"
        boot_file.parent.mkdir(parents=True)
        current, older = "1" * 36, "2" * 36
        boot_file.write_text(current)
        self.run.mkdir(parents=True, exist_ok=True)
        (self.run / "job.out").write_text("repair_status=ok\n")
        for kind, rc, boot, fields, expected in [
                ("livepatch-repair", 0, current, "ok 21 21", True),
                ("livepatch-repair", 0, current, "ok 13 21", False),
                ("livepatch-repair", 0, current, "", False),
                ("livepatch-repair", 0, older, "ok 21 21", False),
                ("livepatch-repair", 1, current, "ok 21 21", False),
                ("collect", 0, current, "ok 21 21", False)]:
            with self.subTest(kind=kind, rc=rc, boot=boot, fields=fields):
                (self.run / "job.state").write_text(f"{kind} done {rc} {boot} {fields}\n")
                lines = self.action("job-status").stdout.splitlines()
                self.assertIn("out=repair_status=ok", lines)
                self.assertEqual("repair_status=ok" in lines, expected, lines)
                self.assertEqual("repair_live=21/21" in lines, expected, lines)

    def test_stock_reference_signals_are_observations_only(self):
        # A V040 car may share the receiver input from an unrelated V039 model.
        # Never infer the vehicle, or make the archive claim which code is live.
        self.assertFalse((self.nemesis / "livepatch/table").exists())
        tree = self.nemesis / "livepatch"
        tree.mkdir()
        table = tree / "table"
        aa = "/system/lib/libautoreceiver_infobank.so"
        pp = "/system/app/PhoneProjection.odex"
        gpm = "/system/app/HKMC_GPM.odex"
        seen = "/system/app/Iap2ServerApp.odex"
        private = "abcdef0123456789" * 2
        real = json.loads((ROOT / "profiles/kia/cvev/kor/261103/profile.json").read_bytes())["stock"]
        def entry(name, stock):
            return f"{name} /private/{Path(name).name} {stock} {'b' * 32} private-key\n"
        one = entry(aa, real[aa[8:]]["md5"].upper())
        table.write_text(one + entry(pp, private) + entry(gpm, "private-id") + entry("/extra", private))
        def inspect():
            return self.action("diag", "integrity").stdout
        result = inspect()
        self.assertIn("stock_inputs=livepatch_table_v1", result.splitlines())
        self.assertIn("stock_aa_receiver=AX1.V039,CVEV.V040,NEEV.V039,NX4.V039", result.splitlines())
        self.assertIn("stock_phone_projection=unlisted", result.splitlines())
        self.assertIn("stock_gpm=invalid", result.splitlines())
        self.assertIn("stock_iap2=missing", result.splitlines())
        self.assertNotIn("status=ok", result)
        self.assertNotIn(private, result)
        self.assertNotIn("private", result)
        table.write_text(one + one + entry(seen, real[seen[8:]]["md5"]))
        repeat = inspect()
        self.assertIn("stock_aa_receiver=ambiguous", repeat.splitlines())
        self.assertIn("stock_iap2=CVEV.V040", repeat.splitlines())
        self.assertEqual(next(s for s in result.splitlines() if s.startswith("integrity=")),
                         next(s for s in repeat.splitlines() if s.startswith("integrity=")))

    def test_integrity_card_matches_real_usb_zip_with_recording_off(self):
        """Compare the app response and USB evidence before and after a file changes."""
        import hashlib
        target = "/system/lib/libautoreceiver_infobank.so"
        original = json.loads((ROOT / "profiles/kia/cvev/kor/261103/profile.json").read_bytes())
        stock = original["stock"][target[8:]]["md5"]
        image = b"private fixture image"
        digest = hashlib.md5(image).hexdigest()
        (self.app / "BUILD").write_text("danpung-test\n")
        (self.bin / "livepatch-targets.txt").write_text(f"mounted {target} assembly:{stock}:{digest}\n")
        tree = self.nemesis / "livepatch"
        package = tree / "pkg/danpung"
        package.mkdir(parents=True)
        (package / "status").write_text(f"{target}\tok\tprivate-detail\n")
        live = self.root / target[1:]
        built = tree / "out" / target[1:]
        for file in (live, built):
            file.parent.mkdir(parents=True)
            file.write_bytes(image)
        ledger = f"{target} /data/nemesis/livepatch/out{target} {stock} {digest} private-chain-key\n"
        (tree / "table").write_text(ledger)
        self.executable(self.commands / "md5", 'exec md5sum "$1"')
        service = self.root / "system/xbin/nemesis"
        service.parent.mkdir()
        self.executable(service, f"""case "$*" in
  'livepatch status') echo wrapper=1 safe=0; echo '{target} unmounted';;
  'version') echo '1.17.4';;
  *) exit 75;;
esac""")
        for sequence, state in enumerate(("equal", "different"), 1):
            if sequence == 2:
                live.write_bytes(image[:-1] + b"!")
            report = self.action("diag", "integrity").stdout
            saved = self.collect(sequence)
            info = (saved / "sysinfo.txt").read_text()
            self.assertIn("integrity=status=mismatch ", report)
            self.assertIn("live=0/1 out=1/1 mounted=0/1 farmed=0/0 unmounted=1", report)
            self.assertIn("stock_aa_receiver=AX1.V039,CVEV.V040,NEEV.V039,NX4.V039", report.splitlines())
            self.assertIn("integrity_item_1=AaReceiver,unmounted,verified," + state, report.splitlines())
            evidence = ("integrity=", "integrity_", "stock_")
            self.assertEqual([l for l in report.splitlines() if l.startswith(evidence)],
                             [l for l in info.splitlines() if l.startswith(evidence)])
            for secret in (stock, digest, "private-chain-key", "private-detail", str(self.root)):
                self.assertNotIn(secret, report + info)
            self.assertEqual((tree / "table").read_text(), ledger)
            self.assertEqual(built.read_bytes(), image)
            self.assertFalse((self.props / "persist.danpung.lane.log").exists())

    def test_queue_diagnostics_bounded_redacted_and_read_only(self):
        queue = self.nemesis / "queue"
        self.assertIn("nemesis_queue_rows=0", self.action("diag", "integrity").stdout)
        queue.mkdir()
        def job(seq, state, ident="danpung", unclean=0):
            path = queue / ("%08d.job" % seq)
            path.write_text(f"action=install\nid={ident}\nname=private-name\nzip=private-path\n"
                            f"state={state}\nrc=1\nunclean={unclean}\n")
            return path
        for seq in range(1, 9):
            job(seq, "queued")
        job(9, "running", "private-package")
        job(10, "interrupted", unclean=1)
        job(11, "failed")
        (queue / "00000011.out").write_text("private-name\ndanpung.post.error=epoch_write\n")
        (queue / "00000012.job").symlink_to(queue / "00000001.job")
        output = self.action("livepatch-status").stdout
        self.assertIn("nemesis_queue_rows=8", output)
        self.assertIn("error=interrupted_in_hook", output)
        self.assertIn("step=post.sh error=epoch_write", output)
        self.assertIn("id=other", output)
        for hidden in ("00000003", "00000012", "private-"):
            self.assertNotIn(hidden, output)
        queue.rename(self.nemesis / "saved-queue")
        queue.symlink_to(self.nemesis / "saved-queue", target_is_directory=True)
        self.assertIn("nemesis_queue_rows=0", self.action("diag", "integrity").stdout)

    def test_seat_snapshots_export_only_known_numeric_fields(self):
        files = self.root / "data/data/com.daudio.app.dipo/files"
        files.mkdir(parents=True)
        snapshot = files / "danpung-cpc.seats"
        snapshot.write_text("v=1\ngen=7\nraw=1,2,3,-1,0\nwrite=private-name\nunknown=55\n")
        (files / "danpung-cpc.seats.prev").symlink_to(snapshot)
        out = self.action("diag", "health").stdout
        self.assertIn("cp.seats.raw=1,2,3,-1,0", out)
        for hidden in ("cp.seats.write", "cp.seats.unknown", "cp.seats.prev.", "private-name"):
            self.assertNotIn(hidden, out)

    def test_native_link_current_previous_without_recording(self):
        files = self.root/"data/data/com.daudio.app.dipo/files"
        files.mkdir(parents=True)
        body = ("v=1 gen=8 ka_prof=2 ka_err=0 lp_neg=0 first_end=2 end_err=-6722 scr_phase=1 "
                "scr_exp=128 scr_got=16 scr_err=-6722 grace_try=1 grace_ok=0 grace_fail=1 grace_cancel=0 "
                "dt_scr_end_ms=31000 dt_rtsp_ms=-1 dt_aud_ms=20 dt_scr_ms=200").replace(" ","\n")+"\n"
        current, previous = [files/name for name in ("danpung-cpc.link","danpung-cpc.link.prev")]
        current.write_text(body)
        previous.write_text(body.replace("gen=8", "gen=7"))
        for output in (self.action("diag", "conn").stdout, self.action("diag", "health").stdout,
                       (self.collect(1)/"sysinfo.txt").read_text()):
            self.assertIn("cp.link.gen=8\n", output)
            self.assertIn("cp.link.prev.gen=7\n", output)
            self.assertIn("cp.link.prev.dt_rtsp_ms=-1\n", output)
        for bad in (body+"unexpected=1\n",body.split("first_end=")[0],body.replace("gen=8","gen=2147483648"),
                    body.replace("ka_err=0","ka_err=PRI\0VATE")):
            current.write_bytes(bad.encode())
            out=self.action("diag","conn").stdout
            self.assertNotIn("cp.link.v=",out)
            self.assertIn("cp.link.prev.v=1\n",out)
        current.unlink()
        current.symlink_to(previous)
        self.assertNotIn("cp.link.v=",self.action("diag","health").stdout)

    def test_link_history_survives_reconnection_when_recording_off(self):
        files = self.root/"data/data/com.daudio.app.dipo/files"
        files.mkdir(parents=True, exist_ok=True)
        history = files/"danpung-cpc.link.history"
        # r2 field pattern. The terminal session disappears from current/previous after two starts.
        def row(g):
            data = [1, 1, 32000*g, 32000*g+31000, 1, 2, 1, 0, 2, g, 3, 0, 1, 2, -1,
                    0, 0, 0, 0, 0, 0, 0, 0, -1, 782, -1, -1, 2, -1, 0, 0, 0, 0, 0, 782, 30144,
                    3, 32000*g-500, 1]
            return " ".join(map(str, data))+"\n"
        records = "".join(row(g) for g in range(1, 9))
        history.write_text(records)
        for out in (self.action("diag", "conn").stdout, (self.collect(1)/"sysinfo.txt").read_text()):
            self.assertIn("cp.link.history.1="+row(1), out)
            self.assertIn("cp.link.history.8="+row(8), out)
            self.assertEqual(out.count("cp.link.history."), 8)
        for bad in (records.rstrip(), records+row(9), records+"private\n", row(1).replace("30144","-2"),
                    row(1).replace(" 31500 1\n"," 31500 3\n"), row(1).replace(" 31500 1\n"," 31500 0\n"),
                    row(1).replace("30144","030144"), "9"*5000+"\n"):
            history.write_text(bad)
            self.assertNotIn("cp.link.history.",self.action("diag", "conn").stdout)
        history.unlink()
        other = files/"other"
        other.write_text(records)
        history.symlink_to(other)
        self.assertNotIn("cp.link.history.",self.action("diag", "conn").stdout)

    def test_install_timing_exports_only_last_valid_numeric_fields(self):
        base = self.nemesis / "logs"
        base.mkdir(parents=True, exist_ok=True)
        (base / "livepatch-danpung.log").write_bytes(
            b"ignored \xff\n"
            b"dplptime v=1 app=HKMC_GPM restore_ms=3 dexopt_ms=4 total_ms=10\n"
            b"dplptime v=1 app=HKMC_GPM restore_ms=8 dexopt_ms=10 total_ms=22\n"
            b"dplptime v=1 app=HKMC_GPM restore_ms=8 dexopt_ms=10 total_ms=PRIVATE\n"
            b"dplptime v=1 app=PRIVATE restore_ms=3 dexopt_ms=4 total_ms=10\n")
        (base / "porter-danpung-HKMC_DiPO.json").write_text(
            '{"ms": [\n "deodex+text 12", "names 0",\n "port 34", "check+build 56"\n], "note":"PRIVATE"}')
        out = (self.collect(1) / "sysinfo.txt").read_text()
        self.assertEqual([l for l in out.splitlines() if l.startswith(("last_fast_ms.", "last_porter_ms."))],
                         ["last_fast_ms.HKMC_GPM=8 10 22", "last_porter_ms.HKMC_DiPO=12 0 34 56"])
        self.assertNotIn("PRIVATE", out)

    def test_install_origin_and_confirmed_power_are_numeric_or_closed(self):
        control = self.nemesis / "danpung-control"
        control.mkdir(exist_ok=True)
        (self.app/"BUILD").write_text("danpung-r3 variant=fast tier=fast-test wave=r3\n")
        (control/"dev.mode").write_text("v=1 build=danpung-r3\n")
        (control/"dev.origin").write_text("v1 danpung-r3 fast-test\n")
        (self.props/"sys.danpung.accstop").write_text("1")
        (self.props/"sys.danpung.accobs").write_text("1;255;55821")
        (self.props/"sys.danpung.lighttest").write_text("55800")
        (self.props/"ro.build.product").write_text("NEEV.KOR.0000.V040.001.261103")
        (self.props/"ro.mobis.targetdir").write_text("neev_kr")
        (self.props/"persist.danpung.cp.stab").write_text("0")
        out = (self.collect(1)/"sysinfo.txt").read_text().splitlines()
        for row in ("dev_mode=1", "dev_source=fast-test", "build_tier=fast-test",
                    "acc_stop=1", "acc_observation=1;255;55821", "light_test=0", "cp_stability_next=1", "projection.cp_stability=off"):
            self.assertIn(row, out)
        (self.props/"sys.danpung.accobs").write_text("1;255;00010\nprivate")
        (self.props/"persist.danpung.cp.stab").write_text("0\nprivate")
        (control/"dev.origin").write_text("v1 danpung-other usb-manual\n")
        out = (self.collect(2)/"sysinfo.txt").read_text()
        self.assertIn("cp_stability_next=1\n", out)
        self.assertIn("dev_source=unknown\n", out)
        self.assertIn("acc_observation=unknown\n", out)
        self.assertNotIn("private",out)
        (control/"dev.mode").unlink()
        (self.props/"persist.danpung.cp.stab").write_text("0")
        self.assertIn("cp_stability_next=1", self.action("sysinfo").stdout.splitlines())
        (self.props/"ro.mobis.targetdir").write_text("unknown_kr")
        self.assertNotIn("cp_stability_next=", self.action("sysinfo").stdout)

    def test_numeric_climate_probe_and_admission_export(self):
        control = self.nemesis / "danpung-control"
        dipo = self.root / "data/data/com.daudio.app.dipo/files"
        control.mkdir()
        dipo.mkdir(parents=True)
        probe = control / "d_climate.probe"
        admitted = dipo / "danpung-cpc.admit"
        scope = "NEEV.KOR.0000.V039.001.260902|none|none"
        probe.write_text(f"v=1 op=4 rc=-1 scope={scope} status=ready\n")
        admitted.write_text("1 2 1 0 1 1 1 1 16 16 7\n")
        (self.props / "sys.danpung.aaset").write_text("v1;1234;5;2;1;1;0;12;2")
        info = (self.collect(1) / "sysinfo.txt").read_text().splitlines()
        self.assertIn(f"climprobe=v=1 op=4 rc=-1 scope={scope} status=ready", info)
        self.assertIn("cpadmit=1 2 1 0 1 1 1 1 16 16 7", info)
        self.assertIn("sys.danpung.aaset=v1;1234;5;2;1;1;0;12;2", info)
        produced = ("v=1 abi=0xfffffffffff backend=bcm_vr usm_opt=-9,-9,-9,-9 usm_st=-9,-9,-9,-9 "
                    "bcm_opt=2,2,0,0 bcm_st=8,2,0,0 vr_opt=2 caps=0x3fffff "
                    "last_wr=0,8,0x020a,0,8,20 fb=1")
        (self.props / "sys.danpung.d.climate").write_text("off")
        probe.write_text(produced + "\n")
        info = self.action("sysinfo").stdout.splitlines()
        self.assertIn(f"climprobe={produced}", info)
        self.assertIn("sys.danpung.d.climate=off", info)
        for bad in (produced + " private=fixture-private", produced.replace("bcm_vr", "fixture-private"),
                    produced + "\n" + produced, produced + " " * 768):
            probe.write_text(bad)
            self.assertNotIn("climprobe=", self.action("sysinfo").stdout)
        admitted.write_text("v=1 peer=fixture-private order=2 hook=2\n")
        mixed = self.action("sysinfo").stdout
        self.assertIn("cpadmit=v=1 order=2 hook=2", mixed.splitlines())
        self.assertNotIn("fixture-private", mixed)
        probe.write_text("v=1 peer=fixture-private\n")
        admitted.unlink()
        admitted.symlink_to(probe)
        output = self.action("sysinfo").stdout
        for field in ("fixture-private", "climprobe=", "cpadmit="):
            self.assertNotIn(field, output)

    def archive_path(self, number, destination=None):
        return (destination or self.usb) / f"DANPUNG-LOG-{number}.zip"

    def open_archive(self, path):
        archive = self.enterContext(zipfile.ZipFile(path))
        members = archive.infolist()
        self.assertTrue(all(not member.is_dir() and member.compress_type == zipfile.ZIP_STORED
                            and member.file_size == member.compress_size for member in members))
        names = archive.namelist()
        self.assertEqual(len(set(name.casefold() for name in names)), len(names))
        for name in names:
            self.assertNotIn("\\", name)
            self.assertFalse(any(part in ("", ".", "..") for part in name.split("/")), name)
            if name.casefold().endswith(".bin"):
                self.assertRegex(name, r"\A(?:seg/s[0-9]{6}|spool/(?:before|pending|c[0-9]{6}(?:-[0-9]{1,4})?))/aa-raw\.[01]\.bin\Z")
                self.assertLessEqual(archive.getinfo(name).file_size, 8 * 1024 * 1024)
        self.assertIsNone(archive.testzip())
        self.assertTrue({"sysinfo.txt", "REPORT.txt", "collect-trace.txt"}.issubset(names))
        # Consumers can use the same relative member paths as in an extracted legacy folder.
        return zipfile.Path(archive)

    def collect_job(self):
        result = self.action("collect")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        state = self.run / "job.state"
        self.wait_for(lambda: state.exists() and " done " in state.read_text())
        return state.read_text()

    def collect(self, number, destination=None):
        state = self.collect_job()
        self.assertIn("collect done 0 ", state, (self.run / "job.out").read_text())
        return self.open_archive(self.archive_path(number, destination))

    def hold_sysinfo(self):
        started, release = self.root / "copy-started", self.root / "copy-release"
        # ZIP 게시 전 sysinfo를 작성하는 실제 명령에 작업을 정지시킨다.
        self.executable(self.commands / "df", f'touch "{started}"\n'
                        f'i=0; while [ ! -f "{release}" ]; do i=$((i+1)); [ "$i" -lt 500 ] || exit 1; sleep .04; done\n'
                        'echo "/data 512M 320M 192M 4096"')
        self.addCleanup(release.touch)
        return started, release

    def test_health_uses_the_full_available_quantity(self):
        for token, expected in (("1.25G", 1280), ("0.125G", 128), ("1.999999G", 2047),
                                ("0.0001T", 104), ("0.0T", 0), ("1xM", -1)):
            with self.subTest(token=token):
                self.executable(self.commands / "df", f'echo "/data 2G 500M {token} 4096"')
                self.assertIn(f"free_mib={expected}", self.action("diag", "health").stdout.splitlines())

    def test_recording_off_export_repeat_and_partial_segment(self):
        handler = self.nemesis / "logs/usb-handler/usb-handler.log"
        handler.parent.mkdir(parents=True)
        handler.write_text("USB handler fixture\n")
        files = self.root / "data/data/com.daudio.app.dipo/files"
        files.mkdir(parents=True, exist_ok=True)
        (files / "cpstd.guard").touch()
        first = self.collect(1)
        info = (first / "sysinfo.txt").read_text().splitlines()
        self.assertTrue(any(line.startswith("cpfiles2=") and "sguard=1" in line.split() for line in info))
        for key in ("sys.danpung.cpstd.guard", "sys.danpung.d.carplay", "sys.danpung.d.climate"):
            self.assertEqual(sum(line.startswith(key + "=") for line in info), 1)
        report = (first / "REPORT.txt").read_text()
        for field in ("RESULT=OK", "storage_tree=disabled", "recording_result=OK",
                      "report_version=2", "archive_format=ZIP_STORED", "verification_scope=prepared_members"):
            self.assertIn(field, report.splitlines())
        self.assertIn("segments=0 ", report)
        self.assertIn("nemesis_queue_rows=0", report)
        self.assertTrue((first / "nemesis/usb-handler.log").is_file())
        self.assertIn("usb_logs=1", (first / "sysinfo.txt").read_text())
        self.assertIn("/data 512M 320M 192M 4096", (first / "sysinfo.txt").read_text())
        self.assertIn("free_mib=192", self.action("diag", "health").stdout)
        self.assertIn("persist.danpung.media.autopopup=", (first / "sysinfo.txt").read_text())
        self.assertIn("일반 기록 없이 기기 정보를 저장했습니다.",
                      (self.run / "job.out").read_text().splitlines()[-1])
        second = self.collect(2)
        self.assertIn("RESULT=OK", (second / "REPORT.txt").read_text())
        self.assertEqual((first / "REPORT.txt").read_text(), report)
        seg = self.nemesis / "danpung-log/seg/s000001"
        seg.mkdir(parents=True)
        (seg / "events.txt").write_text("event\n")
        partial = self.collect(3)
        for field in ("RESULT=PARTIAL", "storage_tree=disabled", "recording_result=PARTIAL", "partial_reason=unclean"):
            self.assertIn(field, (partial / "REPORT.txt").read_text().splitlines())
        self.assertFalse(self.key.exists())

    def test_partial_reasons_are_counted_without_disclosing_omitted_names(self):
        seg = self.nemesis / "danpung-log/seg/s000001"
        seg.mkdir(parents=True)
        (seg / "seg.meta").write_text("ring_gap=1\n")
        (seg / "events.txt").write_text("event\n")
        (seg / "private-one.bin").write_bytes(b"unrecognized")
        (seg / "private-two.data").write_bytes(b"unrecognized")
        (seg / "filter.stats").symlink_to(self.root / "private-link")
        folder = self.collect(1)
        report = (folder / "REPORT.txt").read_text()
        self.assertIn("partial_reason=unclean,ring_gap,excluded\n", report)
        self.assertIn("EXCLUDED path=1 binary=1 unknown=1 capsule=0\n", report)
        self.assertNotIn("private-", report)
        self.assertTrue((seg / "private-one.bin").exists())

    def test_nav_audio_summary_from_closed_segment(self):
        legacy = ("navaudio=gen=1 mode=-1 codec=1 hz=48000 ch=1 alt_starts=1 alt_rebuf=0 "
                  "alt_grace=0 alt_pcm_retry0=3 alt_pcm_retry1=0 alt_first_buf_min_ms=120 "
                  "alt_first_buf_max_ms=120 native_rebuf=0")
        current = legacy + " policy=2 wake=1"
        seg = self.nemesis / "danpung-log/seg/s000036"
        live, detail = seg / "live.kv", seg / "detail.stats"
        unknown = "navaudio=unobserved"
        def health():
            result = self.action("diag", "health")
            self.assertEqual(result.returncode, 0, result.stderr)
            return [line for line in result.stdout.splitlines() if line.startswith("navaudio=")]
        self.assertEqual(health(), [unknown])
        for seq, value in enumerate((current, legacy), 1):
            with self.subTest(value=value):
                seg.mkdir(parents=True, exist_ok=True)
                (seg / "events.txt").write_text("fixture\n")
                (seg / "filter.done").write_text("ok\n")
                live.write_text(value + "\n")
                detail.write_text(current.replace("retry0=3", "retry0=0") + "\n")
                self.assertEqual(health(), [value])
                out = self.collect(seq)
                rows = (out / "sysinfo.txt").read_text().splitlines()
                self.assertEqual([row for row in rows if row.startswith("navaudio=")], [value])
                self.assertEqual((out / "seg/s000036/live.kv").read_text().strip(), value)
        seg.mkdir(parents=True, exist_ok=True)
        detail.write_text(legacy + "\n")
        live.write_text(current.replace("policy=", "other=") + "\n")
        self.assertEqual(health(), [legacy])
        live.unlink()
        live.symlink_to(detail)
        self.assertEqual(health(), [legacy])
        detail.unlink()
        self.assertEqual(health(), [unknown])
        outside = self.root / "other"
        outside.write_text(current + "\n")
        detail.symlink_to(outside)
        self.assertEqual(health(), [unknown])

    def test_nav_audio_schema_and_int32_bounds(self):
        row = ("gen=1 mode=-1 codec=-1 hz=-1 ch=-1 alt_starts=0 alt_rebuf=0 alt_grace=-1 "
               "alt_pcm_retry0=0 alt_pcm_retry1=0 alt_first_buf_min_ms=-1 "
               "alt_first_buf_max_ms=-1 native_rebuf=-1 policy=-1 wake=-1")
        changes = (("gen=1", "gen=0"), ("gen=1", "gen=-1"), ("mode=-1", "mode=3"),
                   ("codec=-1", "codec=0"), ("hz=-1", "hz=123"), ("ch=-1", "ch=0"),
                   ("alt_starts=0", "alt_starts=-1"), ("alt_rebuf=0", "alt_rebuf=-1"),
                   ("retry0=0", "retry0=-1"), ("retry1=0", "retry1=-2"),
                   ("min_ms=-1", "min_ms=0"), ("max_ms=-1", "max_ms=2"),
                   ("min_ms=-1 alt_first_buf_max_ms=-1", "min_ms=2 alt_first_buf_max_ms=1"),
                   ("min_ms=-1 alt_first_buf_max_ms=-1", "min_ms=0 alt_first_buf_max_ms=120001"),
                   ("policy=-1", "policy=3"), ("wake=-1", "wake=2147483648"),
                   ("wake=-1", "wake=080"), ("gen=1", "gen=10000000000"),
                   ("hz=-1 ch=-1", "ch=-1 hz=-1"), ("ch=-1", "hz=-1"), ("ch=-1", "ch=*"),
                   ("wake=-1", "wake=-1 other=0"), (" ch=-1", "  ch=-1"))
        valid = [row, row.rsplit(" policy=", 1)[0], row.replace("wake=-1", "wake=2147483647")]
        invalid = [row.replace(a, b) for a, b in changes]
        # danpung-nav-audio v=3 adds part, full and init_ms (-1 or 0..120000) as three more fields.
        v3 = row + " part=-1 full=-1 init_ms=-1"
        valid += [v3, row + " part=4 full=1 init_ms=180", row + " part=0 full=0 init_ms=120000"]
        invalid += [v3.replace("init_ms=-1", "init_ms=120001"), v3.replace("init_ms=-1", "init_ms=-2"),
                    v3.replace("part=-1", "part=x"), v3.replace("full=-1", "full=01"),
                    v3.rsplit(" init_ms=", 1)[0], v3.replace("init_ms=-1", "init=-1"),
                    v3 + " other=0"]
        seg = self.nemesis / "danpung-log/seg/s000001"
        seg.mkdir(parents=True)
        for raw in valid + invalid:
            with self.subTest(raw=raw):
                (seg / "live.kv").write_text("navaudio="+raw+"\n")
                out = self.action("diag", "health").stdout.splitlines()
                self.assertIn("navaudio="+(raw if raw in valid else "unobserved"),out)

    def test_nav_pcm_property_after_handover_and_while_recording_off(self):
        capture = self.props / "sys.danpung.navpcm"
        (self.props / "persist.danpung.log").write_text("0")
        keys = "v gen block first state second gap_us retry_us failures omitted".split()
        cases = ("1 1 0 -1 0 0 -1 -1 1 0", "1 2 3 -32 1 0 9128 38 2 0",
                 "1 2 34 -1 2 -1 -1 52 20 4")
        def nav(text):
            return [r for r in text.splitlines() if r.startswith("navpcm=")]
        for seq, raw in enumerate(cases, 1):
            capture.write_text(raw)
            expected = ["navpcm=" + " ".join(k + "=" + v for k, v in zip(keys, raw.split()))]
            health = self.action("diag", "health")
            self.assertEqual(health.returncode, 0, health.stderr)
            self.assertEqual(nav(health.stdout), expected)
            usb = (self.collect(seq) / "sysinfo.txt").read_text()
            self.assertIn("persist.danpung.log=0", usb.splitlines())
            self.assertEqual(nav(usb), expected)
    def test_nav_pcm_rejects_invalid_property_and_preserves_signed_results(self):
        valid = "1 2147483647 2147483647 -2147483648 2 2147483647 999999 999999 999999 999999"
        raw = "1 1 2 -32 2 -1 -1 90 1 0"
        changes = {0: ["0", "2"], 1: ["0", "-1", "2147483648"], 2: ["-1", "01"],
                   3: ["0", "-2147483649", "2147483648"], 4: ["3"], 5: ["0", "-0"],
                   6: ["-2", "1000000"], 7: ["-2", "1000000"], 8: ["0", "-1", "1000000"],
                   9: ["2", "-1", "1000000"]}
        invalid = ["", raw + " private", raw + " 2", raw.replace(" 2 ", "  2 ", 1),
                   "1 1 2 -1 1 -1 -1 20 1 0", "1 1 2 -1 0 0 -1 20 1 0",
                   "1 1 2 -1 0 -1 -1 -1 1 0", "0" * 92]
        for index, values in changes.items():
            for value in values:
                words = raw.split()
                words[index] = value
                invalid.append(" ".join(words))
        for value in [valid]+invalid:
            with self.subTest(value=value):
                (self.props / "sys.danpung.navpcm").write_text(value)
                result = self.action("diag", "health")
                rows = [s for s in result.stdout.splitlines() if s.startswith("navpcm=")]
                if value == valid:
                    self.assertIn("first=-2147483648 state=2 second=2147483647", rows[0])
                else:
                    self.assertEqual(rows, ["navpcm=unobserved"])

    def test_duplicate_collect_unplug_and_existing_file_preservation(self):
        spool = self.nemesis / "danpung-log/spool/c000001"
        spool.mkdir(parents=True)
        (spool / "aa.log").write_text("saved fixture\n")
        started, release = self.hold_sysinfo()
        accepted = self.action("collect")
        self.assertEqual(accepted.returncode, 0, accepted.stdout)
        self.wait_for(started.exists)
        self.assertNotEqual(self.action("collect").returncode, 0)
        detached = self.usb.with_name("detached")
        self.usb.rename(detached)
        self.usb.mkdir()
        replacement = self.usb / "DANPUNG-LOG-1"
        replacement.mkdir()
        (replacement / "REPORT.txt").write_text("other USB")
        release.touch()
        self.wait_for(lambda: " done " in (self.run / "job.state").read_text())
        self.assertIn(" done 1 ", (self.run / "job.state").read_text())
        self.assertEqual((replacement / "REPORT.txt").read_text(), "other USB")
        self.assertEqual(list(replacement.iterdir()), [replacement / "REPORT.txt"])
        self.assertTrue((spool / "aa.log").exists())
        self.assertFalse(self.archive_path(1, detached).exists())
        self.assertFalse(any(p.is_dir() for p in detached.iterdir()))

    def test_number_skips_legacy_folder_published_zip_and_leftover_partial(self):
        legacy = self.usb / "DANPUNG-LOG-1"
        legacy.mkdir()
        (legacy / "REPORT.txt").write_bytes(b"legacy receipt\n")
        published = self.archive_path(2)
        with zipfile.ZipFile(published, "w") as old:
            old.writestr("REPORT.txt", b"previous receipt\n")
        before = published.read_bytes()
        partial = self.usb / ".DANPUNG-LOG-3.partial"
        partial.write_bytes(b"stale partial\n")

        self.collect(4)
        self.assertEqual(sorted(p.name for p in self.usb.iterdir()),
                         [partial.name, legacy.name, published.name, self.archive_path(4).name])
        self.assertEqual((legacy / "REPORT.txt").read_bytes(), b"legacy receipt\n")
        self.assertEqual(published.read_bytes(), before)
        self.assertEqual(partial.read_bytes(), b"stale partial\n")
        trace = (self.run / "last-collect-trace.txt").read_text()
        self.assertIn("USB_CREATE success=1 create_collisions=0 reserved=3", trace.splitlines())
        self.assertRegex(
            trace, r"(?m)^USB_PUBLISH mode=(?:noreplace|link|checked_rename) "
            r"errno=\d+(?: rename_noreplace_errno=\d+)?$",
        )

    def test_mount_id_change_preserves_snapshot_even_at_same_path_and_inode(self):
        spool = self.nemesis / "danpung-log/spool/c000001"
        spool.mkdir(parents=True)
        source = spool / "aa.log"
        source.write_bytes(b"saved fixture\n")
        started, release = self.hold_sysinfo()
        self.assertEqual(self.action("collect").returncode, 0)
        self.wait_for(started.exists)
        self.mountinfo.write_text("13 1 8:9 / /storage/usb0 rw - vfat /dev/block/fixture rw\n")
        release.touch()
        state = self.run / "job.state"
        self.wait_for(lambda: " done " in state.read_text())
        self.assertIn("collect done 1 ", state.read_text())
        self.assertEqual(list(self.usb.iterdir()), [])
        self.assertEqual(source.read_bytes(), b"saved fixture\n")

    def test_power_off_manual_usb_retry_and_next_session(self):
        # Exercise ctl and its real supervisor, including the USB fallback when
        # a parked owner intentionally has no live ring reader.
        nemesis = self.root / "system/xbin/nemesis"
        nemesis.parent.mkdir(parents=True)
        command = self.command[2:] if self.command[0] == "unshare" else self.command
        self.executable(nemesis, 'test "$*" = "service start danpung/dp-logd" || exit 1\n'
                        f'exec {shlex.join(map(str, command))} logd supervise --svc logd.sh')
        power = self.props / "sys.danpung.accstop"
        gate = self.props / "persist.danpung.log"
        power.write_text("1")
        logs = self.run.parent
        session = logs / "session"
        owner = self.run / "logd.pid"

        def shutdown():
            if owner.exists():
                (self.run / "stop.request").touch()
                self.wait_for(lambda: not owner.exists())

        self.addCleanup(shutdown)
        started = self.action("start")
        self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
        self.assertIn("대기", started.stdout)
        self.assertTrue(session.is_file())
        self.assertEqual((self.run / "state").read_text().strip(), "parked")
        self.assertFalse((self.run / "dfilter.pid").exists())
        self.assertEqual(gate.read_text(), "0")
        segment = logs / "seg/s000001"
        segment.mkdir(parents=True)
        source = segment / "events.txt"
        source.write_bytes(b"pre-acc fixture\n")
        (segment / "filter.done").write_text("ok\n")
        blocked, release = self.hold_sysinfo()
        self.assertEqual(self.action("collect").returncode, 0)
        self.wait_for(blocked.exists)
        self.mountinfo.write_text("13 1 8:9 / /storage/usb0 rw - vfat /dev/block/fixture rw\n")
        release.touch()
        self.wait_for(lambda: "collect done 1 " in (self.run / "job.state").read_text())
        self.assertTrue(session.is_file() and owner.exists())
        self.assertFalse(self.archive_path(1).exists())
        self.assertEqual(source.read_bytes(), b"pre-acc fixture\n")
        self.assertEqual(gate.read_text(), "0")
        self.assertEqual((self.run / "state").read_text().strip(), "parked")
        saved = self.collect(1)
        self.assertEqual((saved / "seg/s000001/events.txt").read_bytes(), b"pre-acc fixture\n")
        self.assertFalse(session.exists() or owner.exists() or source.exists())
        self.assertEqual(gate.read_text(), "0")
        power.write_text("0")
        self.assertNotIn("recording=1", self.action("ui-state").stdout)
        power.write_text("1")
        restarted = self.action("start")
        self.assertEqual(restarted.returncode, 0, restarted.stdout + restarted.stderr)
        self.assertTrue(session.is_file() and owner.exists())
        self.assertEqual(gate.read_text(), "0")
        self.assertEqual(self.action("stop").returncode, 0)
        self.wait_for(lambda: "stop done 0 " in (self.run / "job.state").read_text())
        self.assertFalse(session.exists() or owner.exists())

    def simulate_projection(self, rows, old=(), standby=False, space=192, while_live=None):
        """Exercise real nonblocking logger_entry reads. Never start ordinary logd."""
        from contextlib import ExitStack
        import struct

        props, rings = self.props, self.root / "dev/log"
        directory = self.nemesis / "danpung-native"
        boot = self.root / "proc/sys/kernel/random/boot_id"
        for d in (rings, directory, boot.parent, self.root / "system/bin"):
            d.mkdir(exist_ok=True, parents=True)
        if space is not None:
            self.executable(self.root / "system/bin/df", f'echo "/data 512M 320M {space}M 4096"')
        boot.write_text("20000000-0000-4000-8000-000000000002\n")
        gen = "10000000-0000-4000-8000-000000000001"
        (directory / "generation").write_text(f"v2 {gen} {gen}\n")
        (props / "persist.danpung.log").write_text("0")
        (props / "sys.danpung.accstop").write_text("1" if standby else "0")
        recent = props / "sys.danpung.recent"
        recent.unlink(missing_ok=True)
        env = dict(self.env, DANPUNG_DEV_LOG_DIR=str(rings), DANPUNG_TZ="Asia/Seoul")

        def record(ms, tag, body, priority=4):
            message = bytes([priority]) + tag.encode() + b"\0" + body.encode() + b"\0"
            sec, rem = divmod(ms, 1000)
            return struct.pack("<HHiiii", len(message), 0, 232, 236,
                               1700000000 + sec, rem * 1000000) + message

        with ExitStack() as held:
            fds = []
            for name in ("main", "system"):
                p = rings / name
                p.unlink(missing_ok=True)
                os.mkfifo(p)
                fd = os.open(p, os.O_RDWR | os.O_NONBLOCK)
                held.callback(os.close, fd)
                fds.append(fd)
            for row in old:
                os.write(fds[0], record(*row))
            proc = subprocess.Popen([*self.command, "health"], env=env,
                                    stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            try:
                self.wait_for(lambda: recent.exists() and recent.read_text() == "1" or proc.poll() is not None)
                self.assertIsNone(proc.poll())
                for row in rows:
                    raw = record(*row)
                    self.assertEqual(os.write(fds[0], raw), len(raw))
                if while_live:
                    while_live(lambda row: os.write(fds[0], record(*row)))
                held.close()
                stdout, stderr = proc.communicate(timeout=25)
                self.assertEqual((proc.returncode, stdout), (0, b""), stderr)
                return stderr.decode()
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()

    @staticmethod
    def video_restarts():
        return [(t, "GalReceiver", "[VideoSink]playbackStart()")
                for t in (3600000, 3601183, 3602116, 3604731, 3606064)]

    def test_incident_from_live_video_without_recording_is_exported_once(self):
        burst = self.video_restarts()
        log = self.nemesis / "danpung-log"
        self.assertEqual(self.simulate_projection(burst[:3], old=burst), "")
        self.assertFalse((log / "incidents").exists(), "boot backlog or normal transitions triggered")
        context = [
            (3590000, "DanpungLane", "dp src=aa aactl v=1 seq=27 ev=5 a=2 b=2 c=0 d=32"),
            (3591000, "GalReceiver", "[VideoSink]handleCodecConfig()"),
            (3592000, "GalReceiver", "Failed to dispatch message of type 32789 size=4", 6),
            (3593000, "GalReceiver", "dial 010-9988-7766"),
            (3594000, "GalReceiver", "peer=13:24:59:A4:B3:C2"),
        ]
        self.assertEqual(self.simulate_projection(context + burst), "")
        slots = list((log / "incidents").glob("*.cap"))
        self.assertEqual(len(slots), 1)
        for forbidden in (b"010-9988-7766", b"13:24:59:A4:B3:C2"):
            self.assertNotIn(forbidden, slots[0].read_bytes())
        state = self.action("ui-state").stdout.splitlines()
        for kv in ("incidents=1", "recording=0", "session=0", "unsaved=1"):
            self.assertIn(kv, state)
        self.assertEqual((self.props / "persist.danpung.log").read_text(), "0")
        arc = self.collect(1)
        folder = arc / "incidents/i00000000000000000001"
        self.assertIn("cause=aa_video_restarts", (folder / "incident.meta").read_text())
        self.assertIn("window_ms=60000", (folder / "incident.meta").read_text())
        self.assertIn("signal=play", (folder / "incident.meta").read_text())
        self.assertIn("buffer_truncated=0", (folder / "incident.meta").read_text())
        self.assertIn("aavideo v=1 ev=config", (folder / "events.txt").read_text())
        self.assertEqual((folder / "events.txt").read_text().count("aavideo v=1 ev=play"), 4)
        self.assertIn("seq=27 ev=5", (folder / "navlog.txt").read_text())
        self.assertIn("seq=27 ev=5", (folder / "detail.txt").read_text())
        self.assertIn("INCIDENTS included=1", (arc / "REPORT.txt").read_text())
        self.assertFalse(slots[0].exists(), (self.run / "last-collect-trace.txt").read_text()[-1200:])
        self.assertNotIn("incidents=1", self.action("ui-state").stdout)
        self.assertFalse((self.collect(2) / "incidents").exists())

    def test_split_folds_do_not_hide_a_later_codec_error(self):
        # Fold cadence of the parked 1.0.3-r4 log. The real error follows 12 s later.
        folds = (27930, 27970, 31120, 31150, 32970, 33000, 34730, 34770, 36320, 36350)
        rows = [(ms, "GalReceiver", "[VideoSink]setSurface()") for ms in folds]
        self.assertEqual(self.simulate_projection(rows), "")
        folder = self.nemesis / "danpung-log/incidents"
        self.assertFalse(list(folder.glob("*.cap")), "resizing the surface was stored as an error")
        rows.append((48350, "GalReceiver", "[GalMediaCodec]GalMediaCodec() - create ERROR", 6))
        self.assertEqual(self.simulate_projection(rows), "")
        meta, = [p.read_text() for p in (self.collect(1) / "incidents").glob("*/incident.meta")]
        self.assertIn("cause=aa_codec_failure\n", meta)
        self.assertIn("pre.video_surface=10,", meta)

    def test_incident_captures_followup_without_duplication_or_raw_context(self):
        first = self.nemesis / "danpung-log/incidents/slot-0.cap"

        def after_commit(send):
            self.wait_for(first.is_file)
            self.assertIn(b"cause=aa_video_restarts\n", first.read_bytes())
            self.assertNotIn(b"post.aa_connected", first.read_bytes())
            send((3606500, "AAProjection", "GalConnectionSession : Wireless << setGpmStatus: 6"))
            send((3606600, "AAProjection", "GalConnectionSession : guidanceStreamCallback = false"))

        rows = [
            (3590000, "GalReceiver", "Failed to dispatch message of type 32789 size=4", 6),
            (3591000, "AAProjection", "GalConnectionSession : guidanceStreamCallback = true"),
        ] + self.video_restarts() + [
            (3606220, "AAProjection", "GalReceiver : AA ping timed out!! [10000]ms has been passed."),
            (3606310, "GalReceiver", "Failed to dispatch message of type 32789 size=4", 6),
            (3606400, "GalReceiver", "dial 010-9988-7766"),
        ]
        self.assertEqual(self.simulate_projection(rows, while_live=after_commit), "")
        incidents = self.collect(1) / "incidents"
        self.assertEqual(len(list(incidents.iterdir())), 1)
        folder = incidents / "i00000000000000000001"
        meta = (folder / "incident.meta").read_text()
        for mark in ("pre.dispatch32789=1,", "pre.guidance_start=1,",
                     "post.video_play=1,", "post.aa_ping_timeout=1,",
                     "post.dispatch32789=1,", "post.aa_connected=1,", "post.guidance_stop=1,",
                     "post_window_ms=15000", "post_complete=0"):
            self.assertIn(mark, meta)
        self.assertNotIn("010-9988-7766", meta)
        self.assertNotIn("GalReceiver", meta)
        self.assertEqual((folder / "events.txt").read_text().count("aavideo v=1 ev=play"), 4)

    def test_cp_demo_masks_survive_log_off_without_remote_strings(self):
        vs = self.root / "data/data/com.daudio.app.dipo/files"
        vs.mkdir(parents=True)
        (self.props / "persist.danpung.log").write_text("0")
        demo = "2 1 3 15 57 6 0 7 1 2048 1536 2"
        (vs / "danpung-cpc.vs").write_text(demo + "\n")
        (vs / "danpung-cpc.vs.prev").write_text("1 1 3 13 46 6 0 5 1\n")
        self.run.mkdir(parents=True, exist_ok=True)
        (self.run / "last-collect-trace.txt").write_text(
            "PAYLOAD incidents=1 audio=1 unsafe=0\nWORKER worker_done=1 elapsed_ms=893 rc=1\n")
        sysinfo = (self.collect(1) / "sysinfo.txt").read_text()
        self.assertIn("cpvs=" + demo + "\n", sysinfo)
        self.assertIn("cpvs.prev=1 1 3 13 46 6 0 5 1\n", sysinfo)
        self.assertIn("last_collect_payload=incidents=1 audio=1 unsafe=0", sysinfo)
        (vs / "danpung-cpc.vs").write_text(demo + " url=private\n")
        (vs / "danpung-cpc.vs.prev").write_text(demo[:-1] + "4\n")
        sysinfo = (self.collect(2) / "sysinfo.txt").read_text()
        self.assertNotIn("cpvs=", sysinfo)
        self.assertNotIn("cpvs.prev=", sysinfo)
        self.assertNotIn("url=private", sysinfo)

    def test_cp_view_incident_with_audio_exports_once_after_retry(self):
        # A view transition alone is not a timeout. Use a separate, explicit
        # timeout to exercise the incident path with a real media callback.
        rows = [(50, "DanpungClimate", "cpvol v=1 ev=1 stream=14"),
                (100, "DanpungClimate", "cpvehicle v=1 ev=8 lane=0 kind=6 flags=0"),
                (110, "DanpungClimate", "cpvol v=1 ev=2 stream=14"),
                (120, "DanpungClimate", "cpvolshow v=1 hide=0 stream=14"),
                (150, "DanpungClimate", "cpvol v=1 ev=1 stream=14 extra=8"),
                (200, "CarPlay_", "[ DipoService ] onAudioStreamStart() MainHigh : Media : 44100"),
                (300, "CarPlayService", "[ CarPlayService ] onScreenTimeout()")]
        self.assertEqual(self.simulate_projection(rows), "")
        slot = self.nemesis / "danpung-log/incidents/slot-0.cap"
        original = slot.read_bytes()
        mounts = self.mounts.read_bytes()
        self.mounts.write_bytes(b"")
        self.assertIn("collect done 1 ", self.collect_job())
        self.assertEqual(slot.read_bytes(), original)
        self.mounts.write_bytes(mounts)
        arc = self.collect(1)
        self.assertIn("cp_media_callback", (arc / "audio-timeline.txt").read_text())
        meta = (arc / "incidents/i00000000000000000001/incident.meta").read_text()
        self.assertIn("cause=cp_screen_timeout", meta)
        self.assertIn("pre.cp_demo_open=1,", meta)
        for name in ("events.txt", "detail.txt"):
            rows = (arc / "incidents/i00000000000000000001" / name).read_text()
            self.assertIn("cpvol v=1 ev=1 stream=14", rows)
            self.assertIn("cpvol v=1 ev=2 stream=14", rows)
            self.assertIn("DanpungClimate: cpvolshow v=1 hide=0 stream=14\n", rows)
            self.assertNotIn("extra=8", rows)
        self.assertIn("INCIDENTS included=1", (arc / "REPORT.txt").read_text())
        self.assertFalse(slot.exists())
        self.assertFalse((self.collect(2) / "incidents").exists())

    def test_power_down_ping_is_context_for_a_crash_not_a_separate_incident(self):
        proc = self.root / "proc/232"
        proc.mkdir()
        (proc / "cmdline").write_bytes(b"com.google.android.projection.sink\0")
        aa, gal = "AAProjection", "GalReceiver"
        rows = [
            (1000, aa, "GalReceiverService : onPowerStatusChanged: 2", 3),
            (1250, aa, "GalReceiverService : mScreenReceiver = ACTION_SCREEN_OFF", 3),
            (1800, gal, "[AudioSink]playbackStop"),
            (5000, aa, "GalReceiverService : onPowerStatusChanged: 6", 3),
            (5100, gal, "[VideoSink]playbackStop()"),
            (25000, aa, "GalReceiver : AA ping timed out!! [3000]ms has been passed.\n"
                        "mTimeoutChecker mLastPingSentTimeMs =3338613", 5),
            (25250, "libc", "Fatal signal 11 (SIGSEGV) at 0x000000f0 code=1", 7),
        ]
        self.assertEqual(self.simulate_projection(rows), "")
        folder = self.collect(1) / "incidents"
        meta = [p.read_text() for p in folder.glob("*/incident.meta")]
        self.assertEqual(len(meta), 1)
        self.assertIn("cause=projection_native_crash\ncomponent=aa\nsignal=sigsegv", meta[0])
        self.assertIn("pre.aa_ping_timeout=1,", meta[0])

    PING = ("AAProjection", "GalReceiver : AA ping timed out!! [3000]ms has been passed.\n"
            "mTimeoutChecker mLastPingSentTimeMs =3338613", 5)

    @staticmethod
    def power(ms, code):
        return ms, "AAProjection", f"GalReceiverService : onPowerStatusChanged: {code}", 3

    def power_off_without_music(self):
        # Vehicle log: the screen goes dark together with status 2 and no audio was playing.
        dark = "GalReceiverService : mScreenReceiver = ACTION_SCREEN_OFF"
        return [self.power(1000, 2), (1000, "AAProjection", dark, 3), self.power(5200, 6),
                (5600, "GalReceiver", "[VideoSink]playbackStop()"), (11900, "AAProjection", dark, 3),
                (32620, *self.PING)]

    def test_power_down_without_music_or_after_a_minute_is_not_an_incident(self):
        late = [self.power(1000, 2), self.power(2800, 6),
                (3800, "GalReceiver", "[VideoSink]playbackStop()"), (143800, *self.PING)]
        for name, rows in (("no music", self.power_off_without_music()), ("142.8 s", late)):
            with self.subTest(name):
                self.assertEqual(self.simulate_projection(rows), "")
                self.assertFalse((self.nemesis / "danpung-log/incidents").exists())

    def test_crash_after_power_down_without_music_is_one_incident(self):
        proc = self.root / "proc/232"
        proc.mkdir()
        (proc / "cmdline").write_bytes(b"com.google.android.projection.sink\0")
        crash = (32870, "libc", "Fatal signal 11 (SIGSEGV) at 0x000000f0 code=1", 7)
        self.assertEqual(self.simulate_projection([*self.power_off_without_music(), crash]), "")
        metas = self.incident_metas(1)
        self.assertEqual([m.splitlines()[1] for m in metas], ["cause=projection_native_crash"])
        self.assertIn("pre.aa_ping_timeout=1,", metas[0])

    def test_lost_link_after_power_returns_is_recorded(self):
        rows = [self.power(1000, 2), self.power(5000, 6),
                (5100, "GalReceiver", "[VideoSink]playbackStop()"), (25000, *self.PING),
                self.power(40000, 0),
                (47000, "AAProjection", "GalConnectionSession : Wireless << setGpmStatus: 6", 3),
                (55000, *self.PING)]
        self.assertEqual(self.simulate_projection(rows), "")
        meta, = self.incident_metas(1)
        self.assertIn("cause=aa_ping_timeout\n", meta)
        self.assertIn("pre.aa_ping_timeout=2,", meta)

    def test_carplay_link_that_ends_after_power_down_is_not_an_incident(self):
        def status(ms, code, before):
            return ms, "CarPlay_", f"[ DipoService ] onPowerStatusChanged() accStatus: {code} mPrevPowerStatus : {before}"

        beacon = ("TccCarPlay", "[AirPlay] Keep alive thread timeout", 6)
        failed = ("CarPlayService", "[ CarPlayService ] onSessionFailed()")
        frozen = ("CarPlayService", "[ CarPlayService ] onScreenTimeout()")
        off = [self.power(940, 2), status(1000, 2, 0), (1050, "CarPlayService", "[ CarPlayService ] onScreenStopped()"),
               self.power(2790, 6), status(2800, 6, 2)]
        on = status(90000, 0, 6)
        observed = self.props / "sys.danpung.accobs"
        folder = self.nemesis / "danpung-log/incidents"
        observed.write_text("1;6;2810")
        for late in ((31100, *beacon), (61100, *failed), (61100, *frozen)):
            with self.subTest(late[2]):
                self.assertEqual(self.simulate_projection([*off, late]), "")
                self.assertFalse(folder.exists(), "the phone left with the driver")
        # Each doubt is enough: the state read from the car says on or nothing, the link was silent
        # before the power-off, one app reported nothing, or the power came back. A row that was
        # left out must not hold back the next one.
        for number, (state, rows) in enumerate((
                ("1;0;2810", [*off, (31100, *beacon)]),
                ("", [*off, (31100, *beacon)]),
                ("1;6;2810", [*off, (20000, *beacon)]),
                ("1;6;2810", [*off[1:3], off[4], (31100, *beacon)]),
                ("1;6;2810", [*off, (31100, *beacon), on, (91000, *beacon)])), 1):
            with self.subTest(number):
                observed.write_text(state)
                self.assertEqual(self.simulate_projection(rows), "")
                self.assertEqual(self.incident_counts(), ["incidents=1", "incident_links=1", "incident_source=cp"])
                meta, = self.incident_metas(number)
                self.assertIn("cause=cp_transport_failed\n", meta)

    def test_wireless_ping_frame_then_late_guidance_crash_and_recovery(self):
        # One binary logger frame, split into two lines only on export.
        proc = self.root / "proc/232"
        proc.mkdir()
        (proc / "cmdline").write_bytes(b"com.google.android.projection.sink\0")
        aa = "AAProjection"
        gal = "GalReceiver"
        ap = "DanpungExistingAp"
        ping = ("GalReceiver : AA ping timed out!! [3000]ms has been passed.\n"
                "mTimeoutChecker mLastPingSentTimeMs =3338613")
        rows = [
            (15230, aa, "AudioFocusManager : ==> onAudioFocusRequest (MD->HU), request = RELEASE(4)", 3),
            (18680, aa, ping, 5),
            (18680, aa, "GalReceiverService : ==> pingTimeOut, session=Wireless", 3),
            (19350, aa, "GalReceiverService : ==> onDisconnected retry=true errno=0 session=Wireless", 3),
            (19360, aa, "d : isModemCalling = false"),
            (19360, aa, "d : isCalling = false"),
            (19360, ap, "aafocus v=1 ev=4 ms=4130"),
            (19390, aa, "AudioFocusManager : ==> setPhoneFocusState (HU->MD), focusState = LOSS(3), unsolicited = false", 3),
            (19410, gal, "[AudioPlayer]OnStart streamType=14"),
            (19420, gal, "[PcmPlayThread]run - start StreamType=14,mShouldQuit=0"),
            (19420, gal, "[AudioPlayer]OnStop streamType=14"),
            (19460, aa, "GalReceiver : stop", 3),
            (19590, gal, "[AudioPlayer]~AudioPlayer mAudioTrack "),
            (19630, "libc", "Fatal signal 11 (SIGSEGV) at 0x000000f0 code=1", 7),
            (19800, "ActivityManager", "Start proc com.google.android.projection.sink for service test"),
            (24000, aa, "GalConnectionSession : Wireless << setGpmStatus: 6", 3),
        ]
        self.assertEqual(self.simulate_projection(rows), "")
        folder = self.collect(1) / "incidents"
        meta = [p.read_text() for p in sorted(folder.glob("*/incident.meta"), key=str)]
        self.assertEqual(len(meta), 2)
        for mark in ("cause=aa_ping_timeout", "pre.aa_focus_release=1,", "post.aa_ping_wireless=1,",
                     "post.aa_disconnect_retry=1,", "post.aa_focus_call_slow=1,",
                     "post_aa_focus_call_slow_max_ms=4130", "post.aa_focus_reply=1,",
                     "post.nav_thread_start=1,", "post.aa_receiver_stop=1,",
                     "post.aa_player_destroy=1,", "post.projection_native_crash=1,",
                     "post.aa_process_start=1,", "post.aa_connected=1,"):
            self.assertIn(mark, meta[0])
        self.assertIn("cause=projection_native_crash\ncomponent=aa\nsignal=sigsegv", meta[1])
        self.assertIn("pre.aa_ping_timeout=1,", meta[1])
        self.assertNotIn("3338613", "".join(meta))

    def incident_counts(self):
        rows = self.action("ui-state").stdout.splitlines()
        return [r for r in rows if r.startswith("incident")]

    def incident_metas(self, number):
        folder = self.collect(number) / "incidents"
        return [p.read_text() for p in sorted(folder.glob("*/incident.meta"), key=str)]

    def test_cp_hidden_surface_and_decoder_before_keepalive(self):
        service = "CarPlayService"
        label = "[ CarPlayService ] "
        # A wireless start and a deliberate hide can precede an unrelated
        # keepalive alarm. Preserve ordering, never an Android object address.
        frames = [
            (16690, service, label + "onSessionStarted() : transportType(1)"),
            (16970, service, label + "onScreenStarted()"),
            (17010, service, label + "showDisplay() : Surface(name=null)/@0xfedc1234"),
            (33880, service, label + "hideDisplay()"),
            (33910, service, label + "onNotifyDecodeFailure() : type(1)"),
            (33911, service, label + "onNotifyDecodeFailure() : type(4)"),
            (33912, service, label + "hideDisplay() private"),
            (33970, service, label + "onScreenStopped()"),
            (64000, "TccCarPlay", " [AirPlay] Keep alive thread timeout"),
            (65230, service, label + "onScreenStarted()"),
        ]
        self.assertEqual(self.simulate_projection(frames), "")
        self.assertEqual(self.incident_counts(), ["incidents=1", "incident_links=1", "incident_source=cp"])
        head, = self.incident_metas(1)
        for name in ("pre.cp_session_wireless", "pre.cp_screen_start", "pre.cp_show", "pre.cp_hide",
                     "pre.cp_decode_1", "pre.cp_screen_stop", "post.cp_screen_start"):
            self.assertIn(name + "=1,", head)
        self.assertNotIn("fedc1234", head)
        self.assertNotIn("cp_decode_4", head)
        self.assertNotIn("private", head)

    def test_lost_link_is_counted_apart_and_keeps_the_error_behind_it(self):
        # The phone disconnects from the access
        # point 3.16 s before the timeout and comes back about 3 s after it.
        sta, aa, gal = "13:24:59:A4:B3:C2", "AAProjection", "GalReceiver"
        ping = ("GalReceiver : AA ping timed out!! [3000]ms has been passed.\n"
                "mTimeoutChecker mLastPingSentTimeMs =3338613")
        lost = [
            (48540, gal, "Failed to dispatch message of type 32789 size=4", 6),
            (49170, "hostapd", f"nl80211: Delete station {sta}", 3),
            (49170, "hostapd", f"wlan0: STA {sta} IEEE 802.11: disassociated"),
            (49170, "hostapd", f"wlan0: AP-STA-DISCONNECTED {sta} peer=LEGACY"),
            (49170, "WifiMonitor", f"handleHostApEvents AP-STA-DISCONNECTED {sta} peer=LEGACY", 3),
            (52330, aa, ping, 5),
            (52330, aa, "GalReceiverService : ==> pingTimeOut, session=Wireless", 3),
            (55100, "hostapd", f"wlan0: AP-STA-CONNECTED {sta} peer=LEGACY"),
            (55200, "WifiMonitor", f"handleHostApEvents AP-STA-CONNECTED {sta} peer=LEGACY", 3),
            (56830, aa, "GalConnectionSession : Wireless << setGpmStatus: 6", 3),
        ]
        codec = (58000, gal, "[GalMediaCodec]GalMediaCodec() - create ERROR", 6)

        state, metas = self.incident_counts, self.incident_metas
        self.assertEqual(self.simulate_projection(lost), "")
        self.assertEqual(state(), ["incidents=1", "incident_links=1"])
        meta, = metas(1)
        for mark in ("cause=aa_ping_timeout\n", "pre.wifi_disassociated=1,", "pre.wifi_peer_down=1,",
                     "post.wifi_peer_up=1,", "post.aa_connected=1,"):
            self.assertIn(mark, meta)
        self.assertNotIn("A4:B3", meta)
        # An error behind the lost link is an incident of its own.
        self.assertEqual(self.simulate_projection([*lost, codec]), "")
        self.assertEqual(state(), ["incidents=2", "incident_links=1"])
        first, second = metas(2)
        self.assertIn("cause=aa_ping_timeout\n", first)
        self.assertIn("post.aa_codec_failure=1,", first)
        self.assertIn("cause=aa_codec_failure\n", second)
        self.assertIn("pre.aa_ping_timeout=1,", second)
        # A lost link behind an error belongs to that error and never softens it.
        self.assertEqual(self.simulate_projection([(48000, *codec[1:]), *lost]), "")
        self.assertEqual(state(), ["incidents=1"])
        meta, = metas(3)
        self.assertIn("cause=aa_codec_failure\n", meta)
        self.assertIn("post.aa_ping_timeout=1,", meta)

    def crash_and_ping(self):
        proc = self.root / "proc/232"
        proc.mkdir()
        (proc / "cmdline").write_bytes(b"com.google.android.projection.sink\0")
        return (("libc", "Fatal signal 11 (SIGSEGV) at 0x000000f0 code=1", 7),
                ("AAProjection", "GalReceiver : AA ping timed out!! [3000]ms has been passed.\n"
                 "mTimeoutChecker mLastPingSentTimeMs =3338613", 5))

    def test_lost_link_with_the_only_trace_of_a_crash_is_an_error(self):
        crash, ping = self.crash_and_ping()
        folder = self.nemesis / "danpung-log/incidents"

        def saved_to_usb_then_again(send):
            self.wait_for(lambda: len(list(folder.glob("*.cap"))) == 1)
            self.assertIn("cause=projection_native_crash\n", self.incident_metas(1)[0])
            self.assertEqual(self.incident_counts(), [])
            send((9000, *ping))
            self.wait_for(lambda: len(list(folder.glob("*.cap"))) == 1)
            # Within 60 s of the first crash this one gets no record of its own.
            send((19000, *crash))

        self.assertEqual(self.simulate_projection([(1000, *crash)], while_live=saved_to_usb_then_again), "")
        self.assertEqual(self.incident_counts(), ["incidents=1"])
        meta, = self.incident_metas(2)
        self.assertIn("cause=aa_ping_timeout\n", meta)
        self.assertIn("post.projection_native_crash=1,", meta)

    def test_twenty_lost_links_do_not_push_out_a_crash(self):
        crash, ping = self.crash_and_ping()
        for n, event in enumerate([crash, *[ping] * 21]):
            self.assertEqual(self.simulate_projection([(100000 * (n + 1), *event)]), "")
        self.assertEqual(self.incident_counts(), ["incidents=20", "incident_links=19"])
        causes = [m.splitlines()[1] for m in self.incident_metas(1)]
        self.assertEqual(causes, ["cause=projection_native_crash", *["cause=aa_ping_timeout"] * 19])

    def test_xrun_uses_typed_device_and_owner_without_arbitrary_text(self):
        marker = "xrun v=2 active=1 card=0 pcm=12 sub=1 owner=mediaserver"
        rows = [(150, "DanpungPCM", marker + " secret"),
                (200, "DanpungPCM", marker.replace("mediaserver", "private")),
                (250, "DanpungPCM", marker)]
        self.assertEqual(self.simulate_projection(rows), "")
        folder = self.collect(1) / "incidents"
        meta, = [p.read_text() for p in folder.glob("*/incident.meta")]
        self.assertIn("cause=pcm_xrun", meta)
        self.assertIn("pcm_card=0\npcm_device=12\npcm_sub=1\npcm_owner=mediaserver\n", meta)
        self.assertNotIn("secret", meta)
        self.assertNotIn("private", meta)

    def test_incident_xrun_does_not_consume_video_or_crash_slots(self):
        rows = [(100, "DanpungPCM", "xrun v=1 active=0"),
                (150, "DanpungPCM", "xrun v=1 active=1 unrecognized"),
                (170, "DanpungPCM", "xrun v=1 active=1"),
                (300, "DanpungPCM", "xrun v=1 active=1"),
                (500, "GalReceiver", "[GalMediaCodec]GalMediaCodec() - create ERROR", 6)]
        self.assertEqual(self.simulate_projection(rows), "")
        folder = self.collect(1) / "incidents"
        meta = [file.read_text() for file in sorted(folder.glob("*/incident.meta"), key=str)]
        self.assertEqual(len(meta), 2)
        self.assertIn("cause=pcm_xrun\n", meta[0])
        self.assertIn("post.pcm_xrun=1,", meta[0])
        self.assertIn("post.aa_codec_failure=1,", meta[0])
        self.assertIn("cause=aa_codec_failure\n", meta[1])
        self.assertNotIn("unrecognized", "".join(meta))
        self.assertIn("build_tier=unknown\n", meta[0])

    def test_incident_cp_and_aa_survive_usb_change_then_user_erase(self):
        row = (3000, "CarPlayService", "[ CarPlayService ] onScreenTimeout()")
        guard = (8000, "DanpungLane", "dp src=aa aactl v=1 seq=13 ev=13 a=6 b=4 c=4731 d=111")
        self.assertEqual(self.simulate_projection([row, guard, guard]), "")
        folder = self.nemesis / "danpung-log/incidents"
        before = {p.name:p.read_bytes() for p in folder.glob("*.cap")}
        self.assertEqual(len(before), 2)
        self.assertIn(b"aa_control_guard", b"".join(before.values()))
        self.assertIn(b"cp_screen_timeout", b"".join(before.values()))
        started, release = self.hold_sysinfo()
        self.assertEqual(self.action("collect").returncode, 0)
        self.wait_for(started.exists)
        self.mountinfo.write_text("13 1 8:9 / /storage/usb0 rw - vfat /dev/block/fixture rw\n")
        release.touch()
        state = self.run / "job.state"
        self.wait_for(lambda: " done " in state.read_text())
        self.assertIn("collect done 1 ", state.read_text())
        self.assertEqual(before, {p.name:p.read_bytes() for p in folder.glob("*.cap")})
        self.assertIn("incidents=2", self.action("ui-state").stdout)
        self.assertEqual(self.action("erase-unsaved").returncode, 0)
        self.assertFalse(list(folder.glob("*.cap")))
        self.assertNotIn("incidents=2", self.action("ui-state").stdout)

    def test_incident_runtime_dlogd_block_releases_memory_but_keeps_health_alive(self):
        folder = self.nemesis / "danpung-log/incidents"
        gate = self.nemesis / "danpung-control/DLogd.off"
        gate.parent.mkdir(exist_ok=True)
        active = self.props / "sys.danpung.recent"
        def change_gate(send):
            # The first accepted line after a one-second interval rechecks
            # the control flag without starting an idle polling thread.
            gate.touch()
            time.sleep(1.1)
            send((5100, "CarPlayService", "[ CarPlayService ] onScreenTimeout()"))
            self.wait_for(lambda: active.read_text() == "0")
            send((5300, "linker", "dlopen failed libCarPlayCore", 6))
            self.wait_for(lambda: (self.nemesis / "danpung-native/carplay.load").exists())
            self.assertFalse(list(folder.glob("*.cap")))
            gate.unlink()
            time.sleep(1.1)
            send((7000, "CarPlayService", "[ CarPlayService ] onScreenTimeout()"))
            self.wait_for(lambda: active.read_text() == "1")
        prefix = [(100, "DanpungLane", "dp src=aa aactl v=1 seq=33333 ev=5 a=5 b=2 c=0 d=32")]
        self.assertEqual(self.simulate_projection(prefix, while_live=change_gate), "")
        slots = list(folder.glob("*.cap"))
        self.assertEqual(len(slots), 1)
        self.assertIn(b"cause=cp_screen_timeout", slots[0].read_bytes())
        self.assertNotIn(b"seq=33333", slots[0].read_bytes())

    def test_bluetooth_native_fault_adds_only_class_and_boot_time_to_metadata(self):
        proc = self.root / "proc/232"
        proc.mkdir()
        (proc / "cmdline").write_bytes(b"com.android.bluetooth\x00private")
        rows = [(16000, "ActivityManager", "Start proc com.android.bluetooth for service test"),
                (21900, "BTCMService", "<> mbtcmReceiver::: ACTION_STATE_CHANGED 12"),
                (21900, "BTCMService", "<> mbtcmReceiver::: ACTION_STATE_CHANGED 12", 3),
                (22970, "BTCMService", "Bluetooth Connection Manager Service is ready", 3),
                (23000, "libc", "Fatal signal 11 (SIGSEGV) at 0xdeadbeef code=1 in tid 232 (private)", 7),
                (23200, "ActivityManager", "Start proc com.android.bluetooth.other for service test"),
                (23800, "ActivityManager", "Start proc com.android.bluetooth for service test")]
        self.assertEqual(self.simulate_projection(rows), "")
        slot = self.nemesis / "danpung-log/incidents/slot-0.cap"
        data = slot.read_bytes()
        self.assertIn(b"cause=projection_native_crash\ncomponent=bt\nsignal=sigsegv\n", data)
        self.assertIn(b"boot_ms=", data)
        # The OEM emits the adapter marker at both INFO and DEBUG for one transition.
        for field in (b"pre.bt_process_start=1,", b"pre.bt_adapter_on=2,", b"pre.bt_service_ready=1,",
                      b"post.bt_process_start=1,"):
            self.assertIn(field, data)
        # The existing filtered events record retains the fault address for
        # comparison. The new incident metadata has no address or thread ID.
        meta_size = int.from_bytes(data[24:28], "little")
        self.assertGreater(meta_size, 0)
        self.assertNotIn(b"deadbeef", data[28:28 + meta_size])
        self.assertNotIn(b"private", data)

    def test_incident_managed_crash_is_private_and_does_not_trip_an_unrelated_fuse(self):
        folder = self.nemesis / "danpung-log/incidents"
        folder.mkdir(parents=True, mode=0o700)
        pending = folder / ".pending"
        pending.write_bytes(b"incomplete")
        notes = [
            (11, "AndroidRuntime", "FATAL EXCEPTION: main", 6),
            (13, "AndroidRuntime", "Process: com.example.other, PID: 232", 6),
            (17, "AndroidRuntime", "java.lang.IllegalStateException: unrelated", 6),
        ]
        self.assertEqual(self.simulate_projection(notes), "")
        self.assertFalse(pending.exists())
        self.assertFalse(list(folder.glob("*.cap")))
        notes[1] = (13, "AndroidRuntime", "Process: com.daudio.app.phoneprojection, PID: 232", 6)
        notes[2] = (17, "AndroidRuntime", "java.lang.NullPointerException", 6)
        self.assertEqual(self.simulate_projection(notes), "")
        saved = list(folder.glob("*.cap"))
        self.assertEqual(len(saved), 1)
        self.assertIn(b"cause=projection_java_crash", saved[0].read_bytes())
        self.assertEqual([p.name for p in (self.nemesis / "danpung-native").iterdir()], ["generation"])

    def test_incident_erase_cancels_the_unpublished_writer_and_forgets_ram_history(self):
        # Block the background writer at the free space check, after filtering
        # but before it obtains the slot lock. The reader must stay responsive.
        entered, release = self.root / "checking-space", self.root / "release"
        system = self.root / "system/bin"
        system.mkdir(parents=True)
        self.executable(system / "df", f'touch "{entered}"\n'
                        f'i=0; while [ ! -f "{release}" ]; do i=$((i+1)); [ "$i" -lt 500 ] || exit 1; sleep .02; done\n'
                        'echo "/data 512M 320M 192M 4096"')
        self.addCleanup(release.touch)
        folder = self.nemesis / "danpung-log/incidents"

        def clear_and_fail_again(send):
            try:
                self.wait_for(entered.exists)
                self.assertEqual(self.action("erase-unsaved").returncode, 0)
                self.assertFalse(list(folder.glob("*.cap")))
                send((3608800, "DanpungLane", "dp src=aa aactl v=1 seq=88888 ev=13 a=6 b=4 c=4731 d=3606"))
            finally:
                release.touch()

        self.assertEqual(self.simulate_projection(self.video_restarts(), space=None, while_live=clear_and_fail_again), "")
        slots = list(folder.glob("*.cap"))
        self.assertEqual(len(slots), 1)
        saved = slots[0].read_bytes()
        self.assertIn(b"cause=aa_control_guard", saved)
        self.assertIn(b"seq=88888", saved)
        self.assertNotIn(b"aa_video_restarts", saved)
        self.assertNotIn(b"aavideo v=1 ev=play", saved)
        self.assertNotIn(b"[VideoSink]", saved)

    def test_incident_parked_and_low_space_preserve_last_twenty(self):
        folder = self.nemesis / "danpung-log/incidents"
        burst = self.video_restarts()
        self.assertEqual(self.simulate_projection(burst, standby=True), "")
        self.assertFalse(folder.exists())
        for n in range(1, 23):
            self.assertEqual(self.simulate_projection(burst), "")
            files = list(folder.glob("*.cap"))
            self.assertEqual(len(files), min(20, n))
            self.assertEqual(sorted(int.from_bytes(p.read_bytes()[8:16], "little") for p in files),
                             list(range(max(1,n-19), n+1)))
        before = {p.name:p.read_bytes() for p in files}
        self.simulate_projection(burst, space=65)
        self.assertEqual(before, {p.name:p.read_bytes() for p in folder.glob("*.cap")})
        arc = self.collect(1)
        for n in range(3, 23):
            self.assertTrue((arc / f"incidents/i{n:020d}/incident.meta").is_file())
        self.assertIn("INCIDENTS included=20 window_ms=60000 limit=20", (arc / "REPORT.txt").read_text())
        self.assertFalse(list(folder.glob("*.cap")))

    def install_package(self, version, boot):
        """Run the real post hook, as NEMESIS does after it unpacked a package."""
        kernel = self.root / "proc/sys/kernel/random"
        for directory in (kernel, self.nemesis / "danpung-native"):
            directory.mkdir(parents=True, exist_ok=True)
        (kernel / "boot_id").write_text(boot + "\n")
        (kernel / "uuid").write_text("30000000-0000-4000-8000-000000000003\n")
        (self.app / "BUILD").write_text(f"danpung-{version} target=GEN5W variant=native "
                                        f"tier=official-release wave={version}\n")
        done = subprocess.run([*self.command, "hook", "post"], env=self.env,
                              capture_output=True, text=True, timeout=15)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)

    def test_update_results_reach_the_saved_log_as_fixed_numbers(self):
        app, control = self.root / "data/data/kr.danpung.manager/files", self.nemesis / "danpung-control"
        names = ("update.check", "update.get", "update.install", "update.request", "update.erase")

        def saved(number):
            text = (self.collect(number) / "sysinfo.txt").read_text()
            rows = dict(line.split("=", 1) for line in text.splitlines() if line.startswith("update."))
            self.assertEqual(sorted(rows), sorted(names), text)
            return rows

        self.assertEqual(saved(1), dict.fromkeys(names, "none"))
        # 버튼을 누른 설치 요청은 실제 DCore가 거절하고, 업데이트의 post 훅은 실제로 기록을 비운다.
        self.assertNotEqual(self.action("update", "1.0.4.3", "0" * 64).returncode, 0)
        self.install_package("1.0.4-r1", "10000000-0000-4000-8000-000000000001")
        (control / "hooks.last").write_text("v=1 hook=pre update=1 rc=0 err=-\n")
        self.install_package("1.0.4-r2", "10000000-0000-4000-8000-000000000001")
        app.mkdir(parents=True)
        (app / "update.check").write_text("v=1 at=1798070000 by=0 rc=4\n")
        (app / "update.get").write_text("v=1 at=1798070001 by=1 rc=25\n")
        (app / "update.install").write_text("v=1 at=1798070002 by=1 rc=98\n")
        rows = saved(2)
        self.assertEqual([rows[n] for n in names[:3]], ["v=1 at=1798070000 by=0 rc=4", "v=1 at=1798070001 by=1 rc=25",
                                                       "v=1 at=1798070002 by=1 rc=98"])
        self.assertRegex(rows["update.request"], r"^v=1 at=1[0-9]{9} by=1 rc=3$")
        self.assertRegex(rows["update.erase"], r"^v=1 at=1[0-9]{9} by=0 rc=0$")

        # 약속한 숫자 네 개가 아니면 한 글자도 옮기지 않는다.
        private = "CANARY_HOME_NETWORK"
        files = [app / n for n in names[:3]] + [control / n for n in names[3:]]
        for number, wrong in enumerate((
                (f"v=1 at=1 by=0 rc={private}\n", f"v=1 at=1 by=0 rc=1 {private}\n", f"v=1 at=1 by=0 rc=1\n{private}\n",
                 private * 40, "v=1 at=1 by=0 rc=1"),
                ("v=1 at=1 by=2 rc=1\n", "v=1 at=1 by=0 rc=100\n", "v=2 at=1 by=0 rc=1\n", "", None)), 3):
            for file, text in zip(files, wrong):
                file.unlink()
                if text is None:
                    (self.root / "other").write_text("v=1 at=1 by=0 rc=1\n")
                    file.symlink_to(self.root / "other")
                else:
                    file.write_text(text)
            self.assertEqual(saved(number), dict.fromkeys(names, "invalid"))
        with zipfile.ZipFile(self.archive_path(3)) as archive:
            self.assertFalse([n for n in archive.namelist() if private.encode() in archive.read(n)])

    def test_incident_between_install_and_reboot_names_both_versions(self):
        # After boot and an update, two incidents occur before the next reboot.
        self.install_package("1.0.3-r4", "10000000-0000-4000-8000-000000000001")
        folder = self.nemesis / "danpung-log/incidents"

        def update_while_driving(send):
            self.wait_for(lambda: len(list(folder.glob("*.cap"))) == 1)
            self.install_package("1.0.4-r0", "20000000-0000-4000-8000-000000000002")
            # A second package in the same boot must not hide what is really running.
            self.install_package("1.0.4-r1", "20000000-0000-4000-8000-000000000002")
            send((8000, "DanpungLane", "dp src=aa aactl v=1 seq=13 ev=13 a=6 b=4 c=4731 d=111"))

        before = (3000, "CarPlayService", "[ CarPlayService ] onScreenTimeout()")
        self.assertEqual(self.simulate_projection([before], while_live=update_while_driving), "")
        first, second = [p.read_text() for p in
                         sorted((self.collect(1) / "incidents").glob("*/incident.meta"), key=str)]
        self.assertIn("cause=cp_screen_timeout\n", first)
        self.assertIn("build=1.0.3-r4\nreboot_pending=0\nbuild_tier=official-release\n", first)
        self.assertNotIn("boot_build=", first)
        self.assertIn("cause=aa_control_guard\n", second)
        self.assertIn("build=1.0.4-r1\nreboot_pending=1\nboot_build=1.0.3-r4\n"
                      "build_tier=official-release\n", second)

    def test_unknown_or_equal_boot_version_is_left_out_and_never_stops_an_install(self):
        guard = (8000, "DanpungLane", "dp src=aa aactl v=1 seq=13 ev=13 a=6 b=4 c=4731 d=111")
        marker = self.nemesis / "danpung-control/d.build.boot"
        first, second = ("10000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000002")
        self.install_package("1.0.4-r0", first)
        self.assertEqual(marker.read_text(), f"v1 {first} -\n")
        for number, blocked in ((1, False), (2, True)):
            if blocked:  # the note cannot be written
                marker.unlink()
                marker.mkdir()
                (marker / "keep").touch()
            def update(send, version="1.0.4-r1" if blocked else "1.0.4-r0"):
                self.install_package(version, second)
                send(guard)

            self.assertEqual(self.simulate_projection([], while_live=update), "")
            meta, = [p.read_text() for p in (self.collect(number) / "incidents").glob("*/incident.meta")]
            self.assertIn("reboot_pending=1\nbuild_tier=official-release\n", meta)
            self.assertNotIn("boot_build=", meta)

    def prepare_recorder(self):
        """`action("start")` runs the real supervisor after this. The result stops it and waits."""
        rings = self.root / "dev/log"
        rings.mkdir(parents=True)
        for name in ("main", "system"):
            os.mkfifo(rings / name)
            fd = os.open(rings / name, os.O_RDWR | os.O_NONBLOCK)
            self.addCleanup(os.close, fd)
        self.env.update(DANPUNG_DEV_LOG_DIR=str(rings), DANPUNG_TZ="Asia/Seoul")
        nemesis = self.root / "system/xbin/nemesis"
        nemesis.parent.mkdir(parents=True)
        command = self.command[2:] if self.command[0] == "unshare" else self.command
        self.executable(nemesis, 'test "$*" = "service start danpung/dp-logd" || exit 1\n'
                        f'exec {shlex.join(map(str, command))} logd supervise --svc logd.sh')
        owner = self.run / "logd.pid"

        def finished():
            if owner.exists():
                (self.run / "stop.request").touch()
            self.wait_for(lambda: not owner.exists())

        self.addCleanup(finished)
        return finished

    def test_segment_metadata_names_the_version_that_recorded_it(self):
        # The real supervisor writes seg.meta. USB collection scrubs it line by line.
        boot = "20000000-0000-4000-8000-000000000002"
        self.install_package("1.0.3-r4", "10000000-0000-4000-8000-000000000001")
        self.prepare_recorder()
        for number, version in ((1, "1.0.4-r0"), (2, None)):
            if version:
                self.install_package(version, boot)
            else:  # the car was restarted after the update
                boot = "40000000-0000-4000-8000-000000000004"
                (self.root / "proc/sys/kernel/random/boot_id").write_text(boot + "\n")
            started = self.action("start")
            self.assertEqual(started.returncode, 0, started.stdout + started.stderr)
            self.wait_for((self.run.parent / f"seg/s{number:06}/seg.meta").is_file)
            meta = (self.collect(number) / f"seg/s{number:06}/seg.meta").read_text()
            self.assertIn(f"boot_id={boot}\n", meta)
            self.assertIn("build=1.0.4-r0\n" + ("reboot_pending=1\nboot_build=1.0.3-r4\n" if version
                                                else "reboot_pending=0\n"), meta)
            self.assertEqual("boot_build=" in meta, bool(version))

    def update_package(self, version, boot):
        """The old version's preun, then the new version's hooks. Its pre leaves this line for post."""
        done = subprocess.run([*self.command, "hook", "preun", "--update"], env=self.env,
                              capture_output=True, text=True, timeout=30)
        self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        (self.nemesis / "danpung-control/hooks.last").write_text("v=1 hook=pre update=1 rc=0 err=-\n")
        self.install_package(version, boot)

    def test_recording_that_was_on_goes_on_after_an_update_and_a_restart(self):
        # NEMESIS 1.17.4 stops the services, runs the hooks and starts the services again, in that order.
        # A restart starts them again too. Nothing presses "start" for the driver in between.
        first, second = ("10000000-0000-4000-8000-000000000001", "20000000-0000-4000-8000-000000000002")
        self.install_package("1.0.4-r0", first)
        self.prepare_recorder()
        owner, segments = self.run / "logd.pid", self.run.parent / "seg"

        def stop_service():
            os.kill(int(owner.read_text().split()[0]), signal.SIGTERM)
            self.wait_for(lambda: not owner.exists())

        def start_service():
            service = subprocess.Popen([*self.command, "logd", "supervise", "--svc", "logd.sh"], env=self.env)
            self.addCleanup(service.wait, 20)
            self.addCleanup(service.terminate)
            self.wait_for(lambda: service.poll() is not None or (self.run / "dfilter.pid").exists())
            self.assertIsNone(service.poll(), "the recorder found nothing to record")
            self.wait_for(lambda: list(segments.glob("*/seg.meta")))
            return max(segments.glob("*/seg.meta")).read_text()

        for mode in ("manual", "always"):
            with self.subTest(mode):
                if mode == "always":
                    self.assertEqual(self.action("set", "log", "on").returncode, 0)
                self.assertEqual(self.action("start").returncode, 0)
                self.wait_for(lambda: list(segments.glob("*/seg.meta")))
                (self.run.parent / "seg/old").write_text("old")
                stop_service()
                self.update_package("1.0.4-r1", second)
                self.assertFalse(list(segments.iterdir()))
                expected = {"recording=1", f"session={int(mode == 'manual')}",
                            "mode=" + ("on" if mode == "always" else "off"), "paused=0"}
                for restarted in (0, 1):  # "Later" and driving on, then the next start of the car
                    if restarted:
                        stop_service()
                        (self.root / "proc/sys/kernel/random/boot_id").write_text(
                            "40000000-0000-4000-8000-000000000004\n")
                    self.assertIn(f"build=1.0.4-r1\nreboot_pending={1 - restarted}\n", start_service())
                    self.assertLessEqual(expected, set(self.action("ui-state").stdout.splitlines()))
                    self.assertEqual((self.props / "persist.danpung.log").read_text(), "1")
                if mode == "manual":
                    self.assertEqual(self.action("stop").returncode, 0)
                    self.wait_for(lambda: "stop done 0 " in (self.run / "job.state").read_text())
                    shutil.rmtree(segments)
                    self.install_package("1.0.4-r0", first)

    def test_error_recorder_goes_on_after_an_update(self):
        folder = self.nemesis / "danpung-log/incidents"
        lost = [(3000, "CarPlayService", "[ CarPlayService ] onScreenTimeout()")]
        self.run.mkdir(parents=True)  # the ordinary recorder makes it at every start of the car
        self.install_package("1.0.4-r0", "10000000-0000-4000-8000-000000000001")
        self.assertEqual(self.simulate_projection(lost), "")
        self.assertEqual(len(list(folder.glob("*.cap"))), 1)
        self.update_package("1.0.4-r1", "20000000-0000-4000-8000-000000000002")
        self.assertFalse(list(folder.glob("*.cap")))
        self.assertEqual(self.simulate_projection(lost), "")
        meta, = self.incident_metas(1)
        self.assertIn("cause=cp_screen_timeout\n", meta)
        self.assertIn("build=1.0.4-r1\n", meta)

    def test_fault_journal_is_exported_without_its_original_segment(self):
        journal = self.nemesis / "danpung-log/faults"
        journal.mkdir(parents=True, exist_ok=True)
        record = "12-01 09:10:00.000 seg=s000041 proto=cp ev=audio why=pcm_write a=0 b=0 c=0\n"
        (journal / "fault-audio.txt").write_text(record)
        out = self.collect(1)
        copies = [out / entry.filename for entry in out.root.infolist()
                  if Path(entry.filename).match("spool/c*/fault-audio.txt")]
        self.assertEqual([p.read_text() for p in copies], [record])
        self.assertFalse((journal / "fault-audio.txt").exists())
        self.assertFalse(list((self.nemesis / "danpung-log/spool").glob("c*/fault-audio.txt")))

    def test_legacy_key_symlink_is_untouched_by_collect(self):
        victim = self.root / "other"
        victim.write_bytes(b"x" * 32)
        self.key.symlink_to(victim)
        out = self.collect(1)
        self.assertIn("storage_tree=disabled", (out / "REPORT.txt").read_text())
        self.assertTrue(self.key.is_symlink())
        self.assertEqual(victim.read_bytes(), b"x" * 32)
        self.assertFalse((out / "storage-tree.tsv").exists())

    def test_live_detail_writer_stops_export_then_retry_redacts(self):
        ring = self.nemesis / "danpung-log/seg/s000001/detail.txt.1"
        ring.parent.mkdir(parents=True)
        line = "12-01 09:00:00.000 101 102 I Iap2Service: ssid : TEST-PRIVATE\n"
        ring.write_text(line)
        # 소유자가 살아 있는 실제 PID 영수증을 남겨 드레인 실패를 재생한다.
        self.run.mkdir(exist_ok=True)
        sleeper = subprocess.Popen(["sleep","40"])
        self.addCleanup(sleeper.kill)
        stat = Path(f"/proc/{sleeper.pid}/stat").read_text().rsplit(") ",1)[1].split()
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        writer = self.run/"ddetailf.pid"
        writer.write_text(f"{sleeper.pid} {stat[19]} {boot}\n")
        self.assertIn("collect done 1 ", self.collect_job())
        self.assertEqual(list(self.usb.iterdir()), [])
        self.assertEqual(ring.read_text(), line)
        self.assertFalse((self.run/"lock/collecting").exists())
        sleeper.terminate()
        sleeper.wait(timeout=2)
        writer.unlink(missing_ok=True)
        out = self.collect(1)
        self.assertEqual((out/"seg/s000001/detail.txt.1").read_text(),
                         "12-01 09:00:00.000 <WITHHELD>\n")
        self.assertFalse(ring.exists())

    def test_partial_app_move_retains_both_parts_until_retry(self):
        files = self.root / "data/data/com.google.android.projection.sink/files"
        files.mkdir(parents=True)
        (files/"danpung-lane.log.1").write_text("first\n")
        second = self.root / "original-cp-files"
        second.mkdir()
        current = second/"danpung-lane.log"
        current.write_text("second\n")
        cp = self.root/"data/data/com.daudio.app.dipo/files"
        cp.parent.mkdir()
        cp.symlink_to(second, target_is_directory=True)
        self.assertIn("collect done 1 ", self.collect_job())
        self.assertFalse(self.archive_path(1).exists())
        self.assertEqual(current.read_text(), "second\n")
        spool = self.nemesis/"danpung-log/spool"
        self.assertEqual([p.read_text() for p in spool.glob("c*/aa.1.log")], ["first\n"])
        cp.unlink()
        second.rename(cp)
        retry = self.collect(1)
        self.assertIn("RESULT=OK", (retry/"REPORT.txt").read_text())
        for member, content in (("aa.1.log", "first\n"), ("cp.log", "second\n")):
            matches = [entry.filename for entry in retry.root.infolist()
                       if Path(entry.filename).match(f"spool/c*/{member}")]
            self.assertEqual([(retry / name).read_text() for name in matches], [content])

    def test_usb_wrapper_only_preserves_logs_and_skips_scanner(self):
        wrapper = "11 1 0:82 / /storage/usb0 rw - fuse /dev/fuse rw\n"
        self.mountinfo.write_text(wrapper)
        spool = self.nemesis / "danpung-log/spool/c000001"
        spool.mkdir(parents=True)
        (spool / "aa.log").write_text("fixture\n")
        out = self.collect(1)
        self.assertIn("storage_tree=disabled", (out / "REPORT.txt").read_text())
        self.assertEqual((out / "spool/c000001/aa.log").read_text(), "fixture\n")
        self.assertFalse(self.key.exists())
        self.assertFalse((out / "storage-tree.tsv.partial").exists())
        self.assertIn("reverify=cached", (self.run / "last-collect-trace.txt").read_text())
        self.assertEqual((spool / "aa.log").read_text(), "fixture\n")
        self.mountinfo.write_text("12 1 8:9 / /storage/usb0 rw - vfat /dev/block/fixture rw\n")
        self.assertIn("storage_tree=disabled", (self.collect(2) / "REPORT.txt").read_text())
        self.assertFalse(self.key.exists())
        self.assertFalse((spool / "aa.log").exists())

    def test_raw_usb_is_preferred_over_fuse_alias(self):
        raw = self.root / "mnt/media_rw/usb0"
        raw.mkdir(parents=True)
        self.mounts.write_text("fuse /storage/usb0 fuse rw 0 0\nraw /mnt/media_rw/usb0 vfat rw 0 0\n")
        self.mountinfo.write_text("11 1 0:82 / /storage/usb0 rw - fuse /dev/fuse rw\n"
                                  "12 1 8:9 / /mnt/media_rw/usb0 rw master:7 - vfat /dev/block/fixture rw\n")
        self.assertIn("storage_tree=disabled", (self.collect(1, raw) / "REPORT.txt").read_text())
        self.assertEqual(list(self.usb.iterdir()), [])

    def test_interrupted_job_retains_unsaved_files_until_retry(self):
        spool = self.nemesis / "danpung-log/spool/c000001"
        spool.mkdir(parents=True)
        source = spool / "aa.log"
        source.write_text("saved fixture\n")
        started, release = self.hold_sysinfo()
        self.assertEqual(self.action("collect").returncode, 0)
        self.wait_for(started.exists)
        pid = int((self.run / "job.pid").read_text().split()[0])
        os.kill(pid, signal.SIGTERM)
        release.touch()
        self.wait_for(lambda: " done " in (self.run / "job.state").read_text())
        self.assertIn(" done 143 ", (self.run / "job.state").read_text())
        self.assertTrue(source.is_file())
        self.assertFalse(self.archive_path(1).exists())
        self.assertIn("storage_tree=disabled", (self.collect(1) / "REPORT.txt").read_text())

    def test_toolbox_listing_and_update_remove_key(self):
        out = self.collect(1)
        self.assertIn("storage_tree=disabled", (out / "REPORT.txt").read_text())
        self.assertFalse(any(p.name == self.key.name for p in self.usb.rglob("*")))
        self.assertFalse(self.key.exists())
        previous = bytes(range(32))
        self.key.write_bytes(previous)
        self.key.chmod(0o600)
        parent = self.root / "proc" / str(os.getpid())
        parent.mkdir()
        (parent / "cmdline").write_bytes(b"nemesis\0uninstall\0danpung\0")
        def remove(*args):
            subprocess.run([*self.command,"hook","postun",*args],env=self.env,check=True)
        shadow = self.root / "data/nemesis/danpung-log/shadow"
        work = shadow / f"detail-s000001/work-{os.getpid()}"
        work.mkdir(parents=True)
        (work / "detail.txt").write_bytes(b"copy")
        remove("--update")
        self.assertEqual(self.key.read_bytes(), previous)
        self.assertTrue((work / "detail.txt").is_file())
        remove()
        self.assertFalse(self.key.exists())
        self.assertFalse(shadow.exists())
        victim = self.root / "unrelated-key"
        victim.write_bytes(previous)
        self.key.symlink_to(victim)
        remove()
        self.assertFalse(self.key.is_symlink())
        self.assertEqual(victim.read_bytes(), previous)

    def test_app_and_payload_are_connected(self):
        files = json.loads((ROOT / "packaging/files.json").read_text())
        self.assertEqual(files["dp-manager/control.sh"], "packaging/runtime/dp-manager/control.sh")
        app = ROOT / "toolchain/manager/app/src/kr/danpung/manager"
        self.assertIn('call("collect")', (app / "MainActivity.java").read_text())
        self.assertIn('bin/DCore ctl ', (app / "Bridge.java").read_text())


if __name__ == "__main__":
    unittest.main()
