// SPDX-License-Identifier: GPL-3.0-or-later
//! Regenerate the pattern.jar data with "rustc --edition=2021 tools/build-pattern-data.rs".
#[path = "../src/d-native/crates/d-core/src/ctl/pattern/catalog.rs"]
mod catalog;
#[path = "../src/d-native/crates/d-core/src/ctl/pattern/program.rs"]
mod program;

fn main() {
    let path = std::env::args_os().nth(1).expect("output .hex");
    std::fs::write(path, program::encode()).expect("write table");
}
