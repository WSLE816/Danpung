// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::io::Write;

pub(super) fn segments() -> Vec<PathBuf> {
    entries(&path(LOG).join("seg"))
        .into_iter()
        .filter(|d| {
            d.file_name()
                .is_some_and(|n| n.as_encoded_bytes().starts_with(b"s"))
                && fs::symlink_metadata(d).is_ok_and(|m| m.is_dir())
        })
        .collect()
}
fn nonempty(p: &Path) -> bool {
    p.metadata().is_ok_and(|m| m.is_file() && m.len() > 0)
}
pub(super) fn empty_segment(p: &Path) -> bool {
    let pcm = first(&p.join("pcm.stats"));
    if pcm.split_whitespace().any(|s| {
        s.split_once('=').is_some_and(|(k, v)| {
            matches!(k, "active_samples" | "late_samples" | "run_delay_valid_us")
                && v.starts_with(|c| matches!(c, '1'..='9'))
        })
    }) || p.join("fault.context").is_file()
        || contents(&p.join("seg.meta"))
            .lines()
            .any(|s| s == "ring_gap=1")
    {
        return false;
    }
    for (name, n) in [
        ("sessions", 1),
        ("navlog", 7),
        ("events", 3),
        ("audio", 1),
        ("cluster", 1),
        ("detail", 7),
    ] {
        if nonempty(&p.join(format!("{name}.txt"))) {
            return false;
        }
        for i in 1..=n {
            if nonempty(&p.join(format!("{name}.txt.{i}"))) {
                return false;
            }
        }
    }
    true
}
fn raw_sources() -> impl Iterator<Item = (PathBuf, String)> {
    let dir = path("/data/data/com.google.android.projection.sink/files");
    (0..2).map(move |i| {
        let name = format!("aa-raw.{i}.bin");
        (dir.join(format!("danpung-{name}")), name)
    })
}

// Only stop the writer here. Captures survive mode changes until verified USB
// export or an explicit erase; manual recording does not depend on dev mode.
pub(super) fn raw_off_if_disabled() -> io::Result<()> {
    if !dev_on() && !regular(&path(LOG).join("session")) {
        crate::supervisor::raw_off()?;
    }
    Ok(())
}

pub(super) fn raw_capture(p: &Path) -> bool {
    matches!(p.file_name().and_then(|v| v.to_str()), Some("aa-raw.0.bin" | "aa-raw.1.bin"))
}

pub(crate) fn segment_has_raw(dir: &Path) -> bool {
    fs::read_dir(dir).into_iter().flatten().flatten().any(|e| {
        raw_capture(&e.path()) && e.file_type().is_ok_and(|kind| kind.is_file())
    })
}

fn legacy_own_files() -> Vec<(PathBuf, String)> {
    let mut files = Vec::new();
    for (pkg, short) in [
        ("com.google.android.projection.sink", "aa"),
        ("com.daudio.app.dipo", "cp"),
        ("com.mnsoft.navi", "navi"),
    ] {
        for suffix in [".1", ""] {
            files.push((
                path("/data/data")
                    .join(pkg)
                    .join(format!("files/danpung-lane.log{suffix}")),
                format!("{short}{suffix}.log"),
            ));
        }
    }
    files.retain(|(p, _)| regular(p) && nonempty(p));
    files
}
fn text_files() -> Vec<(PathBuf, String)> {
    let mut files = legacy_own_files();
    files.extend(jobs::app_generation_files(None));
    files
}
pub(super) fn own_files() -> Vec<(PathBuf, String)> {
    let mut files = text_files();
    // Export every pending capture even after a mode change. Only the native
    // writer's two fixed paths may supply unsanitized binary data.
    files.extend(raw_sources().filter(|(p, _)| regular(p) && nonempty(p)));
    files
}
pub(super) fn move_own() -> io::Result<()> {
    for (p, n) in legacy_own_files() {
        fs::rename(p, path(LOG).join("before").join(n))?
    }
    Ok(())
}
fn empty_spool(dir: &Path, reclaim: bool) -> bool {
    dir.file_name()
        .is_some_and(|n| n.as_encoded_bytes().starts_with(b"c"))
        && collect::clean(dir)
        && fs::read_dir(dir).is_ok_and(|mut items| items.next().is_none())
        && (!reclaim || fs::remove_dir(dir).is_ok())
}

// Incident slots are independent. They never prevent a new recording.
pub(super) fn ordinary_unsaved(locked: bool) -> bool {
    for d in segments() {
        if !empty_segment(&d) || segment_has_raw(&d) {
            return true;
        }
        if locked && jobs::owned("logd").is_none() && !jobs::filter_live() {
            let _ = fs::remove_dir_all(d);
        }
    }
    let root = path(LOG);
    for s in ["spool", "faults", "before"] {
        for p in entries(&root.join(s)) {
            if !p.exists() || p.file_name().is_some_and(|name| name.as_encoded_bytes().starts_with(b".")) {
                continue;
            }
            if s == "spool" && empty_spool(&p, locked) {
                continue;
            }
            return true;
        }
    }
    // A retiring supervisor can still own its PID immediately after a manual
    // collect. Under the start lock a new generation must not get past the guard.
    !root.join("session").is_file() && (locked || !jobs::logger_running()) && !own_files().is_empty()
}

// Record only counters after a manual save. The USB archive was already
// published by then, so the next export carries these numbers in sysinfo.
pub(super) fn trace_remaining(trace: &mut String) {
    let root = path(LOG);
    let count = |dir: &str| entries(&root.join(dir)).len();
    let raw = raw_sources().filter(|(p, _)| regular(p) && nonempty(p)).count();
    trace.push_str(&format!(
        "REMAIN unsaved={} app_text={} aa_raw={} seg={} spool={} before={} faults={}\n",
        super::unsaved() as u8, text_files().len(), raw, segments().len(),
        count("spool"), count("before"), count("faults")
    ));
}

pub(super) fn free_mib() -> i64 {
    let Ok(out) = Command::new("df").arg("/data").output() else {
        return -1;
    };
    for row in String::from_utf8_lossy(&out.stdout).lines() {
        let f: Vec<_> = row.split_whitespace().collect();
        let value = match f.first() {
            Some(&"/data") => f.get(3),
            Some(&"/data:") => f
                .iter()
                .position(|k| k.starts_with("available"))
                .and_then(|i| i.checked_sub(1))
                .and_then(|i| f.get(i)),
            _ => None,
        };
        let Some(v) = value else { continue };
        let num = v.trim_end_matches(|c: char| c.is_ascii_alphabetic());
        let (whole, frac) = num.split_once('.').unwrap_or((num, ""));
        let Ok(whole) = whole.parse::<i64>() else {
            return -1;
        };
        let tenth = frac
            .chars()
            .next()
            .and_then(|c| c.to_digit(10))
            .unwrap_or(0) as i64;
        return match v.as_bytes().last().map(u8::to_ascii_lowercase) {
            Some(b'k') => whole / 1024,
            Some(b'm') => whole,
            Some(b'g') => whole.saturating_mul(1024).saturating_add(tenth * 102),
            Some(b't') => 1048576,
            _ => -1,
        };
    }
    -1
}
// Only report observations from the active recording on this boot.
fn cp_probe<'a>(segment: &Path, live: &'a str) -> Option<&'a str> {
    let meta = read_app_record(&segment.join("seg.meta"), 4096)?;
    let id = boot();
    if id.is_empty() || !meta.lines().any(|l| l.strip_prefix("boot_id=") == Some(id.as_str()))
        || !live.lines().any(|l| l == "live=1")
    {
        return None;
    }
    let row = live.lines().find_map(|l| l.strip_prefix("lane.cp_probe="))?;
    let body = row.strip_prefix("v1;")?;
    (row.len() <= 96 && body.split(';').count() == 15
        && body.bytes().all(|b| b.is_ascii_digit() || matches!(b, b'-' | b';')))
        .then_some(row)
}

pub(super) fn ui() {
    let root = path(LOG);
    let segments = segments();
    let recording = jobs::filter_live();
    let session = root.join("session").is_file();
    let auto = prop("persist.danpung.lane.log") == "1";
    let alert = first(&runfile("state"));
    let alert = if (auto || session) && matches!(alert.as_str(), "low_space" | "restart_limit") {
        alert.as_str()
    } else {
        "none"
    };
    let (incidents, links) = collect::incidents::pending_kinds();
    replyln!("recording={}\nsession={}\nmode={}\npaused={}\nunsaved={}\nsegments={}\nfree_mib={}\nalert={alert}",
        recording as u8,session as u8,if auto{"on"}else{"off"},(auto && first(&runfile("paused"))==boot()) as u8,(incidents!=0 || ordinary_unsaved(false)) as u8,segments.len(),free_mib());
    if incidents != 0 {
        replyln!("incidents={incidents}");
    }
    if links != 0 {
        replyln!("incident_links={links}");
    }
    livepatch::print_status("lp_");
    if crate::usbwifi::watch::Status::current().is_some_and(|s| s.missing()) {
        replyln!("wifi_notice=missing");
    }
    replyln!(
        "net_modem={}\nreboot_pending={}",
        update::net_modem(),
        crate::hooks::reboot_pending()
    );
    let j = jobs::job();
    replyln!(
        "job={}\njob_kind={}\njob_rc={}\njob_unread={}",
        j.state, j.kind, j.rc, j.unread as u8
    );
    settings::ui();
    reply_raw!("{}", crate::hooks::build_receipt());
    replyln!("boot_notice={}", crate::startup::status());
    let dir = path(CONF);
    replyln!(
        "compat_tier={}\nonebin_model={}\nraw_log={}\ndetail_stream={}\nconf={}\nbuild={}",
        tier(),
        model(),
        if regular(&dir.join("aaraw.on")) {
            "on"
        } else {
            "off"
        },
        if jobs::detail_live() { "on" } else { "off" },
        if regular(&dir.join("settings.conf")) {
            "present"
        } else {
            "absent"
        },
        livepatch::build()
    );
    let s = first(&root.join("scenario.state"));
    let mut fields = s.split_whitespace();
    let scenario = match (fields.next(), fields.next(), fields.next()) {
        (Some(n), Some(step), Some(result))
            if number(n, 1, 40) && number(step, 1, 12) && number(result, 0, 3) => [n, step, result],
        _ => ["0", "0", "0"],
    };
    let live = segments.last().and_then(|d| read_app_record(&d.join("live.kv"), 65536)).unwrap_or_default();
    let summary = live.lines().find_map(|l| l.strip_prefix("lane.summary=")).unwrap_or("none");
    if dev_on() {
        let probe = if recording {
            segments.last().and_then(|d| cp_probe(d, &live)).unwrap_or("waiting")
        } else { "off" };
        replyln!("cp_probe={probe}");
    }
    replyln!(
        "scenario={}\nscenario_step={}\nscenario_result={}\nuptime_s={}\nlane_summary={summary}",
        scenario[0],
        scenario[1],
        scenario[2],
        uptime()
    );
}
const FIELDS: [&str; 19] = [
    "v",
    "gen",
    "ka_prof",
    "ka_err",
    "lp_neg",
    "first_end",
    "end_err",
    "scr_phase",
    "scr_exp",
    "scr_got",
    "scr_err",
    "grace_try",
    "grace_ok",
    "grace_fail",
    "grace_cancel",
    "dt_scr_end_ms",
    "dt_rtsp_ms",
    "dt_aud_ms",
    "dt_scr_ms",
];
const LINK_V2_EXTRA: [&str; 9] = [
    "real_end",
    "real_end_err",
    "bg_td_cnt",
    "last_scr_phase",
    "last_scr_exp",
    "last_scr_got",
    "last_scr_err",
    "dt_http_ms",
    "dt_ka3_ms",
];
pub(super) fn link_ok(line: &str) -> bool {
    let extra = if line.starts_with("v=1 ") && line.len() <= 512 {
        &[][..]
    } else if line.starts_with("v=2 ") && line.len() <= 768 {
        &LINK_V2_EXTRA[..]
    } else {
        return false;
    };
    let mut words = line.split(' ');
    for key in FIELDS.into_iter().chain(extra.iter().copied()) {
        let Some((k, v)) = words.next().and_then(|s| s.split_once('=')) else {
            return false;
        };
        if key != k {
            return false;
        }
        let (lo, hi) = match key {
            "v" => (1, 2),
            "gen" => (1, i32::MAX as i64),
            "ka_prof" | "real_end" => (0, 3),
            "lp_neg" => (0, 1),
            "first_end" => (0, 4),
            "scr_phase" | "last_scr_phase" => (0, 5),
            k if k.ends_with("_err") => (i32::MIN as i64, i32::MAX as i64),
            k if k.starts_with("dt_") => (-1, i32::MAX as i64),
            _ => (0, i32::MAX as i64),
        };
        if !number(v, lo, hi) {
            return false;
        }
    }
    words.next().is_none()
}
// DiPO's bounded event history, in chronological order. Only integer columns survive.
// An invalid record rejects the whole snapshot so a partial write cannot look authoritative.
pub(super) fn link_history(dir: &Path) -> Option<String> {
    if dir.ancestors().any(Path::is_symlink) {
        return None;
    }
    let data = read_app_record(&dir.join("danpung-cpc.link.history"), 4096)?;
    if dir.ancestors().any(Path::is_symlink) {
        return None;
    }
    let mut output = String::new();
    let mut previous = None;
    for (i, line) in data.strip_suffix('\n')?.split('\n').enumerate() {
        if i >= 8 || line.len() > 467 {
            return None;
        }
        let cols: [&str; 39] = line.split(' ').collect::<Vec<_>>().try_into().ok()?;
        let max = i64::from(i32::MAX);
        if cols[0] != "1" || !number(cols[1], 1, max) || !number(cols[2], 0, max)
            || !number(cols[3], -1, max) || !number(cols[4], 0, 1)
            || !number(cols[5], 0, max) || !number(cols[6], 0, max)
            || !number(cols[7], 0, 15) || cols[8] != "2"
            || (cols[36..] != ["0", "0", "0"] && !(number(cols[36], 1, 99999999)
                && number(cols[37], 0, max) && number(cols[38], 1, 2)))
        {
            return None;
        }
        let body = FIELDS.into_iter().chain(LINK_V2_EXTRA)
            .zip(&cols[8..36]).map(|(k, v)| format!("{k}={v}")).collect::<Vec<_>>().join(" ");
        let pair = (cols[1], cols[9]);
        if !link_ok(&body) || previous == Some(pair) {
            return None;
        }
        previous = Some(pair);
        output.push_str(&format!("cp.link.history.{}={line}\n", i + 1));
    }
    Some(output)
}
/// 네이티브가 이력에 남긴 마지막 무선 연결의 시작과 종료(부팅 후 ms). 이어지는 동안 종료는 -1이다.
/// 설정과 관계없이 연결을 시작할 때 바로 쓰는 기록이다.
pub(super) fn last_link(dir: &Path) -> Option<(i64, i64)> {
    let rows = link_history(dir)?;
    let mut row = rows.lines().next_back()?.split(' ').skip(2);
    Some((row.next()?.parse().ok()?, row.next()?.parse().ok()?))
}
fn link_snapshot() {
    let dir = path("/data/data/com.daudio.app.dipo/files");
    if let Some(history) = link_history(&dir) {
        reply_raw!("{history}");
    }
    for key in ["link", "link.prev"] {
        if dir.ancestors().any(Path::is_symlink) {
            return;
        }
        let p = dir.join(format!("danpung-cpc.{key}"));
        let Some(data) = read_app_record(&p, 768) else {
            continue;
        };
        if dir.ancestors().any(Path::is_symlink) {
            continue;
        }
        let Some(payload) = data.strip_suffix('\n') else {
            continue;
        };
        let lines: Vec<_> = payload.split('\n').collect();
        if lines.iter().all(|l| l.len() <= 32) && link_ok(&lines.join(" ")) {
            for line in lines {
                replyln!("cp.{key}.{line}")
            }
        }
    }
}
pub(super) fn diag(kind: &str) {
    replyln!("recording={}", jobs::filter_live() as u8);
    if kind == "conn" {
        reply_raw!("{}", super::settings::projection_inputs());
        if let Some(detail) = crate::hub::last_return() {
            replyln!("return_trace={detail}");
        }
        link_snapshot()
    }
    let Some(seg) = segments().pop() else { return };
    let prefix = if kind == "conn" { "conn." } else { "lane." };
    for line in contents(&seg.join("live.kv"))
        .split_inclusive('\n')
        .filter_map(|s| s.strip_suffix('\n'))
    {
        if line.starts_with(prefix)
            || kind == "conn"
                && line.starts_with("cplink.")
                && line.strip_prefix("cplink.native=").is_none_or(link_ok)
        {
            replyln!("{line}")
        }
    }
}
pub(super) fn bookmark(kind: &str, info: &str) -> io::Result<()> {
    let file = path(LOG).join("marks.txt");
    let data = contents(&file);
    let rows: Vec<_> = data
        .split_inclusive('\n')
        .filter(|s| s.ends_with('\n'))
        .collect();
    if rows.len() >= 256
        && atomic(&file, rows[rows.len() - 128..].concat().as_bytes(), 0o600).is_err()
    {
        return Err(io::Error::other("bookmark rotation"));
    }
    let wall = Command::new("date")
        .arg("+%Y-%m-%d_%H:%M:%S")
        .output()
        .ok()
        .map(|o| String::from_utf8_lossy(&o.stdout).trim_end().to_string())
        .unwrap_or_default();
    fs::OpenOptions::new()
        .append(true)
        .create(true)
        .mode(0o600)
        .custom_flags(NOFOLLOW)
        .open(&file)
        .and_then(|mut f| writeln!(f, "kind={kind} up={} wall={wall} {info}", up_raw()))
}
pub(super) fn mark(args: &[&str]) -> i32 {
    let (kind, info, label) = match args {
        ["mark", id, age @ ..] if age.len() <= 1 => {
            let label = match *id {
                "1" => "연결 실패",
                "2" => "차선 없음",
                "3" => "게이지",
                "4" => "기타",
                "5" => "소리 문제",
                _ => return refuse("알 수 없는 표시입니다."),
            };
            let age = age.first().copied().unwrap_or("0");
            ("symptom", format!("id={id} age={age}"), Some(label))
        }
        ["pattern-note", check, reason, gear, gpm, dipo, cps] => (
            "patgate",
            format!("check={check} reason={reason} gear={gear} gpm={gpm} dipo={dipo} cps={cps}"),
            None,
        ),
        _ => return refuse("알 수 없는 표시입니다."),
    };
    let write = bookmark(kind, &info);
    if write.is_err() {
        return if kind == "symptom" {
            refuse("표시를 저장하지 못했습니다. /data 상태를 확인하세요.")
        } else {
            1
        };
    }
    if let Some(label) = label {
        let up = uptime();
        let recording = jobs::filter_live();
        if matches!(args, ["mark", "5", ..]) && recording {
            if let Some(d) = segments().pop() {
                let p = d.join("audiowant.mark");
                if !p.is_symlink() {
                    let _ = atomic(&p, format!("{up} 1\n").as_bytes(), 0o600);
                }
            }
        }
        replyln!(
            "표시를 남겼습니다: {label}, 가동 시간 {up} 초{}",
            if recording {
                ""
            } else {
                ". 지금은 기록 중이 아닙니다."
            }
        );
    }
    0
}
