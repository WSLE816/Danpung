#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# The adapter and the standalone porting build share the pinned ARM Rust toolchain.
set -eu
here=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
exec python3 -I -B "$here/../../toolchain/native-features/build_ev6aac.py" --output "${1:-./libev6aac.so}"
