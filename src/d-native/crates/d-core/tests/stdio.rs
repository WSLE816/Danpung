// SPDX-License-Identifier: GPL-3.0-or-later
#![cfg(target_os = "linux")]

use std::{
    ffi::OsStr,
    fs::OpenOptions,
    io,
    os::fd::OwnedFd,
    os::unix::{ffi::OsStrExt, net::UnixStream},
    process::{Command, Stdio},
};

fn selftest(out: Stdio) -> io::Result<()> {
    let result = Command::new(env!("CARGO_BIN_EXE_DCore"))
        .arg("selftest")
        .stdout(out)
        .output()?;
    assert_eq!(result.status.code(), Some(74));
    assert!(result.stderr.is_empty());
    Ok(())
}

#[test]
fn selftest_reports_io_failure_without_aborting() -> io::Result<()> {
    let full = OpenOptions::new().write(true).open("/dev/full")?;
    selftest(full.into())?;
    let (writer, reader) = UnixStream::pair()?;
    drop(reader);
    selftest(OwnedFd::from(writer).into())
}

#[test]
fn output_and_usage_are_stable() -> io::Result<()> {
    let run = |arg: &OsStr| Command::new(env!("CARGO_BIN_EXE_DCore")).arg(arg).output();
    let ok = run(OsStr::new("selftest"))?;
    assert!(ok.status.success());
    assert_eq!(ok.stdout, b"DCore selftest ok\n");
    let bad = run(OsStr::from_bytes(b"\xff"))?;
    assert_eq!(bad.status.code(), Some(64));
    assert!(bad.stdout.is_empty() && bad.stderr.is_empty());
    Ok(())
}
