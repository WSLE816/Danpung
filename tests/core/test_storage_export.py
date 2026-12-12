"""관리 앱 collect 진입점과 분리된 USB 저장 작업을 실제 DCore에서 재생한다."""
import json
import os
from pathlib import Path
import signal
import shutil
import subprocess
import tempfile
import time
import unittest


ROOT = Path(__file__).resolve().parents[2]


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
        info = (self.collect(1) / "sysinfo.txt").read_text().splitlines()
        self.assertIn(f"climprobe=v=1 op=4 rc=-1 scope={scope} status=ready", info)
        self.assertIn("cpadmit=1 2 1 0 1 1 1 1 16 16 7", info)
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

    def collect(self, number, destination=None):
        result = self.action("collect")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        state = self.run / "job.state"
        self.wait_for(lambda: state.exists() and " done " in state.read_text())
        return (destination or self.usb) / f"DANPUNG-LOG-{number}"

    def hold_sysinfo(self):
        started, release = self.root / "copy-started", self.root / "copy-release"
        # 세그먼트 복사 직후 sysinfo를 작성하는 실제 명령에서 작업을 정지한다.
        self.executable(self.commands / "df", f'touch "{started}"\n'
                        f'i=0; while [ ! -f "{release}" ]; do i=$((i+1)); [ "$i" -lt 500 ] || exit 1; sleep .04; done\n'
                        'echo "/data 512M 320M 192M 4096"')
        self.addCleanup(release.touch)
        return started, release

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
        self.assertIn("RESULT=OK\nstorage_tree=disabled\nrecording_result=OK", report)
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
        self.assertIn("RESULT=PARTIAL\nstorage_tree=disabled\nrecording_result=PARTIAL",
                      (partial / "REPORT.txt").read_text())
        self.assertFalse(self.key.exists())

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
        self.assertTrue((detached / "DANPUNG-LOG-1").is_dir())

    def test_fault_journal_is_exported_without_its_original_segment(self):
        journal = self.nemesis / "danpung-log/faults"
        journal.mkdir(parents=True, exist_ok=True)
        record = "12-01 09:10:00.000 seg=s000041 proto=cp ev=audio why=pcm_write a=0 b=0 c=0\n"
        (journal / "fault-audio.txt").write_text(record)
        out = self.collect(1)
        copies = list((out / "spool").glob("c*/fault-audio.txt"))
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
        out = self.collect(1)
        self.assertEqual(list(out.iterdir()), [])
        self.assertEqual(ring.read_text(), line)
        self.assertFalse((self.run/"lock/collecting").exists())
        sleeper.terminate()
        sleeper.wait(timeout=2)
        writer.unlink(missing_ok=True)
        out = self.collect(2)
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
        out = self.collect(1)
        self.assertIn("RESULT=FAILED", (out/"REPORT.txt").read_text())
        self.assertEqual(current.read_text(), "second\n")
        spool = self.nemesis/"danpung-log/spool"
        self.assertEqual([p.read_text() for p in spool.glob("c*/aa.1.log")], ["first\n"])
        cp.unlink()
        second.rename(cp)
        retry = self.collect(2)
        self.assertIn("RESULT=OK", (retry/"REPORT.txt").read_text())
        self.assertEqual([p.read_text() for p in (retry/"spool").glob("c*/aa.1.log")], ["first\n"])
        self.assertEqual([p.read_text() for p in (retry/"spool").glob("c*/cp.log")], ["second\n"])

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
        self.mountinfo.write_text(wrapper + "12 1 8:9 / /storage/usb0 rw - vfat /dev/block/fixture rw\n")
        self.assertIn("storage_tree=disabled", (self.collect(2) / "REPORT.txt").read_text())
        self.assertFalse(self.key.exists())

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
        out = self.usb / "DANPUNG-LOG-1"
        self.wait_for(started.exists)
        pid = int((self.run / "job.pid").read_text().split()[0])
        os.kill(pid, signal.SIGTERM)
        release.touch()
        self.wait_for(lambda: " done " in (self.run / "job.state").read_text())
        self.assertIn(" done 143 ", (self.run / "job.state").read_text())
        self.assertTrue(source.is_file())
        self.assertFalse((out / "storage-tree.tsv").exists())
        self.assertFalse((out / "REPORT.txt").exists())
        self.assertIn("storage_tree=disabled", (self.collect(2) / "REPORT.txt").read_text())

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
