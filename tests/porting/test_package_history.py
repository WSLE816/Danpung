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
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'tools'))
import package_usb


class PackageHistoryTests(unittest.TestCase):
    def run_package(self, root, jobs, gate):
        files = {f'Danpung_{package_usb.fmt.VERSION}_{variant}_Install.zip': variant.encode()
                 for variant in ('Fast', 'Universal')}
        argv = ['package_usb.py', '--mode', 'both', '--output', str(root / 'usb'),
                '--fast-deltas-dir', str(root / 'deltas'), '--cp-history-ledger', str(root / 'ledger')]
        with patch.object(sys, 'argv', argv), patch.object(sys, 'platform', 'linux'), \
                patch.dict(os.environ, {'DANPUNG_CP_JOBS': str(jobs)}), \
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
