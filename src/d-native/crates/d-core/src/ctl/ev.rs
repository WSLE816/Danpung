// SPDX-License-Identifier: GPL-3.0-or-later
//! Developer-only OEM observations. The stock navigator owns the destination
//! and conditioning lifecycle. We never invent charger types or route data.
use super::*;
use crate::hub;
use std::io::{Read, Write};
use std::time::Duration;

const TTL: i64 = 120;
const LIMIT: usize = 160;
const INVALID: io::ErrorKind = io::ErrorKind::InvalidData;

pub(crate) fn vehicle(product: &str, active: &str) -> bool {
    let Some([head, ..]) = d_common::firmware::domestic(product) else {
        return false;
    };
    platform::tier_for(product, active, false) == "verified"
        && matches!(
            head,
            "NEEV" | "ECOHMC" | "CEEV" | "ECOHMCSE" | "CVEV" | "ECOKMC"
        )
}
pub(crate) const JAR: &str = "DEvBinder.jar";

// The archive is universal. Only a supported EV with the staged component
// may expose the feature. Capability must not depend on READY, P or HVAC.
pub(super) fn installed() -> bool {
    vehicle(&prop("ro.build.product"), &model())
        && crate::climate::platform::BinderChild::ev_available()
}

// Projection processes cannot read the manager's private files. This hint
// suppresses the optional worker and AA service. It grants no DCore command.
pub(crate) fn announce() {
    let _ = crate::prop::set("sys.danpung.evm", if installed() { "1" } else { "0" });
}

fn enabled() -> bool {
    dev_on()
        && hub::power_state() == Some(false)
        && installed()
        && ["D.off", "D.off.safemode", "DCore.off"].iter().all(|entry| {
            matches!(fs::symlink_metadata(path(CONF).join(entry)), Err(e) if e.kind() == io::ErrorKind::NotFound)
        })
}
fn station_name(s: &str) -> Option<&str> {
    (!s.is_empty()
        && s.len() <= LIMIT
        && s.chars().any(char::is_alphanumeric)
        && !s.chars().any(|c| {
            c.is_control()
                || matches!(c, '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}' | '\u{feff}')
        }))
    .then_some(s.trim())
}

// /dev is tmpfs on Gen5W. Keep station names out of settings, logs and the
// USB archive. The lock covers cache access only, never a remote Binder call.
fn locked<T>(f: impl FnOnce(&Path) -> io::Result<T>) -> io::Result<T> {
    let dir = path("/dev/.danpung-ev");
    private_dir(&dir, 0o700)?;
    let lock = fs::OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(false)
        .custom_flags(NOFOLLOW)
        .mode(0o600)
        .open(dir.join("lock"))?;
    lock.try_lock()?;
    f(&dir.join("station"))
}
fn decode<'a>(s: &'a str, now: i64, scope: &str) -> Option<(&'a str, Duration)> {
    let (owner, s) = s.split_once('\n')?;
    if scope.is_empty() || owner != scope {
        return None;
    }
    let (at, name) = s.split_once('\n')?;
    let at = at.parse().ok()?;
    let age = now.checked_sub(at)?;
    if at <= 0 || !(0..TTL).contains(&age) {
        return None;
    }
    Some((
        station_name(name)?,
        Duration::from_secs(TTL.saturating_sub(age) as u64),
    ))
}
fn fetch(p: &Path, now: i64, scope: &str, take: bool) -> io::Result<Option<(String, Duration)>> {
    let Some(text) = read_app_record(p, LIMIT + 80) else {
        return Ok(None);
    };
    if text.starts_with("pending ") {
        return Ok(None);
    }
    let name = decode(&text, now, scope);
    if take || name.is_none() {
        remove(p)?;
    }
    Ok(name.map(|(v, left)| (v.to_owned(), left)))
}
fn read_cache(take: bool) -> Option<(String, Duration)> {
    if !path("/dev/.danpung-ev/station").is_file() {
        return None;
    }
    let owner = if enabled() {
        hub::station_scope()
    } else {
        None
    };
    locked(|p| fetch(p, uptime(), owner.as_deref().unwrap_or(""), take))
        .ok()
        .flatten()
}
pub(crate) fn remaining() -> Option<Duration> {
    read_cache(false).map(|v| v.1)
}
pub(super) fn station_for_delay(delay: Duration) -> Option<String> {
    read_cache(false).and_then(|record| enough_time(record, delay))
}
fn enough_time((name, left): (String, Duration), delay: Duration) -> Option<String> {
    (left > delay).then_some(name)
}
pub(super) fn peek_station() -> Option<String> {
    read_cache(false).map(|v| v.0)
}
pub(super) fn cached_station() -> Option<String> {
    let place = read_cache(true)?.0;
    let _ = hub::watch_station();
    Some(place)
}
pub(crate) fn clear_cached() -> io::Result<()> {
    if !path("/dev/.danpung-ev").try_exists()? {
        return Ok(());
    }
    locked(remove)
}

fn integer(input: &mut impl Read) -> io::Result<i32> {
    let mut bytes = [0; 4];
    input.read_exact(&mut bytes)?;
    Ok(i32::from_be_bytes(bytes))
}
fn binary(n: i32) -> i32 {
    if matches!(n, 0 | 1) {
        n
    } else {
        -1
    }
}
struct Status {
    soc: i32,
    range: i32,
    ready: i32,
    setting: i32,
    indicator: i32,
    gear_p: i32,
    parked: bool,
}

impl Status {
    fn read(input: &mut impl Read) -> io::Result<Option<Self>> {
        if integer(input)? != 0x44455631 {
            return Err(INVALID.into());
        }
        match integer(input)? {
            0 => return Ok(None),
            1 => (),
            _ => return Err(INVALID.into()),
        }
        let pct = f32::from_bits(integer(input)? as u32);
        let range = integer(input)?;
        let ready = binary(integer(input)?);
        let setting = match integer(input)? {
            1 => 0,
            2 => 1,
            _ => -1,
        };
        let indicator = binary(integer(input)?);
        let mut safety = [-1; 5];
        for value in &mut safety {
            *value = integer(input)?;
        }
        Ok(Some(Self {
            soc: if (0.0..=100.0).contains(&pct) {
                pct.round() as i32
            } else {
                -1
            },
            range: if (0..2000).contains(&range) {
                range
            } else {
                -1
            },
            ready,
            setting,
            indicator,
            // P, zero speed, rear camera off, reverse off, no regulation.
            gear_p: binary(safety[0]),
            parked: d_climate_wire::ev_parked(&safety),
        }))
    }

    fn action(&self, name: &str) -> Result<u8, &'static str> {
        match name {
            "status" => Err("ok"),
            "stop" => Err("oem_owned"),
            "test" if self.indicator == 1 => Err("active"),
            _ if !self.parked => Err("blocked"),
            "test" if (self.ready, self.setting, self.indicator) == (1, 1, 0) => Ok(2),
            "lookup" => Ok(1),
            "route" => Ok(4),
            "search" => Ok(2),
            "settings" => Ok(3),
            _ => Err("blocked"),
        }
    }
}

fn label(input: &mut impl Read) -> io::Result<String> {
    let n = integer(input)? as usize;
    let mut buf = [0; LIMIT];
    let bytes = buf.get_mut(..n).ok_or(INVALID)?;
    input.read_exact(bytes)?;
    Ok(std::str::from_utf8(bytes).map_err(|_| INVALID)?.to_owned())
}
fn station(input: &mut impl Read) -> io::Result<(String, i32, i32)> {
    let distance = f32::from_bits(integer(input)? as u32);
    let unit = integer(input)?;
    let name = label(input)?;
    let name = station_name(&name).ok_or(INVALID)?;
    let address = label(input)?;
    let query = match station_name(&address) {
        Some(address) if !name.contains(address) => format!("{address} {name}"),
        _ => name.to_owned(),
    };
    if !(0.0..=1_000_000.0).contains(&distance) || unit < 0 {
        return Err(INVALID.into());
    }
    if query.len() > LIMIT {
        return Err(INVALID.into());
    }
    Ok((query, distance.round() as i32, unit))
}

// Voice navigation's live destination reply is independent of nearest-GIS.
// It has no reliable EV type, coordinates or distance unit. Use only its
// explicit active-destination flag and text, after an operator request.
fn active_destination(input: &mut impl Read) -> io::Result<String> {
    if integer(input)? != 1 {
        return Err(INVALID.into());
    }
    let name = label(input)?;
    let address = label(input)?;
    let name = (!name.trim().is_empty()).then(|| station_name(&name).ok_or(INVALID)).transpose()?;
    let address = (!address.trim().is_empty()).then(|| station_name(&address).ok_or(INVALID)).transpose()?;
    match (name,address) {
        (Some(name),Some(address)) if !name.contains(address) => {
            let query=format!("{address} {name}");
            if query.len()>LIMIT {return Err(INVALID.into());}
            Ok(query)
        }
        (Some(name),_) => Ok(name.to_owned()),
        (None,Some(address)) => Ok(address.to_owned()),
        _ => Err(INVALID.into()),
    }
}

// ActivityManager reports its own launch result. A queued/cancelled
// switch or a rejected screen must never be reported as an opened screen.
fn settings_result(result: i32) -> &'static str {
    match result {
        0 | 2 | 3 => "opened", // success, task to front, delivered to top
        _ => "blocked",
    }
}

#[cfg(target_os = "linux")]
mod reply;

#[cfg(target_os = "linux")]
fn query(operation: &str, ticket: &str, receiver: &str, step: &mut u8) -> io::Result<&'static str> {
    let scope = hub::station_scope();
    *step = 3;
    let (_child, mut stream) = crate::climate::platform::BinderChild::spawn_ev()?;
    stream.set_nonblocking(false)?;
    stream.set_read_timeout(Some(Duration::from_secs(4)))?;
    stream.set_write_timeout(Some(Duration::from_secs(1)))?;
    *step = 4;
    let Some(status) = Status::read(&mut stream)? else {
        return Ok("unsupported");
    };
    if !status.parked {
        clear_cached()?;
    }
    replyln!("ev_supported=1\nev_soc={}\nev_range={}\nev_ready={}\nev_setting={}\nev_indicator={}\nev_gear_p={}\nev_parked={}",
        status.soc, status.range, status.ready, status.setting, status.indicator, status.gear_p, u8::from(status.parked));
    *step = 5;
    let action = match status.action(operation) {
        Ok(value) => value,
        Err(reason) => return Ok(reason),
    };
    let Some(scope) = scope else {
        return Ok("blocked");
    };
    let unchanged = || enabled() && hub::station_scope().as_ref() == Some(&scope);
    if !unchanged() {
        return Ok("blocked");
    }
    let callback = if matches!(action, 1 | 4) {
        *step = 13;
        Some((reply::listen(receiver)?, hub::clock_ms().ok_or(INVALID)?))
    } else {
        None
    };
    *step = 6;
    if !unchanged() {
        return Ok("blocked");
    }
    stream.write_all(&[action])?;
    let outcome = integer(&mut stream)?;
    if outcome == d_climate_wire::EV_BLOCKED {
        // perform() already cleans up the pending ticket for this lookup.
        return Ok("blocked");
    }
    if !unchanged() {
        return Ok("blocked");
    }
    match (action, outcome) {
        (3, result) => return Ok(settings_result(result)),
        (2, 1) => return Ok(if operation == "test" { "choose_dc" } else { "opened" }),
        (1, d_climate_wire::EV_NEAREST) | (4, d_climate_wire::EV_ROUTE) => (),
        _ => return Err(INVALID.into()),
    }
    let (socket, start) = callback.ok_or(INVALID)?;
    let Some((name, distance, unit)) = reply::receive(socket, start, action, step)? else {
        return Ok(if action == 4 { "no_route" } else { "no_station" });
    };
    *step = 8;
    if !crate::startup::parked() || !unchanged() {
        return Ok("blocked");
    }
    *step = 9;
    let saved = locked(|p| {
        if read_app_record(p, 64).as_deref() != Some(ticket) {
            return Ok(false);
        }
        atomic(
            p,
            format!("{scope}\n{}\n{name}", uptime()).as_bytes(),
            0o600,
        )?;
        Ok(true)
    })?;
    if !saved {
        return Ok("cancelled");
    }
    *step = 10;
    if !hub::watch_station() || !unchanged() || peek_station().as_ref() != Some(&name) {
        clear_cached()?;
        return Ok("cancelled");
    }
    *step = 11;
    // Only the explicit lab inspection may read the private selection.
    if action == 1 {
        replyln!("ev_distance={distance}\nev_unit={unit}");
    }
    Ok("ok")
}
#[cfg(not(target_os = "linux"))]
fn query(_: &str, _: &str, _: &str, _: &mut u8) -> io::Result<&'static str> {
    Ok("unavailable")
}

fn perform(op: &str, receiver: &str, step: &mut u8) -> io::Result<&'static str> {
    if op == "clear" {
        clear_cached()?;
        return Ok("ok");
    }
    if matches!(op, "test" | "search" | "settings" | "stop") {
        clear_cached()?;
    }
    let ticket = format!("pending {} {}", std::process::id(), uptime());
    if !enabled() {
        clear_cached()?;
        return Ok("unsupported");
    }
    let saving = matches!(op,"lookup" | "route");
    if saving {
        clear_cached()?;
        *step = 2;
        hub::prepare_station()?;
        locked(|p| atomic(p, ticket.as_bytes(), 0o600))?;
    }
    let result = query(op, &ticket, receiver, step);
    if saving && !matches!(result, Ok("ok")) {
        locked(|p| {
            if read_app_record(p, 64).as_deref() == Some(&ticket) {
                remove(p)?;
            }
            Ok(())
        })?;
    }
    result
}
pub(super) fn run(operation: &str, receiver: &str) -> i32 {
    // Non-identifying lookup progress only. No payload, exception, station or token.
    let mut step = 1;
    let result = match perform(operation, receiver, &mut step) {
        Ok(reason) => reason,
        Err(e)
            if matches!(
                e.kind(),
                io::ErrorKind::TimedOut | io::ErrorKind::WouldBlock
            ) =>
        {
            "timeout"
        }
        Err(_) => "unavailable",
    };
    if result == "unsupported" {
        replyln!("ev_supported=0");
    }
    if matches!(operation, "clear" | "lookup" | "route") {
        let state = if operation == "clear" { String::new() } else { step.to_string() };
        let _ = crate::prop::set(super::lab::STEP, &state);
        let _ = crate::prop::set(
            super::lab::QUERY,
            if operation == "clear" { "" } else { result },
        );
    }
    replyln!("ev_result={result}");
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn encoded(data: &[i32]) -> Vec<u8> {
        data.iter().flat_map(|i| i.to_be_bytes()).collect()
    }

    #[test]
    fn active_route_requires_an_explicit_flag_and_a_searchable_label() {
        let destination=|present:i32, name:&str, address:&str| {
            let mut data=encoded(&[present,name.len() as i32]);
            data.extend_from_slice(name.as_bytes());
            data.extend(encoded(&[address.len() as i32]));
            data.extend_from_slice(address.as_bytes());
            active_destination(&mut data.as_slice()).ok()
        };
        for n in [-1,0,2] { assert_eq!(destination(n,"A","B"),None); }
        assert_eq!(destination(1,"",""),None);
        assert_eq!(destination(1,"invalid\nname","B"),None);
        assert_eq!(destination(1,&"a".repeat(159),"B"),None);
        assert_eq!(destination(1,"\n","\u{202e}"),None);
        assert_eq!(destination(1,"급속","가상로").as_deref(),Some("가상로 급속"));
        assert_eq!(destination(1,"가상로 급속","가상로").as_deref(),Some("가상로 급속"));
        assert_eq!(destination(1,"","가상로").as_deref(),Some("가상로"));
        assert_eq!(destination(1,"출구","").as_deref(),Some("출구"));
    }

    #[test]
    fn only_registered_evs_with_verified_product_and_model() {
        assert!(vehicle("NEEV.KOR.0000.V040.001.261103", "neev_kr"));
        assert!(vehicle("ECOHMCSE.KOR.0000.V039.001.260902", "ceev_kr"));
        assert!(vehicle("CVEV.KOR.S5W_M.V040.001.261103", "cvev_kr"));
        assert!(!vehicle("NEEV.KOR.0000.V040.001.261103", "nx4_kr"));
        assert!(!vehicle("ECOHMC.KOR.0000.V040.001.261103", "none"));
        assert!(!vehicle("AX1.KOR.0000.V040.001.261103", "ax1_kr"));
        assert!(!vehicle("NX4.KOR.0000.V039.001.260902", "nx4_kr"));
        assert!(!vehicle("NEEV.KOR.0000.V041.001.270101", "neev_kr"));
        for (product, model, expected) in [
            ("NEEV.KOR.S5W_M.V039.001.260902", "none", true),
            ("ECOHMC.KOR.0000.V040.001.261103", "neev_kr", true),
            ("CEEV.KOR.S5W_M.V039.001.260902", "ceev_kr", true),
            ("CEEV.KOR.S5W_M.V040.001.261103", "ceev_kr", true),
            ("ECOKMC.KOR.S5W_M.V040.001.261103", "cvev_kr", true),
            ("CVEV.KOR.0000.V039.001.260902", "cvev_kr", false),
            ("ECOKMC.KOR.S5W_M.V040.001.261103", "none", false),
            ("ECOHMCSE.KOR.S5W_M.V040.001.261103", "neev_kr", false),
            ("HYUNDAI.KOR.S5W_M.V040.001.261103", "nx4_kr", false),
            ("HYUNDAI.KOR.S5W_M.V039.001.260902", "ax1_kr", false),
            ("QX.KOR.S5W_M.V040.001.261103", "qx_kr", false),
        ] {
            assert_eq!(vehicle(product, model), expected, "{product} {model}");
        }
    }

    #[test]
    fn only_accepted_android_activity_results_confirm_settings() {
        for (result, expected) in [(-4,"blocked"),(-1,"blocked"),(0,"opened"),(1,"blocked"),
            (2,"opened"),(3,"opened"),(4,"blocked"),(i32::MAX,"blocked")] {
            assert_eq!(settings_result(result), expected);
        }
    }

    #[test]
    fn no_invented_requests_for_unreadable_conditions() {
        let fields = [
            0x44455631,
            1,
            77.6f32.to_bits() as i32,
            320,
            1,
            2,
            0,
            1,
            0,
            0,
            0,
            0,
        ];
        let read = |row: &[i32]| Status::read(&mut encoded(row).as_slice()).unwrap();
        let good = read(&fields).unwrap();
        assert_eq!(
            (
                good.soc,
                good.range,
                good.ready,
                good.setting,
                good.indicator
            ),
            (78, 320, 1, 1, 0)
        );
        assert_eq!(good.gear_p, 1);
        for left in [0, 9, 10, 11, 120] {
            let candidate = ("station".to_owned(), Duration::from_secs(left));
            assert_eq!(enough_time(candidate, Duration::from_secs(10)).is_some(), left > 10);
        }
        assert_eq!(good.action("lookup"), Ok(1));
        assert_eq!(good.action("test"), Ok(2));
        assert_eq!(good.action("search"), Ok(2));
        assert_eq!(good.action("settings"), Ok(3));
        for op in ["enable", "disable", "force", "stop"] {
            assert!(good.action(op).is_err());
        }
        for index in 4..fields.len() {
            let mut bad = fields;
            bad[index] = -1;
            let status = read(&bad).unwrap();
            assert_eq!(status.gear_p, if index == 7 { -1 } else { 1 });
            assert_eq!(status.action("test"), Err("blocked"));
            if index >= 7 {
                for action in ["lookup", "search", "settings"] {
                    assert_eq!(status.action(action), Err("blocked"));
                }
            }
        }
        for (index, value) in [(4, 0), (5, 1), (7, 0), (8, 1), (9, 1), (10, 1), (11, 1)] {
            let mut bad = fields;
            bad[index] = value;
            assert_eq!(read(&bad).unwrap().action("test"), Err("blocked"));
        }
        let mut bad = fields;
        bad[6] = 1;
        assert_eq!(read(&bad).unwrap().action("test"), Err("active"));
        bad[2] = f32::NAN.to_bits() as i32;
        bad[3] = 2000;
        let invalid = read(&bad).unwrap();
        assert_eq!((invalid.soc, invalid.range), (-1, -1));
        bad[1] = 0;
        assert!(read(&bad).is_none());
        assert!(Status::read(&mut encoded(&fields[..11]).as_slice()).is_err());
    }

    #[test]
    fn protect_and_consume_only_fresh_station_names() {
        let name = "가상 도시 충전소";
        let sample = format!("scope\n40\n{name}");
        assert_eq!(
            decode(&sample, 159, "scope"),
            Some((name, Duration::from_secs(1)))
        );
        for at in [0, 39, 160, 9999] {
            assert_eq!(decode(&sample, at, "scope"), None);
        }
        assert!(decode(&sample, 41, "other phone").is_none());
        for invalid in [
            "",
            "  ",
            "N\n",
            "\u{202e}ev",
            "a\0b",
            "🚧",
            &"x".repeat(161),
        ] {
            assert!(station_name(invalid).is_none());
        }
        let mut wire = encoded(&[53f32.to_bits() as i32, 5, name.len() as i32]);
        wire.extend_from_slice(name.as_bytes());
        let mut addressed = wire.clone();
        let address = "모형로 1";
        addressed.extend((address.len() as i32).to_be_bytes());
        addressed.extend_from_slice(address.as_bytes());
        assert_eq!(
            station(&mut addressed.as_slice()).unwrap().0,
            format!("{address} {name}")
        );
        wire.extend(0i32.to_be_bytes());
        assert_eq!(
            station(&mut wire.as_slice()).unwrap(),
            (name.to_owned(), 53, 5)
        );
        wire.pop();
        assert!(station(&mut wire.as_slice()).is_err());
        assert!(station(&mut encoded(&[0, 0, -1]).as_slice()).is_err());
        let dir = std::env::temp_dir().join(format!("ev-{}", std::process::id()));
        fs::create_dir(&dir).unwrap();
        let p = dir.join("record");
        atomic(&p, sample.as_bytes(), 0o600).unwrap();
        assert_eq!(fetch(&p, 41, "scope", false).unwrap().unwrap().0, name);
        assert_eq!(fetch(&p, 42, "scope", true).unwrap().unwrap().0, name);
        assert_eq!(fetch(&p, 43, "scope", true).unwrap(), None);
        atomic(&p, sample.as_bytes(), 0o600).unwrap();
        assert_eq!(fetch(&p, 41, "", false).unwrap(), None);
        assert!(!p.exists());
        atomic(&p, sample.as_bytes(), 0o600).unwrap();
        assert_eq!(fetch(&p, 160, "scope", false).unwrap(), None);
        assert!(!p.exists());
        fs::remove_dir(&dir).unwrap();
    }
}
