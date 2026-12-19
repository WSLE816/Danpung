// SPDX-License-Identifier: GPL-3.0-or-later
pub(crate) mod child;
pub mod logger;
pub(crate) mod process;
pub mod tz;

use std::{
    fs::{self, OpenOptions},
    io::{self, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU32, Ordering},
};

/// Publish a private snapshot without exposing a truncated file to readers.
pub(crate) fn atomic(file: &Path, data: &[u8]) -> io::Result<()> {
    static SERIAL: AtomicU32 = AtomicU32::new(0);
    let (tmp, mut out) = loop {
        let mut name = file.as_os_str().to_owned();
        let seq = SERIAL.fetch_add(1, Ordering::Relaxed);
        name.push(format!(".tmp.{}.{seq}", std::process::id()));
        let tmp = PathBuf::from(name);
        match OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&tmp)
        {
            Ok(out) => break (tmp, out),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e),
        }
    };
    let result = out.write_all(data).and_then(|()| fs::rename(&tmp, file));
    if result.is_err() {
        let _ = fs::remove_file(tmp);
    }
    result
}

/// Nonmodal OEM popup. The command has no access to the provider's input pipe.
pub(crate) fn toast(text: &str) {
    let text = text.to_owned();
    toast_when(move || Some(text));
}

/// Resolve any disk-backed condition away from the session coordinator.
pub(crate) fn toast_when(message: impl FnOnce() -> Option<String> + Send + 'static) {
    use std::{process::Command, sync::atomic::AtomicBool, thread, time::Duration};
    let _ = thread::Builder::new()
        .name("dp-toast".into())
        .spawn(move || {
            let Some(text) = message() else { return };
            let mut cmd = Command::new(crate::path("/system/bin/app_process"));
            cmd.env("CLASSPATH", "/system/framework/am.jar").args([
                "/system/bin",
                "com.android.commands.am.Am",
                "broadcast",
                "-a",
                "com.hkmc.intent.action.TOAST",
                "-e",
                "com.hkmc.intent.extra.TOAST_MESSAGE",
                &text,
                "--ez",
                "com.hkmc.intent.extra.TOAST_POPUPSHOWING",
                "true",
            ]);
            let _ = child::capture(
                &mut cmd,
                &AtomicBool::new(false),
                4096,
                Duration::from_secs(5),
            );
        });
}
