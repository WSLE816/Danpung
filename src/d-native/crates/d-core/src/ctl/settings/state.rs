// SPDX-License-Identifier: GPL-3.0-or-later
use super::super::{dev_on, uptime};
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

// CpLayoutDiag가 같은 세션에 기록한 시작/재확인 및 SETUP 승인 비트를 읽는다.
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
fn climate_state(enabled: bool) -> &'static str {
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
    let setup = first(&dir.join("danpung-cpc.setup"));
    let parts: Vec<_> = setup.split_ascii_whitespace().collect();
    let ["2", off, en, ..] = parts.as_slice() else {
        return "idle";
    };
    if !digits(off, 8) || !digits(en, 8) {
        return "idle";
    }
    if parts.get(5) == Some(&"2") {
        return "not_ready";
    }
    if off.parse::<u32>().unwrap_or(0) & 1 == 0 {
        return "no_offer";
    }
    if en.parse::<u32>().unwrap_or(0) & 1 == 0 {
        return "not_ready";
    }
    let streams = first(&dir.join("danpung-cpc.streams"));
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
    let session = p("sys.danpung.cpsess");
    let info = p("sys.danpung.cplayout");
    // During a restart the two properties can refer to different connections.
    // Do not project a stale mode, screen or transport onto the new session.
    if session == p("sys.danpung.cpsess") {
        replyln!("cp_mode_live={}", mode_live(&session, &info));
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
        view_state(&view, theme_state(theme))
    );
    replyln!(
        "cp_climate_gate={}\ncp_climate_state={}",
        on(regular(&control("cpclimate.on"))),
        view_state(&view, climate_state(cp))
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
            climate_state(p(schema::CP_CLIMATE.property) == "1"),
        )
        .into(),
    )
}

#[cfg(test)]
mod observed_display_tests {
    use super::*;

    const SESSION: &str = "v1;3;1;1;9;0;0;0;0;0;0;0;0;0;0;0;0;0;0;0";
    const LAYOUT: &str = "v1;3;1;1;0;0;0;0;1920;720;1;1;1;0;0;0;0;1;3;3;1;1;1";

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
