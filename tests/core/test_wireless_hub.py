"""Linux IPC contract replay for the packaged DCore and a host build of the same DWireless JNI."""
import os
from pathlib import Path
import select
import signal
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT))
from tools.build import ensure_wireless_host, javac, jdk

PROBE = """import java.io.*;
import kr.danpung.usbexisting.WirelessPolicy;
class HubClient {
    public static void main(String[] args) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in));
        String line;
        if (!WirelessPolicy.available()) throw new AssertionError("no JNI");
        while ((line = reader.readLine()) != null) {
            String[] a = line.split(" ");
            if (a.length == 3)
                WirelessPolicy.publish(Integer.parseInt(a[0]), Long.parseLong(a[1]), Integer.parseInt(a[2]));
            if (a.length == 4)
                WirelessPolicy.buttons(Integer.parseInt(a[0]), Integer.parseInt(a[1]),
                        Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            System.out.println((WirelessPolicy.permitsAuto(1) ? "C" : "-")
                    + (WirelessPolicy.permitsAuto(2) ? "A" : "-"));
        }
    }
}"""


def compile_client(work):
    source = work / "HubClient.java"
    source.write_text(PROBE, encoding="utf-8", newline="\n")
    javac(["-d", work, source, ROOT / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"], cwd=work, check=True)


@unittest.skipUnless(sys.platform == "linux", "Linux abstract AF_UNIX")
class HubContract(unittest.TestCase):
    def test_role_exchange_replacement_off_resume_and_restart(self):
        core = os.getenv("DANPUNG_DCORE_BIN")
        if not core:
            self.skipTest("DANPUNG_DCORE_BIN is required")
        cmd = [str(Path(core).resolve())]
        if Path(core).read_bytes()[18:20] == b"\x28\x00":
            cmd.insert(0, shutil.which("qemu-arm-static") or "qemu-arm")
        ensure_wireless_host()
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        base = Path(tmp.name)
        props = base / "props"
        props.mkdir()
        packages = base / "packages.list"
        names = ("com.daudio.app.phoneprojection", "com.google.android.projection.sink",
                 "com.daudio.app.dipo", "com.tcc.iap2server")
        packages.write_text("".join(f"{name} {os.getuid()}\n" for name in names))
        env = dict(os.environ, DANPUNG_ROOT=str(base), DANPUNG_PROC_ROOT=str(base),
                   DANPUNG_PACKAGES_LIST=str(packages), DANPUNG_ZYGOTE_PID="1111",
                   DANPUNG_PROP_MOCK_DIR=str(props), DANPUNG_HUB_HOST_MOCK=str(props))
        compile_client(base)

        def stop(p):
            if p.poll() is None:
                p.terminate()
                p.wait(timeout=5)
            for stream in (p.stdin, p.stdout):
                if stream:
                    stream.close()

        def start(args, **kwargs):
            p = subprocess.Popen(args, cwd=base, env=env, **kwargs)
            self.addCleanup(stop, p)
            return p

        prop = props / "sys.danpung.hub"

        def server():
            old = prop.read_text() if prop.exists() else ""
            p = start([*cmd, "hub", "serve"])
            for _ in range(200):
                self.assertIsNone(p.poll(), "hub cannot start or address is already owned")
                if prop.exists() and prop.read_text().startswith("1;") and prop.read_text() != old:
                    return p
                time.sleep(0.01)
            self.fail("no fresh hub epoch")

        def client(role, boot):
            p = start([jdk("java"), "-Xverify:all", "-cp", str(base), "HubClient"],
                      stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
            proc = base / str(p.pid)
            proc.mkdir()
            (proc / "cmdline").write_bytes(names[role].encode() + b"\0")
            (proc / "status").write_text("PPid: 1111\n")
            (proc / "stat").write_text(f"{p.pid} (app) S " + "0 " * 18 + str(boot))
            return p

        def send(p, event="query"):
            p.stdin.write(event + "\n")
            p.stdin.flush()
            self.assertTrue(select.select([p.stdout], [], [], 5)[0])
            return p.stdout.readline().strip()

        def status(*wanted):
            for _ in range(40):
                with socket.socket(socket.AF_UNIX) as peer:
                    peer.settimeout(2)
                    peer.connect("\0danpung.hub.v1")
                    peer.sendall(b"DHR1")
                    result = peer.recv(768).decode()
                if all(s in result for s in wanted):
                    return result
                time.sleep(0.01)
            self.fail((wanted, result))

        # Twenty unread, root-private slots are the notification condition. Only a
        # genuine accepted projection start may cause the OEM toast broadcast.
        folder = base / "data/nemesis/danpung-log/incidents"
        folder.mkdir(parents=True, mode=0o700)
        slots = [folder / f"slot-{n}.cap" for n in range(20)]
        for slot in slots:
            slot.write_bytes(b"unread")
            slot.chmod(0o600)
        overlay = base / "system/bin/app_process"
        overlay.parent.mkdir(parents=True)
        notices = base / "notices"
        overlay.write_text('#!/bin/sh\nprintf "%s\\n" "$*" >> "$DANPUNG_ROOT/notices"\n')
        overlay.chmod(0o755)

        def check_notices(n):
            for _ in range(100):
                lines = notices.read_text().splitlines() if notices.is_file() else []
                if len(lines) >= n:
                    break
                time.sleep(.01)
            self.assertEqual(len(lines), n, lines)
            self.assertTrue(all("com.hkmc.intent.action.TOAST" in l for l in lines))
            return lines[-1]

        daemon = server()
        pp, aa, cp, iap = [client(i, 100+i) for i in range(4)]
        self.assertEqual(send(aa), "CA")
        send(pp, "1 1 17")
        status("target=1 ", "s1=1,1,17,")
        self.assertEqual(send(aa), "C-")
        send(aa, "2 1 17")
        self.assertIn("단풍 오류 기록이 가득 찼어요", check_notices(1))
        (props / "persist.sys.language").write_text("en")
        send(cp, "3 1 17")
        self.assertIn("Danpung error log is full", check_notices(2))
        send(iap, "6 1 3")
        send(pp, "5 1 1")
        send(aa, "4 1 3")
        send(cp, "7 1 3")
        snapshot = status("s2=1,1,17,", "s3=1,1,17,", "s4=1,1,3,", "s5=1,1,1,", "s6=1,1,3,", "s7=1,1,3,")
        self.assertIn("accepted=7 ", snapshot)
        receipt = prop.read_text()
        send(aa, "2 1 17")
        send(aa, "2 1 23")
        send(iap, "6 2 2")
        status("s2=1,2,23,", "s6=2,2,2,")
        self.assertEqual(prop.read_text(), receipt, "media and AP changes must not retire the session")
        send(iap, "1 90 18")
        status("rejected=1 ", "target=1 ")
        pp2 = client(0, 222)
        send(pp2, "1 1 18")
        status("target=2 ")
        send(pp, "1 2 17")
        status("rejected=2 ", "target=2 ")
        self.assertEqual(send(cp), "-A")
        check_notices(2)
        # DiPO restarts its tasks on REPEATED_WIRED. No intervening END
        # occurred. Keep validating new ownership but do not re-prompt.
        send(cp, "3 2 0")
        # Only a record of a lost AA link has a text of its own.
        meta = b"incident_version=1\ncause=aa_ping_timeout\ncomponent=aa\n"
        link = b"DPINC02\n" + bytes(16) + len(meta).to_bytes(4, "little") + meta
        for slot in slots:
            slot.write_bytes(link)
        (props / "persist.sys.language").write_text("ko")
        send(cp, "3 3 33")
        notice = check_notices(3)
        self.assertIn("Android Auto 연결이 끊긴 기록이 가득 찼어요", notice)
        self.assertNotIn("단풍 오류", notice)
        send(cp, "3 3 35")
        send(cp, "3 4 33")
        status("s3=4,5,33,")
        send(cp, "3 5 0")
        # Any other pending record keeps the error text for all of them.
        other = slots[-1]
        other.write_bytes(link.replace(b"DPINC02", b"DPINC01"))
        send(cp, "3 6 33")
        self.assertIn("단풍 오류 기록이 가득 찼어요", check_notices(4))
        other.unlink()  # nineteen are left: every later start must stay silent
        (props / "sys.danpung.accstop").write_text("1")
        send(pp2, "8 100 1")
        self.assertNotIn("s2=", status("off=1 ", "selection=0 "))
        (props / "sys.danpung.accstop").write_text("0")
        send(pp2, "8 101 0")
        status("off=0 ", "target=0 ")
        self.assertEqual(send(cp), "CA")
        send(cp, "3 1 17")
        status("s3=1,8,17,")
        stop(daemon)
        self.assertEqual(send(aa, "2 2 17"), "CA")
        daemon = server()
        send(cp, "3 1 17")
        status("s3=1,9,17,")
        (props / "sys.danpung.main").write_text("1;2;12345;1;200;1")
        (props / "sys.danpung.cptheme").write_text("v1;1;3;0;100;99;1")
        report = subprocess.check_output([*cmd, "hub", "status"], env=env, cwd=base, text=True, timeout=4)
        self.assertIn("tbt=2,1,200 theme=3,0,100", report)
        self.assertNotIn("12345;", report)
        print(report.strip())

        # A stalled sender may not consume the status client's 70 ms budget
        # (or serialize unrelated PP, AA, CP and climate snapshots behind it).
        import contextlib
        with contextlib.ExitStack() as stack:
            for _ in range(10):
                idle = stack.enter_context(socket.socket(socket.AF_UNIX))
                idle.connect("\0danpung.hub.v1")
                idle.sendall(b"D")
            query = stack.enter_context(socket.socket(socket.AF_UNIX))
            query.settimeout(0.07)
            before = time.monotonic()
            query.connect("\0danpung.hub.v1")
            query.sendall(b"DHR1")
            self.assertIn(b"s3=1,9,17,", query.recv(768))
            print("ten pending fragments, query ms", round((time.monotonic()-before)*1000, 2))
        # Also cover a valid query split into two writes.
        with socket.socket(socket.AF_UNIX) as peer:
            peer.settimeout(0.2)
            peer.connect("\0danpung.hub.v1")
            peer.sendall(b"DH")
            peer.sendall(b"R1")
            self.assertIn(b"hub v=1", peer.recv(768))

        # A fast OFF/ON may finish before either snapshot reaches the hub.
        # Clearing the stop bit does not transfer the previous user's reservation.
        send(pp2, "1 10 17")
        status("target=1 ")
        epoch = prop.read_text().split(";")[1]
        (props / "sys.danpung.accgen").write_text("1")
        send(pp2, "8 102 0")
        cleared = status("off=0 ", "target=0 ", "selection=0 ")
        self.assertNotIn("s1=", cleared)
        self.assertNotIn("s3=", cleared)
        self.assertNotIn("epoch=" + epoch + " ", cleared)
        self.assertEqual(send(cp), "CA")
        send(pp2, "1 11 18")
        status("selection=1 target=2 ")
        send(pp2, "8 103 0")
        status("selection=1 target=2 ")
        self.assertEqual(send(cp), "-A")

        # The producer can enqueue a complete change and never have another
        # callback. Lose just the consumer's first property write, then leave it idle.
        prior = prop.with_suffix(".saved")
        os.kill(daemon.pid, signal.SIGSTOP)
        try:
            os.waitpid(daemon.pid, os.WUNTRACED)
            send(pp2, "1 12 0")
            prop.rename(prior)
            prop.mkdir()
        finally:
            os.kill(daemon.pid, signal.SIGCONT)
        status("selection=2 target=0 ")
        prop.rmdir()
        prior.rename(prop)
        deadline = time.monotonic() + 1
        while time.monotonic() < deadline and prop.read_text().split(";")[5] != "0":
            time.sleep(.01)
        self.assertEqual(prop.read_text().split(";")[5], "0", "an idle publisher cannot repair a lost release")
        self.assertEqual(send(cp), "CA")
        time.sleep(.5)  # a notice has a thread of its own
        check_notices(4)  # nineteen unsaved records never notify

        def request(command, wanted):
            deadline = time.monotonic() + 5
            while True:
                with socket.socket(socket.AF_UNIX) as peer:
                    peer.settimeout(2)
                    peer.connect("\0danpung.hub.v1")
                    peer.sendall(command)
                    result = peer.recv(768).decode()
                if result.startswith(wanted):
                    return result
                if time.monotonic() >= deadline or command == b"DMM1":
                    self.fail((wanted, result))
                time.sleep(.04)

        # A synthetic procfs tree contains no real client memory. The same
        # developer-only trial is replayed on host and packaged ARM DCore.
        request(b"DMM1", "memory idle")
        dev = base / "data/nemesis/danpung-control/dev.mode"
        dev.parent.mkdir(parents=True, exist_ok=True)
        build = base / "data/nemesis/apps/danpung/BUILD"
        build.parent.mkdir(parents=True, exist_ok=True)
        build.write_text("probe tier=fast-test\n")
        dev.write_text("v=1 build=probe\n")
        path = base / "system/lib/libDAA.so"
        path.parent.mkdir(parents=True)
        path.write_bytes(b"fixture only")
        file = path.stat()
        smaps = base / str(aa.pid) / "smaps"

        def sample(n):
            smaps.write_text(f"1000-4000 r-xp 00000000 {os.major(file.st_dev):x}:{os.minor(file.st_dev):x} "
                             f"{file.st_ino} /system/lib/libDAA.so\n"
                             f"Rss: {n} kB\nPss: {n-2} kB\nShared_Clean: 4 kB\nShared_Dirty: 0 kB\n"
                             f"Private_Clean: {n-4} kB\nPrivate_Dirty: 0 kB\n")

        request(b"DMM2", "memory idle")
        request(b"DMM1", "memory waiting,0,0,0")
        sample(8)
        send(pp2, "10 0 496")  # EV6 mixed signatures, one match
        request(b"DHL1", "layout 496")
        send(aa, "11 0 1")
        send(aa, "2 80 17")
        send(aa, "11 80 2")
        send(aa, "11 80 9")
        send(aa, "11 80 10")
        send(aa, "13 3 3 1")
        request(b"DHB1", "buttons 2,3,12582913,")
        request(b"DHT1", "timeline 2,1,1,0,0,")
        first = request(b"DMM2", "memory waiting,1,2,16")
        self.assertIn(" 8,4,4,6 ", first)
        send(aa, "2 81 0")
        status("s2=81,")
        self.assertEqual(request(b"DHB1", "buttons"), "buttons")
        send(aa, "2 82 17")
        request(b"DMM2", "memory waiting,2,2,16")
        send(aa, "2 83 0")
        sample(12)
        send(aa, "2 84 17")
        send(aa, "11 84 10")
        measured = request(b"DMM2", "memory done,3,2,16")
        self.assertIn(" 8,4,4,6 ", measured)
        self.assertIn(" 12,4,8,10 ", measured)
        self.assertNotIn("/", measured)
        print("memory synthetic", measured)
        dev.unlink()
        request(b"DMM2", "memory idle")
        request(b"DMM1", "memory idle")
        request(b"DMM3", "memory idle")

        # App callback / JNI / daemon. The second start deliberately misses an
        # END. An unchanged reading is valid only after a fresh callback.
        send(aa, "2 85 0")
        status("s2=85,")
        for proc, owner in ((aa, 2), (cp, 3)):
            view = str(owner + 11) + " 3 3 1"
            send(proc, f"{owner} 90 17")
            status(f"s{owner}=90,")
            # The two 22-bit masks are independent. An oversized last mask
            # must not be aliased to an observed bit in the first one.
            send(proc, f"{owner + 11} 3 0 4194304")
            time.sleep(.2)
            self.assertEqual(request(b"DHB1", "buttons"), "buttons")
            send(proc, view)
            request(b"DHB1", f"buttons {owner},3,12582913,")
            send(proc, f"{owner} 91 17")
            status(f"s{owner}=91,")
            self.assertEqual(request(b"DHB1", "buttons"), "buttons")
            send(proc, view)
            request(b"DHB1", f"buttons {owner},3,12582913,")
            send(proc, f"{owner} 92 0")
            status(f"s{owner}=92,")
            self.assertEqual(request(b"DHB1", "buttons"), "buttons")



if __name__ == "__main__":
    unittest.main()
