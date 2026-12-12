"""Run the product recovery state machine with bounded, memory-only I/O."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from tests.core.carplay_host_fixture import compile_host



ROOT = Path(__file__).resolve().parents[2]


class ScreenGraceTest(unittest.TestCase):
    def test_frame_recovery_contract(self):
        with tempfile.TemporaryDirectory() as tmp:
            executable = Path(tmp) / "screen"
            compile_host(Path(__file__).with_name("screen_grace_test.c"), executable, screen=True)
            subprocess.run([executable], check=True, timeout=15)
