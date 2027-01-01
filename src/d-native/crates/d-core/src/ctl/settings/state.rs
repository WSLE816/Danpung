// SPDX-License-Identifier: GPL-3.0-or-later
use super::super::{dev_on, state::last_link, uptime};
use super::*;
fn p(k: &str) -> String {
    prop::get(k).unwrap_or_default()
}
fn on(v: bool) -> &'static str {
    if v {
        "on"
    } else {
        "off"
    }
}
fn digits(s: &str, max: usize) -> bool {
    !s.is_empty() && s.len() <= max && s.bytes().all(|c| c.is_ascii_digit())
}
fn single(p: &Path) -> Option<String> {
    if !regular(p) {
        return None;
    }
    fs::read_to_string(p)
        .ok()?
        .strip_suffix('\n')
        .filter(|s| !s.contains('\n'))
        .map(str::to_owned)
}
fn ar() {
    let now = uptime();
    let mut best = -1;
    let mut out = ["-".to_string(), "-1".into(), "-1".into(), "-1".into()];
    for src in ["aa", "cp"] {
        let raw = p(&format!("sys.danpung.ar.{src}"));
        let v: Vec<_> = raw.split(';').collect();
        let ["v1", t, mode, speed, dist] = v.as_slice() else {
            continue;
        };
        let Some(t) = number(t, 999999999).map(i64::from) else {
            continue;
        };
        if !matches!(*mode, "1" | "2")
            || (*speed != "-1" && number(speed, 510).is_none())
            || !valid("ar_dist_m", dist)
        {
            continue;
        }
        if now >= 0 && t > best && t >= now - 6 && t <= now + 2 {
            best = t;
            out = [src.into(), (*mode).into(), (*speed).into(), (*dist).into()];
        }
    }
    for (k, v) in ["ar_src", "ar_mode", "ar_kmh", "ar_win"].iter().zip(out) {
        replyln!("{k}={v}");
    }
}
pub(in crate::ctl) fn aa_pause_next() -> bool {
    let raw = p("sys.danpung.cc.pause");
    if raw.is_empty() || raw.starts_with('0') || !digits(&raw, 12) {
        return false;
    }
    let now = uptime();
    now > 0
        && raw
            .parse::<i64>()
            .is_ok_and(|deadline| deadline > now && deadline <= now.saturating_add(180))
}

fn aa_state(enabled: bool) -> String {
    if !enabled {
        return "off".into();
    }
    let guard = p("sys.danpung.cc.guard") == "1";
    let raw = p("sys.danpung.aaclimate");
    if raw == "paused" && !guard {
        return "paused".into();
    }
    let layout;
    let mut v: Vec<&str> = raw.split(';').collect();
    if v.first() == Some(&"v2") && raw.len() <= 91 && matches!(v.len(), 9 | 10 | 14) {
        layout = layout_read("cc.layout");
        if v.len() == 9 {
            v.push(if layout.len() == 1 { &layout } else { "0" });
        }
        let valid_base = v[1..10].iter().all(|s| digits(s, 7))
            && number(v[1], 4).is_some()
            && number(v[3], 3).is_some()
            && number(v[9], 7).is_some();
        let valid_ext = v.len() == 10
            || (v[10..14].iter().all(|s| digits(s, 6))
                && [v[10], v[11]]
                    .iter()
                    .all(|s| s.parse::<u32>().is_ok_and(|n| n <= 20))
                && matches!(v[12], "0" | "1"));
        if valid_base && valid_ext {
            if let (true, Some(state)) = (guard, v.get_mut(1)) {
                *state = "4";
            }
            return v.join(";");
        }
    }
    if guard {
        return "guarded".into();
    }
    (match v.as_slice() {
        ["v1", "3", _, _, ..] => "guarded",
        ["v1", "2", _, _, ..] => "active",
        ["v1", "1", _, _, ..] => "declared",
        _ => "waiting",
    })
    .into()
}
// The selected screen describes the next receiver. Keep the measured
// mode of any live session and real guard states separately observable.
fn view_state(view: &str, state: &'static str) -> &'static str {
    if restricted_view(view) && !matches!(state, "off" | "guarded") {
        "standard"
    } else {
        state
    }
}

pub(super) fn theme_state(enabled: bool) -> &'static str {
    if !enabled || !regular(&control("cptheme.on")) {
        return "off";
    }
    if p("sys.danpung.cptheme.guard") == "1" {
        return "guarded";
    }
    let raw = p("sys.danpung.cptheme");
    match raw.split(';').collect::<Vec<_>>().as_slice() {
        ["v1", _, "5", _, _, ..] => return "guarded",
        ["v1", _, "3" | "4", _, _, ..] => return "ready",
        ["v1", _, "2", "21", _, ..] => return "wait_first",
        ["v1", _, "1" | "2", _, _, ..] => return "preparing",
        _ => (),
    }
    let dir = path(THEME);
    if ["danpung-theme.ready", "danpung-theme.reply"]
        .iter()
        .all(|n| regular(&dir.join(n)))
    {
        "ready"
    } else if regular(&dir.join("cpc-airplay")) {
        "preparing"
    } else {
        "wait_first"
    }
}
fn numeric_row(raw: &str, count: usize) -> Option<Vec<&str>> {
    let values: Vec<_> = raw.strip_prefix("v1;")?.split(';').collect();
    (raw.len() <= 91 && values.len() == count && values.iter().all(|s| *s == "-1" || digits(s, 8)))
        .then_some(values)
}
// The CP /info record carries the dimensions offered by the receiver.
fn cp_observation(session: &str, info: &str) -> Option<(&'static str, u32, u32)> {
    let s = numeric_row(session, 19)?;
    if !matches!(s[1], "1" | "2") || number(s[0], 9999)? == 0 {
        return None;
    }
    let tr = match s[2] {
        "0" => "usb",
        "1" => "wireless",
        _ => return None,
    };
    if let Some(row) = numeric_row(info, 22) {
        if row[..2] == s[..2] && row[2] == "1" {
            return Some((
                tr,
                number(row[7], 4096).unwrap_or_default(),
                number(row[8], 4096).unwrap_or_default(),
            ));
        }
    }
    Some((tr, 0, 0))
}

/// DiPO 서비스가 시작한 시각(cptheme). 속성은 DiPO가 다시 시작해도 남으므로 이보다 앞선 연결은 끝난 것이다.
fn attached(theme: &str) -> Option<i64> {
    if theme.is_empty() {
        return Some(0);
    }
    number(numeric_row(theme, 6)?[0], 99_999_999).map(i64::from)
}

/// cpsess 행이 지금 이어지는 연결의 것인지 본다. 재부팅하면 속성은 사라지고 파일은 남는다.
/// 공조와 테마를 모두 끄면 뒤의 행을 쓰지 않으므로 네이티브의 마지막 무선 연결과 시각을 견준다.
/// 네이티브는 DiPO보다 먼저 시작을 적는다. 연결 번호는 유선도 세는 DiPO와 달라 쓰지 않는다.
fn session_live(session: &str, theme: &str, link: impl FnOnce() -> Option<(i64, i64)>) -> bool {
    let Some(s) = numeric_row(session, 19) else {
        return false;
    };
    let (Some(1..), "1" | "2", Some(start)) = (number(s[0], 9999), s[1], number(s[3], 99_999_999)) else {
        return false;
    };
    let start = i64::from(start);
    attached(theme).is_some_and(|service| service <= start)
        && !(s[2] == "1"
            && link().is_some_and(|(begin, end)| begin.min(99_999_999) > start || end >= start))
}

fn live_session() -> String {
    let session = p("sys.danpung.cpsess");
    if session_live(&session, &p("sys.danpung.cptheme"), || last_link(&path(THEME))) {
        session
    } else {
        String::new()
    }
}

// CpLayoutDiag가 같은 세션에 기록한 시작/재확인 및 SETUP 승인 비트를 읽는다.
// A reply that appeared after SETUP can prepare the next connection. It
// cannot retroactively add UI Sync (bit 3) to the current receiver.
fn live_theme_state(state: &'static str, mode: &str, layout: &str) -> &'static str {
    if mode != "S2" || state != "ready" { return state; }
    let Some(row) = numeric_row(layout, 22) else { return state };
    match (number(row[17],15), number(row[18],15)) {
        (Some(offer), Some(en)) if en & !offer == 0 && en & 8 == 0 => {
            if offer & 8 == 0 { "no_offer" } else { "no_sync" }
        }
        _ => state,
    }
}

fn mode_live(session_row: &str, layout_row: &str) -> &'static str {
    let guarded = p("sys.danpung.d.carplay") == "0" || p("sys.danpung.cpstd.guard") == "1";
    session_mode(session_row, layout_row, guarded)
}

fn session_mode(session_row: &str, layout_row: &str, guarded: bool) -> &'static str {
    let Some(session) = numeric_row(session_row, 19) else {
        return "unknown";
    };
    if !matches!(session[1], "1" | "2") || !digits(session[0], 4) || session[0].starts_with('0') {
        return "unknown";
    }
    match session[2] {
        "0" => return "S0",
        "1" => (),
        _ => return "unknown",
    }
    if guarded {
        return "S0";
    }
    let Some(layout) = numeric_row(layout_row, 22) else {
        return "unknown";
    };
    if layout[..2] != session[..2] || layout[16] != "1" {
        return "unknown";
    }
    let (Some(offer), Some(enabled)) = (number(layout[17], 15), number(layout[18], 15)) else {
        return "unknown";
    };
    if enabled & !offer != 0 {
        return "unknown";
    }
    match (enabled, layout[20]) {
        (0, "0") => "S0",
        (1 | 5, "0") => "S1",
        (3 | 7 | 11 | 15, "1") => "S2",
        _ => "unknown",
    }
}

// Session IDs can be reused after a DiPO service restart. Keep the raw pair
// (including start time and recheck event) until the P/speed reads complete.
#[derive(PartialEq)]
struct DemoSession {
    id: u32,
    session: String,
    layout: String,
    cycle: String,
}

fn demo_snapshot(read: impl Fn(&str) -> Option<String>) -> Option<DemoSession> {
    let session = read("sys.danpung.cpsess")?;
    let layout = read("sys.danpung.cplayout")?;
    if read("sys.boot_completed")? != "1"
        || read(schema::CP_DEMO.property)? != "1"
        || read(CP_VIEW)? != "wide"
        || read("sys.danpung.d.carplay")? != "1"
        || !matches!(read("sys.danpung.cpc.guard")?.as_str(), "" | "0")
        || !matches!(read("sys.danpung.cptheme.guard")?.as_str(), "" | "0")
        || !matches!(read("sys.danpung.cpstd.guard")?.as_str(), "" | "0")
        || session_mode(&session, &layout, false) != "S2"
        || cp_observation(&session, &layout) != Some(("wireless", 1920, 720))
    {
        return None;
    }
    let cycle = read("sys.danpung.accgen")?;
    let fields = numeric_row(&session, 19)?;
    let id = number(fields[0], 9999)?;
    let started = number(fields[3], 99_999_999)?;
    let theme = read("sys.danpung.cptheme")?;
    if !theme.is_empty() {
        let attached = number(numeric_row(&theme, 6)?[0], 99_999_999)?;
        if started < attached {
            return None;
        }
    }
    if read("sys.danpung.cplayout")? != layout || read("sys.danpung.cpsess")? != session {
        return None;
    }
    Some(DemoSession { id, session, layout, cycle })
}

fn parked_session(
    mut snapshot: impl FnMut() -> Option<DemoSession>,
    parked: impl FnOnce() -> bool,
) -> Option<u32> {
    let before = snapshot()?;
    (parked() && snapshot()? == before).then_some(before.id)
}

pub(in crate::ctl) fn demo_guard() -> Option<u32> {
    parked_session(|| demo_snapshot(|key| prop::get(key).ok()), crate::startup::parked)
}

fn dipo(pid: &str, limit: usize, subprocess: bool) -> bool {
    if !digits(pid, limit) || pid.starts_with('0') {
        return false;
    }
    let f = path(&format!("/proc/{pid}/cmdline"));
    let Ok(data) = fs::read(f) else {
        return false;
    };
    let name = data
        .split(|c| *c == 0 || *c == b'\n')
        .next()
        .unwrap_or_default();
    name == b"com.daudio.app.dipo" || (subprocess && name.starts_with(b"com.daudio.app.dipo:"))
}
/// 파일을 이번 부팅에 썼는지 본다. 벽시계가 바뀌면 틀릴 수 있어 활성 판정에는 쓰지 않는다.
fn this_boot(file: &Path) -> bool {
    fs::symlink_metadata(file)
        .and_then(|m| m.modified())
        .ok()
        .and_then(|t| std::time::SystemTime::now().duration_since(t).ok())
        .is_some_and(|age| i64::try_from(age.as_secs()).is_ok_and(|s| s <= uptime()))
}

fn climate_state(enabled: bool, live: bool) -> &'static str {
    if !enabled || !regular(&control("cpclimate.on")) {
        return "off";
    }
    if p("sys.danpung.cpc.guard") == "1" || p("sys.danpung.cpstd.guard") == "1" {
        return "guarded";
    }
    let dir = path(THEME);
    if !dir.is_dir()
        || dir.ancestors().any(Path::is_symlink)
        || !dipo(&first(&dir.join("danpung-cpc.ready")), 7, true)
    {
        return "not_ready";
    }
    let setup = dir.join("danpung-cpc.setup");
    setup_state(
        &first(&setup),
        &first(&dir.join("danpung-cpc.streams")),
        live,
        || {
            this_boot(&setup)
                && match last_link(&dir) {
                    Some((begin, end)) => {
                        end < 0 && attached(&p("sys.danpung.cptheme")).is_some_and(|service| service <= begin)
                    }
                    None => p("sys.danpung.cpsess").is_empty(),
                }
        },
    )
}

// 두 파일에는 부팅이나 연결 번호가 없다. 지금 이어지는 연결일 때만 협상 결과로 쓴다.
fn setup_state(setup: &str, streams: &str, live: bool, open: impl FnOnce() -> bool) -> &'static str {
    let parts: Vec<_> = setup.split_ascii_whitespace().collect();
    let ["2", off, en, ..] = parts.as_slice() else {
        return "idle";
    };
    if !digits(off, 8) || !digits(en, 8) {
        return "idle";
    }
    let stock = parts.get(5) == Some(&"2");
    if !live {
        // 공조와 테마를 끈 채 연결하면 새 cpsess 행이 없다. 그 연결이 이어지는 동안 켜면 다음 연결부터 적용된다.
        return if stock && open() { "not_ready" } else { "idle" };
    }
    if stock {
        return "not_ready";
    }
    if off.parse::<u32>().unwrap_or(0) & 1 == 0 {
        return "no_offer";
    }
    if en.parse::<u32>().unwrap_or(0) & 1 == 0 {
        return "not_ready";
    }
    let v: Vec<_> = streams.split_ascii_whitespace().collect();
    let bits = match v.as_slice() {
        ["2", bits, ..] | [bits] if digits(bits, 8) => bits.parse::<u32>().unwrap_or(0),
        _ => 0,
    };
    if bits & 3 != 0 {
        "active"
    } else {
        "setup_only"
    }
}
/// 상태 판정에 쓴 두 파일의 숫자만 남긴다. old=1이면 이번 부팅에 쓴 파일이 아니다.
pub(in crate::ctl) fn climate_source() -> Option<String> {
    let dir = path(THEME);
    let file = dir.join("danpung-cpc.setup");
    let setup = first(&file);
    let v: Vec<_> = setup.split_ascii_whitespace().collect();
    let ["2", offer, en, enabled, theme, ..] = v.as_slice() else {
        return None;
    };
    let mode = number(enabled, 1)? + number(theme, 1)?;
    let streams = first(&dir.join("danpung-cpc.streams"));
    let bits = streams.strip_prefix("2 ").and_then(|s| number(s.split(' ').next()?, 255));
    Some(format!(
        "v1 offer={} en={} mode={mode} streams={} old={}",
        number(offer, 255)?,
        number(en, 255)?,
        bits.map_or(-1, i64::from),
        !this_boot(&file) as u8
    ))
}
fn caps() -> String {
    if let Some(line) = single(&path(THEME).join("danpung-cpc.caps")) {
        if let ["1", pid, mask, steps] =
            line.split_ascii_whitespace().collect::<Vec<_>>().as_slice()
        {
            if number(mask, 4194303).is_some()
                && number(steps, 127).is_some()
                && dipo(pid, 8, false)
            {
                return (*mask).into();
            }
        }
    }
    "-1".into()
}
fn detected(climate_ready: bool) -> u32 {
    let native = control("d_climate.detected");
    let file = if climate_ready && regular(&native) {
        native
    } else {
        path(THEME).join("danpung-cpc.detected")
    };
    if file.parent().is_none_or(Path::is_symlink) {
        return 0;
    }
    let Some(data) = super::super::read_app_record(&file, 512) else {
        return 0;
    };
    if data.len() + usize::from(!data.ends_with('\n')) > 512 || data.contains('\r') {
        return 0;
    }
    let (mut version, mut scope, mut mask) = (None, None, None);
    for (i, line) in data.split_terminator('\n').enumerate() {
        if i >= 16 {
            return 0;
        }
        match line.split_once('=') {
            Some(("v", v @ ("1" | "2"))) if version.is_none() => version = Some(v),
            Some(("scope", s)) if !s.is_empty() && scope.is_none() => scope = Some(s),
            Some(("detected", s)) if !s.is_empty() && mask.is_none() => mask = Some(s),
            Some(("steps" | "steps_known" | "seat_opts" | "steer_opt", s)) if !s.is_empty() => (),
            _ => return 0,
        }
    }
    let want = super::super::climate_scope();
    if scope != Some(want.as_str()) {
        return 0;
    }
    mask.and_then(|s| number(s, 4194303)).unwrap_or(0)
        & match version {
            Some("1") => 4165696,
            Some("2") => 4166736,
            _ => 0,
        }
}
pub(in crate::ctl) fn ui() {
    let field = |s: schema::Setting| {
        let v = p(s.property);
        replyln!(
            "{}={}",
            s.key,
            if valid(s.key, &v) { &v } else { s.default }
        );
    };
    let toggle = |s: schema::Setting| {
        let enabled = p(s.property) == "1";
        replyln!("{}={}", s.key, on(enabled));
        enabled
    };
    field(schema::AR_DIST_M);
    toggle(schema::AR_SPEED);
    for s in [
        schema::AR_LOW_KMH,
        schema::AR_LOW_M,
        schema::AR_HIGH_KMH,
        schema::AR_HIGH_M,
    ] {
        field(s);
    }
    toggle(schema::DIST_ROUND);
    ar();
    replyln!("log={}", on(p(schema::CLEANUP_ALIAS) == "1"));
    let aa = aa_version();
    replyln!("aa_version={aa}");
    replyln!(
        "switch_autoplay={}",
        on(p(schema::SWITCH_AUTOPLAY.property) != "0")
    );
    // Report the saved request separately from per-channel and live diagnostics.
    replyln!("projection_climate={}", on(p(schema::PROJECTION_CLIMATE.property) != "0"));
    let aa_on = aa == "6.1" && p(schema::AA_CLIMATE.property) == "1";
    if aa_on && aa_pause_next() {
        replyln!("aa_pause_next=1");
    }
    replyln!(
        "aa_climate={}\naa_climate_state={}",
        on(aa_on),
        aa_state(aa_on)
    );
    field(schema::AA_SEAT_C);
    field(schema::AA_DPI);
    let lanes = match p(schema::AA_STOCK_LANES.property).as_str() {
        "2" => "estimate",
        "1" => "on",
        _ => "off",
    };
    replyln!("aa_stock_lanes={lanes}");
    field(schema::AA_ROUNDABOUT);
    replyln!("warn_guard={}", on(p(schema::WARN_GUARD.property) != "0"));
    toggle(schema::ARRIVAL_HOLD);
    toggle(schema::TUNNEL_GUIDE);
    toggle(schema::BOOT_CONFIRM);
    replyln!("{}", super::nav::summary());
    replyln!(
        "aa_buffer={}",
        if p(schema::AA_BUFFER.property) == "1" {
            "large"
        } else {
            "normal"
        }
    );
    let cp = toggle(schema::CP_CLIMATE);
    toggle(schema::MEDIA_AUTO_POPUP);
    toggle(schema::KNOB_FOCUS);
    toggle(schema::CP_DEMO);
    toggle(schema::MUSIC_RESUME);
    toggle(schema::NAV_FOCUS);
    toggle(schema::AA_SPLIT_CC);
    field(schema::AA_SPLIT_DPI);
    // The legacy mirror is visible in diag conn. The installed DEX
    // carries no Bluetooth-retention override when this flag is off.
    replyln!("cp_keepbt={}", schema::CP_KEEPBT.default);
    if let Some(enabled) = super::super::actions::cp_stability_state() {
        replyln!("cp_stability={}", on(enabled));
    }
    let theme = toggle(schema::CP_THEME);
    let session = live_session();
    let info = p("sys.danpung.cplayout");
    // During a restart the two properties can refer to different connections.
    // Do not project a stale mode, screen or transport onto the new session.
    let mut live = "unknown";
    if session == p("sys.danpung.cpsess") {
        live = mode_live(&session, &info);
        replyln!("cp_mode_live={live}");
        if let Some((link, w, h)) = cp_observation(&session, &info) {
            replyln!("cp_transport={link}");
            if w != 0 && h != 0 {
                replyln!("cp_pixels={w}x{h}");
            }
        }
    } else {
        replyln!("cp_mode_live=unknown");
    }
    let video = p("sys.danpung.aaview");
    let tr = p("sys.danpung.aatr");
    if video == p("sys.danpung.aaview") {
        if let Some(info) = numeric_row(&video, 5) {
            if info.iter().all(|n| number(n, 4096).is_some()) {
                replyln!("aa_view={video}");
                if matches!(tr.as_str(), "usb" | "wireless") {
                    replyln!("aa_transport={tr}");
                }
            }
        }
    }
    let view = p(CP_VIEW);
    if valid_cp_view(&view) {
        replyln!("cp_view={view}");
    }
    replyln!(
        "cp_theme_gate={}\ncp_theme_state={}",
        on(regular(&control("cptheme.on"))),
        view_state(&view, live_theme_state(theme_state(theme), live, &info))
    );
    replyln!(
        "cp_climate_gate={}\ncp_climate_state={}",
        on(regular(&control("cpclimate.on"))),
        view_state(&view, climate_state(cp, !session.is_empty()))
    );
    field(schema::CP_APPEARANCE);
    field(schema::CP_SCALE);
    field(schema::CP_DOCK);
    field(schema::CP_FPS);
    field(schema::CP_NAV_DB);
    let appearance = p("sys.danpung.cpappear");
    replyln!(
        "cp_appearance_live={}",
        if appearance.is_empty() {
            "unobserved"
        } else if appearance.starts_with("v1;")
            && appearance.len() <= 40
            && appearance
                .bytes()
                .all(|b| b.is_ascii_digit() || b"v;-".contains(&b))
        {
            &appearance
        } else {
            "unreadable"
        }
    );
    let dev = dev_on();
    if dev {
        replyln!("ev_module={}", u8::from(super::super::ev::installed()));
        super::super::lab::summary();
    }
    if dev
        && p(super::super::actions::LIGHT_TEST)
            .parse::<i64>()
            .is_ok_and(|t| t > 0)
    {
        replyln!("light_test=on");
    }
    replyln!(
        "pattern_tools={}\ndev_mode={}",
        on(dev && regular(&path("/data/nemesis/apps/danpung/dp-manager/pattern.jar"))),
        dev as u8
    );
    let climate_ready = modules::print_status();
    replyln!("cc_layout={}", layout_read("cc.layout"));
    replyln!("cc_split={}", layout_read("cc.split"));
    {
        replyln!("cpcc_layout={}", layout_read("cpcc.layout"));
        for k in ["cc", "cpcc"] {
            for slot in 1..=3 {
                replyln!(
                    "{k}_preset_{slot}={}",
                    layout_read(&format!("{k}.preset.{slot}"))
                );
            }
        }
    }
    replyln!(
        "cpcc_caps={}\ncpcc_detected={}",
        caps(),
        detected(climate_ready)
    );
}

pub(in crate::ctl) fn climate_summary() -> (String, String) {
    (
        aa_state(aa_version() == "6.1" && p(schema::AA_CLIMATE.property) == "1"),
        view_state(
            &p(CP_VIEW),
            climate_state(p(schema::CP_CLIMATE.property) == "1", !live_session().is_empty()),
        )
        .into(),
    )
}

#[cfg(test)]
mod observed_display_tests {
    use super::*;

    const SESSION: &str = "v1;3;1;1;9;0;0;0;0;0;0;0;0;0;0;0;0;0;0;0";
    const LAYOUT: &str = "v1;3;1;1;0;0;0;0;1920;720;1;1;1;0;0;0;0;1;3;3;1;1;1";

    #[test]
    fn theme_local_ready_and_live_sync_are_independent() {
        let session = "v1;1;2;1;42503;3;0;1;1;1;1;-1;1;0;5;0;-1;0;0;0";
        let layout = "v1;1;2;1;17376;2;1;2;1920;720;292;110;2;1;1;1;0;1;7;7;1;1;11";
        let state = |s, l: &str| live_theme_state(s,session_mode(session,l,false),l);
        assert_eq!(session_mode(session,layout,false),"S2");
        assert_eq!(state("ready",layout),"no_offer");
        assert_eq!(state("guarded",layout),"guarded");
        assert_eq!(state("off",layout),"off");
        assert_eq!(state("ready",&layout.replace(";7;7;",";15;7;")),"no_sync");
        assert_eq!(state("ready",&layout.replace(";7;7;",";15;15;")),"ready");
        assert_eq!(state("ready",&layout.replace(";1;2;1;",";2;2;1;")),"ready");
        assert_eq!(state("ready",&layout.replace(";7;7;",";7;15;")),"ready");
    }

    fn sample(changes: &[(&str, &str)]) -> Option<DemoSession> {
        demo_snapshot(|key| {
            let value = changes.iter().find(|(k, _)| *k == key).map(|(_, v)| *v);
            Some(value.unwrap_or(match key {
                "sys.danpung.cpsess" => SESSION,
                "sys.danpung.cplayout" => LAYOUT,
                "sys.boot_completed" | "persist.danpung.cp.demo" | "sys.danpung.d.carplay" => "1",
                "sys.danpung.cptheme" => "v1;7;3;0;8;8;1",
                "sys.danpung.cpview" => "wide",
                _ => "",
            }).to_owned())
        })
    }

    #[test]
    fn demo_needs_an_active_full_wireless_s2_and_explicit_consent() {
        assert_eq!(parked_session(|| sample(&[]), || true), Some(3));
        assert_eq!(parked_session(|| sample(&[]), || false), None);
        assert!(demo_snapshot(|_| None).is_none());
        for (key, value) in [
            ("sys.boot_completed", "0"), ("persist.danpung.cp.demo", "0"),
            ("persist.danpung.cp.demo", ""), ("sys.danpung.d.carplay", "0"),
            (CP_VIEW, "pending"), (CP_VIEW, "split"), (CP_VIEW, "compact"),
            ("sys.danpung.cpc.guard", "1"), ("sys.danpung.cpstd.guard", "1"),
            ("sys.danpung.cptheme.guard", "1"),
            ("sys.danpung.cptheme", "v1;10;-1;0;-1;-1;0"),
        ] {
            assert!(sample(&[(key, value)]).is_none(), "{key}={value}");
        }
        for row in ["0;1;1", "10000;1;1", "03;1;1", "3;1;0", "3;3;1", "3;2;1"] {
            assert!(sample(&[("sys.danpung.cpsess", &SESSION.replacen("3;1;1", row, 1))]).is_none());
        }
        for layout in [
            LAYOUT.replace("1920", "1280"), LAYOUT.replace("720", "480"),
            LAYOUT.replace(";3;3;1;1;", ";3;1;1;0;"), LAYOUT.replace(";3;3;1;1;", ";3;0;0;0;"),
            LAYOUT.replacen("v1;3;1", "v1;2;1", 1),
        ] {
            assert!(sample(&[("sys.danpung.cplayout", &layout)]).is_none());
        }
    }

    #[test]
    fn demo_rechecks_session_and_power_after_park_query() {
        for change in [
            ("sys.danpung.accgen", "1".to_owned()),
            ("sys.danpung.cpsess", SESSION.replace(";9;", ";12;")),
            ("sys.danpung.cplayout", LAYOUT.replace("1920", "1280")),
            ("persist.danpung.cp.demo", "0".to_owned()),
        ] {
            let mut states = [sample(&[]), sample(&[(change.0, &change.1)])].into_iter();
            assert_eq!(parked_session(|| states.next().flatten(), || true), None);
        }
    }

    // 실제 로그의 행. 순서는 번호, 단계(1 시작, 2 재확인, 3 종료), 전송, 시작 시각이다.
    const LIVE: &str = "v1;1;2;1;42503;3;0;1;1;1;1;-1;1;0;5;0;-1;0;0;0";
    const ENDED: &str = "v1;1;3;1;44394;3;0;1;1;1;1;9;1;1;17;0;1;1;1;4";
    const THEME_ROW: &str = "v1;38826;3;0;45362;41371;5";
    const S2_SETUP: &str = "2 15 15 1 1 3 1 1 1 1 1 4 3 1";
    const S0_SETUP: &str = "2 15 0 0 0 2 0 2 1 1 0 0 0 0";

    #[test]
    fn ended_or_earlier_connections_are_not_current() {
        let live = |session: &str, theme: &str, link| session_live(session, theme, || link);
        assert!(live(LIVE, THEME_ROW, None));
        assert!(live(&LIVE.replacen("1;2;1", "1;1;1", 1), "", None));
        assert!(live(LIVE, THEME_ROW, Some((42275, -1))));
        assert!(!live("", THEME_ROW, None));
        assert!(!live(ENDED, THEME_ROW, Some((44212, 53618))));
        // DiPO가 다시 시작한 뒤 남은 행.
        assert!(!live(LIVE, "v1;60000;3;0;60100;60100;1", None));
        assert!(!live(LIVE, "v1;broken;3;0;1;1;1", None));
        // 연결 중에 둘 다 꺼서 종료 행이 없는 경우와, 그 뒤 새 연결이 시작된 경우.
        assert!(!live(LIVE, THEME_ROW, Some((42275, 90021))));
        assert!(!live(LIVE, THEME_ROW, Some((105101, -1))));
        // 지난 연결의 종료만 남아 있으면 이번 연결의 이력이 아직 쓰이지 않은 것이다.
        assert!(live(LIVE, THEME_ROW, Some((39000, 41000))));
        // cpsess의 시각은 약 27시간에서 멈춘다.
        let late = LIVE.replacen(";42503;", ";99999999;", 1);
        assert!(live(&late, THEME_ROW, Some((120_000_000, -1))));
        assert!(!live(&late, THEME_ROW, Some((120_000_000, 130_000_000))));
        // 유선 연결은 무선 기록과 비교하지 않는다.
        assert!(live(&LIVE.replacen("1;2;1", "1;2;0", 1), THEME_ROW, Some((44212, 53618))));
        for bad in ["v1;1;2;1", "v1;0;2;1;42503;3;0;1;1;1;1;-1;1;0;5;0;-1;0;0;0"] {
            assert!(!live(bad, THEME_ROW, None), "{bad}");
        }
    }

    #[test]
    fn setup_files_count_only_for_the_current_connection() {
        let state = |setup, streams, live, open: bool| setup_state(setup, streams, live, || open);
        let active = "2 3 1 1 0 0 0 0 0 0";
        assert_eq!(state(S2_SETUP, active, true, false), "active");
        assert_eq!(state(S2_SETUP, "2 0 0 0 0 0 0 0 0 0", true, false), "setup_only");
        assert_eq!(state(S0_SETUP, "", true, false), "not_ready");
        assert_eq!(state("2 0 0 1 0 3 0 4 1 1 0 0 0 0", "", true, false), "no_offer");
        for open in [false, true] {
            assert_eq!(state(S2_SETUP, active, false, open), "idle");
        }
        assert_eq!(state(S0_SETUP, "", false, true), "not_ready");
        assert_eq!(state(S0_SETUP, "", false, false), "idle");
        assert_eq!(state("", "", true, true), "idle");
    }

    #[test]
    fn only_current_cp_records_contribute_pixels() {
        let session = "v1;3;1;1;9;0;0;0;0;0;0;0;0;0;0;0;0;0;0;0";
        let info = "v1;3;1;1;0;0;0;0;1280;720;1;1;1;0;0;0;0;1;3;0;1;0;1";
        assert_eq!(cp_observation(session, info), Some(("wireless", 1280, 720)));
        assert_eq!(mode_live(session, info), "S0");
        for stale in [
            info.replacen("3;1;", "2;1;", 1),
            info.replacen("3;1;", "3;2;", 1),
        ] {
            assert_eq!(cp_observation(session, &stale), Some(("wireless", 0, 0)));
            assert_eq!(mode_live(session, &stale), "unknown");
        }
        assert_eq!(
            cp_observation(&session.replacen("3;1;1", "3;3;1", 1), info),
            None
        );
        assert_eq!(
            cp_observation(&session.replacen("3;1;1", "3;1;0", 1), info),
            Some(("usb", 1280, 720))
        );
        assert_eq!(cp_observation("v1;1;1", info), None);
    }
}
