#!/bin/bash
# Build the isolated exec and fixture readers. No NEMESIS checkout is needed.
set -euo pipefail
umask 077
[[ $# == 1 && ! -e "$1" && ! -L "$1" ]] || { echo 'usage: build.sh NEW_OUTPUT_DIR' >&2; exit 2; }
mkdir -- "$1"
out="$(realpath "$1")"
cd "$(dirname "$0")"
export CARGO_TARGET_DIR="$out/target" CARGO_INCREMENTAL=0
target=armv7-unknown-linux-musleabi
host="$(rustc -Vv | awk '/^host:/ { print $2 }')"
export CARGO_TARGET_ARMV7_UNKNOWN_LINUX_MUSLEABI_LINKER="$(rustc --print sysroot)/lib/rustlib/$host/bin/rust-lld"
cargo test --locked --offline
cargo test --locked --offline --features replay
cargo build --locked --offline --release --features replay
cp "$CARGO_TARGET_DIR/release/danpung-single-exec" "$out/replay-host"
export RUSTFLAGS="-Clinker-flavor=ld.lld -Clink-self-contained=yes -Ctarget-feature=+crt-static -Crelocation-model=static -Clink-arg=--build-id=none -Clink-arg=-z -Clink-arg=noexecstack"
cargo build --locked --offline --release --target "$target" --features replay
cp "$CARGO_TARGET_DIR/$target/release/danpung-single-exec" "$out/replay-arm"
cargo build --locked --offline --release --target "$target"
cp "$CARGO_TARGET_DIR/$target/release/danpung-single-exec" "$out/exec-arm"
cd "$out"
sha256sum exec-arm replay-arm replay-host
