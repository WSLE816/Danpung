"""Check publication and per-archive receipt isolation without running the release suites."""
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import unittest
import zipfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools'))
import package_usb
import cp_history_check as history


class PackageHistoryTests(unittest.TestCase):
    def test_native_package_requires_exactly_one_tier_and_no_fast_inputs(self):
        root = Path("missing")
        for options in ({}, {"native_test_dir": root, "native_release_dir": root},
                        {"native_release_dir": root, "universal_test": True},
                        {"native_release_dir": root, "fast_deltas_dir": root},
                        {"native_release_dir": root, "neev040_fast_test": True},
                        {"native_release_dir": root, "porter_pins_path": root},
                        {"native_release_dir": root, "binary_overrides": {"test": root}},
                        {"native_release_dir": root, "allow_held_delta": True}):
            with self.subTest(options=options), self.assertRaisesRegex(ValueError, "Native"):
                package_usb.build(root, root, mode="native", porter_dir=root, v040_porter_dir=root, **options)
        for mode in ("fast", "universal", "both"):
            with self.subTest(mode=mode), self.assertRaisesRegex(ValueError, "Native"):
                package_usb.build(root, root, mode=mode, native_release_dir=root)
        with patch.object(sys, "platform", "win32"), self.assertRaisesRegex(ValueError, "Linux"):
            package_usb.build(root, root, mode="native", native_release_dir=root,
                              porter_dir=root, v040_porter_dir=root)

    def test_native_release_and_trial_bind_to_their_own_chain(self):
        fmt = package_usb.fmt
        base = dict(package_variant='native', dex_engine='exec', profile=fmt.OFFICIAL_PROFILES['neev'],
                    fast_delta_count=0, native_rule_count=14, host_os='linux', qemu_arm_verified=True)
        release = dict(base, build_tier='official-release')
        trial = dict(base, build_tier='fast-test', native_test=True, test_build=True)
        release_line = fmt.LABEL.encode() + b' variant=native tier=official-release\n'
        trial_line = fmt.LABEL.encode() + b' variant=native tier=fast-test native_test=1\n'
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

    def test_paired_archives_need_distinct_digests_and_full_scope(self):
        fmt = package_usb.fmt
        common = dict(test_build=True, build_tier='fast-test', host_os='linux',
                      qemu_arm_verified=True, profile=fmt.OFFICIAL_PROFILES['neev'])
        fast = dict(common, package_variant='fast', dex_engine='exec', all_fast_test=True,
                    vehicles=list(fmt.OFFICIAL_PROFILES), fast_delta_count=fmt.OFFICIAL_FAST_DELTA_COUNT)
        universal = dict(common, package_variant='universal', dex_engine='dex', universal_test=True)
        build = fmt.LABEL.encode() + b' variant=fast tier=fast-test\n'
        history.check_universal_build(fast, build)
        for bad in (build + b'tier=official-release', build.replace(b'fast-test', b'official-release'),
                    build.replace(b' variant=', b'\nvariant=')):
            with self.assertRaises(ValueError):
                history.check_universal_build(fast, bad)
        for bad in (dict(vehicles=['neev']), dict(fast_delta_count=7), dict(all_fast_test=False),
                    dict(neev040_fast_test=False), dict(qemu_arm_verified=False), dict(dex_engine='dex')):
            with self.assertRaises(ValueError):
                fmt.all_fast_test_receipt({**fast, **bad})
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            entries = {}
            for variant, receipt in [('fast', fast), ('universal', universal)]:
                (root / 'package' / ('installed-native-' + variant)).mkdir(parents=True)
                path = root / (variant + '.zip')
                with zipfile.ZipFile(path, 'w') as z:
                    z.writestr('BUILD_RECEIPT.json', json.dumps(receipt))
                entries[variant] = dict(sha256=hashlib.sha256(path.read_bytes()).hexdigest())
            def bind(zips, **flags):
                stage = dict(install_zips=zips, install_zip_sha256=entries['universal']['sha256'])
                chain = dict(universal_test=True, stages=dict(package=stage), **flags)
                (root / 'chain-receipt.json').write_text(json.dumps(chain), encoding='utf-8')
            bind(entries, with_fast_test=True)
            for variant in entries:
                self.assertEqual(history.resolve_installed_native_dir(root, root / (variant + '.zip')),
                                 root / 'package' / ('installed-native-' + variant))
            for invalid in (dict(universal=entries['universal']), dict(entries, fast=entries['universal']),
                            dict(entries, fast=dict(sha256='0' * 64))):
                bind(invalid, with_fast_test=True)
                with self.assertRaises(ValueError):
                    history.resolve_installed_native_dir(root, root / 'fast.zip')
            bind(entries)
            with self.assertRaises(ValueError):
                history.resolve_installed_native_dir(root, root / 'fast.zip')

    def run_package(self, root, jobs, gate):
        files = {f'Danpung_{package_usb.fmt.VERSION}_{variant}_Install.zip': variant.encode()
                 for variant in ('Fast', 'Universal')}
        argv = ['package_usb.py', '--mode', 'both', '--output', str(root / 'usb'),
                '--fast-deltas-dir', str(root / 'deltas'), '--cp-history-ledger', str(root / 'ledger')]
        with patch.object(sys, 'argv', argv), patch.object(sys, 'platform', 'linux'), \
                patch.object(os, 'environ', dict(os.environ, DANPUNG_CP_JOBS=str(jobs))), \
                patch.object(package_usb, 'build', return_value=files), \
                patch.object(package_usb.subprocess, 'run', side_effect=gate):
            package_usb.main()

    def gate(self, argv, *, env, barrier=None, scratch=None, fail=None):
        self.assertIn('--strict-all-engines', argv)
        install = Path(argv[argv.index('--archive') + 1])
        receipt = Path(argv[argv.index('--receipt') + 1])
        variant = install.read_text()
        self.assertEqual(receipt.name, f'cp-history-receipt-{variant.lower()}.json')
        if barrier is not None:
            scratch[variant] = Path(env['TMPDIR']), Path(env['CARGO_TARGET_DIR'])
            self.assertTrue(scratch[variant][0].is_dir())
            barrier.wait(timeout=10)
        else:
            self.assertIsNone(env)
            scratch.append(variant)
        if fail == 'missing' and variant == 'Universal':
            return subprocess.CompletedProcess(argv, 1)
        digest = hashlib.sha256(install.read_bytes()).hexdigest()
        report = dict(status='PASS', archive_sha256=digest, failed=[], missing=[], skipped=[])
        if variant == 'Universal' and fail == 'partial':
            report.pop('missing')
        receipt.write_text(json.dumps(report), encoding='utf-8')
        return subprocess.CompletedProcess(argv, 0)

    def test_native_install_requires_an_independent_strict_receipt(self):
        for trial in (False, True):
            for missing in (False, True):
                with self.subTest(trial=trial, missing=missing), tempfile.TemporaryDirectory() as tmp:
                    root = Path(tmp)
                    flag = '--native-test-dir' if trial else '--native-release-dir'
                    tag = 'Native_Test' if trial else 'Native'
                    name = f'Danpung_{package_usb.fmt.VERSION}_{tag}_Install.zip'
                    argv = ['package_usb.py', '--mode', 'native', flag, str(root / 'rules'),
                            '--output', str(root / 'usb'), '--cp-history-ledger', str(root / 'ledger')]
                    def check(args, **kw):
                        if missing:
                            return subprocess.CompletedProcess(args, 1)
                        return self.gate(args, scratch=[], **kw)
                    with patch.object(sys, 'argv', argv), patch.object(sys, 'platform', 'linux'), \
                            patch.object(package_usb, 'build', return_value={name: b'Native'}) as build, \
                            patch.object(package_usb.subprocess, 'run', side_effect=check):
                        if missing:
                            with self.assertRaisesRegex(ValueError, '영수증 누락'):
                                package_usb.main()
                            self.assertFalse((root / 'usb').exists())
                        else:
                            package_usb.main()
                            usb = root / 'usb'
                            self.assertEqual([p.name for p in usb.glob('*_Install.zip')], [name])
                            self.assertEqual((usb / 'cp-history-receipt-native.json').read_bytes(),
                                             (usb / 'cp-history-receipt.json').read_bytes())
                        self.assertEqual(build.call_args.kwargs[flag[2:].replace('-', '_')], root / 'rules')

    def test_universal_trial_qualifies_single_archive_before_install(self):
        name = f'Danpung_{package_usb.fmt.VERSION}_Universal_Test_Install.zip'
        for missing in (False, True):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                scratch = []
                argv = ['package_usb.py', '--universal-test', '--output', str(root / 'usb'),
                        '--cp-history-ledger', str(root / 'ledger')]

                def check(argv, **kw):
                    return self.gate(argv, scratch=scratch, fail='missing' if missing else None, **kw)

                with patch.object(sys, 'argv', argv), patch.object(sys, 'platform', 'linux'), \
                        patch.object(package_usb, 'build', return_value={name: b'Universal'}) as build, \
                        patch.object(package_usb.subprocess, 'run', side_effect=check):
                    if missing:
                        with self.assertRaisesRegex(ValueError, '영수증 누락'):
                            package_usb.main()
                        self.assertFalse((root / 'usb').exists())
                    else:
                        package_usb.main()
                        self.assertTrue((root / 'usb' / name).is_file())
                        self.assertTrue((root / 'usb' / 'cp-history-receipt-universal.json').is_file())
                    self.assertEqual(scratch, ['Universal'])
                    self.assertTrue(build.call_args.kwargs['universal_test'])
                    self.assertEqual(build.call_args.kwargs['mode'], 'universal')

    def test_universal_trial_rejects_fast_or_incomplete_inputs(self):
        for opts in ({'mode': 'both'}, {'neev_fast_test': True}, {'fast_deltas_dir': Path('deltas')}, {}):
            with self.subTest(opts=opts), self.assertRaisesRegex(ValueError, 'universal-test'):
                package_usb.build(package_usb.REFERENCE, None, universal_test=True, **opts)

    def test_paired_trial_checks_both_or_publishes_neither(self):
        for missing in (False, True):
            with self.subTest(missing=missing), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                files = {f'Danpung_{package_usb.fmt.VERSION}_{v}_Test_Install.zip': v.encode()
                         for v in ('Fast', 'Universal')}
                argv = ['package_usb.py', '--universal-test', '--with-fast-test',
                        '--mode', 'both', '--fast-deltas-dir', str(root / 'deltas'),
                        '--output', str(root / 'usb'), '--cp-history-ledger', str(root / 'ledger')]
                seen = []
                def check(argv, **kw):
                    return self.gate(argv, scratch=seen, fail='missing' if missing else None, **kw)
                with patch.object(sys, 'argv', argv), patch.object(sys, 'platform', 'linux'), \
                        patch.object(package_usb, 'build', return_value=files) as build, \
                        patch.object(package_usb.subprocess, 'run', side_effect=check):
                    if missing:
                        with self.assertRaisesRegex(ValueError, '영수증 누락'):
                            package_usb.main()
                        self.assertFalse((root / 'usb').exists())
                    else:
                        package_usb.main()
                        for v in ('fast', 'universal'):
                            self.assertTrue((root / 'usb' / f'cp-history-receipt-{v}.json').is_file())
                    self.assertEqual(seen, ['Fast', 'Universal'])
                    self.assertTrue(build.call_args.kwargs['with_fast_test'])

    def test_paired_trial_needs_full_universal_and_fast_inputs(self):
        for kw in ({}, {'mode': 'both'}, {'universal_test': True},
                   {'universal_test': True, 'mode': 'both'},
                   {'universal_test': True, 'mode': 'both', 'neev_fast_test': True, 'fast_deltas_dir': Path('x')}):
            with self.subTest(kw=kw), self.assertRaises(ValueError):
                package_usb.build(package_usb.REFERENCE, None, with_fast_test=True, **kw)

    def test_default_order_and_parallel_receipts(self):
        for jobs in (1, 2):
            with self.subTest(jobs=jobs), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                barrier = threading.Barrier(2) if jobs > 1 else None
                scratch = {} if barrier else []
                self.run_package(root, jobs, lambda argv, **kw: self.gate(
                    argv, **kw, barrier=barrier, scratch=scratch))
                if barrier:
                    self.assertNotEqual(scratch['Fast'][0], scratch['Universal'][0])
                    self.assertNotEqual(scratch['Fast'][1], scratch['Universal'][1])
                    self.assertFalse(any(p.exists() for pair in scratch.values() for p in pair))
                else:
                    self.assertEqual(scratch, ['Fast', 'Universal'])
                out = root / 'usb'
                self.assertEqual((out / 'cp-history-receipt.json').read_bytes(),
                                 (out / 'cp-history-receipt-universal.json').read_bytes())
                self.assertNotEqual((out / 'cp-history-receipt-fast.json').read_bytes(),
                                    (out / 'cp-history-receipt-universal.json').read_bytes())

    def test_incomplete_pair_is_never_published(self):
        for fail in ('missing', 'partial'):
            with self.subTest(fail=fail), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                barrier = threading.Barrier(2)
                with self.assertRaises((ValueError, KeyError)):
                    self.run_package(root, 2, lambda argv, **kw: self.gate(
                        argv, **kw, barrier=barrier, scratch={}, fail=fail))
                self.assertFalse((root / 'usb').exists())
