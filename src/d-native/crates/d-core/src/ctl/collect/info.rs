// SPDX-License-Identifier: GPL-3.0-or-later
use super::*;
use std::fmt::Write as _;
use std::net::Ipv4Addr;
use std::os::unix::process::ExitStatusExt;
use std::process::Output;

const DIPO: &str = "/data/data/com.daudio.app.dipo/files";
const IAP: &str = "/data/data/com.tcc.iap2server/files";
const SINK: &str = "/data/data/com.google.android.projection.sink/files";
const PROPS: &[&str] = &[
    "persist.danpung.log",
    "persist.danpung.lane.log",
    "persist.danpung.cp.lanes",
    "persist.danpung.cp.keepbt",
    "persist.danpung.media.autopopup",
    "persist.danpung.knob.focus",
    "persist.danpung.delete.aa",
    "persist.danpung.ar.dist",
    "persist.danpung.dist.round",
    "persist.danpung.ar.speed",
    "persist.danpung.ar.low.kmh",
    "persist.danpung.ar.low.m",
    "persist.danpung.ar.high.kmh",
    "persist.danpung.ar.high.m",
    "sys.danpung.ar.aa",
    "sys.danpung.ar.cp",
    "persist.danpung.aa.version",
    "persist.danpung.detail.log",
    "persist.danpung.proj.climate",
    "persist.danpung.aa.climate",
    "persist.danpung.aa.seat_c",
    "persist.danpung.aa.dpi",
    "persist.danpung.aa.buffer",
    "persist.danpung.aa.lanes",
    "persist.danpung.aa.circle",
    "persist.danpung.warn.guard",
    "persist.danpung.arrival",
    "persist.danpung.tunnel",
    "persist.danpung.boot.confirm",
    "persist.danpung.cp.climate",
    "persist.danpung.cp.theme",
    "persist.danpung.cp.appearance",
    "persist.danpung.cp.scale",
    "persist.danpung.cp.dock",
    "persist.danpung.cp.fps",
    "persist.danpung.cp.vehicle",
    "persist.danpung.cp.nav.db",
    "persist.danpung.switch.keep",
    "persist.danpung.switch.autoenter",
    "persist.danpung.switch.autoplay",
    "persist.iap2.debug.dbg",
    "persist.iap2.debug.data",
    "persist.iap2.dbg.control",
    "persist.iap2.data.control",
    "persist.service.adb.tcp.enable",
    "persist.adb.tcp.port",
    "service.adb.tcp.port",
];
const SYS_PROPS: &[&str] = &[
    "sys.danpung.cptheme",
    "sys.danpung.cptheme.guard",
    "sys.danpung.cpc.guard",
    "sys.danpung.cpstd.guard",
    "sys.danpung.d.carplay",
    "sys.danpung.d.climate",
    "sys.danpung.d.lanes.gpm",
    "sys.danpung.d.lanes.dipo",
    "sys.danpung.d.lanes.iap2",
    "sys.danpung.d.lanes.navi",
    "sys.danpung.aaclimate",
    "sys.danpung.aaset",
    "sys.danpung.cc.guard",
    "sys.danpung.cpsess0",
    "sys.danpung.cplayout0",
    "sys.danpung.cpreq0",
    "sys.danpung.cpsess",
    crate::ctl::settings::CP_VIEW,
    "sys.danpung.cplayout",
    "sys.danpung.cpreq",
    "sys.danpung.themegate",
    "sys.danpung.ppswitch",
    "sys.danpung.cpappear",
    "sys.danpung.cpappear.set",
];
fn record(file: &Path, max: usize) -> String {
    safe_text(file, max).unwrap_or_default()
}
fn bit(p: &Path) -> u8 {
    (clean(p) && regular(p)) as u8
}
fn flag_row(entries: &[(&str, PathBuf)]) -> String {
    entries
        .iter()
        .map(|(k, p)| format!("{k}={}", bit(p)))
        .collect::<Vec<_>>()
        .join(" ")
}
fn fired(row: Option<&str>, boot_id: &str) -> u8 {
    let Some(row) = row else { return 1 };
    let mut lines = row.split('\n');
    let first = lines.next().unwrap_or_default();
    if first.contains('\r')
        || first.len() >= 127
        || lines.any(|l| !l.trim_matches([' ', '\t']).is_empty())
        || boot_id.is_empty()
    {
        return 1;
    }
    let f: Vec<_> = first.split_ascii_whitespace().collect();
    match f.as_slice() {
        [id, n] => (*id == boot_id && !matches!(*n, "0" | "1")) as u8,
        _ => 1,
    }
}
fn dcontrol() -> String {
    let dir = path(CONF);
    let mut flags = Vec::new();
    for key in [
        "D.off",
        "D.off.safemode",
        "DCore.off",
        "DCorectl.off",
        "DHealth.off",
        "DLogd.off",
        "DClimate.off",
        "DCarPlay.off",
        "DAA.off",
        "DLanes.off",
    ] {
        flags.push(format!(
            "{key}={}",
            fs::symlink_metadata(dir.join(key)).is_ok() as u8
        ));
    }
    for k in ["carplay", "climate", "aa", "lanes", "logd", "health", "ctl"] {
        let name = format!("dcrash.{k}");
        let file = dir.join(&name);
        let present = fs::symlink_metadata(&file).is_ok();
        let now = if present {
            fired(safe_text(&file, 512).as_deref(), &boot())
        } else {
            0
        };
        flags.push(format!("{name}={}/{now}", present as u8));
    }
    flags.join(" ")
}
fn processes() -> (String, String, String) {
    let names = [
        ("sink", "com.google.android.projection.sink"),
        ("pp", "com.daudio.app.phoneprojection"),
        ("dipo", "com.daudio.app.dipo"),
        ("iap2", "com.tcc.iap2server"),
        ("navi", "com.mnsoft.navi"),
        ("manager", "com.nemesis.manager"),
        ("bt", "com.android.bluetooth"),
        ("btsettings", "com.android.btsettings"),
    ];
    let mut monitored = vec![String::from("-"); names.len()];
    let mut daemons = [0u8; 6];
    let mut workers = [0u8; 5];
    for dir in entries(&path("/proc")) {
        let Some(pid) = dir
            .file_name()
            .and_then(|s| s.to_str())
            .filter(|v| v.parse::<u32>().is_ok())
        else {
            continue;
        };
        // procfs가 ESRCH를 돌려주면 해당 태스크만 건너뛴다.
        let Ok(stat) = fs::read_to_string(dir.join("stat")) else {
            continue;
        };
        let Some((prefix, fields)) = stat.rsplit_once(") ") else {
            continue;
        };
        let Some((stat_pid, comm)) = prefix.split_once(" (") else {
            continue;
        };
        if stat_pid != pid {
            continue;
        }
        match comm {
            "DClimSup" => workers[0] = 1,
            "DClimate" => {
                daemons[1] = 1;
                workers[1] = 1;
            }
            "DHealthSup" => workers[2] = 1,
            "DHealth" => {
                daemons[4] = 1;
                workers[3] = 1;
            }
            "DLogd" => {
                daemons[3] = 1;
                workers[4] = 1;
            }
            "DLogBasic" | "DLogDetail" => daemons[5] = 1,
            _ => (),
        }
        let Ok(args) = fs::read(dir.join("cmdline")) else {
            continue;
        };
        let mut argv = args.split(|c| *c == 0);
        let name = argv.next().unwrap_or_default();
        if matches!(comm, "mksh" | "sh") {
            let script = std::str::from_utf8(argv.next().unwrap_or_default()).unwrap_or("");
            if Path::new(script).ends_with("dp-manager/climate.sh") {
                daemons[0] = 1;
            }
            if Path::new(script).ends_with("dp-manager/logd.sh")
                && argv.next().unwrap_or_default().is_empty()
            {
                daemons[2] = 1;
            }
        }
        if let Some(i) = names.iter().position(|(_, n)| n.as_bytes() == name) {
            if let Some(start) = fields
                .split_whitespace()
                .nth(19)
                .filter(|s| s.parse::<u64>().is_ok())
            {
                monitored[i] = format!("{pid}:{start}");
            }
        }
    }
    let d = [
        "climate_sh",
        "climate",
        "logd_sh",
        "logd",
        "health",
        "dfilter",
    ]
    .into_iter()
    .zip(daemons)
    .map(|(k, v)| format!("{k}={v}"))
    .collect::<Vec<_>>()
    .join(" ");
    let w = [
        "clim_sup",
        "clim_wrk",
        "health_sup",
        "health_wrk",
        "logd",
    ]
    .into_iter()
    .zip(workers)
    .map(|(k, v)| format!("{k}={v}"))
    .collect::<Vec<_>>()
    .join(" ");
    let p = names
        .iter()
        .zip(monitored)
        .map(|((k, _), v)| format!("{k}={v}"))
        .collect::<Vec<_>>()
        .join(" ");
    (d, w, p)
}
fn numeric_list(s: &str) -> bool {
    !s.is_empty() && s.len() <= 120 && s.split(',').all(|v| canonical_i32(v).is_some())
}
// 알려진 숫자 측정값과 그 이름만 내보낸다. 원문 행에 자유 텍스트가 들어오면 거부한다.
fn climate_probe(row: &str, scope: &str) -> Option<String> {
    let row = row.strip_suffix('\n').unwrap_or(row);
    if row.starts_with("v=1 abi=") {
        return crate::logd::climate_probe(row).then(|| row.to_owned());
    }
    if row.is_empty()
        || row.len() > 768
        || row
            .bytes()
            .any(|b| !b.is_ascii_graphic() && !matches!(b, b' ' | b'\n'))
    {
        return None;
    }
    let mut out = Vec::new();
    for field in row.split_ascii_whitespace() {
        if let Some((k, v)) = field.split_once('=') {
            if (k == "scope" && !scope.is_empty() && v == scope)
                || (matches!(k, "status" | "state")
                    && matches!(
                        v,
                        "dcore"
                            | "legacy"
                            | "ready"
                            | "waiting"
                            | "guarded"
                            | "off"
                            | "unavailable"
                            | "unobserved"
                    ))
            {
                out.push(field);
                continue;
            }
            if !matches!(
                k,
                "v" | "gen"
                    | "seq"
                    | "op"
                    | "rc"
                    | "status"
                    | "state"
                    | "mode"
                    | "mask"
                    | "want"
                    | "got"
                    | "steps"
                    | "caps"
                    | "raw"
                    | "result"
                    | "why"
                    | "id"
                    | "src"
                    | "dst"
                    | "pid"
                    | "uid"
                    | "elapsed_ms"
                    | "uptime_ms"
                    | "session"
                    | "request"
                    | "admit"
                    | "admitted"
                    | "count"
                    | "bind"
                    | "ready"
                    | "scope"
                    | "seat"
                    | "seats"
                    | "front"
                    | "rear"
                    | "driver"
                    | "passenger"
                    | "layout"
                    | "climate"
                    | "enabled"
                    | "offered"
                    | "observed"
                    | "probed"
                    | "supported"
            ) || !numeric_list(v)
            {
                return None;
            }
        } else if !numeric_list(field) {
            return None;
        }
        out.push(field);
    }
    (!out.is_empty()).then(|| out.join(" "))
}
// danpung-cpc.admit v1의 숫자 순서는 d-carplay::admit::Admit::values와 일치한다.
// 파일에는 위치별 정수가 들어가며 이름이 붙은 진단 행은 승인된 숫자 필드만 복원한다.
const ADMIT_FIELDS: [(&str, &str, i32, i32); 11] = [
    ("v", "v", 1, 1),
    ("order", "ord", 0, 2),
    ("hook", "hook", 1, 3),
    ("policy_state", "ps", 0, 3),
    ("caps_sign", "cs", 0, 2),
    ("wireless", "wl", 0, 2),
    ("admitted", "ad", 0, 2),
    ("latched", "la", 0, 2),
    ("offer", "of", 0, 16),
    ("approved", "ap", 0, 16),
    ("publish_stage", "st", 0, 10),
];
fn carplay_admit_eleven<'a>(mut fields: impl Iterator<Item = &'a str>) -> Option<Vec<&'a str>> {
    let mut out = Vec::with_capacity(ADMIT_FIELDS.len());
    for (_, _, lo, hi) in ADMIT_FIELDS {
        let value = fields.next()?;
        if !(lo..=hi).contains(&canonical_i32(value)?) {
            return None;
        }
        out.push(value);
    }
    fields.next().is_none().then_some(out)
}
fn carplay_admit(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.len() > 768 || raw.contains('\0') || raw.contains('\r') {
        return None;
    }
    let mut lines = raw.lines().filter(|s| !s.trim().is_empty());
    let first_line = lines.next()?;
    let mut first_fields = first_line.split_ascii_whitespace().peekable();
    if canonical_i32(first_fields.peek()?).is_some() {
        let head = carplay_admit_eleven(first_fields)?;
        let mut rows = vec![head.join(" ")];
        let mut seen_hooks = 0u8;
        for line in lines {
            let (hook, csv) = line.split_once('=')?;
            let bit = match hook {
                "pre" => 1u8,
                "setup" => 2u8,
                "info" => 4u8,
                _ => return None,
            };
            if seen_hooks & bit != 0 {
                return None;
            }
            seen_hooks |= bit;
            let vals = carplay_admit_eleven(csv.split(','))?;
            rows.push(format!("{hook}={}", vals.join(",")));
        }
        return Some(rows.join(" ; "));
    }
    if lines.next().is_some() {
        return None;
    }
    let mut result = Vec::new();
    let mut seen = 0u16;
    for field in first_fields {
        let Some((key, value)) = field.split_once('=') else {
            continue;
        };
        let Some((index, (_, _, lo, hi))) = ADMIT_FIELDS
            .iter()
            .enumerate()
            .find(|(_, spec)| key == spec.0 || key == spec.1)
        else {
            continue;
        };
        if seen & (1 << index) != 0 || !(*lo..=*hi).contains(&canonical_i32(value)?) {
            return None;
        }
        seen |= 1 << index;
        result.push(field);
    }
    (seen != 0).then(|| result.join(" "))
}
fn carplay_diplay(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.len() > 1024 || raw.contains('\0') || raw.contains('\r') {
        return None;
    }
    let trimmed = raw.strip_suffix('\n').unwrap_or(raw);
    if !trimmed.contains('\n') {
        let tokens: Vec<_> = trimmed.split(' ').collect();
        if tokens.first().and_then(|s| canonical_u32(s, 99_999_999)).is_some() {
            let ns = tokens
                .iter()
                .map(|s| canonical_u32(s, 99_999_999))
                .collect::<Option<Vec<_>>>()?;
            let [1, mode, _wpx, _hpx, _wmm, _hmm, scale_pct, _edge, _fps, nav_db] = ns.as_slice()
            else {
                return None;
            };
            return (*mode <= 2 && *scale_pct <= 500 && *nav_db <= 12)
                .then(|| tokens.join(" "));
        }
    }
    crate::logd::typed_kv_record(raw)
}
fn carplay_vs(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.len() > 1024 || raw.contains('\0') || raw.contains('\r') {
        return None;
    }
    let trimmed = raw.strip_suffix('\n').unwrap_or(raw);
    if !trimmed.contains('\n') {
        let tokens: Vec<_> = trimmed.split(' ').collect();
        if tokens.first().and_then(|s| canonical_u32(s, 99_999_999)).is_some() {
            let ns = tokens
                .iter()
                .map(|s| canonical_u32(s, 99_999_999))
                .collect::<Option<Vec<_>>>()?;
            return match ns.as_slice() {
                [1, _, 0..=3, _, _, _, _, _, _] => Some(tokens.join(" ")),
                [2, _, 0..=3, _, _, _, _, _, _, 0..=0xff_ffff, 0..=0xffff, 0..=3] => Some(tokens.join(" ")),
                _ => None,
            };
        }
    }
    crate::logd::typed_kv_record(raw)
}
fn aa_snap(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.len() > 2048 || raw.contains('\0') || raw.contains('\r') {
        return None;
    }
    let lines: Vec<_> = raw.lines().filter(|s| !s.is_empty()).collect();
    if lines.is_empty() || lines.len() > 8 {
        return None;
    }
    let is_aa_tag = |t: &str| {
        matches!(
            t,
            "aaside" | "aavcfg" | "aacompact" | "aadisp" | "aatouch" | "aasnap"
        )
    };
    if lines.len() == 1 && !lines[0].split_once(' ').is_some_and(|(t, _)| is_aa_tag(t)) {
        return crate::logd::typed_kv_record(lines[0]);
    }
    let mut valid_rows = Vec::new();
    for line in lines {
        let Some((tag, rest)) = line.split_once(' ') else {
            continue;
        };
        if is_aa_tag(tag)
            && crate::logd::record_producer(tag.as_bytes(), rest.as_bytes()) == Some(true)
        {
            valid_rows.push(line);
        }
    }
    (!valid_rows.is_empty()).then(|| valid_rows.join(" ; "))
}
fn media_ring(raw: &str) -> Option<String> {
    if raw.is_empty() || raw.contains('\0') || raw.contains('\r') {
        return None;
    }
    let mut rows = Vec::new();
    for line in raw.lines().filter(|s| !s.is_empty()) {
        if rows.len() >= 16 {
            return None;
        }
        rows.push(crate::logd::media_ring_row(line)?);
    }
    (!rows.is_empty()).then(|| rows.join(" ; "))
}
fn diagnostic_files(out: &mut String) {
    let dip = path(DIPO);
    for name in ["seats", "seats.prev"] {
        let data = record(&dip.join(format!("danpung-cpc.{name}")), 4096);
        for row in data.lines().take(16) {
            if let Some((k, v)) = row.split_once('=') {
                if matches!(
                    k,
                    "v" | "gen"
                        | "mask"
                        | "steps"
                        | "max"
                        | "sub0"
                        | "sub1"
                        | "write"
                        | "raw"
                        | "level"
                        | "on"
                        | "tx"
                        | "sent"
                ) && numeric_list(v)
                {
                    let _ = writeln!(out, "cp.{name}.{k}={v}");
                }
            }
        }
    }
    if let Some(history) = state::link_history(&dip) {
        out.push_str(&history);
    }
    if let Some(raw) = safe_text(&dip.join("danpung-cpc.starts"), 2048) {
        for (i, row) in raw.lines().take(12).enumerate() {
            if row.starts_with("1 ")
                && (25..=32).contains(&row.split(' ').count())
                && row.split(' ').all(|v| canonical_i32(v).is_some())
            {
                let _ = writeln!(out, "cp.start.{}={row}", i + 1);
            }
        }
    }
    for name in ["link", "link.prev"] {
        let data = record(&dip.join(format!("danpung-cpc.{name}")), 768);
        let Some(payload) = data.strip_suffix('\n') else {
            continue;
        };
        let lines = payload.split('\n').collect::<Vec<_>>();
        if lines.iter().all(|s| s.len() <= 32) && state::link_ok(&lines.join(" ")) {
            for row in lines {
                let _ = writeln!(out, "cp.{name}.{row}");
            }
        }
    }
    if let Some(line) = safe_text(&path(CONF).join("d_climate.probe"), 768) {
        if let Some(value) = climate_probe(&line, &climate_scope()) {
            let _ = writeln!(out, "climprobe={value}");
        }
    }
    if let Some(raw) = safe_text(&path(CONF).join("d_climate.exit"), 512) {
        let rows: Vec<_> = raw.lines().collect();
        if (1..=4).contains(&rows.len()) && rows.iter().all(|row| {
            row.contains(" stage=exit ") && crate::logd::record_producer(b"climbridge", row.as_bytes()) == Some(true)
        }) {
            let _ = writeln!(out, "climbexit={}", rows.join(" ; "));
        }
    }
    if let Some(row) = safe_text(&path(CONF).join("d_climate.bridge"), 128)
        .as_deref()
        .and_then(|raw| raw.strip_suffix('\n'))
        .filter(|s| crate::logd::record_producer(b"climbridge", s.as_bytes()) == Some(true))
    {
        let _ = writeln!(out, "climbridge={row}");
    }
    if let Some(row) = super::super::settings::climate_source() {
        let _ = writeln!(out, "cpclimsrc={row}");
    }
    if let Some(raw) = safe_text(&path(CONF).join("d_climate.txring"), 2048) {
        let mut rows = Vec::new();
        let mut ok = true;
        for row in raw.lines().filter(|s| !s.is_empty()) {
            if rows.len() >= 8 || crate::logd::record_producer(b"ccbind", row.as_bytes()) != Some(true) {
                ok = false;
                break;
            }
            rows.push(row);
        }
        if ok && !rows.is_empty() {
            let _ = writeln!(out, "climtx={}", rows.join(" ; "));
        }
    }
    for (key, file) in [
        ("cpadmit", "danpung-cpc.admit"),
        ("cpadmit.prev", "danpung-cpc.admit.prev"),
    ] {
        if let Some(value) = safe_text(&dip.join(file), 768)
            .as_deref()
            .and_then(carplay_admit)
        {
            let _ = writeln!(out, "{key}={value}");
        }
    }
    for (key, file) in [
        ("cpdiplay", "danpung-cpc.diplay"),
        ("cpdiplay.prev", "danpung-cpc.diplay.prev"),
    ] {
        if let Some(value) = safe_text(&dip.join(file), 1024)
            .as_deref()
            .and_then(carplay_diplay)
        {
            let _ = writeln!(out, "{key}={value}");
        }
    }
    for (key, file) in [
        ("cpvs", "danpung-cpc.vs"),
        ("cpvs.prev", "danpung-cpc.vs.prev"),
    ] {
        if let Some(value) = safe_text(&dip.join(file), 1024)
            .as_deref()
            .and_then(carplay_vs)
        {
            let _ = writeln!(out, "{key}={value}");
        }
    }
    let layout_prev = safe_text(&dip.join("danpung-cpc.layout.prev"), 512)
        .or_else(|| safe_text(&dip.join("cplayout.prev"), 512))
        .or_else(|| {
            let v = prop("sys.danpung.cplayout.prev");
            (!v.is_empty()).then_some(v)
        });
    if let Some(raw) = layout_prev {
        let line = raw.trim_matches(|c| c == '\n' || c == '\r');
        if semi_tuple(line, &["v1"], 1, 28, 160) {
            let _ = writeln!(out, "cplayout.prev={line}");
        } else if let Some(kv) = crate::logd::typed_kv_record(line) {
            let _ = writeln!(out, "cplayout.prev={kv}");
        }
    }
    let sink = path(SINK);
    for (key, file) in [
        ("aasnap", "danpung-aa.snap"),
        ("aasnap.prev", "danpung-aa.snap.prev"),
    ] {
        if let Some(value) = safe_text(&sink.join(file), 2048)
            .as_deref()
            .and_then(aa_snap)
        {
            let _ = writeln!(out, "{key}={value}");
        }
    }
    for (key, base, file) in [
        ("mediaring.cp", &dip, "danpung-media.ring"),
        ("mediaring.cp.prev", &dip, "danpung-media.ring.prev"),
        ("mediaring.aa", &sink, "danpung-media.ring"),
        ("mediaring.aa.prev", &sink, "danpung-media.ring.prev"),
    ] {
        if let Some(value) = safe_text(&base.join(file), 4096)
            .as_deref()
            .and_then(media_ring)
        {
            let _ = writeln!(out, "{key}={value}");
        }
    }
}

fn dlogd_drops_summary() -> String {
    let seg_root = path(LOG).join("seg");
    let mut latest = None;
    for seg in entries(&seg_root) {
        if safe_dir(&seg) {
            if let Some(name) = seg.file_name().and_then(|v| v.to_str()).filter(|s| {
                s.strip_prefix('s')
                    .is_some_and(|tail| !tail.is_empty() && tail.bytes().all(|b| b.is_ascii_digit()))
            }) {
                latest = Some((name.to_owned(), seg));
            }
        }
    }
    let Some((seg_name, seg_dir)) = latest else {
        return "none".into();
    };
    let read_stat = |text: &str, key: &str| -> Option<u64> {
        for line in text.lines() {
            if let Some(v) = line.strip_prefix(key).and_then(|r| r.strip_prefix('=')) {
                if !v.is_empty() && v.len() <= 12 && v.bytes().all(|b| b.is_ascii_digit()) {
                    return v.parse::<u64>().ok();
                }
            }
        }
        None
    };
    let fstats = safe_text(&seg_dir.join("filter.stats"), 8192).unwrap_or_default();
    let dstats = safe_text(&seg_dir.join("detail.stats"), 8192).unwrap_or_default();
    if fstats.is_empty() && dstats.is_empty() {
        return "none".into();
    }
    format!(
        "seg={} rate={} iap2={} hud={} audio={} iap2_basic={} withheld={} oversize={}",
        seg_name,
        read_stat(&dstats, "rate_dropped").unwrap_or(0),
        read_stat(&dstats, "rate_dropped_iap2").unwrap_or(0),
        read_stat(&fstats, "hud_budget_dropped_lines").unwrap_or(0),
        read_stat(&fstats, "audio_suppressed").unwrap_or(0),
        read_stat(&fstats, "iap2_suppressed").unwrap_or(0),
        read_stat(&dstats, "withheld_lines").unwrap_or(0),
        read_stat(&fstats, "oversized_lines").unwrap_or(0),
    )
}
fn canonical_i32(v: &str) -> Option<i32> {
    let n = v.parse::<i32>().ok()?;
    (n.to_string() == v).then_some(n)
}
fn canonical_u32(v: &str, max: u32) -> Option<u32> {
    let n = v.parse::<u32>().ok()?;
    (n <= max && n.to_string() == v).then_some(n)
}
fn canonical_i64(v: &str) -> Option<i64> {
    let n = v.parse::<i64>().ok()?;
    (n.to_string() == v && (-999_999_999_999..=999_999_999_999).contains(&n)).then_some(n)
}

// elapsedRealtime and /proc/uptime both include suspend. Procfs truncates to 10 ms.
fn map_uptime_ms(raw: &str) -> Option<i64> {
    let (sec, cs) = raw.split_once('.')?;
    if !number(sec, 0, i64::MAX) || cs.len() != 2 || !cs.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    sec.parse::<i64>().ok()?.checked_mul(1000)?.checked_add(cs.parse::<i64>().ok()? * 10)
}

fn map_cycle() -> Option<u32> {
    let cycle = crate::prop::get("sys.danpung.accgen").ok()?;
    if !matches!(crate::prop::get("sys.danpung.accstop").ok()?.as_str(), "" | "0") {
        return None;
    }
    if cycle.is_empty() { Some(0) } else { canonical_u32(&cycle, i32::MAX as u32) }
}

// A navigation receiver observation and the two initial projections have
// different lifetimes. Show each one's own mode, sequence and age.
#[derive(Clone, Copy, PartialEq)]
enum MapSlot {
    First,
    Latest,
    Projection,
}

fn map_slot(raw: &str, slot: MapSlot, cycle: u32, now: i64) -> Option<String> {
    let receiver = slot != MapSlot::Projection;
    if raw.is_empty() {
        return Some("unobserved".into());
    }
    if raw.len() > 91 {
        return None;
    }
    let mut fields = raw.strip_prefix("v1;")?.split(';');
    let generation = canonical_u32(fields.next()?, i32::MAX as u32)?;
    let reg = if receiver { canonical_u32(fields.next()?, 1)? } else { 0 };
    let seq = canonical_u32(fields.next()?, i32::MAX as u32)?;
    let mode = canonical_i32(fields.next()?)?;
    let time = fields.next()?;
    if !(-1..=1).contains(&mode) || !number(time, 0, now.saturating_add(9)) {
        return None;
    }
    let ms = time.parse::<i64>().ok()?;
    let age = (now - ms).max(0);
    let line = if receiver {
        let dim = canonical_i32(fields.next()?)?;
        let illum = canonical_i32(fields.next()?)?;
        let ui = canonical_u32(fields.next()?, 32)?;
        if !(-1..=3).contains(&dim) || !(-1..=1).contains(&illum) || !matches!(ui, 0 | 16 | 32) {
            return None;
        }
        let age = match (reg, seq, mode, ms) {
            (_, 0, -1, 0) => -1,
            (1, 1.., 0 | 1, 1..) => age,
            _ => return None,
        };
        let mut value = format!("reg={reg} gen={generation} seq={seq} mode={mode} age_ms={age} dim={dim} illum={illum} ui={ui}");
        if slot == MapSlot::First {
            if seq != 1 {
                return None;
            }
            let _ = write!(value, " elapsed_ms={ms}");
        }
        value
    } else {
        let rc = canonical_u32(fields.next()?, 9)?;
        if rc == 0 && (seq == 0 || mode == -1) {
            return None;
        }
        format!("gen={generation} seq={seq} mode={mode} age_ms={age} rc={rc}")
    };
    if fields.next().is_some() {
        return None;
    }
    Some(if generation == cycle { line } else { "stale".into() })
}

fn map_summary(out: &mut String) {
    let cycle = map_cycle();
    let slots = [
        ("maptheme_first", "mtfirst", MapSlot::First),
        ("maptheme", "maptheme", MapSlot::Latest),
        ("maptheme_aa", "mtaa", MapSlot::Projection),
        ("maptheme_cp", "mtcp", MapSlot::Projection),
    ].map(|(key, id, slot)| (key, slot, crate::prop::get(&format!("sys.danpung.{id}"))));
    let now = map_uptime_ms(&up_raw());
    // An ACC transition during the property reads invalidates the entire snapshot.
    let stable = cycle.filter(|_| cycle == map_cycle()).zip(now);
    for (key, slot, raw) in slots {
        let value = match (stable, raw) {
            (Some((generation, now)), Ok(raw)) => map_slot(&raw, slot, generation, now)
                .unwrap_or_else(|| "invalid".into()),
            _ => "unavailable".into(),
        };
        let _ = writeln!(out, "{key}={value}");
    }
}

fn semi_tuple(raw: &str, versions: &[&str], min_fields: usize, max_fields: usize, max_len: usize) -> bool {
    if raw.is_empty() || raw.len() > max_len {
        return false;
    }
    let mut parts = raw.split(';');
    let Some(ver) = parts.next() else {
        return false;
    };
    if !versions.contains(&ver) {
        return false;
    }
    let mut count = 0usize;
    for item in parts {
        if canonical_i64(item).is_none() {
            return false;
        }
        count += 1;
    }
    (min_fields..=max_fields).contains(&count)
}
// Collection may read a slot before install migration. Keep the same vocabulary
// and conflict checks as the live layout without modifying the file.
fn cc_layout_for_report(value: &str) -> Option<Cow<'_, str>> {
    super::super::settings::normalize_aa_layout(value)
}
fn prop_valid(id: &str, val: &str) -> bool {
    if val.is_empty() {
        return true;
    }
    match id {
        "persist.danpung.ar.dist" | "persist.danpung.ar.low.m" | "persist.danpung.ar.high.m" => {
            canonical_u32(val, 1000).is_some_and(|n| n >= 50 && n % 10 == 0)
        }
        "persist.danpung.ar.low.kmh" | "persist.danpung.ar.high.kmh" => {
            canonical_u32(val, 200).is_some_and(|n| n % 5 == 0)
        }
        "persist.danpung.aa.seat_c" => canonical_u32(val, 35).is_some(),
        "persist.danpung.aa.version" => matches!(val, "1.6" | "6.1"),
        "persist.danpung.aa.dpi" => matches!(val, "240" | "216" | "200" | "180" | "160"),
        "persist.danpung.aa.buffer" => matches!(val, "0" | "1" | "normal" | "large"),
        "persist.danpung.aa.lanes" => matches!(val, "0" | "1" | "2"),
        "persist.danpung.aa.circle" => matches!(val, "auto" | "cw" | "ccw"),
        "persist.danpung.arrival" | "persist.danpung.tunnel" | "persist.danpung.warn.guard" | "persist.danpung.boot.confirm" => matches!(val, "0" | "1"),
        "persist.danpung.cp.appearance" => matches!(val, "auto" | "light" | "dark"),
        "persist.danpung.cp.scale" => matches!(val, "85" | "92" | "100" | "108" | "115"),
        "persist.danpung.cp.dock" => matches!(val, "auto" | "bottom" | "left"),
        "persist.danpung.cp.fps" => matches!(val, "60" | "30"),
        "persist.danpung.cp.nav.db" => matches!(val, "0" | "3" | "6" | "9" | "12"),
        "persist.danpung.log"
        | "persist.danpung.lane.log"
        | "persist.danpung.cp.lanes"
        | "persist.danpung.cp.keepbt"
        | "persist.danpung.media.autopopup"
        | "persist.danpung.knob.focus"
        | "persist.danpung.delete.aa"
        | "persist.danpung.dist.round"
        | "persist.danpung.ar.speed"
        | "persist.danpung.detail.log"
        | "persist.danpung.proj.climate"
        | "persist.danpung.aa.climate"
        | "persist.danpung.cp.climate"
        | "persist.danpung.cp.theme"
        | "persist.danpung.cp.vehicle"
        | "persist.danpung.switch.keep"
        | "persist.danpung.switch.autoenter"
        | "persist.danpung.switch.autoplay" => matches!(val, "0" | "1" | "on" | "off"),
        "sys.danpung.ar.aa" | "sys.danpung.ar.cp" => semi_tuple(val, &["v1"], 4, 4, 91),
        "persist.iap2.debug.dbg"
        | "persist.iap2.debug.data"
        | "persist.iap2.dbg.control"
        | "persist.iap2.data.control" => matches!(val, "t" | "f" | "0" | "1"),
        "persist.service.adb.tcp.enable" => matches!(val, "0" | "1"),
        "persist.adb.tcp.port" | "service.adb.tcp.port" => {
            val == "-1" || canonical_u32(val, 65535).is_some()
        }
        _ => false,
    }
}
fn sys_prop_valid(id: &str, val: &str) -> bool {
    if val.is_empty() {
        return true;
    }
    match id {
        crate::ctl::settings::CP_VIEW => crate::ctl::settings::valid_cp_view(val),
        "sys.danpung.d.lanes.gpm" | "sys.danpung.d.lanes.dipo"
        | "sys.danpung.d.lanes.iap2" | "sys.danpung.d.lanes.navi" =>
            matches!(val, "on" | "off" | "loading" | "absent" | "fused"),
        "sys.danpung.d.climate" => matches!(val, "dcore" | "off" | "legacy" | "0" | "1"),
        "sys.danpung.cptheme.guard"
        | "sys.danpung.cpc.guard"
        | "sys.danpung.cpstd.guard"
        | "sys.danpung.d.carplay"
        | "sys.danpung.cc.guard" => matches!(val, "0" | "1"),
        "sys.danpung.cpappear.set" => matches!(val, "0" | "1" | "2"),
        "sys.danpung.aaset" => {
            if !semi_tuple(val, &["v1"], 8, 8, 44) {return false;}
            val.split(';').skip(1).enumerate().all(|(i,n)| {
                let (lo,hi)=match i {0=>(0,99_999_999),6=>(-1,26),7=>(0,99),_=>(0,999)};
                n.parse::<i32>().is_ok_and(|v| (lo..=hi).contains(&v))
            })
        }
        "sys.danpung.aaclimate" if val == "paused" => true,
        "sys.danpung.aaclimate" | "sys.danpung.ppswitch" => {
            semi_tuple(val, &["v1", "v2"], 1, 24, 91)
        }
        "sys.danpung.cptheme"
        | "sys.danpung.cpsess0"
        | "sys.danpung.cplayout0"
        | "sys.danpung.cpreq0"
        | "sys.danpung.cpsess"
        | "sys.danpung.cplayout"
        | "sys.danpung.cpreq"
        | "sys.danpung.themegate"
        | "sys.danpung.cpappear" => semi_tuple(val, &["v1"], 1, 28, 91),
        _ => false,
    }
}
fn navpcm(raw: &str) -> Option<String> {
    if raw.len() > 91 {
        return None;
    }
    let ns = raw
        .split(' ')
        .map(canonical_i32)
        .collect::<Option<Vec<_>>>()?;
    let [1, generation, block, first, state, second, gap, retry, failures, omitted] = ns.as_slice()
    else {
        return None;
    };
    if *generation < 1
        || *block < 0
        || *first == 0
        || !(-1..=999999).contains(gap)
        || !(-1..=999999).contains(retry)
        || !(1..=999999).contains(failures)
        || !(0..=*failures).contains(omitted)
    {
        return None;
    }
    match state {
        0 if *second == 0 && *retry == -1 => (),
        1 if *second == 0 => (),
        2 if *second != 0 => (),
        _ => return None,
    }
    let names = [
        "v", "gen", "block", "first", "state", "second", "gap_us", "retry_us", "failures",
        "omitted",
    ];
    Some(
        names
            .into_iter()
            .zip(ns)
            .map(|(k, v)| format!("{k}={v}"))
            .collect::<Vec<_>>()
            .join(" "),
    )
}
fn nav_audio_valid(raw: &str) -> bool {
    const KEYS: &[&str] = &[
        "gen",
        "mode",
        "codec",
        "hz",
        "ch",
        "alt_starts",
        "alt_rebuf",
        "alt_grace",
        "alt_pcm_retry0",
        "alt_pcm_retry1",
        "alt_first_buf_min_ms",
        "alt_first_buf_max_ms",
        "native_rebuf",
        "policy",
        "wake",
        "part",
        "full",
        "init_ms",
    ];
    if raw.len() > 512 {
        return false;
    }
    let fields = raw.split(' ').collect::<Vec<_>>();
    if !matches!(fields.len(), 13 | 15 | 18) {
        return false;
    }
    let mut min = -1;
    for (field, expected) in fields.into_iter().zip(KEYS.iter().copied()) {
        let Some((key, value)) = field.split_once('=') else {
            return false;
        };
        let Some(n) = canonical_i32(value) else {
            return false;
        };
        if key != expected || n < -1 {
            return false;
        }
        let ok = match key {
            "gen" => n >= 1,
            "mode" | "policy" => (-1..=2).contains(&n),
            "codec" => matches!(n, -1 | 1..=3),
            "hz" => matches!(n, -1 | 16000 | 24000 | 44100 | 48000),
            "ch" => matches!(n, -1 | 1 | 2),
            "alt_starts" | "alt_rebuf" | "alt_pcm_retry0" | "alt_pcm_retry1" => n >= 0,
            "alt_first_buf_min_ms" => {
                min = n;
                true
            }
            "alt_first_buf_max_ms" => {
                if min == -1 {
                    n == -1
                } else {
                    (min..=120000).contains(&n)
                }
            }
            "init_ms" => n <= 120000,
            _ => true,
        };
        if !ok {
            return false;
        }
    }
    true
}
fn navaudio() -> String {
    let Some(dir) = entries(&path(LOG).join("seg")).into_iter().rev().find(|p| {
        safe_dir(p)
            && p.file_name()
                .unwrap_or_default()
                .as_encoded_bytes()
                .starts_with(b"s")
    }) else {
        return "unobserved".into();
    };
    for name in ["live.kv", "detail.stats"] {
        for line in record(&dir.join(name), 131072).lines() {
            if let Some(row) = line
                .strip_prefix("navaudio=")
                .filter(|s| nav_audio_valid(s))
            {
                return row.to_owned();
            }
        }
    }
    "unobserved".into()
}
fn uuid(s: &str) -> bool {
    s.len() == 36 && s.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
}
fn time_shape(s: &str, shape: &str) -> bool {
    s.len() == shape.len()
        && s.bytes().zip(shape.bytes()).all(|(a, b)| {
            if b == b'0' {
                a.is_ascii_digit()
            } else {
                a == b
            }
        })
}
fn native_health(out: &mut String) {
    let native = path("/data/nemesis/danpung-native");
    let genfile = record(&native.join("generation"), 180);
    let fields = genfile.split_ascii_whitespace().collect::<Vec<_>>();
    let generation = match fields.as_slice() {
        ["v2", g, _] if uuid(g) && *g == g.to_ascii_lowercase() => *g,
        _ => "",
    };
    let mut observed = Vec::new();
    if !generation.is_empty() {
        for c in ["aa", "bt", "carplay", "codec", "iap2"] {
            for r in ["jni", "load", "symbol", "journal"] {
                let key = format!("{c}.{r}");
                let s = record(&native.join(&key), 180);
                let f = s.split_ascii_whitespace().collect::<Vec<_>>();
                if let ["v2", g, id, day, time] = f.as_slice() {
                    if *g != generation
                        || !uuid(id)
                        || !time_shape(day, "00-00")
                        || !time_shape(time, "00:00:00.000")
                    {
                        continue;
                    }
                    let when = if boot().is_empty() {
                        "unknown"
                    } else if *id == boot() {
                        "current"
                    } else {
                        "previous"
                    };
                    let _ = writeln!(out, "native.last.{key}={when} {day} {time}");
                    observed.push(key);
                }
            }
        }
        if !observed.is_empty() {
            let _ = writeln!(out, "native.observed={}", observed.join(","));
        }
        for key in ["pending", "interrupted", "fault"] {
            let s = record(&path(IAP).join(format!("danpung-iap-native.{key}")), 128);
            if let ["v2", g, v @ ("1" | "2" | "3")] =
                s.split_ascii_whitespace().collect::<Vec<_>>().as_slice()
            {
                if *g == generation {
                    let _ = writeln!(out, "native.iap2.{key}={v}");
                }
            }
        }
    }
    let s = record(&native.join("install"), 32);
    let valid = |v: &str| matches!(v, "0" | "20" | "21" | "22" | "23" | "24" | "25");
    let msg = match s.split_ascii_whitespace().collect::<Vec<_>>().as_slice() {
        ["v1", u, o] if valid(u) && valid(o) => format!("utils:{u},opus:{o}"),
        _ => "unavailable".into(),
    };
    let _ = writeln!(out, "native.install={msg}");
}
fn net_summary(text: &str) -> String {
    let mut out = Vec::new();
    let mut nets = [Vec::new(), Vec::new()];
    let mut seen = [false; 2];
    for row in text.lines() {
        let fields = row.split_ascii_whitespace().collect::<Vec<_>>();
        let [iface, state, addr, ..] = fields.as_slice() else {
            continue;
        };
        let eth = *iface == "eth0";
        if !eth && !crate::usbwifi::wireless(iface)
            && !iface.strip_prefix("p2p").is_some_and(|t| t.len() == 1 && t.as_bytes()[0].is_ascii_digit())
        {
            continue;
        }
        let state = if matches!(*state, "UP" | "DOWN") {
            state
        } else {
            "-"
        };
        let (raw, pfx) = addr.split_once('/').unwrap_or((addr, "32"));
        let ip = pfx
            .parse::<u32>()
            .ok()
            .filter(|n| *n <= 32)
            .and_then(|_| raw.parse::<Ipv4Addr>().ok());
        let class = match ip {
            None => "unknown",
            Some(ip) if ip.is_unspecified() => "none",
            Some(ip) if ip.is_private() => "private",
            _ => "other",
        };
        out.push(format!("{iface}:{state}:{class}"));
        let i = eth as usize;
        if let Some(ip) = ip.filter(|_| state != "-") {
            seen[i] = true;
            if state == "UP" && !ip.is_unspecified() {
                nets[i].push(u32::from(ip) >> 8);
            }
        }
    }
    let clash = if seen.iter().all(|v| *v) {
        nets[0].iter().any(|n| nets[1].contains(n)) as i32
    } else {
        -1
    };
    out.push(format!("clash={clash}"));
    out.join(" ")
}
fn command_output(command: &Path, args: &[&str]) -> Option<Output> {
    Command::new(command)
        .args(args)
        .stdin(std::process::Stdio::null())
        .output()
        .ok()
}
fn output_text(output: Option<Output>) -> String {
    output
        .filter(|o| o.status.success())
        .and_then(|o| String::from_utf8(o.stdout).ok())
        .unwrap_or_default()
        .trim_end()
        .into()
}
fn cmd_text(command: &str, args: &[&str]) -> String {
    output_text(command_output(Path::new(command), args))
}
// Only the fixed command label escapes to the trace, never argv, stdout or stderr.
fn timed_command(
    trace: &mut String,
    label: &'static str,
    executable: Option<&Path>,
    args: &[&str],
) -> Option<Output> {
    let started = Instant::now();
    let output = executable.and_then(|exe| command_output(exe, args));
    let rc = output.as_ref().map_or(-1, |o| {
        o.status
            .code()
            .or_else(|| o.status.signal().map(|sig| 128 + sig))
            .unwrap_or(-1)
    });
    let wall_ms = started.elapsed().as_millis();
    let _ = writeln!(trace, "SYSINFO cmd={label} wall_ms={wall_ms} rc={rc}");
    output
}

fn previous_collect_tail(out: &mut String) {
    // The trace can contain hundreds of member rows. Only fixed numeric fields in
    // the final records can be included in the next export.
    let Ok(mut file) = open_file(&runfile("last-collect-trace.txt")) else {
        return;
    };
    let Ok(size) = file.metadata().map(|m| m.len()) else {
        return;
    };
    let offset = size.saturating_sub(512);
    if file.seek(SeekFrom::Start(offset)).is_err() {
        return;
    }
    let mut bytes = Vec::new();
    if file.take(512).read_to_end(&mut bytes).is_err() {
        return;
    }
    append_collect_tail(out, &bytes, offset != 0);
}
fn append_collect_tail(out: &mut String, bytes: &[u8], clipped: bool) {
    let mut lines = bytes.split(|b| *b == b'\n');
    if clipped {
        lines.next();
    }
    for bytes in lines {
        let Ok(line) = std::str::from_utf8(bytes) else {
            continue;
        };
        let mut fields = line.split(' ');
        let (name, keys): (&str, &[&str]) = match fields.next() {
            Some("TAIL") => (
                "tail",
                &["report_tail_ms", "reclaim_unlink_ms", "internal_sync_ms"],
            ),
            Some("PAYLOAD") => ("payload", &["incidents", "audio", "unsafe"]),
            Some("WORKER") => ("worker", &["worker_done", "elapsed_ms", "rc"]),
            Some("RECLAIM") => ("reclaim", &["deleted", "pending"]),
            Some("REMAIN") => ("remain", &["unsaved", "app_text", "aa_raw", "seg", "spool", "before", "faults"]),
            _ => continue,
        };
        let mut values = Vec::new();
        for key in keys {
            let Some((given, n)) = fields.next().and_then(|s| s.split_once('=')) else {
                break;
            };
            if given != *key || n.is_empty() || !n.bytes().all(|b| b.is_ascii_digit()) {
                break;
            }
            let Ok(value) = n.parse::<u64>() else { break };
            if *key == "worker_done" && value != 1 {
                break;
            }
            values.push(format!("{key}={value}"));
        }
        if values.len() == keys.len() && fields.next().is_none() {
            let _ = writeln!(out, "last_collect_{name}={}", values.join(" "));
        }
    }
}
fn wifi_health(out: &mut String) {
    let sys = path("/sys/class/net");
    let dev = |name: &str| {
        let p = sys.join(name);
        fs::canonicalize(p.join("device"))
            .or_else(|_| fs::canonicalize(p))
            .unwrap_or_default()
    };
    let driver = |name: &str| {
        let p = fs::canonicalize(sys.join(name).join("device/driver")).unwrap_or_default();
        p.file_name()
            .and_then(|n| n.to_str())
            .filter(|n| {
                n.len() <= 64
                    && n.bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
            })
            .unwrap_or("none")
            .to_owned()
    };
    let is_usb = |p: &Path| {
        p.components()
            .any(|c| c.as_os_str().as_encoded_bytes().starts_with(b"usb"))
    };
    let mut ap = "none".to_string();
    for p in entries(&sys) {
        let Some(name) = p.file_name().and_then(|n| n.to_str()) else {
            continue;
        };
        if name == "wlan0" || !crate::usbwifi::wireless(name)
            || !is_usb(&dev(name))
        {
            continue;
        }
        let up = fs::read_to_string(p.join("operstate")).is_ok_and(|s| s.trim() == "up");
        if up || ap == "none" {
            ap = name.into();
        }
        if up {
            break;
        }
    }
    let wlan = dev("wlan0");
    let w0 = if is_usb(&wlan) {
        "usb"
    } else if wlan.as_os_str().is_empty()
        || wlan == sys.join("wlan0")
        || wlan.components().any(|c| c.as_os_str() == "virtual")
    {
        "none"
    } else {
        "builtin"
    };
    let installed = ["apps", "packages"]
        .iter()
        .any(|dir| safe_dir(&path("/data/nemesis").join(dir).join("usbwifi.hotspot")));
    let grt = prop("sys.danpung.grt.ap");
    let grt = if grt.is_empty() {
        "unset"
    } else if grt.len() <= 91 && grt.bytes().all(|b| b.is_ascii_digit() || b == b';') {
        &grt
    } else {
        "unreadable"
    };
    let hotspot = prop("persist.sys.usbwifi.hotspot") == "1";
    let backend = if w0 == "builtin" {
        "builtin"
    } else if grt.starts_with("1;0;") {
        if installed && hotspot {
            "grt"
        } else {
            "external-usb"
        }
    } else if w0 == "usb" {
        "usb-wlan0"
    } else if grt.starts_with("1;1;") {
        "builtin"
    } else if installed && (hotspot || sys.join("rtwlan0").is_dir()) {
        "grt"
    } else if ap != "none" {
        "external-usb"
    } else {
        "none"
    };
    let raw = cmd_text("settings", &["get", "global", "wifi_on"]);
    let on = if raw == "null" || (raw.len() == 1 && raw.as_bytes()[0].is_ascii_digit()) {
        &raw
    } else {
        "unknown"
    };
    let net = net_summary(&cmd_text("netcfg", &[]));
    let clash = net.rsplit_once("clash=").map(|(_, v)| v).unwrap_or("-1");
    let _=writeln!(out,"wifi.backend={backend}\nwifi.wlan0_drv={}\nwifi.ap_if={ap}\nwifi.ap_drv={}\nwifi.grt_ap={grt}\nwifi.client_on={on}\nwifi.eth_clash={clash}",driver("wlan0"),driver(&ap));
}
pub(in crate::ctl) fn health() -> i32 {
    let mut out = format!("recording={}\n", jobs::filter_live() as u8);
    diagnostic_files(&mut out);
    let _ = writeln!(
        out,
        "navaudio={}\nnavpcm={}",
        navaudio(),
        navpcm(&prop("sys.danpung.navpcm"))
            .as_deref()
            .unwrap_or("unobserved")
    );
    native_health(&mut out);
    let _ = writeln!(
        out,
        "compat_tier={}\nonebin_model={}\nprocesses={}",
        tier(),
        model(),
        processes().1
    );
    for (key, name) in [
        ("logd", "dp-logd"),
        ("grt", "dp-usbwifi-provider"),
        ("native", "dp-native-health"),
        ("climate", "dp-climate"),
    ] {
        let result = livepatch::nemesis_exe()
            .and_then(|e| {
                Command::new(e)
                    .args(["service", "status", &format!("danpung/{name}")])
                    .output()
                    .ok()
            })
            .and_then(|v| String::from_utf8(v.stdout).ok())
            .unwrap_or_default();
        let _ = writeln!(out, "service.{key}={}", result.trim_end());
    }
    let integrity = livepatch::integrity_line(None, &mut |_, _| {});
    let status = ["wrapper", "safe", "mounted", "farmed", "unmounted"]
        .map(|key| {
            integrity
                .split_ascii_whitespace()
                .find(|s| s.split_once('=').map(|(k, _)| k) == Some(key))
                .map(str::to_owned)
                .unwrap_or_else(|| format!("{key}=unknown"))
        })
        .join(" ");
    let _ = writeln!(out, "livepatch={status}");
    wifi_health(&mut out);
    for key in [
        "persist.ium.support",
        "persist.sys.iap2.wifi",
        "persist.iap2.iden.wireless",
        "persist.wifi.state",
        "persist.danpung.log",
        "persist.danpung.lane.log",
        "persist.service.adb.tcp.enable",
    ] {
        let _ = writeln!(out, "prop.{key}={}", prop(key));
    }
    let _ = writeln!(out, "free_mib={}", state::free_mib());
    if let Some(c) = safe_text(&runfile("cluster.last"), 4096) {
        let _ = writeln!(out, "cluster={}", c.lines().next().unwrap_or(""));
    }
    reply_raw!("{out}");
    0
}
fn cc_files() -> String {
    let guard = path(SINK).join("danpung-cc-guard");
    let guardrow = record(&guard, 128);
    let f = guardrow.split_ascii_whitespace().collect::<Vec<_>>();
    let (n, b) = match f.as_slice() {
        ["v=1", n, "m=0" | "m=1", b @ ("b=0" | "b=1")]
            if n.strip_prefix("n=").is_some_and(|v| {
                !v.is_empty() && v.len() <= 2 && v.bytes().all(|b| b.is_ascii_digit())
            }) =>
        {
            (n.trim_start_matches("n="), b.trim_start_matches("b="))
        }
        _ => ("-", "-"),
    };
    let raw = record(&path(CONF).join("cc.layout"), 202);
    let value = raw.strip_suffix('\n').map_or(raw.as_str(), |line| line.strip_suffix('\r').unwrap_or(line));
    let layout = cc_layout_for_report(value).unwrap_or(Cow::Borrowed("1"));
    format!("layout={layout} guard={} n={n} b={b}", bit(&guard))
}
fn installation_and_power(out: &mut String) {
    let build = livepatch::build();
    let receipt = crate::hooks::build_receipt();
    let _ = writeln!(out, "boot_notice={}", crate::startup::status());
    if let Some(trace) = crate::startup::trace() {
        let _ = writeln!(out, "boot_notice_tx={trace}");
    }
    let _ = writeln!(out, "{}", super::super::settings::guidance_summary());
    let dev = super::super::dev_on();
    let origin = safe_text(&path(CONF).join("dev.origin"), 128).unwrap_or_default();
    let source = match origin.strip_suffix('\n').and_then(|s| s.strip_prefix(&format!("v1 {build} "))) {
        Some(s @ ("fast-test" | "usb-install" | "usb-manual")) if dev => s,
        Some(s @ ("manual-off" | "default")) if !dev => s,
        _ => "unknown",
    };
    let stop = match prop("sys.danpung.accstop").as_str() {
        "1" => 1, "0" => 0, _ => -1,
    };
    let obs = prop("sys.danpung.accobs");
    let acc = match obs.split(';').collect::<Vec<_>>().as_slice() {
        ["1", code, time] if number(code, 0, 255) && number(time, 0, i64::MAX) => obs.as_str(),
        _ => "unknown",
    };
    let test = dev && stop != 1 && number(&prop("sys.danpung.lighttest"), 1, i64::MAX);
    out.push_str(&super::super::settings::projection_inputs());
    let _ = writeln!(out, "aa_pause_next={}", super::super::settings::aa_pause_next() as u8);
    if let Some(enabled) = super::super::actions::cp_stability_state() {
        let _ = writeln!(out, "cp_stability_next={}", enabled as u8);
    }
    let _ = writeln!(out, "{receipt}dev_mode={}\ndev_source={source}\nacc_stop={stop}\nacc_observation={acc}\nlight_test={}", dev as u8, test as u8);
}

pub(super) fn summary(usb_logs: usize, trace: &mut String) -> String {
    let mut out = String::new();
    let _ = writeln!(
        out,
        "build={}\nproduct={}\ncompat_tier={}\nonebin_model={}",
        livepatch::build(),
        prop("ro.build.product"),
        tier(),
        model()
    );
    installation_and_power(&mut out);
    if super::super::dev_on() {
        super::super::lab::diagnostics(&mut out);
    }
    map_summary(&mut out);
    crate::climate::primary::summary(&mut out);
    crate::hub::summary(&mut out);
    if let Some(detail) = crate::hub::last_return() {
        out.push_str(&format!("return_trace={detail}\n"));
    }
    for &id in PROPS {
        let val = prop(id);
        let shown = if prop_valid(id, &val) {
            val.as_str()
        } else {
            "invalid"
        };
        let _ = writeln!(out, "{id}={shown}");
    }
    for &id in SYS_PROPS {
        let value = prop(id);
        let shown = if sys_prop_valid(id, &value) {
            value.as_str()
        } else if id == "sys.danpung.d.climate" {
            "unreadable"
        } else {
            "invalid"
        };
        let _ = writeln!(out, "{id}={shown}");
    }
    let d = path(DIPO);
    let c = path(CONF);
    let _ = writeln!(
        out,
        "cpfiles={}",
        flag_row(&[
            ("cflag", c.join("cpclimate.on")),
            ("tflag", c.join("cptheme.on")),
            ("cready", d.join("danpung-cpc.ready")),
            ("tready", d.join("danpung-theme.ready")),
            ("treply", d.join("danpung-theme.reply")),
            ("ident", d.join("cpc-airplay")),
            ("held", d.join("cpc-airplay.keep")),
            ("req", d.join("danpung-theme.req"))
        ])
    );
    let _ = writeln!(
        out,
        "cpfiles2={}",
        flag_row(&[
            ("tgate", d.join("danpung-theme.gate")),
            ("cguard", d.join("danpung-cpc.guard")),
            ("sguard", d.join("cpstd.guard")),
            ("latch", d.join("cpc-session.latch")),
            ("infofirst", d.join("cpc-session.infofirst"))
        ])
    );
    let iap = path(IAP);
    let _ = writeln!(
        out,
        "iap2files=dir={} {}",
        safe_dir(&iap) as u8,
        flag_row(
            &[
                "d_carplay.loading",
                "d_carplay.starts",
                "d_carplay.sess_guard",
                "d_lanes.loading",
                "d_lanes.starts"
            ]
            .map(|n| (n, iap.join(n)))
        )
    );
    let (daemons, workers, processes) = processes();
    let hooks_last = safe_text(&c.join("hooks.last"), 256)
        .as_deref()
        .and_then(livepatch::hooks_last_line)
        .unwrap_or_else(|| "none".into());
    let _ = writeln!(
        out,
        "dcontrol={}\nddaemons={daemons}\ndworkers={workers}\nhooks.last={hooks_last}\ndlogd.drops={}\nccfiles={}",
        dcontrol(),
        dlogd_drops_summary(),
        cc_files()
    );
    update::report(&mut out);
    out.push_str(&crate::climate::diagnostic());
    diagnostic_files(&mut out);
    let _ = writeln!(
        out,
        "navaudio={}\nnavpcm={}",
        navaudio(),
        navpcm(&prop("sys.danpung.navpcm"))
            .as_deref()
            .unwrap_or("unobserved")
    );
    out.push_str(&livepatch::history_summary());
    let _ = writeln!(out, "usb_logs={usb_logs}");
    previous_collect_tail(&mut out);
    timing::append(&mut out);
    native_health(&mut out);
    let (aa, cp) = settings::climate_summary();
    let version = aa_version();
    let nemesis = livepatch::nemesis_exe();
    let nv = timed_command(trace, "nemesis_ver", nemesis.as_deref(), &["version"])
        .and_then(|v| String::from_utf8(v.stdout).ok())
        .unwrap_or_default();
    let nv = nv.trim_end();
    let nv = if nv.len() <= 100
        && nv
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
    {
        nv
    } else {
        "unreadable"
    };
    let boot_status = if boot().is_empty() { "unknown" } else { "ok" };
    let net = net_summary(&output_text(timed_command(
        trace, "netcfg", Some(Path::new("netcfg")), &[],
    )));
    let wall = output_text(timed_command(trace, "date", Some(Path::new("date")), &[]));
    let status = timed_command(trace, "lp_status", nemesis.as_deref(), &["livepatch", "status"])
        .filter(|o| o.status.success())
        .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
        .unwrap_or_default();
    let mut md5_calls = 0;
    let (integrity, detail) = livepatch::integrity_report(Some(&status), &mut |wall_ms, rc| {
        md5_calls += 1;
        let _ = writeln!(trace, "SYSINFO cmd=integrity_md5 wall_ms={wall_ms} rc={rc}");
    });
    if md5_calls == 0 {
        let _ = writeln!(trace, "SYSINFO cmd=integrity_md5 wall_ms=0 rc=-1 calls=0");
    }
    let _=writeln!(out,"aa_climate_state={aa}\ncp_climate_state={cp}\naa_version={version}\nnet={}\nwall={}\nuptime={}\nboot_id={boot_status}\nnemesis={nv}\nmode={}\nintegrity={}\nprocesses={processes}",
        net,wall,up_raw(),if prop("persist.danpung.lane.log")=="1"{"on"}else{"off"},integrity);
    out.push_str(&detail);
    for seg in entries(&path(LOG).join("seg")) {
        if safe_dir(&seg) {
            if let Some(name) = seg.file_name().and_then(|v| v.to_str()).filter(|s| {
                s.strip_prefix('s').is_some_and(|tail| {
                    !tail.is_empty() && tail.bytes().all(|b| b.is_ascii_digit())
                })
            }) {
                let _ = writeln!(out, "segment={name}");
            }
        }
    }
    let df = output_text(timed_command(
        trace, "df_data", Some(Path::new("df")), &["/data"],
    ));
    if !df.is_empty() {
        let _ = writeln!(out, "{df}");
    }
    out
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn maptheme_summary_guards_generation_time_and_field_shape() {
        assert_eq!(map_uptime_ms("4321.98"), Some(4_321_980));
        assert_eq!(map_uptime_ms("9223372036854775.99"), None);
        assert_eq!(map_uptime_ms("0.1x"), None);
        let first = |s| map_slot(s, MapSlot::First, 7, 5000);
        assert_eq!(first("v1;7;1;1;1;423;0;1;16").as_deref(),
            Some("reg=1 gen=7 seq=1 mode=1 age_ms=4577 dim=0 illum=1 ui=16 elapsed_ms=423"));
        assert_eq!(first("v1;6;1;1;0;423;0;1;16").as_deref(), Some("stale"));
        assert_eq!(first("").as_deref(), Some("unobserved"));
        assert!(first("v1;7;1;2;0;423;0;1;16").is_none());
        assert!(first("v1;7;1;0;-1;0;0;1;16").is_none());
        assert!(first("v1;7;1;1;1;6000;0;1;16").is_none());
        let observe = |s| map_slot(s, MapSlot::Latest, 7, 5000);
        assert_eq!(observe("").as_deref(), Some("unobserved"));
        assert_eq!(observe("v1;6;1;2;0;4000;0;1;16").as_deref(), Some("stale"));
        assert_eq!(observe("v1;7;1;2;0;4000;0;1;16").as_deref(),
            Some("reg=1 gen=7 seq=2 mode=0 age_ms=1000 dim=0 illum=1 ui=16"));
        assert!(observe("v1;7;0;0;-1;0;-1;-1;0").unwrap().contains("age_ms=-1"));
        assert!(observe("v1;7;1;2;1;5009;0;0;32").unwrap().contains("age_ms=0"));
        for bad in ["v1;7;1;1;1;5010;0;0;32", "v1;7;1;0;1;0;0;0;32",
                    "v1;7;0;1;1;123;0;0;32", "v1;7;1;0;-1;42;0;0;32",
                    "v1;7;1;2;0;100;0;1;16\nprivate", "v1;7;1;2;0;100;0;1;16;0",
                    "v1;7;1;2;0;100;0;1;12", "v1;7;1;2;0;100;0;1", "v1;07;1;2;0;100;0;1;16"] {
            assert_eq!(observe(bad), None, "{bad}");
        }
        let initial = |s: &str| map_slot(s, MapSlot::Projection, 7, 5000);
        for rc in [8, 9] {
            let value = format!("v1;7;1;1;2500;{rc}");
            assert!(initial(&value).unwrap().ends_with(&format!("rc={rc}")));
        }
        assert_eq!(initial("v1;7;2;1;2500;0").as_deref(), Some("gen=7 seq=2 mode=1 age_ms=2500 rc=0"));
        assert_eq!(initial("v1;6;2;1;2500;0").as_deref(), Some("stale"));
        assert!(initial("v1;7;0;0;2500;2").is_some());
        for bad in ["v1;7;0;1;2500;0", "v1;7;2;1;2500;10", "v1;7;2;1;2500;0;1", "v1;7;2;1;2500;0\ncanary"] {
            assert_eq!(initial(bad), None, "{bad}");
        }
    }

    #[test]
    fn sysinfo_reexports_only_complete_numeric_collect_tail_records() {
        let rows = b"TAIL report_tail_ms=77 reclaim_unlink_ms=88 internal_sync_ms=99\n\
            SYSINFO cmd=private wall_ms=0 rc=0\n\
            TAIL report_tail_ms=1 reclaim_unlink_ms=2 internal_sync_ms=3\n\
            TAIL report_tail_ms=4 reclaim_unlink_ms=5 internal_sync_ms=6 private=9\n\
            TAIL report_tail_ms=7 reclaim_unlink_ms=8 internal_sync_ms=10.11.12.13\n\
            WORKER worker_done=0 elapsed_ms=4 rc=0\n\
            WORKER worker_done=1 elapsed_ms=4 rc=0\n";
        let mut out = String::new();
        append_collect_tail(&mut out, rows, true);
        assert_eq!(out, "last_collect_tail=report_tail_ms=1 reclaim_unlink_ms=2 internal_sync_ms=3\nlast_collect_worker=worker_done=1 elapsed_ms=4 rc=0\n");
    }
    #[test]
    fn command_trace_records_exit_code_without_argv_or_output() {
        let mut trace = String::new();
        let output = timed_command(
            &mut trace, "date", Some(Path::new("/bin/sh")), &["-c", "echo private; exit 23"],
        ).unwrap();
        assert_eq!(output.stdout, b"private\n");
        assert!(timed_command(&mut trace, "date", None, &[]).is_none());
        let rows: Vec<_> = trace.lines().collect();
        for (row, expected_rc) in rows.iter().zip(["23", "-1"]) {
            let (ms, rc) = row.strip_prefix("SYSINFO cmd=date wall_ms=")
                .unwrap().split_once(" rc=").unwrap();
            assert!(ms.parse::<u64>().is_ok());
            assert_eq!(rc, expected_rc);
        }
        assert_eq!(rows.len(), 2);
    }
    #[test]
    fn admits_only_complete_numeric_records() {
        assert_eq!(
            climate_probe("v=1 steps=1,0,-1\n", "current").as_deref(),
            Some("v=1 steps=1,0,-1")
        );
        for raw in [
            "v=2 foo=secret",
            "v=1 tag=12.12.12.12",
            "x=1\0",
            "MAC=aa:cc",
            "v=1\n;cmd",
        ] {
            assert!(climate_probe(raw, "current").is_none());
        }
    }
    #[test]
    fn reports_aa_layout_in_the_settings_canonical_form() {
        for (raw, canonical) in [
            ("7", "7"),
            ("v3:stepper:-:-", "v3:stepper:-:-"),
            ("v3:compact:POWER:-", "v3:compact:-:-"),
            ("v3:stepper:-:POWER", "v3:stepper:-:-"),
            ("v2:stepper:AUTO:-", "v3:stepper:-:-"),
            ("v2:compact:AUTO,POWER:-", "v3:compact:-:-"),
            ("v2:compact:AUTO:POWER", "v3:compact:-:-"),
            ("v2:stepper:POWER:-", "v3:stepper:-:-"),
            ("v2:stepper:TEMP_DRV,AUTO:POWER", "v2:stepper:TEMP_DRV:-"),
            ("v2:compact:AUTO:AC,POWER", "v2:compact:-:AC"),
        ] {
            assert_eq!(cc_layout_for_report(raw).as_deref(), Some(canonical), "{raw}");
        }
        for raw in [
            "v2:compact:-:-",
            "v2:compact:AUTO:AUTO",
            "v2:stepper:SMART_SEAT_DRV,AUTO:HEAT_DRV",
            "v2:stepper:AUTO,:-",
            "v2:compact:AUTO:POWER ",
            "v3:stepper:AUTO:-",
            "v3:compact:TEMP_DRV:-",
            "v3:compact:POWER:POWER",
            "v3:compact::-",
        ] {
            assert!(cc_layout_for_report(raw).is_none(), "{raw}");
        }
    }
    #[test]
    fn carplay_admit_v1_numbers_and_named_fields() {
        let row = "1 2 1 0 1 1 1 1 16 16 7";
        assert_eq!(carplay_admit(row).as_deref(), Some(row));
        let multi = "1 1 1 0 1 1 2 2 15 15 7\npre=1,0,3,0,1,1,0,0,16,16,0\nsetup=1,1,2,0,1,1,2,2,15,15,9\ninfo=1,1,1,0,1,1,2,2,15,15,7\n";
        assert_eq!(
            carplay_admit(multi).as_deref(),
            Some("1 1 1 0 1 1 2 2 15 15 7 ; pre=1,0,3,0,1,1,0,0,16,16,0 ; setup=1,1,2,0,1,1,2,2,15,15,9 ; info=1,1,1,0,1,1,2,2,15,15,7")
        );
        assert_eq!(
            carplay_admit("v=1 ssid=private order=2 hook=1").as_deref(),
            Some("v=1 order=2 hook=1")
        );
        for bad in [
            "1 2 1 0",
            "1 2 1 0 1 1 1 1 17 16 7",
            "1 2 1 0 1 1 1 1 16 16 7\npre=1,0,3,0,1,1,0,0,16,16,0\npre=1,0,3,0,1,1,0,0,16,16,0\n",
            "1 2 1 0 1 1 1 1 16 16 7\nextra=1,0,3,0,1,1,0,0,16,16,0\n",
            "hook=secret",
            "v=2",
            "order=2 ord=1",
        ] {
            assert!(carplay_admit(bad).is_none(), "expected None for {bad:?}");
        }
        assert!(climate_probe("scope=foreign status=ready", "current").is_none());
        assert_eq!(
            climate_probe("scope=current status=ready", "current").as_deref(),
            Some("scope=current status=ready")
        );
    }
    #[test]
    fn real_producer_diplay_vs_aasnap_and_prop_domains() {
        let key="sys.danpung.aaset";
        assert!(sys_prop_valid(key,"v1;99999999;999;999;999;999;999;26;99"));
        assert!(sys_prop_valid(key,"v1;34;0;0;0;0;0;-1;0"));
        for bad in ["v1;34;0;0;0;0;0;-1;0;private","v1;34;0;0;0;0;0;27;0","v1;1;1000;0;0;0;0;5;0"] {
            assert!(!sys_prop_valid(key,bad));
        }
        assert_eq!(
            carplay_diplay("1 2 1920 720 290 109 108 1 30 6\n").as_deref(),
            Some("1 2 1920 720 290 109 108 1 30 6")
        );
        assert!(carplay_diplay("1 3 1920 720 290 109 108 1 30 6\n").is_none());
        assert!(carplay_diplay("1 2 1920 720 290 109 108 1 30 15\n").is_none());
        assert_eq!(
            carplay_vs("1 3 3 48 12 4 9 2 1\n").as_deref(),
            Some("1 3 3 48 12 4 9 2 1")
        );
        assert!(carplay_vs("1 3 4 48 12 4 9 2 1\n").is_none());
        let demo = "2 3 3 48 12 4 9 2 1 2048 256 2";
        assert_eq!(carplay_vs(demo).as_deref(), Some(demo));
        for suffix in ["1 1 4", "1 65536 0", "16777216 0 0", "1 1 0 raw", "1 1", "url 0 0"] {
            assert!(carplay_vs(&format!("2 3 3 48 12 4 9 2 1 {suffix}")).is_none());
        }

        let snap = concat!(
            "aaside v=2 seq=1 why=4 clim=1 dpi=252\n",
            "aavcfg v=1 wide=0 clim=1 w=1920 h=1080 dpi=252 real=276 wm=0 hm=0\n",
            "aacompact v=2 seq=1 vid=1920x1080 margin=0x0 reg=1920x1080 surf=1280x720 den=1280x720 dpi=252 real=276\n",
            "aadisp v=1 seq=1 dm=1280x720@240 sv=1280x720@0,0 parent=1280x720 lp=-1,-1 wide=0 fix=1\n",
            "aadisp v=2 wide=0 dm_w=1280 dm_h=720 dm_dpi=240 surf_w=1280 surf_h=720 loc_x=0 loc_y=0 holder_w=1280 holder_h=720 p0_w=1280 p0_h=720 p1_w=1280 p1_h=720 p2_w=-2 p2_h=-2 p3_w=-2 p3_h=-2\n",
            "aatouch v=1 seq=2 kind=sum count=14 min_x=12 max_x=1918 min_y=20 max_y=1060 rail_hits=2\n",
        );
        let parsed = aa_snap(snap).expect("multi-line aasnap must parse");
        assert!(parsed.contains("aaside v=2 ") && parsed.contains(" ; aatouch v=1 "));
        assert!(aa_snap("aaside v=2 seq=1 why=4 clim=1 dpi=252 extra=010-1234-5678\n").is_none());

        assert!(PROPS.contains(&"persist.danpung.tunnel"), "a missing tunnelhud line needs the switch state");
        assert!(prop_valid("persist.danpung.tunnel", "1") && !prop_valid("persist.danpung.tunnel", "2"));
        for &id in PROPS {
            assert!(prop_valid(id, ""), "{id} must allow unset");
            assert!(!prop_valid(id, "010-5544-3322"), "{id} must reject phone");
            assert!(!prop_valid(id, "(202) 555-0177"), "{id} must reject paren phone");
            assert!(!prop_valid(id, "202.555.0177"), "{id} must reject dot phone");
        }
        assert!(prop_valid("persist.danpung.cp.scale", "108"));
        assert!(!prop_valid("persist.danpung.cp.scale", "999"));
        for state in ["on", "off", "loading", "absent", "fused"] {
            assert!(sys_prop_valid("sys.danpung.d.lanes.navi", state));
        }
        assert!(!sys_prop_valid("sys.danpung.d.lanes.navi", "on\nextra"));
        for &id in SYS_PROPS {
            assert!(sys_prop_valid(id, ""), "{id} must allow unset");
            assert!(!sys_prop_valid(id, "010-5544-3322"), "{id} must reject phone");
            assert!(!sys_prop_valid(id, "v1;010-5544-3322"), "{id} must reject phone in tuple");
        }
    }
    #[test]
    fn checks_pcm_and_clash_without_exporting_addresses() {
        assert!(navpcm(
            "1 2147483647 2147483647 -2147483648 2 2147483647 999999 999999 999999 999999"
        )
        .is_some());
        for s in [
            "1 01 0 -1 0 0 -1 -1 1 0",
            "1 1 0 1 0 2 -1 -1 1 0",
            "1 1 0 1 0 0 -1 -1 1 2",
        ] {
            assert!(navpcm(s).is_none());
        }
        assert_eq!(
            net_summary("wlan1 UP 172.16.4.9/24\neth0 UP 172.16.4.8/24\nbogus DOWN 10.0.0.1/24"),
            "wlan1:UP:private eth0:UP:private clash=1"
        );
    }
    #[test]
    fn malformed_or_current_crash_fuse_stays_closed() {
        assert_eq!(fired(Some("sample 2\n"), "sample"), 1);
        assert_eq!(fired(Some("sample 1\n"), "sample"), 0);
        assert_eq!(fired(Some("old 2\n"), "sample"), 0);
        assert_eq!(fired(Some("old 2\nx\n"), "sample"), 1);
        assert_eq!(fired(Some("sample 1\r\n"), "sample"), 1);
    }
}
