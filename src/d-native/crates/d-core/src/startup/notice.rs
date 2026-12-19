// SPDX-License-Identifier: GPL-3.0-or-later
//! DHub is the only scheduler. A non-persistent property survives service
//! restarts, not a kernel reboot.
use super::{command, cycle, guard, parcel, registered, stationary, SYSTEM, SYSTEM_API};
use crate::{hub, prop, service};
use d_common::{contract_generated::settings::BOOT_CONFIRM, hub::Grant};
use std::{
    io,
    sync::atomic::{AtomicBool, AtomicI32, Ordering},
    thread,
    time::{Duration, Instant},
};

const MARK: &str = "sys.danpung.notice";
const TRACE: &str = "sys.danpung.notice_tx";
const CONFIRM: &str = "sys.boot.confirm_screen";
const POWER: &str = "com.hkmc.micom.power";
const POWER_API: &str = "com.hkmc.power.IMicomPowerService";
const GET_POWER_STATUS: &str = "1";
const FACTORY: &str = "com.hkmc.factory";
const FACTORY_API: &str = "com.hkmc.factory.IMicomFactoryService";
const HIDE: &str = "82";
const WINDOW_MS: u32 = 30_000;
const MAX_PROBES: u8 = 12;
static SCHEDULED: AtomicI32 = AtomicI32::new(-1);

fn enabled() -> bool {
    prop::get(BOOT_CONFIRM.property)
        .as_deref()
        .is_ok_and(|v| v == "1")
}

fn state(mark: &str, generation: i32) -> Option<&str> {
    let (s, outcome) = mark.split_once(';')?;
    (d_common::hub::cycle_value(s.as_bytes()) == Some(generation)).then_some(outcome)
}

fn record(generation: i32, outcome: &str) -> io::Result<()> {
    prop::set(MARK, &format!("{generation};{outcome}"))
}

pub(crate) fn next_start() -> io::Result<()> {
    // Never acknowledge a window as a side effect of enabling the setting.
    if let Some(generation) = cycle() {
        record(generation, "next")
    } else {
        Err(io::ErrorKind::InvalidData.into())
    }
}

pub(crate) fn status() -> &'static str {
    if !enabled() {
        return "off";
    }
    let (Ok(mark), Some(generation)) = (prop::get(MARK), cycle()) else {
        return "unknown";
    };
    match state(&mark, generation) {
        None | Some("next") => "waiting",
        Some("checking") => "checking",
        Some("factory82") => "factory82",
        Some("comfort") => "comfort",
        Some("shared") => "shared",
        Some("registry") => "registry",
        Some("storage") => "storage",
        Some("disabled") => "disabled",
        Some("model") => "model",
        Some("power") => "power",
        Some("transition") => "transition",
        Some("stationary") => "stationary",
        Some("service") => "service",
        Some("window") => "window",
        Some("sent") => "sent",
        Some("confirmed") => "confirmed",
        Some("attempt" | "failed") => "failed",
        _ => "unknown",
    }
}

// Export only our fixed numerical fields from the current power cycle. Neither
// the window dump nor any profile or raw IPC data belongs in a user log.
pub(crate) fn trace() -> Option<String> {
    if !matches!(status(), "sent" | "confirmed" | "failed") {
        return None;
    }
    let raw = prop::get(TRACE).ok()?;
    let mut fields = state(&raw, cycle()?)?.split(';');
    let direct = fields.next()?.parse::<u8>().ok()?;
    let start = fields.next()?.parse::<u32>().ok()?;
    let send = fields.next()?.parse::<u32>().ok()?;
    let result = fields.next()?.parse::<u32>().ok()?;
    if direct > 1 || send.wrapping_sub(start) >= WINDOW_MS || result.wrapping_sub(send) >= WINDOW_MS
    {
        return None;
    }
    let mut text = format!("direct={direct} start_ms={start} tx_ms={send} result_ms={result}");
    // A same-boot upgrade can still see the original four-field record.
    if let Some(first) = fields.next() {
        let first = first.parse::<u32>().ok()?;
        let probes = fields.next()?.parse::<u8>().ok()?;
        if first.wrapping_sub(start) > send.wrapping_sub(start)
            || !(1..=MAX_PROBES).contains(&probes)
            || fields.next().is_some()
        {
            return None;
        }
        text.push_str(&format!(" probe_ms={first} probes={probes}"));
    }
    Some(text)
}

fn equals(key: &str, value: &str) -> bool {
    prop::get(key).is_ok_and(|s| s == value)
}

// Only before the first power report of a new kernel. Do not synthesize an
// ACC observation or advance the epoch for the other projection consumers.
fn cold_start(generation: i32) -> bool {
    generation == 0
        && equals("sys.danpung.accstop", "")
        && equals("sys.danpung.accgen", "")
        && equals("sys.danpung.accobs", "")
        && crate::ctl::up_raw()
            .split_once('.')
            .is_some_and(|(sec, fraction)| {
                fraction.len() == 2
                    && fraction.bytes().all(|b| b.is_ascii_digit())
                    && sec.parse::<u32>().is_ok_and(|s| s < WINDOW_MS / 1000)
            })
}

fn ready_screen() -> bool {
    equals("sys.boot_completed", "1")
        && equals("sys.boot.show_screen", "true")
        && equals("sys.boot.enabled_screen", "true")
        && equals(CONFIRM, "false")
}

fn fresh_power(row: &str, now: u32) -> bool {
    let Some(stamp) = row.strip_prefix("1;0;") else {
        return false;
    };
    !stamp.is_empty()
        && stamp.bytes().all(|c| c.is_ascii_digit())
        && stamp
            .parse::<u64>()
            .is_ok_and(|t| t != 0 && now.wrapping_sub(t as u32) < WINDOW_MS)
}

fn current(generation: i32, start: u32) -> bool {
    !service::stopped()
        && enabled()
        && cycle() == Some(generation)
        && hub::clock_ms().is_some_and(|now| {
            now.wrapping_sub(start) < WINDOW_MS
                && match hub::power_state() {
                    Some(false) => {
                        prop::get("sys.danpung.accobs").is_ok_and(|row| fresh_power(&row, now))
                    }
                    Some(true) => false,
                    // Permits read-only probes. check() requires a fresh ACCON
                    // reply from the stock power service before any request.
                    None => ready_screen() && cold_start(generation),
                }
        })
}

fn idle() -> Option<Grant> {
    let g = Grant::parse(prop::get(d_common::hub::KEY).ok()?.as_bytes())?;
    (g.epoch != 0 && g.target == 0).then_some(g)
}

fn owns(generation: i32, expected: &str) -> bool {
    prop::get(MARK).is_ok_and(|v| state(&v, generation) == Some(expected))
}

fn check(
    generation: i32,
    start: u32,
    first: u32,
    probes: u8,
    stop: &AtomicBool,
) -> Result<&'static str, &'static str> {
    guard::ready()?;
    let direct = hub::power_state().is_none();
    let grant = idle().ok_or("transition")?;
    let Some(list) = command("/system/bin/service", &["list"], 65536, stop) else {
        return Err("service");
    };
    if !registered(&list, SYSTEM, SYSTEM_API)
        || !registered(&list, FACTORY, FACTORY_API)
        || (direct && !registered(&list, POWER, POWER_API))
    {
        return Err("service");
    }
    if !command(
        "/system/bin/dumpsys",
        &["window", "windows"],
        256 * 1024,
        stop,
    )
    .is_some_and(|s| guard::target(&s))
    {
        return Err("window");
    }
    let measured = Instant::now();
    if !stationary(stop) {
        return Err("stationary");
    }
    // V039/V040 IMicomPowerService.getPowerStatus() is transaction 1.
    // 0 is ACCON. Do not accept screen wake, remote start or invalid replies.
    if direct
        && !command(
            "/system/bin/service",
            &["call", POWER, GET_POWER_STATUS],
            512,
            stop,
        )
        .is_some_and(|s| parcel(&s, &["00000000", "00000000"]))
    {
        return Err("power");
    }
    // Reserve before the only non-read operation. A crash, malformed reply or
    // timeout after this point must never turn into a second confirmation.
    if !owns(generation, "checking") || !current(generation, start) {
        return Err("power");
    }
    record(generation, "attempt").map_err(|_| "failed")?;
    if let Err(why) = guard::ready() {
        return Ok(why);
    }
    if !current(generation, start)
        || !owns(generation, "attempt")
        || (!direct && hub::power_state() != Some(false))
    {
        return Ok("power");
    }
    if idle() != Some(grant) {
        return Ok("transition");
    }
    if measured.elapsed() > Duration::from_millis(1200) {
        return Ok("stationary");
    }
    let pending = equals(CONFIRM, "false");
    if (direct && !ready_screen()) || (!pending && !equals(CONFIRM, "")) {
        return Ok("window");
    }
    let Some(sent) = hub::clock_ms() else {
        return Ok("power");
    };
    let reply = command("/system/bin/service", &["call", FACTORY, HIDE], 512, stop);
    let mut outcome = if reply.is_some_and(|s| parcel(&s, &["00000000"])) {
        "sent"
    } else {
        "failed"
    };
    // Binder acknowledges delivery only. SystemUI sets confirm_screen=true
    // after the last consent instance is confirmed, sometimes after a 1 s
    // profile handoff. A missing transition never triggers another request.
    if pending && outcome == "sent" {
        for _ in 0..16 {
            if service::stopped()
                || !enabled()
                || cycle() != Some(generation)
                || hub::power_state() == Some(true)
                || !owns(generation, "attempt")
            {
                break;
            }
            if equals(CONFIRM, "true") {
                outcome = "confirmed";
                break;
            }
            thread::sleep(Duration::from_millis(100));
        }
    }
    if let Some(end) = hub::clock_ms() {
        let _ = prop::write(
            TRACE,
            &format!(
                "{generation};{};{start};{sent};{end};{first};{probes}",
                direct as u8
            ),
        );
    }
    Ok(outcome)
}

// Only the cold SystemUI window can precede PhoneProjection. Its properties
// can lead the actual focus change. Give that first miss one earlier recheck
// without accelerating service failures or extending the total probe budget.
fn wait_ms(cold: bool, failed: Option<(u8, &str)>) -> u64 {
    match failed {
        None if cold => 100,
        None => 250,
        Some((1, "window")) if cold => 250,
        Some((n, _)) if n < 4 => 500,
        Some(_) => 2000,
    }
}

fn worker(generation: i32, start: u32) {
    let stop = AtomicBool::new(false);
    let mut outcome = "power";
    // Poll local properties while SystemUI starts. Bound the much costlier
    // service list and window probes separately, even on a missing screen.
    let mut probes = 0;
    let mut first = start;
    while let Some(now) = hub::clock_ms().filter(|now| now.wrapping_sub(start) < WINDOW_MS) {
        if service::stopped()
            || cycle() != Some(generation)
            || !enabled()
            || hub::power_state() == Some(true)
        {
            return;
        }
        let failed = if current(generation, start) {
            if probes == 0 {
                // First eligible check, not the time the screen became visible.
                first = now;
                let Ok(mark) = prop::get(MARK) else { return };
                if state(&mark, generation).is_some() || record(generation, "checking").is_err() {
                    return;
                }
            } else if !owns(generation, "checking") {
                return;
            }
            probes += 1;
            match check(generation, start, first, probes, &stop) {
                Ok(result) => {
                    outcome = result;
                    break;
                }
                Err(why @ ("window" | "service")) => outcome = why,
                Err(why) => {
                    outcome = why;
                    break;
                }
            }
            if probes == MAX_PROBES {
                break;
            }
            Some((probes, outcome))
        } else {
            None
        };
        let cold = generation == 0 && hub::power_state().is_none();
        thread::sleep(Duration::from_millis(wait_ms(cold, failed)));
    }
    if probes == 0 {
        // A late authenticated PP event still gets its usual startup window
        // if the cold path never became eligible or reserved a request.
        let _ = SCHEDULED.compare_exchange(generation, -1, Ordering::AcqRel, Ordering::Acquire);
    } else if cycle() == Some(generation)
        && (owns(generation, "attempt") || owns(generation, "checking"))
    {
        let _ = record(generation, outcome);
    }
}

pub(crate) fn observe() {
    if !enabled() || hub::power_state() == Some(true) {
        return;
    }
    let (Some(generation), Some(start)) = (cycle(), hub::clock_ms()) else {
        return;
    };
    if hub::power_state().is_none() && !cold_start(generation) {
        return;
    }
    if SCHEDULED.swap(generation, Ordering::AcqRel) == generation {
        return;
    }
    let Ok(mark) = prop::get(MARK) else { return };
    if state(&mark, generation).is_some() {
        return;
    }
    if thread::Builder::new()
        .name("DNotice".into())
        .stack_size(128 * 1024)
        .spawn(move || worker(generation, start))
        .is_err()
    {
        SCHEDULED.store(-1, Ordering::Release);
    }
}

#[cfg(test)]
#[path = "fixture.rs"]
mod fixture;
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn faster_poll_only_during_initial_screen_readiness() {
        assert_eq!(wait_ms(true, None), 100);
        assert_eq!(wait_ms(false, None), 250);
        assert_eq!(wait_ms(true, Some((1, "window"))), 250);
        assert_eq!(wait_ms(false, Some((1, "window"))), 500);
        assert_eq!(wait_ms(true, Some((1, "service"))), 500);
        for cold in [false, true] {
            assert_eq!(wait_ms(cold, Some((2, "window"))), 500);
            assert_eq!(wait_ms(cold, Some((4, "window"))), 2000);
        }
    }

    #[test]
    fn acc_observation_and_generation_are_required() {
        assert!(fresh_power("1;0;400", 403));
        assert!(fresh_power("1;0;4294967290", 1));
        for row in [
            "",
            "1;7;400",
            "1;255;400",
            "1;0;0",
            "1;0;401",
            "1;0;+21",
            "1;0;1;1",
        ] {
            assert!(!fresh_power(row, 400));
        }
        assert!(!fresh_power("1;0;400", 30400));
        assert_eq!(state("7;sent", 7), Some("sent"));
        assert_eq!(state("7;attempt", 8), None);
        assert_eq!(state("x;sent", 0), None);
    }
}
