// SPDX-License-Identifier: GPL-3.0-or-later
//! Manager and shell readers can disconnect during a request. A reporting
//! failure must not abort DCore in the middle of a transaction or cleanup.

use std::{
    fmt,
    io::{self, Write},
    sync::atomic::{AtomicBool, Ordering},
};

macro_rules! replyln {
    ($($arg:tt)*) => {
        $crate::output::send(format_args!($($arg)*), true)
    };
}
#[cfg(target_os = "linux")]
macro_rules! reply_raw {
    ($($arg:tt)*) => {
        $crate::output::send(format_args!($($arg)*), false)
    };
}
#[cfg(target_os = "linux")]
macro_rules! diagnostic {
    ($($arg:tt)*) => {{
        use std::io::Write as _;
        let _ = writeln!(std::io::stderr().lock(), $($arg)*);
    }};
}

// DCore handles one CLI request per process. Record errors only on stdout.
// Diagnostics and progress messages never replace a hook's actual status.
static BROKEN: AtomicBool = AtomicBool::new(false);

pub(crate) fn track(status: io::Result<()>) {
    if status.is_err() {
        BROKEN.store(true, Ordering::Relaxed);
    }
}

pub(crate) fn send(args: fmt::Arguments<'_>, newline: bool) {
    if BROKEN.load(Ordering::Relaxed) {
        return;
    }
    let mut out = io::stdout().lock();
    track(if newline {
        writeln!(out, "{args}")
    } else {
        out.write_fmt(args)
    });
}

fn needs_reply(command: &str, action: Option<&str>) -> bool {
    match command {
        "selftest" => true,
        "prop" => action == Some("get"),
        "hub" => action == Some("status"),
        "ctl" => matches!(
            action,
            Some(
                "status"
                    | "ui-state"
                    | "job-status"
                    | "livepatch-status"
                    | "diag"
                    | "sysinfo"
                    | "backup-list"
                    | "backup-preview"
                    | "backup-undo-preview"
                    | "nav-list"
                    | "nav-edit"
                    | "nav-scan"
            )
        ),
        _ => false,
    }
}

pub(crate) fn finish(command: &str, args: &[String], code: i32) -> u8 {
    if code == 0
        && needs_reply(command, args.first().map(String::as_str))
        && (BROKEN.load(Ordering::Relaxed) || io::stdout().lock().flush().is_err())
    {
        return 74; // EX_IOERR. A partial query result is not a valid reply.
    }
    code as u8
}

#[cfg(test)]
mod tests {
    use super::needs_reply;

    #[test]
    fn a_lost_query_is_an_error_but_a_committed_install_is_not_retried() {
        for pair in [
            ("selftest", None),
            ("prop", Some("get")),
            ("ctl", Some("ui-state")),
            ("ctl", Some("diag")),
        ] {
            assert!(needs_reply(pair.0, pair.1));
        }
        for pair in [
            ("prop", Some("set")),
            ("ctl", Some("set")),
            ("hook", Some("post")),
            ("climate", Some("serve")),
        ] {
            assert!(!needs_reply(pair.0, pair.1));
        }
    }
}
