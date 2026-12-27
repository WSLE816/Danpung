"""Check Native input rules, chain binding and the strict receipt without running the release suites."""
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import zipfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools'))
import package_usb
import cp_history_check as history
from tests.porting.native_package import build_external


class PackageHistoryTests(unittest.TestCase):
    def test_native_package_requires_exactly_one_tier_and_registered_inputs(self):
        root = Path("missing")
        for options in ({}, {"native_test_dir": root, "native_release_dir": root},
                        {"native_release_dir": root, "porter_pins_path": root},
                        {"native_release_dir": root, "binary_overrides": {"test": root}},
                        {"native_release_dir": root, "allow_held_delta": True}):
            with self.subTest(options=options), self.assertRaisesRegex(ValueError, "Native"):
                package_usb.build(root, root, mode="native", porter_dir=root, v040_porter_dir=root, **options)
        with self.assertRaisesRegex(ValueError, "Native"):
            build_external(root, root, native_release_dir=root)
        with patch.object(sys, "platform", "win32"), self.assertRaisesRegex(ValueError, "Linux"):
            package_usb.build(root, root, mode="native", native_release_dir=root,
                              porter_dir=root, v040_porter_dir=root)

    def test_native_release_and_trial_bind_to_their_own_chain(self):
        fmt = package_usb.fmt
        base = dict(package_variant='native', dex_engine='exec', profile=fmt.OFFICIAL_PROFILES['neev'],
                    fast_delta_count=0, native_rule_count=14, host_os='linux', qemu_arm_verified=True)
        release = dict(base, build_tier='official-release')
        trial = dict(base, build_tier='fast-test', native_test=True, test_build=True)
        release_line = fmt.LABEL.encode() + b' variant=native livepatch=1.17.4 tier=official-release\n'
        trial_line = fmt.LABEL.encode() + b' variant=native livepatch=1.17.4 tier=fast-test native_test=1\n'
        for receipt, line in ((release, release_line), (trial, trial_line)):
            history.check_universal_build(receipt, line)
            for invalid in (trial_line if receipt is release else release_line,
                            line.replace(fmt.LABEL.encode(), b'wrong-label'),
                            line + b'native_release=1', line + b'native_test=1'):
                with self.assertRaises(ValueError):
                    history.check_universal_build(receipt, invalid)
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                target = root / 'package' / 'installed-native-native'
                target.mkdir(parents=True)
                archive = root / 'native.zip'
                with zipfile.ZipFile(archive, 'w') as z:
                    z.writestr('BUILD_RECEIPT.json', json.dumps(receipt))
                digest = hashlib.sha256(archive.read_bytes()).hexdigest()
                comparisons = len(fmt.OFFICIAL_PROFILES) * len(fmt.PORTER_APPS)
                package = dict(mode='verified-candidate', install_zips={'native': dict(sha256=digest)},
                               install_zip_sha256=digest, dex_comparison={'java_matches': comparisons})
                flag = 'native_release' if receipt is release else 'native_test'
                other = 'native_test' if receipt is release else 'native_release'
                def resolve(flags, stage):
                    chain = dict(host_os='linux', qemu_arm_verified=True, stages=dict(package=stage), **flags)
                    (root / 'chain-receipt.json').write_text(json.dumps(chain), encoding='utf-8')
                    return history.resolve_installed_native_dir(root, archive)
                current = {flag: True}
                self.assertEqual(resolve(current, package), target)
                mode = flag.replace('_', '-') + '-install-zip'
                self.assertEqual(resolve(current, dict(package, mode=mode)), target)
                for invalid in ({}, {other: True}, {flag: 1}, {flag: True, other: False},
                                {flag: True, 'universal_test': True}, {flag: True, 'with_fast_test': True}):
                    with self.assertRaises(ValueError):
                        resolve(invalid, package)
                for invalid in (dict(mode=other.replace('_', '-') + '-install-zip'),
                                dict(dex_comparison={'java_matches': 56}),
                                dict(dex_comparison={'java_matches': comparisons - 1}),
                                dict(dex_comparison={'java_matches': comparisons + 1}), dict(fast_deltas={}),
                                dict(install_zips=dict(package['install_zips'], fast={})),
                                dict(install_zip_sha256='0' * 64)):
                    with self.assertRaises(ValueError):
                        resolve(current, dict(package, **invalid))

    def test_native_install_is_left_to_the_test_stage(self):
        for trial in (False, True):
            with self.subTest(trial=trial), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                flag = '--native-test-dir' if trial else '--native-release-dir'
                argv = ['package_usb.py', '--mode', 'native', flag, str(root / 'rules'),
                        '--output', str(root / 'usb')]
                with patch.object(sys, 'argv', argv), patch.object(sys, 'platform', 'linux'), \
                        patch.object(package_usb, 'build') as build, patch.object(package_usb.subprocess, 'run') as run, \
                        patch('sys.stderr', io.StringIO()) as message, self.assertRaises(SystemExit):
                    package_usb.main()
                self.assertIn('qualify.py', message.getvalue())
                self.assertFalse(build.called or run.called or (root / 'usb').exists())

    def test_native_candidate_needs_its_own_strict_receipt(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            archive = root / f'Danpung_{package_usb.fmt.VERSION}_Native_Verification.zip'
            archive.write_bytes(b'Native')
            passed = dict(status='PASS', archive_sha256=hashlib.sha256(b'Native').hexdigest(),
                          failed=[], missing=[], skipped=[])
            for label, report, code, error in (
                ('missing', None, 1, '영수증 누락'),
                ('partial', {k: v for k, v in passed.items() if k != 'missing'}, 0, 'missing'),
                ('failed', dict(passed, status='FAIL', failed=['x']), 1, '출고 검증 FAIL'),
                ('skipped', dict(passed, skipped=['x']), 0, 'skip'),
                ('other archive', dict(passed, archive_sha256='0' * 64), 0, '출고 검증'),
                ('exit code', passed, 1, 'rc=1'),
                ('passed', passed, 0, None),
            ):
                receipts = [root / name for name in ('cp-history-receipt-native.json', 'cp-history-receipt.json')]
                calls = []

                def check(argv, **kw):
                    calls.append((kw.get('env'), kw.get('timeout')))
                    self.assertIn('--strict-all-engines', argv)
                    self.assertEqual(argv[argv.index('--archive') + 1], archive)
                    self.assertEqual(argv[argv.index('--ledger') + 1], root / 'ledger')
                    self.assertEqual(argv[argv.index('--receipt') + 1], receipts[0])
                    if report is not None:
                        receipts[0].write_text(json.dumps(report), encoding='utf-8')
                    return subprocess.CompletedProcess(argv, code)

                with self.subTest(label), patch.object(package_usb.subprocess, 'run', side_effect=check):
                    qualify = lambda: package_usb._qualify_installs([archive], root / 'ledger', env={'A': 'b'}, timeout=7)
                    if error:
                        with self.assertRaisesRegex((ValueError, KeyError), error):
                            qualify()
                        self.assertFalse(receipts[1].exists())
                    else:
                        qualify()
                        self.assertEqual(receipts[0].read_bytes(), receipts[1].read_bytes())
                    self.assertEqual(calls, [({'A': 'b'}, 7)])
