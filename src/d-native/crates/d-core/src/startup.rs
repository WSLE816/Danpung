// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded OEM state reads shared by preset editing and the opt-in startup task.
mod guard;
mod notice;
use crate::{hub, path, sys::child};
pub(crate) use notice::{next_start, observe, status, trace};
use std::{process::Command, sync::atomic::AtomicBool, time::Duration};

const SYSTEM: &str = "com.hkmc.micom.system";
const SYSTEM_API: &str = "com.hkmc.micom.ISystemService";
const GEAR_P: &str = "36";
const SPEED: &str = "33";

fn command(tool: &str, args: &[&str], limit: usize, stop: &AtomicBool) -> Option<String> {
    let captured = child::capture(
        Command::new(path(tool)).args(args),
        stop,
        limit,
        Duration::from_millis(1200),
    );
    if !captured.complete {
        return None;
    }
    String::from_utf8(captured.bytes).ok()
}

fn registered(list: &str, name: &str, descriptor: &str) -> bool {
    let mut matches = list
        .lines()
        .map(|line| line.split_ascii_whitespace())
        .filter(|row| row.clone().nth(1).and_then(|v| v.strip_suffix(':')) == Some(name));
    let Some(mut row) = matches.next() else {
        return false;
    };
    row.next().and_then(|s| s.parse::<u32>().ok()).is_some()
        && row
            .nth(1)
            .and_then(|v| v.strip_prefix('['))
            .and_then(|v| v.strip_suffix(']'))
            == Some(descriptor)
        && row.next().is_none()
        && matches.next().is_none()
}

// Only an exact exception-free Parcel with the expected word count.
fn parcel(reply: &str, words: &[&str]) -> bool {
    let Some(value) = reply
        .trim()
        .strip_prefix("Result: Parcel(")
        .and_then(|r| r.strip_suffix(')'))
    else {
        return false;
    };
    let numeric = if let Some((prefix, quoted)) = value.split_once('\'') {
        let Some(ascii) = quoted.strip_suffix('\'') else {
            return false;
        };
        if ascii.len() != words.len() * 4 || !ascii.bytes().all(|b| b == b'.') {
            return false;
        }
        prefix
    } else {
        value
    };
    numeric.split_ascii_whitespace().eq(words.iter().copied())
}

fn read_is(method: &str, word: &str, stop: &AtomicBool) -> bool {
    command("/system/bin/service", &["call", SYSTEM, method], 512, stop)
        .is_some_and(|r| parcel(&r, &["00000000", word]))
}

fn stationary(stop: &AtomicBool) -> bool {
    read_is(GEAR_P, "00000001", stop) && read_is(SPEED, "00000000", stop)
}

// The very first ACCON precedes the first OFF edge. The writer creates
// accgen on OFF; an absent counter at cold boot is generation zero.
fn cycle() -> Option<i32> {
    hub::power_cycle().or_else(|| {
        crate::prop::get("sys.danpung.accgen")
            .ok()?
            .is_empty()
            .then_some(0)
    })
}

pub(crate) fn parked() -> bool {
    let stop = AtomicBool::new(false);
    let Some(generation) = cycle() else {
        return false;
    };
    hub::power_state() == Some(false)
        && command("/system/bin/service", &["list"], 65536, &stop)
            .is_some_and(|list| registered(&list, SYSTEM, SYSTEM_API))
        && stationary(&stop)
        && cycle() == Some(generation)
        && hub::power_state() == Some(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn require_bounded_known_services_and_exact_parcels() {
        let system = format!("72\t{SYSTEM}: [{SYSTEM_API}]\n");
        assert!(registered(&system, SYSTEM, SYSTEM_API));
        for other in [
            system.repeat(2),
            system.replace("72", "x"),
            system.replace("Service", "Other"),
        ] {
            assert!(!registered(&other, SYSTEM, SYSTEM_API));
        }
        let ok = ["00000000", "00000001"];
        assert!(parcel(
            "Result: Parcel(00000000 00000001  '........')\n",
            &ok
        ));
        assert!(parcel("Result: Parcel(00000000 00000001)", &ok));
        for bad in [
            "",
            "Result: Parcel(00000000)",
            "Result: Parcel(ffffffff 00000001)",
            "Result: Parcel(00000000 00000001 00000000)",
            "Result: Parcel(00000000 00000000)",
            "Result: Parcel(00000000 00000001) extra",
        ] {
            assert!(!parcel(bad, &ok));
        }
    }
}
