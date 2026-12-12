"""차량 실행 파일의 오디오 의존성 검사와 일반 로그 OFF에서의 장애 기록 회귀."""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "tools"))
from private_vault import find_private_vault
sys.path.insert(0, str(ROOT))
from tests.core.r1_oracle import read_script as read_r1_script
from tests.core.test_r3_field_diagnostics_and_pii import resolve_arm_dcore


def copy_audio_auditor(directory):
    # 추적 템플릿은 데이터 파일(100644)이며, NEMESIS는 설치된 도구를 0755로 실행한다.
    dest = Path(directory) / "lp-danpung"
    shutil.copyfile(ROOT / "src/kr-livepatch/prebuilt/lp-danpung.tpl", dest)
    dest.chmod(0o755)
    return dest


def symbol_location(image, name):
    shoff = struct.unpack_from("<I", image, 32)[0]
    count = struct.unpack_from("<H", image, 48)[0]
    sections = [struct.unpack_from("<10I", image, shoff + i * 40) for i in range(count)]
    symbols = next(row for row in sections if row[1] == 11)
    strings = sections[symbols[6]][4]
    for pos in range(symbols[4], symbols[4] + symbols[5], symbols[9]):
        start = strings + struct.unpack_from("<I", image, pos)[0]
        if image.startswith(name.encode() + b"\0", start):
            value = struct.unpack_from("<I", image, pos + 4)[0] & ~1
            section = sections[struct.unpack_from("<H", image, pos + 14)[0]]
            return pos, section[4] + value - section[3]
    raise AssertionError(name)


class AudioAuditTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.runner = os.environ.get("DANPUNG_TEST_QEMU") or shutil.which("qemu-arm-static")
        if not cls.runner:
            raise unittest.SkipTest("ARM QEMU 필요")
        directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(directory.cleanup)
        cls.exe = copy_audio_auditor(directory.name)

    def audit(self, role, image, expected):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "provider.so"
            if image is not None:
                path.write_bytes(image)
            result = subprocess.run([self.runner, self.exe, "audit-audio", role, path],
                                    capture_output=True, timeout=10)
            self.assertEqual(result.returncode, expected, result.stderr)

    def test_utils_positive_missing_abi_hidden_and_stub(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        source = vault / "stock/hyundai/neev/kor/260902/system/lib/libCarPlayUtils.so"
        if not source.is_file():
            self.skipTest("순정 V039 Utils 필요")
        stock = source.read_bytes()
        self.audit("utils", stock, 0)
        self.audit("utils", None, 20)
        self.audit("utils", stock[:100], 21)
        loc, body = symbol_location(stock, "AudioConverterNew")
        hidden = bytearray(stock)
        hidden[loc + 13] = 2
        self.audit("utils", hidden, 22)
        stub = bytearray(stock)
        stub[body] ^= 1
        self.audit("utils", stub, 23)

    def test_opus_requires_real_definitions(self):
        path = os.environ.get("DANPUNG_TEST_OPUS")
        if not path:
            self.skipTest("순정 Opus 공급자 경로 필요")
        stock = Path(path).read_bytes()
        self.audit("opus", stock, 0)
        loc, _ = symbol_location(stock, "opus_encoder_ctl")
        undefined = bytearray(stock)
        struct.pack_into("<H", undefined, loc + 14, 0)
        self.audit("opus", undefined, 22)

    def test_loader_headers_and_first_non_callable_definition(self):
        provider = os.environ.get("DANPUNG_TEST_OPUS")
        if not provider:
            self.skipTest("순정 Opus 공급자 경로 필요")
        stock = Path(provider).read_bytes()
        symbol, _ = symbol_location(stock, "opus_encoder_ctl")
        invalid = bytearray(stock)
        invalid[symbol + 12] = (invalid[symbol + 12] & 0xf0) | 1  # STT_OBJECT
        self.audit("opus", invalid, 22)
        phoff = struct.unpack_from("<I", stock, 28)[0]
        phnum = struct.unpack_from("<H", stock, 44)[0]
        headers = [struct.unpack_from("<8I", stock, phoff + 32*i) for i in range(phnum)]
        dynamic = next(h for h in headers if h[0] == 2)
        soname = next(at for at in range(dynamic[1], dynamic[1]+dynamic[4], 8)
                      if struct.unpack_from("<I", stock, at)[0] == 14)
        for label, at, value in (("no SONAME", soname, 1), ("zero SONAME", soname+4, 0),
                                 ("duplicate STRTAB", soname, 5)):
            with self.subTest(label=label):
                invalid = bytearray(stock)
                struct.pack_into("<I", invalid, at, value)
                self.audit("opus", invalid, 21)
        pi = next(i for i, h in enumerate(headers) if h[0] == 1 and h[4] > 0)
        invalid = bytearray(stock)
        struct.pack_into("<I", invalid, phoff + 32*pi + 20, headers[pi][4] - 1)
        self.audit("opus", invalid, 21)

    def test_utils_requires_reachable_sysv_hash_chain(self):
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        source = vault / "stock/hyundai/neev/kor/260902/system/lib/libCarPlayUtils.so"
        if not source.is_file():
            self.skipTest("순정 V039 Utils 필요")
        stock = source.read_bytes()
        shoff = struct.unpack_from("<I", stock, 32)[0]
        count = struct.unpack_from("<H", stock, 48)[0]
        sections = [struct.unpack_from("<10I", stock, shoff + i * 40) for i in range(count)]
        table = next(row[4] for row in sections if row[1] == 5)
        nbuckets, nsyms = struct.unpack_from("<II", stock, table)
        first_bucket = table + 8
        chains = first_bucket + nbuckets * 4
        # Independent ELF SysV reference hash for "AudioConverterNew".
        bucket = first_bucket + (0x0A429307 % nbuckets) * 4
        entry = struct.unpack_from("<I", stock, bucket)[0]
        self.assertGreater(entry, 0)
        for offset, value, rc in ((bucket, 0, 22), (bucket, nsyms, 21),
                                  (chains + 4 * entry, entry, 21)):
            with self.subTest(offset=offset, value=value):
                image = bytearray(stock)
                struct.pack_into("<I", image, offset, value)
                self.audit("utils", image, rc)


class PreinstallTest(unittest.TestCase):
    def test_real_audio_audit_and_atomic_receipt(self):
        mksh = os.environ.get("MKSH") or shutil.which("mksh")
        qemu = os.environ.get("DANPUNG_TEST_QEMU") or shutil.which("qemu-arm-static")
        vault = find_private_vault(test=True)
        if vault is None:
            raise unittest.SkipTest("순정 입력이 있는 비공개 보관소 필요")
        utils = vault / "stock/hyundai/neev/kor/260902/system/lib/libCarPlayUtils.so"
        opus = os.environ.get("DANPUNG_TEST_OPUS")
        if not (mksh and qemu and utils.is_file() and opus):
            self.skipTest("KitKat 계열 mksh, ARM QEMU, V039 순정 Utils·Opus 필요")

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stage = root / "stage"
            system_bin = root / "system/bin"
            system_lib = root / "system/lib"
            vendor_lib = root / "vendor/lib"
            state = root / "data/nemesis/danpung-native"
            for directory in (stage / "bin", system_bin, root / "system/xbin", system_lib,
                              vendor_lib, root / "system/framework", state.parent):
                directory.mkdir(parents=True)

            def command(path, body):
                path.write_text("#!/bin/sh\n" + body + "\n", encoding="utf-8")
                path.chmod(0o755)

            command(root / "system/xbin/nemesis",
                    'case "$*" in version) echo 1.17.2;; "livepatch status") '
                    'echo wrapper=1 safe=0;; *) exit 1;; esac')
            props = root / "properties"
            props.mkdir()
            (props / "ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902")
            (props / "ro.mobis.targetdir").write_text("neev_kr")
            (stage / "NEMESIS.data").write_text("[nemesis]\nid=danpung\nos=NEEV.KOR.0000.V039.001.260902\nmodels=neev_kr\n")
            _, dcore = resolve_arm_dcore()
            shutil.copyfile(dcore, stage / "bin/DCore")
            shutil.copyfile(copy_audio_auditor(root), stage / "bin/lp-danpung")
            cluster = ("updateTBTInfo updateTBTSubInfo updateTBTSubInfo2C updateTBTTrapInfo "
                       "updateTPTurnList updateTPTurnListNew updateTPCrossroadName "
                       "updateTPFlexibleDestinationName updateLaneInfo updateOperationStatus "
                       "responseNaviAliveStatus")
            (root / "system/framework/automotive.odex").write_text(cluster, encoding="ascii")
            shutil.copyfile(utils, system_lib / utils.name)
            system_opus = system_lib / "libopus.so"
            shutil.copyfile(opus, system_opus)

            pre = ROOT / "packaging/runtime/scripts/pre.sh"
            env = dict(os.environ, DANPUNG_ROOT=str(root), DANPUNG_PROP_MOCK_DIR=str(props))
            record = state / "install"

            def install(rc, receipt, fail_rename=False):
                args = [mksh, pre]
                if fail_rename:
                    # A bind mount on the previous receipt forces the real rename syscall to fail
                    # with EBUSY. The mount disappears when this private namespace exits.
                    args = ["unshare", "--user", "--map-root-user", "--mount", "sh", "-ec",
                            'mount --bind "$1" "$1"; shift; exec "$@"', "pre", record, *args]
                elif os.geteuid() != 0:
                    args = ["unshare", "--user", "--map-root-user", *args]
                result = subprocess.run(args, cwd=stage, env=env, capture_output=True, text=True, timeout=20)
                self.assertEqual(result.returncode, rc, result.stderr)
                self.assertEqual(record.read_text(encoding="ascii"), receipt + "\n")
                self.assertEqual(sorted(p.name for p in state.iterdir()), ["install"])
                self.assertEqual(record.stat().st_mode & 0o777, 0o600)
                self.assertEqual(state.stat().st_mode & 0o777, 0o700)
                return result.stderr

            install(0, "v1 0 0")
            with record.open(encoding="ascii") as prior:
                system_opus.unlink()
                self.assertIn("Utils=0, Opus=24", install(1, "v1 0 24"))
                self.assertNotEqual(os.fstat(prior.fileno()).st_ino, record.stat().st_ino)
                self.assertEqual(prior.read(), "v1 0 0\n")
            shutil.copyfile(opus, system_opus)
            hidden = bytearray(system_opus.read_bytes())
            loc, _ = symbol_location(hidden, "opus_encoder_ctl")
            hidden[loc + 13] = 2
            vendor_opus = vendor_lib / "libopus.so"
            vendor_opus.write_bytes(hidden)
            self.assertIn("Utils=0, Opus=22", install(1, "v1 0 22"))
            vendor_opus.unlink()
            # A failed rename must keep the previous result and refuse the install.
            self.assertIn("os error 16", install(1, "v1 0 22", fail_rename=True))
            install(0, "v1 0 0")


class ObserverTest(unittest.TestCase):
    generation = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"

    def observe(self, root, text, runs=1, same_boot=False):
        mksh = os.environ.get("MKSH") or shutil.which("mksh")
        if not mksh:
            self.skipTest("KitKat 계열 mksh 필요")
        rows = root / "input"
        rows.write_text(text)
        observer = root / "observer"
        state = root / "danpung-native"
        state.mkdir(exist_ok=True)
        boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip() if same_boot else self.generation
        (state / "generation").write_text(f"v2 {self.generation} {boot}\n")
        script = read_r1_script("native-health.sh").decode("utf-8").replace("/data/nemesis", str(root))
        script = script.replace("export PATH=/system/bin:/system/xbin",
                                "export PATH=/usr/bin:/bin\nsetprop() { :; }\nlog() { :; }\nsync() { :; }")
        line, = (line for line in script.splitlines() if line.startswith("/system/bin/logcat ") and line.endswith("|&"))
        observer.write_text(script.replace(line, 'cat "$NATIVE_ROWS" |&', 1), encoding="utf-8")
        env = dict(os.environ, NATIVE_ROWS=str(rows))
        for _ in range(runs):
            proc = subprocess.run([mksh, observer], env=env, capture_output=True, timeout=10)
            self.assertEqual(proc.returncode, 0, proc.stderr)
        native = root / "data/nemesis/danpung-native"
        native.mkdir(parents=True)
        current_boot = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        boot_file = root / "proc/sys/kernel/random/boot_id"
        boot_file.parent.mkdir(parents=True)
        boot_file.write_text(current_boot + "\n")
        (native / "generation").write_text(f"v2 {self.generation} {boot}\n")
        logs = root / "dev/log"
        logs.mkdir(parents=True)
        for ring in ("main", "system"):
            (logs / ring).touch()
        props = root / "props"
        props.mkdir()
        env = dict(os.environ, DANPUNG_ROOT=str(root), DANPUNG_DEV_LOG_DIR=str(logs), DANPUNG_PROP_MOCK_DIR=str(props))
        command = [*resolve_arm_dcore(), "health", "--stdin-threadtime"]
        for _ in range(runs):
            subprocess.run(command, env=env, input=text.encode(), capture_output=True, check=True, timeout=12)
        self.assertEqual({p.name: p.read_bytes() for p in state.iterdir()},
                         {p.name: p.read_bytes() for p in native.iterdir()})
        return native

    def test_log_off_dedup_and_privacy(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            raw = "private-phone private-ssid 00:11:22:33:44:55"
            state = self.observe(root,
                f"11-30 19:00:01.001 222 333 E linker  : cannot locate symbol libCarPlayCore.so {raw}\n"
                f"11-30 19:00:02.002 222 333 E linker  : cannot locate symbol libCarPlayCore.so {raw}\n"
                f"11-30 19:00:03.003 222 333 I EV6AAC  : FDK providers unavailable {raw}\n"
                f"11-30 19:00:04.004 222 333 I Other   : dlopen failed libCarPlayCore.so {raw}\n", runs=2)
            self.assertEqual({p.name for p in state.iterdir()}, {"generation","carplay.symbol", "codec.load"})
            record = (state / "carplay.symbol").read_text()
            self.assertRegex(record, rf"^v2 {self.generation} [a-f0-9-]{{36}} 11-30 19:00:01\.001\n$")
            self.assertEqual((state / "carplay.symbol").stat().st_mode & 0o777, 0o600)
            self.assertEqual(state.stat().st_mode & 0o777, 0o700)

    def test_dead_pid_and_fatal_block_boundaries(self):
        def row(clock, message, pid=2147483647, tid=53, day="11-30"):
            return f"{day} {clock} {pid} {tid} E AndroidRuntime: {message}\n"

        fatal = row("19:00:01.100", "FATAL EXCEPTION: main")
        owner = row("19:00:01.101", "Process: com.daudio.app.dipo, PID: 2147483647")
        error = "java.lang.UnsatisfiedLinkError: Native method not found: example.bridge.open:()V"
        failure = row("19:00:01.120", error)
        cases = [
            ("known", fatal + owner + failure, {"carplay.jni"}),
            ("second PID interleaved", fatal + owner + row("19:00:01.102", "FATAL EXCEPTION: main", pid=2147483646) + failure, {"carplay.jni"}),
            ("missing owner", fatal + failure, set()),
            ("missing fatal", owner + failure, set()),
            ("different thread", fatal + owner + row("19:00:01.120", error, tid=54), set()),
            ("foreign owner reuses PID", fatal + owner + fatal + row("19:00:01.105", "Process: example.foreign, PID: 2147483647") + failure, set()),
            ("unexpected process boundary", fatal + owner + row("19:00:01.102", "Process: example.foreign, PID: 2147483647") + failure, set()),
            ("different announced PID", fatal + row("19:00:01.102", "Process: com.daudio.app.dipo, PID: 2147483646") + failure, set()),
            ("expired", fatal + owner + row("19:00:03.101", error), set()),
            ("clock regressed", fatal + owner + row("19:00:01.010", error), set()),
            ("date changed", fatal + owner + row("19:00:01.120", error, day="12-01"), set()),
            ("unrelated message ended block", fatal + owner + row("19:00:01.108", "Another runtime event") + failure, set()),
        ]
        for signature in ("com.tcc.iap2server.Iap2Service.nativeMethod",
                          "com/tcc/iap2server/Iap2Service.nativeMethod",
                          "Lcom/tcc/iap2server/Iap2Service;->nativeMethod"):
            cases.append((signature, row("19:00:01.120", error.replace("example.bridge.open", signature)), {"iap2.jni"}))
        for signature in ("x.com.tcc.iap2server.Iap2Service.nativeMethod",
                          "com.tcc.iap2server.Iap2ServiceHelper.nativeMethod"):
            cases.append((signature, row("19:00:01.120", error.replace("example.bridge.open", signature)), set()))
        for name, rows, expected in cases:
            with self.subTest(case=name), tempfile.TemporaryDirectory() as tmp:
                state = self.observe(Path(tmp), rows)
                self.assertEqual({p.name for p in state.iterdir()}, expected | {"generation"})

    def test_installation_fence_ignores_old_ring(self):
        older = "11-30 19:00:01.000 22 33 E linker: cannot locate symbol libCarPlayCore.so\n"
        marker = f"11-30 19:00:02.000 22 33 I DanpungNativeEpoch: {self.generation}\n"
        current = "11-30 19:00:03.000 22 33 E linker: cannot locate symbol libiap2session.so\n"
        with tempfile.TemporaryDirectory() as temp:
            state = self.observe(Path(temp), older + marker + current, same_boot=True)
            self.assertEqual({p.name for p in state.iterdir()}, {"generation", "iap2.symbol"})


class HealthReaderTest(unittest.TestCase):
    def test_multiple_categories_survive_map_parse_and_update_fences_previous_install(self):
        mksh = os.environ.get("MKSH") or shutil.which("mksh")
        if not mksh:
            self.skipTest("KitKat 계열 mksh 필요")
        control = read_r1_script("control.sh").decode("utf-8")
        start = control.index("native_health_lines() {")
        function = control[start : control.index("\n}\n", start) + 3]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            state = root / "data/nemesis/danpung-native"
            iap = root / "data/data/com.tcc.iap2server/files"
            state.mkdir(parents=True)
            iap.mkdir(parents=True)
            props = root / "props"
            props.mkdir()
            (props / "ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902")
            (props / "ro.mobis.targetdir").write_text("neev_kr")
            (props / "sys.boot_completed").write_text("1")
            boot_file = root / "proc/sys/kernel/random/boot_id"
            boot_file.parent.mkdir(parents=True)
            current = "10000000-0000-4000-8000-000000000001"
            earlier = "20000000-0000-4000-8000-000000000002"
            first = "30000000-0000-4000-8000-000000000003"
            second = "40000000-0000-4000-8000-000000000004"
            boot_file.write_text(current + "\n")
            (state / "generation").write_text(f"v2 {first} {current}\n")
            (state / "install").write_text("v1 0 0\n")
            (state / "carplay.symbol").write_text(f"v2 {first} {current} 11-30 19:01:07.012\n")
            (state / "iap2.jni").write_text(f"v2 {first} {earlier} 11-29 15:01:02.006\n")
            (state / "aa.load").write_text(f"v1 {current} 11-30 19:01:07.012\n")
            (iap / "danpung-iap-native.interrupted").write_text(f"v2 {first} 2\n")
            (iap / "danpung-iap-native.pending").write_text("3\n")
            script = root / "read"
            function = function.replace("/data/nemesis/danpung-native", str(state))
            function = function.replace("/data/data/com.tcc.iap2server/files", str(iap))
            function = function.replace("/proc/sys/kernel/random/boot_id", str(boot_file))
            script.write_text(function + "\nnative_health_lines\n")

            def read():
                result = subprocess.run([mksh, str(script)], check=True, capture_output=True,
                                        text=True, timeout=5)
                rows = [line.split("=", 1) for line in result.stdout.splitlines()]
                self.assertEqual(len(rows), len(dict(rows)))
                cmd = [*resolve_arm_dcore(), "ctl", "diag", "health"]
                env = dict(os.environ, DANPUNG_ROOT=str(root), DANPUNG_PROP_MOCK_DIR=str(props))
                if os.geteuid() != 0:
                    cmd = ["unshare", "--user", "--map-root-user", *cmd]
                actual = subprocess.run(cmd, env=env, capture_output=True, text=True, timeout=15)
                self.assertEqual(actual.returncode, 0, actual.stderr)
                health = [l.split("=", 1) for l in actual.stdout.splitlines() if l.startswith("native.")]
                self.assertEqual(len(health), len(dict(health)))
                self.assertEqual(dict(rows), dict(health))
                return dict(health)

            self.assertEqual(read(), {
                "native.install": "utils:0,opus:0",
                "native.observed": "carplay.symbol,iap2.jni",
                "native.last.carplay.symbol": "current 11-30 19:01:07.012",
                "native.last.iap2.jni": "previous 11-29 15:01:02.006",
                "native.iap2.interrupted": "2",
            })
            (state / "generation").write_text(f"v2 {second} {current}\n")
            self.assertEqual(read(), {"native.install": "utils:0,opus:0"})
            (state / "codec.load").write_text(f"v2 {second} {current} 11-30 19:03:10.000\n")
            (iap / "danpung-iap-native.fault").write_text(f"v2 {second} 3\n")
            self.assertEqual(read(), {
                "native.install": "utils:0,opus:0",
                "native.observed": "codec.load",
                "native.last.codec.load": "current 11-30 19:03:10.000",
                "native.iap2.fault": "3",
            })


if __name__ == "__main__":
    unittest.main()
