// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::io::{Read, Seek, SeekFrom};

pub(super) fn nemesis_exe() -> Option<PathBuf> {
    let exe = path("/system/xbin/nemesis");
    fs::symlink_metadata(&exe)
        .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
        .then_some(exe)
}

fn safemode_header_active(text: &str) -> bool {
    let first = text.split('\n').next().unwrap_or("").trim_end_matches('\r');
    first.split([' ', '\t']).any(|tok| tok == "safe=1")
}

pub(super) fn safemode_active() -> bool {
    let Some(exe) = nemesis_exe() else {
        return false;
    };
    let Ok(out) = Command::new(exe)
        .args(["livepatch", "status"])
        .stdin(std::process::Stdio::null())
        .output()
    else {
        return false;
    };
    out.status.success() && safemode_header_active(&String::from_utf8_lossy(&out.stdout))
}

fn is_post_error(code: &str) -> bool {
    matches!(
        code,
        "native_dir"
            | "epoch_read"
            | "boot_read"
            | "epoch_format"
            | "epoch_path"
            | "epoch_write"
            | "epoch_prop"
            | "control_path"
            | "safemode"
            | "build"
            | "wave"
            | "settings_lib"
            | "fast_settings"
            | "control_mode"
            | "d_flags"
            | "d_flags_busy"
            | "legacy_keys"
    )
}

pub(super) fn hooks_last_line(raw: &str) -> Option<String> {
    let line = raw.strip_suffix('\n').unwrap_or(raw);
    if line.is_empty()
        || line.len() > 160
        || line.bytes().any(|b| !b.is_ascii_graphic() && b != b' ')
    {
        return None;
    }
    let mut w = line.split(' ');
    let ("v=1", Some(hook), Some(upd), Some(rc), Some(err), None) = (
        w.next().unwrap_or(""),
        w.next().and_then(|s| s.strip_prefix("hook=")),
        w.next().and_then(|s| s.strip_prefix("update=")),
        w.next().and_then(|s| s.strip_prefix("rc=")),
        w.next().and_then(|s| s.strip_prefix("err=")),
        w.next(),
    ) else {
        return None;
    };
    if !matches!(hook, "pre" | "post" | "preun" | "postun")
        || !matches!(upd, "0" | "1")
        || !number(rc, 0, 255)
        || !(err == "-"
            || (!err.is_empty()
                && err.len() <= 32
                && err
                    .bytes()
                    .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')))
    {
        return None;
    }
    Some(format!(
        "v=1 hook={hook} update={upd} rc={rc} err={err}"
    ))
}

pub(super) fn build() -> String {
    let line = first(&path(APP).join("BUILD"));
    let b = line.split(' ').next().unwrap_or("");
    if b.is_empty() {
        "unknown".into()
    } else if b
        .bytes()
        .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
    {
        b.into()
    } else {
        "unreadable".into()
    }
}
fn featurexml(rows: &[(&str, &str)], safe: &str) -> bool {
    let td = prop("ro.mobis.targetdir");
    let td = td.trim_end_matches('/');
    let child = |p: &str| {
        p.strip_prefix("/system/onebin/")
            .is_some_and(|s| !s.is_empty() && !s.contains('/') && !matches!(s, "." | ".."))
    };
    let active = format!("{td}/featurexml.cfg");
    let need = child(td) && path(&active).is_file();
    let mut seen = false;
    let mut matched = false;
    for &(p, status) in rows {
        if p.strip_suffix("/featurexml.cfg").is_none_or(|s| !child(s)) {
            continue;
        }
        matched = true;
        seen |= p == active;
        if !matches!(status, "mounted" | "farmed") {
            return false;
        }
    }
    (!need || seen)
        && (matched
            || safe != "1"
                && entries(&path("/system/onebin"))
                    .iter()
                    .all(|p| !p.join("featurexml.cfg").is_file()))
}
fn live_status() -> String {
    let executable = path("/system/xbin/nemesis");
    executable
        .is_file()
        .then(|| {
            Command::new(executable)
                .args(["livepatch", "status"])
                .output()
                .ok()
        })
        .flatten()
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default()
}
pub(super) fn print_status(prefix: &str) {
    let out = live_status();
    let mut lines = out.lines().filter(|s| !s.is_empty());
    let header = lines.next().unwrap_or("");
    let (wrapper, safe) = header
        .strip_prefix("wrapper=")
        .and_then(|s| s.split_once(" safe="))
        .filter(|(w, s)| matches!(*w, "0" | "1") && matches!(*s, "0" | "1"))
        .unwrap_or(("unknown", "unknown"));
    let rows: Vec<_> = if wrapper == "unknown" {
        Vec::new()
    } else {
        lines.filter_map(|s| s.split_once(' ')).collect()
    };
    let (mut mo, mut mt, mut fo, mut ft, mut u) = (0, 0, 0, 0, 0);
    let t = path(APP).join("dp-manager/livepatch-targets.txt");
    if regular(&t) && t.metadata().is_ok_and(|m| m.len() > 0) {
        for row in contents(&t).lines() {
            let f: Vec<_> = row.split_whitespace().collect();
            let Some(&kind) = f.first() else { continue };
            let target = f.get(1).copied().unwrap_or("");
            let actual = rows
                .iter()
                .find(|(p, _)| *p == target)
                .map(|(_, s)| *s)
                .unwrap_or("");
            match kind {
                "mounted" => {
                    mt += 1;
                    let ok = if target == "/system/onebin/*/featurexml.cfg"
                        && f.get(2) == Some(&"featurexml")
                    {
                        wrapper != "unknown" && featurexml(&rows, safe)
                    } else {
                        matches!(actual, "mounted" | "farmed")
                    };
                    if ok {
                        mo += 1
                    } else {
                        u += 1
                    }
                }
                "farmed" => {
                    ft += 1;
                    if actual == "farmed" {
                        fo += 1
                    } else {
                        u += 1
                    }
                }
                _ => (),
            }
        }
    } else {
        for (_, s) in rows {
            match s {
                "mounted" => {
                    mt += 1;
                    mo += 1
                }
                "farmed" => {
                    ft += 1;
                    fo += 1
                }
                "unmounted" => u += 1,
                _ => (),
            }
        }
    }
    replyln!("{prefix}wrapper={wrapper}\n{prefix}safe={safe}\n{prefix}mounted_ok={mo}\n{prefix}mounted_total={mt}\n{prefix}farmed_ok={fo}\n{prefix}farmed_total={ft}\n{prefix}unmounted={u}");
}
fn queue(summary: &mut String) {
    use std::fmt::Write;
    let d = path("/data/nemesis/queue");
    let mut jobs = if d.is_symlink() || path("/data/nemesis").is_symlink() {
        vec![]
    } else {
        entries(&d)
    };
    jobs.retain(|p| {
        regular(p)
            && p.extension().is_some_and(|s| s == "job")
            && p.file_stem().is_some_and(|s| {
                s.len() == 8 && s.as_encoded_bytes().iter().all(u8::is_ascii_digit)
            })
    });
    let jobs = &jobs[jobs.len().saturating_sub(8)..];
    for p in jobs {
        let Some(seq) = p.file_stem().and_then(|name| name.to_str()) else { continue };
        let data = contents(p);
        let (mut state, mut action, mut id, mut rc, mut unclean) =
            ("unknown", "unknown", "other", "unknown", "unknown");
        for line in data.lines().take(24) {
            match line.split_once('=') {
                Some(("state", v @ ("queued" | "running" | "failed" | "interrupted"))) => state = v,
                Some(("action", v @ ("install" | "uninstall" | "repair"))) => action = v,
                Some(("id", "danpung")) => id = "danpung",
                Some(("rc", v))
                    if v == "-1"
                        || !v.is_empty()
                            && v.len() <= 3
                            && v.bytes().all(|b| b.is_ascii_digit()) =>
                {
                    rc = v
                }
                Some(("unclean", v @ ("0" | "1"))) => unclean = v,
                _ => (),
            }
        }
        let hook = first(&p.with_extension("hook"));
        let mut step = if id == "danpung" {
            hook.rsplit('/')
                .next()
                .filter(|s| matches!(*s, "pre.sh" | "post.sh" | "preun.sh" | "postun.sh"))
                .unwrap_or("unknown")
        } else {
            "unknown"
        };
        let mut error = match (state, unclean) {
            ("interrupted", "1") => "interrupted_in_hook",
            ("interrupted", _) => "interrupted",
            ("failed", _) => "job_failed",
            _ => "none",
        };
        let mut out = Vec::new();
        let outpath = p.with_extension("out");
        if id == "danpung" && state == "failed" && regular(&outpath) {
            if let Ok(f) = fs::File::open(&outpath) {
                let _ = f.take(32768).read_to_end(&mut out);
            }
            if let Some(s) = out
                .split(|b| *b == b'\n')
                .filter_map(|s| {
                    std::str::from_utf8(s)
                        .ok()?
                        .strip_prefix("danpung.post.error=")
                })
                .find(|s| is_post_error(s))
            {
                step = "post.sh";
                error = s
            }
        }
        let _ = writeln!(summary, "nemesis.queue.{seq}=state={state} action={action} id={id} rc={rc} unclean={unclean} step={step} error={error}");
    }
    let _ = writeln!(summary, "nemesis_queue_rows={}", jobs.len());
}
fn history_row(line: &str) -> Option<String> {
    let (date, tail) = line.split_once(' ')?;
    let (clock, tail) = tail.split_once(" queue: job ")?;
    let matches = |value: &str, pattern: &[u8]| {
        value.len() == pattern.len()
            && value.bytes().zip(pattern).all(|(b, p)| match p {
                b'D' => b.is_ascii_digit(),
                b'M' => (b'0'..=b'1').contains(&b),
                b'H' => (b'0'..=b'2').contains(&b),
                b'A' => (b'0'..=b'3').contains(&b),
                b'S' => (b'0'..=b'5').contains(&b),
                _ => b == *p,
            })
    };
    if !matches(date, b"DDDD-MD-AD") || !matches(clock, b"HD:SD:SD") {
        return None;
    }
    let (seq, rest) = tail.split_once(' ')?;
    if seq.is_empty() || seq.len() > 8 || !seq.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    let (state, step, rc) = match rest {
        "(install danpung) interrupted by a reboot" => ("interrupted", "unknown", "-1"),
        "(install danpung) interrupted by a reboot inside a hook" => ("interrupted", "hook", "-1"),
        _ => {
            let rc = rest.strip_prefix("install danpung rc=")?;
            if !number(rc, 0, 999) {
                return None;
            }
            (if rc == "0" { "success" } else { "failed" }, "job_exit", rc)
        }
    };
    Some(format!(
        "at={date}T{clock} seq={seq} action=install step={step} rc={rc} state={state}"
    ))
}
fn history(out: &mut String) {
    use std::fmt::Write;
    let p = path("/data/nemesis/nemesis.log");
    let mut attempts = vec![];
    if regular(&p) {
        if let Ok(mut f) = fs::File::open(&p) {
            let skip = f
                .metadata()
                .map(|m| (m.len() / 1024).saturating_sub(256) * 1024)
                .unwrap_or(0);
            if f.seek(SeekFrom::Start(skip)).is_ok() {
                let mut bytes = Vec::new();
                let _ = f.take(257 * 1024).read_to_end(&mut bytes);
                for s in bytes
                    .split(|b| *b == b'\n')
                    .skip((skip != 0) as usize)
                    .filter(|s| s.len() <= 512)
                {
                    if let Some(a) = std::str::from_utf8(s).ok().and_then(history_row) {
                        attempts.push(a)
                    }
                }
            }
        }
    }
    let tail = &attempts[attempts.len().saturating_sub(8)..];
    let _ = writeln!(out, "nemesis_history_rows={}", tail.len());
    for s in tail {
        let _ = writeln!(out, "nemesis.history={s}");
    }
}
pub(super) fn history_summary() -> String {
    let mut out = String::new();
    queue(&mut out);
    history(&mut out);
    out
}
pub(super) fn status() {
    reply_raw!("{}", history_summary());
    print_status("");
    replyln!("build={}", build());
}

mod integrity;
pub(super) use integrity::{diag_integrity, integrity_line};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn safemode_header_first_line_only() {
        assert!(safemode_header_active("safe=1"));
        assert!(safemode_header_active("safe=1\n"));
        assert!(safemode_header_active(
            "wrapper=0 safe=1\n/system/lib/a unmounted\n"
        ));
        assert!(safemode_header_active("wrapper=1 safe=1\r\n"));
        assert!(safemode_header_active("wrapper=1\tsafe=1\n"));
        assert!(!safemode_header_active(""));
        assert!(!safemode_header_active("\nsafe=1\n"));
        assert!(!safemode_header_active("wrapper=1 safe=0\nsafe=1\n"));
        assert!(!safemode_header_active("wrapper=1 safe=10\n"));
        assert!(!safemode_header_active("not_safe=1\n"));
    }

    #[test]
    fn post_error_allowlist_covers_all_17_codes() {
        let codes = [
            "native_dir",
            "epoch_read",
            "boot_read",
            "epoch_format",
            "epoch_path",
            "epoch_write",
            "epoch_prop",
            "control_path",
            "safemode",
            "build",
            "wave",
            "settings_lib",
            "fast_settings",
            "control_mode",
            "d_flags",
            "d_flags_busy",
            "legacy_keys",
        ];
        assert_eq!(codes.len(), 17);
        for code in codes {
            assert!(is_post_error(code), "missing {code}");
        }
        assert!(!is_post_error(""));
        assert!(!is_post_error("unknown"));
        assert_eq!(
            hooks_last_line("v=1 hook=post update=0 rc=1 err=legacy_keys\n").as_deref(),
            Some("v=1 hook=post update=0 rc=1 err=legacy_keys")
        );
        assert!(hooks_last_line("v=1 hook=post update=0 rc=1 err=SECRET_CANARY\n").is_none());
    }
}
