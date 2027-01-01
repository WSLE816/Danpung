// SPDX-License-Identifier: GPL-3.0-or-later
//! Developer-only, volatile projection experiments. No place names in properties or argv.
use super::{dev_on, ev, prop};
use crate::{
    climate::{identity::Identities, platform},
    hub,
    prop::set,
    startup,
};
use std::{
    fmt::Write as _,
    io::{self, Read, Write},
    os::{
        linux::net::SocketAddrExt,
        unix::net::{SocketAddr, UnixListener, UnixStream},
    },
    time::{Duration, Instant},
};

const AAEV: &str = "sys.danpung.aaev";
const RADIO: &str = "sys.danpung.aaradio";
const ENERGY: &str = "sys.danpung.aaenergy";
const HUD_FORK: &str = "sys.danpung.hudfork";
const COMPACT: &str = "sys.danpung.aa240";
const MODE: &str = "sys.danpung.lab";
const KEY: &str = "sys.danpung.key";
const DEST: &str = "sys.danpung.dest";
const RESULT: &str = "sys.danpung.dres";
// Keep the last dispatch per transport for USB diagnosis, even after the next lookup.
// These labels never carry the station, its token, or the delivery URI.
const AA_LAST: &str = "sys.danpung.adel";
const CP_LAST: &str = "sys.danpung.cdel";
pub(super) const STEP: &str = "sys.danpung.evp";
pub(super) const QUERY: &str = "sys.danpung.qres";
const PICK: &str = "sys.danpung.pick";
const WATCH: &str = "sys.danpung.near";
const DELAY: Duration = Duration::from_secs(10);

pub(super) fn valid(args: &[&str]) -> bool {
    match args {
        ["hudfork" | "aaev" | "aa240" | "energy", "0" | "1"]
        | ["radio", "0" | "1" | "2"]
        | ["mode", "0" | "1" | "3" | "5" | "6" | "7" | "9" | "10"]
        | ["inspect" | "status" | "search" | "clear" | "settings" | "test" | "stop"
        | "cancel"] => true,
        ["lookup" | "route", id] | ["mode", "4", id] => {
            id.len() == 32 && id.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        }
        ["send", app, token] if delivery(app).is_some() => {
            token.len() == 16 && token.bytes().all(|b| b.is_ascii_hexdigit())
        }
        _ => false,
    }
}

// Projected inputs must not lose their timeout cleanup to a simultaneous USB job.
// Only this workflow holds the lock and no operation holds it across a timer.
fn exclusive() -> io::Result<std::fs::File> {
    use std::os::unix::fs::OpenOptionsExt;
    let file = std::fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .custom_flags(super::NOFOLLOW)
        .open(super::runfile("lab.lock"))?;
    file.lock()?;
    Ok(file)
}

// Retain the guard until the caller has changed development mode. Every
// caller of run() rechecks dev_on() under this same lock before arming.
pub(crate) fn reset() -> io::Result<std::fs::File> {
    let lock = exclusive()?;
    for k in [DEST, WATCH, PICK, MODE, AAEV, ENERGY, RADIO, HUD_FORK, COMPACT, KEY, RESULT, AA_LAST, CP_LAST, STEP, QUERY] {
        if !prop(k).is_empty() {
            set(k, "")?;
        }
    }
    ev::clear_cached()?;
    Ok(lock)
}

fn nonce() -> io::Result<String> {
    let mut bytes = [0; 8];
    std::fs::File::open("/dev/urandom")?.read_exact(&mut bytes)?;
    Ok(hex(&bytes))
}

fn hex(b: &[u8]) -> String {
    let mut out = String::with_capacity(b.len() * 2);
    for v in b {
        let _ = write!(out, "{v:02x}");
    }
    out
}

fn selection(v: &str) -> Option<String> {
    if v.trim().is_empty() || v.len() > 160 || v.chars().any(char::is_control) {
        return None;
    }
    // This is a stale selection check. Authentication is by socket peer and process.
    Some(hex(&d_common::sha256(v.as_bytes())[..8]))
}

fn step() -> u8 {
    prop(STEP).parse::<u8>().ok().filter(|s| *s <= 13).unwrap_or(0)
}

// USB records only a bounded stage and a fixed label. In particular, do not
// reuse inspect(), which is private to the local manager and contains a place.
fn outcome(raw: &str) -> &str {
    match raw {
        "ok" | "blocked" | "expired" | "timeout" | "no_station" | "no_route" | "unsupported"
        | "unavailable" | "cancelled" | "sent" | "failed" | "stale" | "unknown"
        | "aa_off" | "aa_reconnect" | "aa_register" | "aa_owner" | "aa_classic" | "aa_not_open" | "cp_session"
        | "no_session" | "waiting" | "park" => raw,
        _ => "-",
    }
}

pub(in crate::ctl) fn diagnostics(out: &mut String) {
    let m = prop(MODE);
    let m = if m == "4" || valid(&["mode", &m]) { m.as_str() } else { "0" };
    let key=prop(KEY);
    if key_report(&key) {
        let _ = writeln!(out, "lab_key={key}");
    }
    let _ = writeln!(out, "lab_mode={m}\nlab_step={}\nlab_query={}\nlab_delivery={}",
        step(), outcome(&prop(QUERY)), outcome(&prop(RESULT)));
    let _ = writeln!(out, "lab_aaev={}\nlab_last_aa={}\nlab_last_cp={}",
        u8::from(prop(AAEV) == "1"), outcome(&prop(AA_LAST)), outcome(&prop(CP_LAST)));
}

pub(super) fn summary() {
    let radio = match prop(RADIO).as_str() {"1"=>1,"2"=>2,_=>0};
    replyln!("lab_radio={radio}");
    replyln!("lab_hudfork={}", (prop(HUD_FORK) == "1") as u8);
    replyln!("lab_aa240={}", (prop(COMPACT) == "1" && dev_on()) as u8);
    replyln!("lab_energy={}", (prop(ENERGY) == "1" && dev_on() && ev::installed()) as u8);
    replyln!("lab_aaev={}", (prop(AAEV) == "1") as u8);
    let mode = prop(MODE);
    let event = prop(KEY);
    replyln!(
        "lab_mode={}",
        if mode == "4" || valid(&["mode", &mode]) { &mode } else { "0" }
    );
    if event.is_empty() || key_report(&event) {
        replyln!("lab_key={event}");
    }
    replyln!("lab_step={}", step());
    let query = prop(QUERY);
    if query.bytes().all(|v| v.is_ascii_lowercase() || v == b'_') {
        replyln!("lab_query={query}");
    }
    let status = prop(RESULT);
    if status.bytes().all(|v| v.is_ascii_lowercase() || v == b'_') {
        replyln!("lab_delivery={status}");
    }
    replyln!("lab_wait={}", (!prop(WATCH).is_empty()) as u8);
}

fn inspect() {
    summary();
    if let Some(place) = ev::peek_station() {
        if let Some(token) = selection(&place) {
            if let Some(left) = ev::remaining() {
                replyln!(
                    "lab_station={}\nlab_token={token}\nlab_ttl={}",
                    hex(place.as_bytes()),
                    left.as_secs()
                );
            }
        }
    }
}

// Log and inspect only the exact non-identifying event produced by map_actions.
// Neither Android properties nor log tags establish the format on their own.
pub(crate) fn key_report(s: &str) -> bool {
    let mut parts = s.split(',');
    matches!(parts.next(), Some("aa" | "cp"))
        && matches!(parts.next(), Some("223" | "224" | "243"))
        && matches!(parts.next(), Some("down" | "up"))
        && parts.next().is_some_and(|n| {
            (1..=8).contains(&n.len()) && n.bytes().all(|b| b.is_ascii_digit())
                && n.parse::<u32>().is_ok_and(|v| v <= 0xff_ffff)
        })
        && matches!(parts.next(), Some("input" | "blocked" | "hold" | "unsupported" | "reconnect"
            | "rotate" | "click" | "unbound" | "partial" | "failed"
            | "mapin" | "mapout" | "mapnone" | "mapbusy"
            | "select" | "near" | "cancel" | "home" | "back" | "vertical" | "horizontal"))
        && parts.next().is_none()
}

fn event_near(s: &str) -> bool {
    key_report(s) && s.ends_with(",near") && s.contains(",243,up,")
}

fn picked(id: &str, event: &str) -> bool {
    event
        .split_once(':')
        .is_some_and(|(token, body)| !token.is_empty() && token == id && event_near(body))
}

fn wait_near(receiver: &str) -> i32 {
    let Ok(id) = nonce() else { return 1 };
    let cycle = hub::power_cycle();
    {
        let Ok(_lock) = exclusive() else {
            return 1;
        };
        if !dev_on()
            || !power_ok(cycle)
            || replace_delivery("")
                .and_then(|_| ev::clear_cached())
                .and_then(|_| set(RESULT, ""))
                .and_then(|_| set(QUERY, ""))
                .and_then(|_| set(STEP, ""))
                .and_then(|_| set(PICK, ""))
                .and_then(|_| set(KEY, ""))
                .and_then(|_| set(WATCH, &id))
                .and_then(|_| set(MODE, "4"))
                .is_err()
        {
            if prop(WATCH) == id {
                let _ = set(WATCH, "");
            }
            return 1;
        }
    }
    let start = Instant::now();
    // Bound the background lifetime even when the manager is hidden or restarted.
    let mut clicked = false;
    while start.elapsed() < Duration::from_secs(90) {
        if prop(WATCH) != id {
            return 1;
        }
        if prop(MODE) != "4" || !dev_on() || !power_ok(cycle) {
            break;
        }
        if picked(&id, &prop(PICK)) {
            clicked = true;
            break;
        }
        std::thread::sleep(Duration::from_millis(150));
    }
    let parked = clicked && startup::parked();
    let Ok(_lock) = exclusive() else {
        return 1;
    };
    if prop(WATCH) != id || prop(MODE) != "4" {
        replyln!("lab_result=cancelled");
        return 1;
    }
    if set(WATCH, "").and_then(|_| set(MODE, "0")).is_err() {
        return 1;
    }
    if parked && dev_on() && power_ok(cycle) && replace_delivery("").is_ok() {
        return ev::run("lookup", receiver);
    }
    let reason = if clicked { "blocked" } else { "expired" };
    let _ = set(QUERY, reason);
    replyln!("lab_result={reason}");
    1
}

fn power_ok(cycle: Option<i32>) -> bool {
    hub::power_state() == Some(false) && cycle == hub::power_cycle()
}

fn answer(stream: &mut UnixStream) -> io::Result<String> {
    let deadline = Instant::now() + Duration::from_secs(2);
    let mut bytes = Vec::new();
    while bytes.len() < 20 {
        stream.set_read_timeout(Some(
            deadline
                .checked_duration_since(Instant::now())
                .ok_or(io::ErrorKind::TimedOut)?,
        ))?;
        let mut one = [0u8];
        stream.read_exact(&mut one)?;
        if one[0] == b'\n' {
            return Ok(String::from_utf8(bytes).unwrap_or_default());
        }
        if !one[0].is_ascii_lowercase() {
            break;
        }
        bytes.push(one[0]);
    }
    Err(io::ErrorKind::InvalidData.into())
}

fn result(line: &str) -> &'static str {
    match line {
        "sent" => "sent",
        "unsupported" => "unsupported",
        "stale" => "stale",
        "failed" => "failed",
        _ => "unknown",
    }
}

fn hello(target: &str, response: &str) -> Result<(), &'static str> {
    match (target, response) {
        ("aa" | "cp", "ready") => Ok(()),
        ("aa", "notready") => Err("aa_reconnect"),
        ("aa", "disabled") => Err("aa_off"),
        ("aa", "register") => Err("aa_register"),
        ("aa", "owner") => Err("aa_owner"),
        ("aa", "classic") => Err("aa_classic"),
        ("aa", "notopen") => Err("aa_not_open"),
        ("cp", "nosession") => Err("cp_session"),
        (_, "unsupported") => Err("unsupported"),
        _ => Err("stale"),
    }
}

fn remember(target: &str, label: &str) {
    let _ = set(if target == "aa" { AA_LAST } else { CP_LAST }, outcome(label));
}

// All replacements and cancellations are serialized by exclusive().
// An old dispatch returning later must not overwrite a newer receipt.
fn replace_delivery(lease: &str) -> io::Result<()> {
    let old = prop(DEST);
    set(DEST, lease)?;
    if let Some((target @ ("aa" | "cp"), _)) = old.split_once('.') {
        remember(target, "cancelled");
    }
    Ok(())
}

// Only a fixed opcode and hex-encoded name cross the verified socket.
// The UI cannot supply a scheme or select an arbitrary receiver.
fn delivery(app: &str) -> Option<(&'static str, &'static str)> {
    Some(match app {
        "aa" => ("aa", "go"),
        "cp" => ("cp", "go"),
        "google" => ("cp", "gg"),
        "naver" => ("cp", "nm"),
        "kakao" => ("cp", "kk"),
        _ => return None,
    })
}

fn connect(
    listener: UnixListener,
    (target, opcode): (&str, &str),
    lease: &str,
    place: &str,
    armed: Instant,
    cycle: Option<i32>,
) -> io::Result<&'static str> {
    let package = match target {
        "aa" => "com.google.android.projection.sink",
        "cp" => "com.daudio.app.dipo",
        _ => return Ok("unsupported"),
    };
    let ids = Identities::new();
    let (mut stream, cred, start) = loop {
        if prop(DEST) != lease || !power_ok(cycle) {
            return Ok("cancelled");
        }
        if armed.elapsed() > Duration::from_secs(4) {
            return Ok("no_session");
        }
        match platform::accept(&listener) {
            Ok((stream, cred)) => {
                if let Ok(start) = ids.verify_app(cred, package) {
                    break (stream, cred, start);
                }
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => (),
            Err(e) => return Err(e),
        }
        std::thread::sleep(Duration::from_millis(50));
    };
    drop(listener);
    stream.set_nonblocking(false)?;
    stream.set_write_timeout(Some(Duration::from_millis(500)))?;
    if let Err(code) = hello(target, &answer(&mut stream)?) {
        return Ok(code);
    }
    while armed.elapsed() < DELAY {
        if prop(DEST) != lease || !power_ok(cycle) || !dev_on() {
            return Ok("cancelled");
        }
        std::thread::sleep(Duration::from_millis(100));
    }
    // Do not re-open a connection if a phone or app was replaced. No automatic retries.
    if !startup::parked() {
        return Ok("park");
    }
    let Ok(_lock) = exclusive() else {
        return Ok("busy");
    };
    if !dev_on()
        || prop(DEST) != lease
        || !power_ok(cycle)
        || armed.elapsed() > DELAY + Duration::from_secs(3)
        || ids.verify_app(cred, package).ok() != Some(start)
        || ev::peek_station().as_deref() != Some(place)
    {
        return Ok("stale");
    }
    if ev::cached_station().as_deref() != Some(place) || !power_ok(cycle) {
        return Ok("stale");
    }
    stream.write_all(format!("{opcode} {}\n", hex(place.as_bytes())).as_bytes())?;
    // Keep cancellation serialized with the final write and the bounded reply.
    // Transport acknowledgement does not imply that the phone accepted a route.
    let ack = answer(&mut stream).map(|v| result(&v)).unwrap_or("unknown");
    set(DEST, "")?;
    set(RESULT, ack)?;
    remember(target, ack);
    Ok(ack)
}

fn send(app: &str, token: &str) -> io::Result<&'static str> {
    let Some(route @ (target, _)) = delivery(app) else { return Ok("unsupported") };
    let armed = Instant::now();
    let cycle = hub::power_cycle();
    if !power_ok(cycle) || !startup::parked() {
        return Ok("park");
    }
    let lease = format!("{target}.{}", nonce()?);
    let addr = SocketAddr::from_abstract_name(format!("dp105.{lease}").as_bytes())?;
    let listener = UnixListener::bind_addr(&addr)?;
    listener.set_nonblocking(true)?;
    let Ok(_lock) = exclusive() else {
        return Ok("busy");
    };
    let Some(place) = ev::station_for_delay(DELAY) else {
        return Ok("expired");
    };
    if !dev_on() || !power_ok(cycle) || selection(&place).as_deref() != Some(token) {
        return Ok("stale");
    }
    if target == "aa" && prop(AAEV) != "1" {
        remember(target, "aa_off");
        return Ok("aa_off");
    }
    replace_delivery(&lease)?;
    if let Err(error) = set(RESULT, "waiting") {
        let _ = set(DEST, "");
        return Err(error);
    }
    drop(_lock);
    let reply = connect(listener, route, &lease, &place, armed, cycle).unwrap_or("failed");
    if let Ok(_lock) = exclusive() {
        if prop(DEST) == lease {
            set(DEST, "")?;
            set(RESULT, reply)?;
            remember(target, reply);
        }
    }
    Ok(reply)
}

// Keep ordinary projection experiments available to combustion and
// hybrid vehicles. Only cleanup can cross from a former EV session.
fn needs_ev(args: &[&str]) -> bool {
    !matches!(args, ["inspect" | "cancel" | "clear"] | ["mode", "0" | "1" | "3" | "5" | "6" | "7" | "9" | "10"] | ["aaev" | "energy", "0"] | ["radio", "0" | "1" | "2"] | ["hudfork" | "aa240", "0" | "1"])
}

pub(super) fn run(args: &[&str]) -> i32 {
    if needs_ev(args) && !ev::installed() {
        replyln!("lab_result=unsupported");
        return 1;
    }
    let code = match args {
        ["inspect"] => "ok",
        ["send", target, token] => send(target, token).unwrap_or("failed"),
        ["mode", "4", receiver] => return wait_near(receiver),
        _ => {
            let Ok(_lock) = exclusive() else {
                return super::refuse("다른 작업이 진행 중입니다.");
            };
            if !dev_on() {
                return 1;
            }
            match args {
                ["hudfork", v] => if set(HUD_FORK, v).is_ok() { "ok" } else { "failed" },
                [test @ ("aa240" | "energy" | "radio"), v] => {
                    let key = match *test {"aa240" => COMPACT, "energy" => ENERGY, _ => RADIO};
                    if set(key, v).is_ok() && prop(key) == *v { "ok" } else { "failed" }
                }
                ["aaev", v] => {
                    let cancel = if prop(DEST).starts_with("aa.") {
                        replace_delivery("").and_then(|_| set(RESULT, "cancelled"))
                    } else if prop(RESULT).starts_with("aa_") {
                        // The previous error is still in the USB receipt. Do not
                        // show it as a live connection requirement on re-enable.
                        set(RESULT, "")
                    } else {
                        Ok(())
                    };
                    if cancel.and_then(|_| set(AAEV, v)).is_ok() {
                        "ok"
                    } else {
                        "failed"
                    }
                }
                ["mode", v] => {
                    if set(WATCH, "")
                        .and_then(|_| set(KEY, ""))
                        .and_then(|_| set(MODE, v))
                        .is_ok()
                    {
                        "ok"
                    } else {
                        "failed"
                    }
                }
                ["clear" | "cancel"] => {
                    if prop(MODE) == "4" && set(MODE, "0").is_err() {
                        return 1;
                    }
                    if args[0] == "cancel" && prop(DEST).is_empty() && prop(WATCH).is_empty() {
                        replyln!("lab_result=idle");
                        return 0;
                    }
                    if replace_delivery("")
                        .and_then(|_| set(WATCH, ""))
                        .and_then(|_| set(RESULT, "cancelled"))
                        .is_err()
                    {
                        return 1;
                    }
                    if args[0] == "clear" {
                        return ev::run("clear", "");
                    }
                    "cancelled"
                }
                [op @ ("lookup" | "route"), receiver] => {
                    if prop(MODE) == "4" && set(MODE, "0").is_err() {
                        return 1;
                    }
                    if replace_delivery("")
                        .and_then(|_| set(RESULT, ""))
                        .and_then(|_| set(WATCH, ""))
                        .is_err()
                    {
                        return 1;
                    }
                    return ev::run(op, receiver);
                }
                [op] if valid(args) => return ev::run(op, ""),
                _ => return 1,
            }
        }
    };
    replyln!("lab_result={code}");
    inspect();
    (!matches!(code, "ok" | "sent" | "cancelled")) as i32
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn diagnostic_labels_exclude_private_fields() {
        assert_eq!(outcome("no_station"), "no_station");
        for value in ["", "fakehouse", "geo:0,0", "0123456789abcdef", "ok\nmore"] {
            assert_eq!(outcome(value), "-");
        }
    }

    #[test]
    fn isolated_scenarios() {
        for transport in ["aalead", "cplead"] {
            for ms in ["0", "40", "60", "80", "100", "120", "", "-1", "080", "100ms"] {
                assert!(!valid(&[transport, ms]));
            }
            assert!(!valid(&[transport, "80", "0"]) && !valid(&[transport]));
        }
        assert!(valid(&["aa240","0"]) && valid(&["aa240","1"]));
        assert!(!needs_ev(&["aa240","1"]) && !valid(&["aa240","2"]) && !valid(&["aa240"]));
        for mode in ["0","1","2"]{
            assert!(valid(&["radio",mode]) && !needs_ev(&["radio",mode]));
        }
        assert!(!valid(&["radio","3"]));
        assert!(valid(&["energy","1"]) && needs_ev(&["energy","1"]));
        assert!(valid(&["energy","0"]) && !needs_ev(&["energy","0"]));
        assert!(!valid(&["energy","2"]) && !valid(&["energy","1","aaev"]));
        assert!(valid(&["hudfork","1"]) && valid(&["hudfork","0"]));
        assert!(!needs_ev(&["hudfork","1"]) && !valid(&["hudfork","2"]));
        let id = "abcd0123456789abcdef0123456789ab";
        assert!(valid(&["mode", "0"]) && valid(&["mode", "4", id]));
        assert!(valid(&["mode","10"]) && !needs_ev(&["mode","10"]));
        assert!(key_report("cp,223,down,1,mapin") && key_report("cp,224,down,2,mapout"));
        assert!(!key_report("cp,223,down,1,mapin,untrusted"));
        assert!(valid(&["lookup", id]) && !valid(&["lookup", &id[1..]]));
        assert!(valid(&["route", id]) && needs_ev(&["route",id]));
        assert!(!valid(&["lookup", &id.to_uppercase()]) && !valid(&["lookup", &" ".repeat(32)]));
        for bad in [
            &["mode", "11"][..],
            &["mode", "09"],
            &["mode", "2"],
            &["mode", "8"],
            &["mode", "4"],
            &["lookup"],
            &["route"],
            &["route", "1"],
            &["mode", "3", id],
            &["mode", "-1"],
            &["send", "aa"],
            &["send", "cp", "fake"],
            &["test", "force"],
            &["wait", "1"],
        ] {
            assert!(!valid(bad));
        }
        for mode in ["0","1","3","5","6","7","9"] {
            assert!(valid(&["mode", mode]) && !needs_ev(&["mode", mode]));
        }
        for cmd in [&["mode","4",id][..], &["aaev","1"], &["send","aa","0123456789abcdef"],
                    &["status"], &["lookup",id], &["search"], &["settings"], &["test"]] {
            assert!(needs_ev(cmd));
        }
        let name = "도심 충전소";
        let ticket = selection(name).unwrap();
        for app in ["aa", "cp", "google", "naver", "kakao"] {
            let cmd=["send",app,&ticket];
            assert!(valid(&cmd) && needs_ev(&cmd));
        }
        for app in ["Kakao", "gg", "maps://", "", "cp path"] {
            assert!(!valid(&["send",app,&ticket]));
        }
        assert_ne!(selection("다른 충전소"), Some(ticket));
        assert!(selection("\na").is_none() && selection(&"a".repeat(161)).is_none());
        assert_eq!(DELAY.as_secs(), 10);
        assert!(event_near("aa,243,up,92,near"));
        assert!(picked("id", "id:aa,243,up,92,near"));
        assert!(!picked("new", "old:aa,243,up,92,near"));
        assert!(!picked("", ":aa,243,up,92,near"));
        for s in [
            "cp,223,down,42,near",
            "aa,243,down,1,pass",
            "cp,243,up,,near",
            "aa,243,up,2,near,extra",
        ] {
            assert!(!event_near(s));
        }
    }

    #[test]
    fn channel_setup_is_distinct_from_delivery() {
        for (target, msg, status) in [
            ("aa", "notready", "aa_reconnect"),
            ("aa", "disabled", "aa_off"),
            ("aa", "register", "aa_register"),
            ("aa", "owner", "aa_owner"),
            ("aa", "classic", "aa_classic"),
            ("aa", "notopen", "aa_not_open"),
            ("cp", "nosession", "cp_session"),
            ("aa", "nosession", "stale"),
            ("cp", "notopen", "stale"),
            ("aa", "sent", "stale"),
        ] {
            assert_eq!(hello(target, msg), Err(status));
            assert_eq!(outcome(status), status);
        }
        assert_eq!(hello("cp", "ready"), Ok(()));
        assert_eq!(hello("aa", "ready"), Ok(()));
        assert_eq!(outcome("aa_off"), "aa_off");
        assert_eq!(outcome("aa_off\nname=place"), "-");
    }

    #[test]
    fn only_acknowledged_dispatch_is_sent() {
        let (mut a, mut b) = UnixStream::pair().unwrap();
        a.write_all(b"ready\nsent\nunsupported\nstale\nbroken\n")
            .unwrap();
        assert_eq!(answer(&mut b).unwrap(), "ready");
        for s in ["sent", "unsupported", "stale", "unknown"] {
            assert_eq!(result(&answer(&mut b).unwrap()), s);
        }
    }
}
