// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::collections::BTreeMap;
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
fn onebin_folder(dir: &str) -> bool {
    dir.strip_prefix("/system/onebin/")
        .is_some_and(|s| !s.is_empty() && !s.contains('/') && !matches!(s, "." | ".."))
}

fn active_feature() -> Option<String> {
    let td = prop("ro.mobis.targetdir");
    let td = td.trim_end_matches('/');
    if !onebin_folder(td) { return None; }
    let active = format!("{td}/featurexml.cfg");
    path(&active).is_file().then_some(active)
}

fn feature_member(path: &str) -> bool {
    path.strip_suffix("/featurexml.cfg").is_some_and(onebin_folder)
}

fn featurexml(rows: &Reports<'_>, safe: &str) -> bool {
    let active = active_feature();
    let mut seen = false;
    let mut matched = false;
    for (&p, &status) in rows {
        if !feature_member(p) {
            continue;
        }
        matched = true;
        seen |= active.as_deref() == Some(p);
        if !matches!(status, "mounted" | "farmed") {
            return false;
        }
    }
    (active.is_none() || seen)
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
fn status_header(header: &str) -> (&str, &str) {
    header
        .strip_prefix("wrapper=")
        .and_then(|s| s.split_once(" safe="))
        .filter(|(w, s)| matches!(*w, "0" | "1") && matches!(*s, "0" | "1"))
        .unwrap_or(("unknown", "unknown"))
}

#[derive(Default)]
struct Mounts {
    mounted: u32,
    mounts: u32,
    farmed: u32,
    farms: u32,
    missing: u32,
    stock_kept: bool,
}

const FEATURE_SET: &str = "/system/onebin/*/featurexml.cfg";

fn target_rows(targets: &str) -> impl Iterator<Item = &str> {
    targets.lines().map(str::trim).filter(|line| !line.is_empty() && !line.starts_with('#'))
}

fn target_fields(row: &str) -> Option<(&str, &str, &str)> {
    let mut fields = row.split_ascii_whitespace();
    let kind @ ("mounted" | "farmed") = fields.next()? else { return None };
    let (target, spec) = (fields.next()?, fields.next()?);
    if fields.next().is_some() || !target.starts_with("/system/") || target.contains("..")
        || target.bytes().any(|b| b.is_ascii_control())
        || target.contains('*') && !(kind == "mounted" && target == FEATURE_SET && spec == "featurexml")
    {
        return None;
    }
    Some((kind, target, spec))
}

type Reports<'a> = BTreeMap<&'a str, &'a str>;

// Index the NEMESIS table once, including the wildcard members.
// A duplicated row is ambiguous even if the first status is positive.
fn reports(status: &str) -> (&str, &str, Reports<'_>) {
    let mut lines = status.lines();
    let (wrapper, safe) = status_header(lines.next().unwrap_or(""));
    let mut rows = Reports::new();
    if wrapper != "unknown" {
        for (target, state) in lines.filter_map(|s| s.split_once(' ')) {
            rows.entry(target).and_modify(|v| *v = "ambiguous").or_insert(state);
        }
    }
    (wrapper, safe, rows)
}

fn mount_counts<'a>(status: &'a str, targets: &str) -> (&'a str, &'a str, Mounts) {
    let (wrapper, safe, rows) = reports(status);
    // NEMESIS reports all packages. Without our own inventory there is no
    // denominator. Preserve the wrapper and safe-mode flags independently.
    let mut counts = Mounts::default();
    let mut seen = std::collections::BTreeSet::new();
    for row in target_rows(targets) {
        let Some((kind, target, _)) = target_fields(row) else {
            return (wrapper, safe, Mounts::default());
        };
        if !seen.insert(target) {
            return (wrapper, safe, Mounts::default());
        }
        if kind == "mounted" {
            if wrapper == "1" && safe == "0" && target == integrity::UTILS
                && !rows.contains_key(target) && integrity::quick_retained(targets)
            {
                counts.stock_kept = true;
                continue;
            }
            counts.mounts += 1;
            let applied = if target == FEATURE_SET {
                wrapper != "unknown" && featurexml(&rows, safe)
            } else {
                matches!(rows.get(target).copied(), Some("mounted" | "farmed"))
            };
            counts.mounted += u32::from(applied);
        } else {
            counts.farms += 1;
            counts.farmed += u32::from(rows.get(target).copied() == Some("farmed"));
        }
    }
    counts.missing = counts.mounts - counts.mounted + counts.farms - counts.farmed;
    (wrapper, safe, counts)
}

fn patch_targets() -> String {
    let file = path(APP).join("dp-manager/livepatch-targets.txt");
    collect::safe_text(&file, 256 * 1024).unwrap_or_default()
}

/// Only the package's own targets are meaningful across a manual rebuild.
/// Ordinary mounts use the status report alone. A retained converter must be verified.
pub(super) fn before_repair() -> String {
    let targets = patch_targets();
    let status = live_status();
    let (wrapper, _, c) = mount_counts(&status, &targets);
    let total = c.mounts + c.farms;
    if targets.is_empty() || wrapper == "unknown" || total == 0 {
        "unknown".into()
    } else {
        format!("{}/{total}", c.mounted + c.farmed)
    }
}

// A package job can run while Safe mode has been requested but other
// outputs are still visible. Check all packages in one NEMESIS reply. This
// is a report of mount state only, never an authorization to write /system.
fn maintenance(status: &str, targets: &str, c: &Mounts) -> &'static str {
    let (wrapper, safe, rows) = reports(status);
    if wrapper != "1" || rows.is_empty() || rows.len() != status.lines().skip(1).count() {
        return "unknown";
    }
    let mut active = false;
    let mut library = false;
    let mut xml = false;
    for (&target, &state) in &rows {
        if !target.starts_with("/system/") || target.contains("..") || target.contains(char::is_whitespace) {
            return "unknown";
        }
        let lib = target.starts_with("/system/lib/");
        let permission = target.starts_with("/system/etc/permissions/");
        match state {
            "unmounted" => (),
            "farmed" | "mounted" => {
                active = true;
                library |= lib && (state == "farmed" || target == "/system/lib/libhardware_legacy.so");
                xml |= permission;
            }
            _ => return "unknown",
        }
    }
    match (library, xml, active) {
        (true, true, _) => "both",
        (true, false, _) => "lib",
        (false, true, _) => "xml",
        (_, _, true) => "active",
        _ if safe == "1" && c.farms > 0 && c.farmed + c.mounted == 0
            && target_rows(targets).all(|row| match target_fields(row) {
                Some(("farmed", target, _)) => rows.get(target) == Some(&"unmounted"),
                Some(("mounted", _, _)) => true,
                _ => false,
            }) => "paused",
        _ => "unknown",
    }
}

pub(super) fn print_status(prefix: &str) {
    let status = live_status();
    let targets = patch_targets();
    let (wrapper, safe, c) = mount_counts(&status, &targets);
    replyln!("{prefix}wrapper={wrapper}\n{prefix}safe={safe}\n{prefix}mounted_ok={}\n{prefix}mounted_total={}\n{prefix}farmed_ok={}\n{prefix}farmed_total={}\n{prefix}unmounted={}",
             c.mounted, c.mounts, c.farmed, c.farms, c.missing);
    replyln!("{prefix}maintenance={}", maintenance(&status, &targets, &c));
    if c.stock_kept {
        replyln!("{prefix}stock_kept=CarPlayUtils");
    }
}
const QUEUE: &str = "/data/nemesis/queue";

pub(super) fn job_files() -> Vec<PathBuf> {
    let d = path(QUEUE);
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
    jobs
}

/// 끝나지 않은 첫 NEMESIS 작업의 번호. `ours`이면 단풍 설치만 찾는다. 대기열을 확인하지 못하면 Err이다.
/// 처음 보는 상태는 진행 중으로 본다. 내용이 없는 파일은 NEMESIS도 작업으로 세지 않는다.
pub(super) fn waiting_job(ours: bool) -> Result<Option<u32>, ()> {
    let dir = path(QUEUE);
    if fs::symlink_metadata(&dir).is_ok() && !crate::hooks::checked_dir(&dir) {
        return Err(());
    }
    for job in job_files() {
        let text = match fs::read(&job) {
            Ok(bytes) => bytes,
            Err(e) if e.kind() == io::ErrorKind::NotFound => continue,
            Err(_) => return Err(()),
        };
        let text = String::from_utf8_lossy(&text);
        let has = |row: &str| text.lines().any(|line| line == row);
        if text.is_empty()
            || has("state=failed")
            || has("state=interrupted")
            || ours && !(has("id=danpung") && has("action=install"))
        {
            continue;
        }
        return Ok(Some(job.file_stem().and_then(|s| s.to_str()?.parse().ok()).ok_or(())?));
    }
    Ok(None)
}

/// NEMESIS가 지금 설치, 제거, 초기화나 자체 업데이트를 하고 있다. NEMESIS Manager의 NEMESIS 업데이트와
/// 셸의 설치는 대기열을 거치지 않지만 끝날 때까지 같은 잠금을 쥔다. 확인하지 못하면 하고 있다고 본다.
pub(super) fn working() -> bool {
    match crate::hooks::open_app_file(&path(QUEUE).join("job.lock")) {
        Ok(lock) => lock.try_lock_shared().is_err(),
        Err(e) => e.kind() != io::ErrorKind::NotFound,
    }
}

/// 다른 패키지가 요청한 재시작을 NEMESIS가 아직 처리하지 않았다.
pub(super) fn restart_requested() -> bool {
    fs::symlink_metadata(path(QUEUE).join("reboot.req")).is_ok()
}

fn queue(summary: &mut String) {
    use std::fmt::Write;
    let jobs = job_files();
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
pub(super) use integrity::{diag_integrity, integrity_line, integrity_report, postcheck, RepairCheck};

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn safe_flag_is_not_a_directory_release_receipt() {
        let targets = "farmed /system/lib/libDCarPlay.so a\nfarmed /system/etc/permissions/wifi.xml b\n";
        let state = |safe, first: &str, second: &str, extra: &str| {
            let text = format!("wrapper=1 safe={safe}\n/system/lib/libDCarPlay.so {first}\n/system/etc/permissions/wifi.xml {second}\n{extra}");
            let (_, _, c) = mount_counts(&text, targets);
            maintenance(&text, targets, &c)
        };
        assert_eq!(state(0, "farmed", "farmed", ""), "both");
        assert_eq!(state(0, "unmounted", "farmed", ""), "xml");
        assert_eq!(state(1, "farmed", "unmounted", ""), "lib");
        assert_eq!(state(1, "unmounted", "unmounted", ""), "paused");
        assert_eq!(state(1, "unmounted", "unmounted", "/system/lib/other.so farmed\n"), "lib");
        assert_eq!(state(1, "unmounted", "unmounted", "/system/app/x.odex mounted\n"), "active");
        assert_eq!(state(1, "unmounted", "unmounted", "/system/lib/libDCarPlay.so unmounted\n"), "unknown");
        assert_eq!(state(1, "unmounted", "unmounted", "bad row\n"), "unknown");
        assert_eq!(state(1, "unmounted", "missing", ""), "unknown");
        assert_eq!(state(0, "unmounted", "unmounted", ""), "unknown");
        let other = "wrapper=1 safe=1\n/system/lib/a.so unmounted\n/system/etc/permissions/b.xml unmounted\n";
        assert_eq!(maintenance(other, targets, &mount_counts(other,targets).2), "unknown");
        assert_eq!(maintenance("wrapper=1 safe=1\n", targets, &Mounts::default()), "unknown");
        assert_eq!(maintenance("wrapper=1 safe=1\n/system/lib/other.so unmounted\n", targets, &Mounts::default()), "unknown");
    }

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
