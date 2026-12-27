# SPDX-License-Identifier: GPL-3.0-or-later
"""Cargo가 호스트마다 다르게 정하는 -C metadata를 고정값으로 바꾸는 RUSTC_WRAPPER를 만든다.

metadata는 심볼 이름에 들어가므로 값이 다르면 같은 소스도 다른 바이트가 된다. Windows에는 셔뱅이 없어 Rust로 작성했다.
"""
import os
import subprocess

SOURCE = r'''use std::{env, process::{exit, Command}};

fn main() {
    let mut words = env::args().skip(1);
    let rustc = words.next().expect("rustc");
    let mut args: Vec<String> = words.collect();
    // An argument file or a joined flag would hide the value from this program.
    assert!(!args.iter().any(|a| a.starts_with('@') || a.starts_with("-Cmetadata=")), "unexpected rustc arguments");
    // Build scripts and host tests carry no --target. They keep Cargo's value.
    let device = args.iter().any(|a| a == "--target") && !args.iter().any(|a| a == "--test");
    let found: Vec<usize> = (0..args.len()).filter(|&i| args[i].starts_with("metadata=")).collect();
    if device && !found.is_empty() {
        let name = args[args.iter().position(|a| a == "--crate-name").expect("--crate-name") + 1].clone();
        let table = env::var("DANPUNG_CRATE_METADATA").expect("DANPUNG_CRATE_METADATA");
        let value = table.split(';').filter_map(|row| row.split_once('='))
            .find(|(crate_name, _)| *crate_name == name || *crate_name == "*")
            .unwrap_or_else(|| panic!("no fixed metadata for {name}")).1.replace("{}", &name);
        assert_eq!(found.len(), 1, "metadata of {name}");
        args[found[0]] = format!("metadata={value}");
    }
    exit(Command::new(rustc).args(args).status().expect("rustc").code().unwrap_or(101));
}
'''


def use_wrapper(rustc, folder, env, table):
    """table은 {크레이트: 값}이다. 이름 '*'는 모든 크레이트를 뜻하고 값의 {}는 크레이트 이름으로 바뀐다."""
    source, tool = folder / "rustc-metadata.rs", folder / ("rustc-metadata" + (".exe" if os.name == "nt" else ""))
    source.write_text(SOURCE, encoding="ascii", newline="\n")
    subprocess.run([rustc, "--edition=2021", "-O", "-o", tool, source], env=env, check=True, timeout=120)
    env.update(RUSTC_WRAPPER=str(tool), DANPUNG_CRATE_METADATA=";".join(f"{name}={value}" for name, value in table.items()))
