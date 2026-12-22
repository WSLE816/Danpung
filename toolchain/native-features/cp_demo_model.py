# SPDX-License-Identifier: GPL-3.0-or-later
"""Read the approved, pre-rendered 2022 Hyundai IONIQ 5 views.

OpenX Assets (c) 2026 Dogan Ulus, original (c) 2022 andikapratamaw.
MPL-2.0 AND CC-BY-4.0. Attribution, source and rendering changes:
docs/technical/carplay-vehicle-demo.md. No GLB or renderer in the build.
"""
from hashlib import sha256
from pathlib import Path

VIEWS = 16
DIRECTORY = Path(__file__).resolve().with_name("cp_demo_frames")
SERIES_HASH = "2f6be4242b9e454048ea056c7954c02e64dfe5997d46dc2407cde97b92deae67"


def frames():
    paths = [DIRECTORY / f"{i:02d}.png" for i in range(VIEWS)]
    if sorted(DIRECTORY.iterdir()) != paths:
        raise ValueError("Expected 16 IONIQ 5 PNGs, 00 through 15")
    views = [p.read_bytes() for p in paths]
    if sha256(b"".join(views)).hexdigest() != SERIES_HASH:
        raise ValueError("Unexpected IONIQ 5 angle sequence")
    return views
