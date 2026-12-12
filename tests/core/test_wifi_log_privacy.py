"""KitKat 상세 수집·USB 내보내기·netcfg 요약에서 합성 식별값 유출을 검사한다."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
RUNTIME = ROOT / "packaging/runtime"
MANAGER = RUNTIME / "dp-manager"
SHELL = os.environ.get("MKSH") or shutil.which("mksh")
STAMP = "12-01 09:00:00.123"
PUBLIC = "WiFi accessory configuration sent"
MESSAGES = [
    ("Iap2Service", "doSendAccessoryConfigurationInformation() ssid : TEST-NETWORK"),
    ("Iap2Service", "doSendAccessoryConfigurationInformation() psk : TEST-KEY"),
    ("WifiService", "SSID\t:\tTEST-NETWORK"),
    ("AAProjection", 'configuration {"pSk":"TEST-KEY"}'),
    ("PhoneProjection", "wifiPassphrase=TEST-KEY"),
    ("hostapd", "wpa_passphrase = TEST-KEY"),
    ("wpa_supplicant", 'associated with SSID="TEST-NETWORK"'),
    ("dnsmasq", "DHCPACK(wlan0) 192.0.2.23 TEST-NETWORK"),
    ("CarPlay_", "connected [fd00:abcd::12]:7000"),
    ("CarPlay_", "socket fe80::%wlan0"),
    ("CarPlay_", "addr:fe80::1%wlan0"),
    ("CarPlay_", "wlan0:fe80::1/64"),
    ("AAProjection", "ip=2001:0db8:0012:0034:0056:0078:009a:00bc"),
    ("WifiMonitor", "link wlx120034005600 down"),
]


def section(source, start, end):
    return source[source.index(start):source.index(end)]


class WifiPrivacyTest(unittest.TestCase):
    def test_runtime_globs_use_kitkat_syntax(self):
        from tools import package_format
        with self.assertRaisesRegex(SystemExit, "POSIX character class"):
            package_format.check_livepatch_scripts({"bad.sh": b"case $1 in *[[:space:]]*) exit 1 ;; esac\n"}, [])
        for path in RUNTIME.rglob("*"):
            if not path.is_file():
                continue
            data = path.read_bytes()
            if path.suffix == ".sh" or data.startswith(b"#!/system/bin/sh"):
                self.assertIsNone(re.search(rb"\[:[a-z]+:\]", data), path)

    def storage(self):
        from tests.core.logd_archive_fixture import native_logd
        from tests.core.test_storage_export import StorageExportTest
        if os.name != "posix":
            self.skipTest("Linux DCore 필요")
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        fixture = StorageExportTest()
        fixture.binary = native_logd(Path(tmp)).exe
        self.addCleanup(fixture.doCleanups)
        fixture.setUp()
        return fixture

    def test_live_and_rotated_export(self):
        fixture=self.storage()
        records = [f"{STAMP} 101 102 I {tag}: {body}" for tag, body in MESSAGES]
        safe = f"{STAMP} 101 102 I Iap2Service: State::Begin {PUBLIC}"
        feed = "\n".join(records + [safe]) + "\n"
        live = fixture.root / "live"
        live.mkdir()
        subprocess.run([*fixture.command, "logd", "detail", live], input=feed,
                       text=True, env=fixture.env, capture_output=True, check=True)
        withheld = STAMP+" <WITHHELD>\n"
        self.assertEqual((live/"detail.txt").read_text(),withheld*(len(records)-1)+safe+"\n")
        segment=fixture.nemesis/"danpung-log/seg/s000001"
        segment.mkdir(parents=True)
        for name in ("detail.txt","detail.txt.1","detail.txt.7"):
            (segment/name).write_text(feed)
        (segment/"conn.txt.1").write_text("up=90 wifi=1/1/wlx120034005600\nup=90 btdump v=1 Connected device: TEST-PHONE\n")
        (segment/"sysinfo.txt").write_text("net=wlan0:UP:192.0.2.23/24 clash=0\n")
        (segment/"detail.txt.2.tmp").write_text("TEST-KEY")
        nav=[f"{STAMP} 101 102 I CarPlay_: {field}: 가짜주소, distance=31, turnCode=2"
             for field in ("mDestinationName","m_Crossroad_Name","m-After-Maneuver-Road-Name","mManeuverDescription","CONNECTION NAME")]
        (segment/"detail.txt.6").write_text("\n".join(nav)+"\n")
        segment=fixture.collect(1)/"seg/s000001"
        for name in ("detail.txt","detail.txt.1","detail.txt.7"):
            self.assertEqual((segment/name).read_text(),withheld*len(records)+safe+"\n")
        self.assertEqual((segment/"conn.txt.1").read_text(),"<WITHHELD>\n<WITHHELD>\n")
        self.assertEqual((segment/"sysinfo.txt").read_text(),"<WITHHELD>\n")
        self.assertFalse((segment/"detail.txt.2.tmp").exists())
        self.assertEqual((segment/"detail.txt.6").read_text(),(STAMP+" <WITHHELD> distance=31 turncode=2\n")*len(nav))

    def test_sysinfo_reports_only_class_link_and_clash(self):
        fixture=self.storage()
        for wlan,eth,result in (
            ("10.2.3.4/24","UP 10.2.3.55/24","private eth0:UP:private clash=1"),
            ("172.16.2.1/24","DOWN 0.0.0.0/0","private eth0:DOWN:none clash=0"),
            ("172.31.255.254/24","UP 172.32.2.1/24","private eth0:UP:other clash=0"),
            ("192.168.4.1/24","UP 256.2.3.4","private eth0:UP:unknown clash=-1"),
        ):
            rows=f"wlan0 UP {wlan} THROWN\nwlx120034005600 UP 192.0.2.23/24 OTHER\neth0 {eth} THROWN"
            fixture.executable(fixture.commands/"netcfg", "echo '"+rows+"'")
            proc=fixture.action("sysinfo")
            self.assertEqual(proc.returncode,0,proc.stdout+proc.stderr)
            self.assertIn("net=wlan0:UP:"+result,proc.stdout.splitlines())
