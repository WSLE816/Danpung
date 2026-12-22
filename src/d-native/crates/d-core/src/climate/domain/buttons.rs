// SPDX-License-Identifier: GPL-3.0-or-later
//! Read-only interpretation. It cannot add a widget or authorize a command.
//! Bits use CpClimateCatalog order. AA pairs are translated only at this
//! diagnostic boundary, after a service has actually announced its layout.
use super::{cache, ops, temp, w, ClimateStateCore, ALL};
use d_climate_wire::aa_layout;
use std::fmt::Write as _;

const AA: [u8; 18] = [
    3, 4, 7, 13, 0, 9, 8, 10, 11, 12, 15, 16, 18, 19, 5, 20, 21, 17,
];
const SEAT: [(u8, &str); 4] = [
    (15, "driver"),
    (16, "passenger"),
    (18, "rear_left"),
    (19, "rear_right"),
];

pub(super) fn facts(out: &mut String, state: &ClimateStateCore, aa: bool, cp: bool) {
    let words = state.words(0);
    let mut known = 0u32;
    let mut blocked = 0u32;
    let ops = words[w::OPERABLE];
    for (slot, field) in [
        (0, w::AC),
        (1, w::AC),
        (2, w::FRONT_DEFROST),
        (3, w::TEMP_HALF_C),
        (4, w::PASSENGER_TEMP_HALF_C),
        (5, w::FAN),
        (6, w::DRIVER_ONLY),
        (7, w::FAN),
        (8, w::RECIRCULATION),
        (9, w::AUTO),
        (10, w::SYNC),
        (11, w::FRONT_DEFROST),
        (12, w::REAR_DEFROST),
        (13, w::VENT_MODE),
        (14, w::VENT_MODE),
        (15, w::DRIVER_HEAT),
        (16, w::PASSENGER_HEAT),
        (17, w::STEER_HEAT),
        (18, w::REAR_LEFT_HEAT),
        (19, w::REAR_RIGHT_HEAT),
        (20, w::DRIVER_VENT),
        (21, w::PASSENGER_VENT),
    ] {
        if words.get(field).is_some_and(|v| *v >= 0) {
            known |= 1 << slot;
        }
    }
    for (slot, op) in [
        (2, ops::FRONT_DEFROST_TOGGLE),
        (5, ops::POWER_TOGGLE),
        (8, ops::RECIRCULATION_TOGGLE),
        (10, ops::SYNC_TOGGLE),
        (11, ops::FRONT_DEFROST_TOGGLE),
        (12, ops::REAR_DEFROST_TOGGLE),
        (13, ops::SET_VENT_MODE),
        (14, ops::SET_VENT_MODE),
    ] {
        if ops < 0 || ops & (1 << op) == 0 {
            blocked |= 1 << slot;
        }
    }
    if matches!(temp::tag(ops), temp::NONE | temp::PENDING) {
        blocked |= (1 << 3) | (1 << 4);
    }
    if words[w::DRIVER_ONLY] == 1 {
        blocked |= 1 << 4;
    }
    let caps = (state.caps() as u32) & ALL;
    // The setter mask does not establish that a particular seat or heater is fitted.
    let gear = state.cache.detected & caps & cache::EQUIPMENT;
    let _ = writeln!(out,"seat.known={known}\nseat.blocked={blocked}\nseat.gear={gear}\nseat.aa_write={}\nseat.cp_write={}",
        u8::from(aa),u8::from(cp));
}

fn mask_aa(bits: u32, vent: u32) -> u32 {
    let mut out = if bits & (1 << 21) != 0 { 1 << 1 } else { 0 };
    for (pair, slot) in AA.into_iter().enumerate() {
        if bits & (1 << pair) == 0 {
            continue;
        }
        if pair == 10 || pair == 11 {
            // A merged property can have both signs. Smart cooling supplies
            // only the negative range. Keep both sides independent.
            let bit = 1 << (pair - 10);
            if vent & bit != 0 {
                out |= 1 << (slot + 5);
            }
            if vent & (bit << 4) != 0 {
                continue;
            }
        }
        out |= 1 << slot;
    }
    out
}

#[derive(Default)]
struct View {
    shown: u32,
    first: u32,
    latest: u32,
    saved: u32,
    smart: u32,
    no_seed: bool,
    elapsed: u32,
}

impl View {
    fn parse(input: &str, aa: &str, cp: &str) -> Option<(&'static str, Self)> {
        let mut parts = input.split(',');
        let role = parts.next()?.parse::<u32>().ok()?;
        let flags = parts.next()?.parse::<u32>().ok()?;
        let packed = parts.next()?.parse::<u64>().ok()?;
        let elapsed = parts.next()?.parse::<u32>().ok()?;
        if parts.next().is_some()
            || !matches!(role, 2 | 3)
            || !d_common::hub::climate_report(role + 11, flags, packed)
        {
            return None;
        }
        let mut row = View {
            shown: flags & ALL,
            first: (packed >> 22) as u32,
            latest: packed as u32 & ALL,
            elapsed,
            ..Self::default()
        };
        if role == 3 {
            let spec = d_climate_wire::cp_layout::Spec::parse(cp.as_bytes())?;
            row.smart = spec.smart_buttons();
            row.saved = spec.fixed() | row.smart;
            return Some(("cp", row));
        }
        let layout = aa_layout::Spec::parse(aa)?;
        let (&[_, _, smart, options], slots) = layout.words().split_first_chunk::<4>()?;
        let bits = slots.iter().fold(0u32, |mask, &n| mask | (1 << n));
        row.saved = mask_aa(bits, 0);
        for i in 0..2 {
            if smart & (1 << i) != 0 && bits & (1 << (10 + i)) != 0 {
                row.smart |= (1 << (15 + i)) | (1 << (20 + i));
            }
        }
        if options & aa_layout::SMART_WHEEL != 0 && bits & (1 << 17) != 0 {
            row.smart |= (1 << 1) | (1 << 17);
        }
        row.saved |= row.smart;
        let vent = (flags >> 18) & 255;
        row.shown = mask_aa((flags & 0x3ffff) | ((flags >> 5) & (1 << 21)), vent);
        row.first = mask_aa(row.first, vent);
        row.latest = mask_aa(row.latest, vent);
        row.no_seed = flags & (1 << 30) != 0;
        Some(("aa", row))
    }
}

fn value<'a>(report: &'a str, key: &str) -> Option<&'a str> {
    report
        .lines()
        .find_map(|l| l.strip_prefix(key)?.strip_prefix('='))
}

struct Conditions<'a> {
    report: &'a str,
    known: u32,
    blocked: u32,
    gear: u32,
    write: bool,
}

impl Conditions<'_> {
    // One reason per button, ordered by the action the user can take.
    fn reason(&self, view: &View, slot: u8, role: &str) -> char {
        let bit = 1 << slot;
        if view.shown & bit == 0 {
            let other = match slot {
                1 => 1 << 17,
                17 => 1 << 1,
                20 | 21 => bit >> 5,
                _ => bit << 5,
            };
            if view.smart & bit != 0 && view.shown & other != 0 {
                return 's';
            }
            if view.saved & bit == 0 {
                return '-';
            }
            if bit & cache::EQUIPMENT != 0 && self.gear & bit == 0 {
                return 'u';
            }
            return 'a';
        }
        let waiting = view.elapsed < 3000 && view.latest & bit == 0;
        if let Some((_, side)) = SEAT
            .iter()
            .find(|(n, _)| *n == slot || *n < 17 && n + 5 == slot)
        {
            let suffix = if role == "aa" { "reason" } else { "cp_reason" };
            let prefix = format!("seat.{side}.");
            match value(self.report, &format!("{prefix}{suffix}")) {
                Some("rear_locked") => return 'l',
                Some("rear_pending") => return 'q',
                Some("stale") => return 't',
                Some("no_equipment" | "no_heat") => return 'n',
                Some("unknown") => return if waiting { 'p' } else { 'u' },
                Some("ready" | "read_only" | "no_state") => {}
                _ => return 'u',
            }
            let axis = if slot >= 20 { "vent" } else { "heat" };
            match value(self.report, &format!("{prefix}{axis}")) {
                Some("0") => return 'n',
                Some("2" | "3") => {}
                _ => return 'u',
            }
            match value(self.report, &format!("{prefix}{suffix}")) {
                Some("no_state") => return if waiting { 'p' } else { 'm' },
                Some("read_only") => return 'b',
                _ => {}
            }
        }
        if waiting {
            return 'p';
        }
        if self.known & bit == 0 {
            if self.gear & bit == 0 && cache::EQUIPMENT & bit != 0 {
                return 'u';
            }
            return 'm';
        }
        if !self.write || self.blocked & bit != 0 {
            return 'b';
        }
        if view.latest & bit == 0 {
            return if role == "aa" { 'd' } else { 'm' };
        }
        if slot == 1 {
            return 'v';
        } // MAX AC is a derived function.
        'r'
    }
}

pub(crate) fn explain(report: &mut String, packet: &str, aa: &str, cp: &str) {
    let Some(records) = packet.strip_prefix("buttons ") else {
        return;
    };
    let number = |key| value(report, key)?.parse::<u32>().ok();
    let (Some(known), Some(blocked), Some(gear)) = (
        number("seat.known"),
        number("seat.blocked"),
        number("seat.gear"),
    ) else {
        return;
    };
    let mut rendered = String::new();
    let mut seen = 0;
    for item in records.split(' ') {
        let Some((role, view)) = View::parse(item, aa, cp) else {
            return;
        };
        let id = if role == "aa" { 1 } else { 2 };
        if seen & id != 0 {
            return;
        }
        seen |= id;
        let conditions = Conditions {
            report,
            known,
            blocked,
            gear,
            write: number(if role == "aa" { "seat.aa_write" } else { "seat.cp_write" }) == Some(1),
        };
        let statuses: String = (0..22)
            .map(|slot| conditions.reason(&view, slot, role))
            .collect();
        let _ = writeln!(rendered, "seat.{role}.buttons={statuses}\nseat.{role}.first={}\nseat.{role}.latest={}\nseat.{role}.shown={}\nseat.{role}.seed={}",
            view.first, view.latest, view.shown, u8::from(!view.no_seed));
    }
    report.push_str(&rendered);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn one_reason_per_button_and_no_reuse_of_stale_permissions() {
        let base = format!(
            "seat.known={ALL}\nseat.gear={ALL}\nseat.blocked=0\nseat.aa_write=1\nseat.cp_write=0\n"
        );
        let mut text = base.clone();
        explain(
            &mut text,
            "buttons 2,12,4,6000 3,128,128,6000",
            "v2:compact:FAN_SPEED,FAN_DIR:-",
            "v1:128",
        );
        let a = value(&text, "seat.aa.buttons").unwrap_or("");
        let b = value(&text, "seat.cp.buttons").unwrap_or("");
        assert_eq!(a.len(), 22);
        assert_eq!(a.chars().nth(7), Some('r'));
        assert_eq!(a.chars().nth(13), Some('d'));
        assert_eq!(b.chars().nth(7), Some('b'));
        assert_eq!(value(&text, "seat.aa.first"), Some("0"));
        assert_eq!(value(&text, "seat.aa.latest"), Some("128"));
        for input in [
            "buttons 2,4,8,5",
            "buttons 3,0,1,5",
            "buttons 2,4,4,0 2,4,4,0",
            "buttons 2,4,4,0 0",
            "buttons 4,4,4,0",
            "buttons 2,4,4,-1",
            "buttons 3,8,8,0,9",
        ] {
            let mut t = base.clone();
            explain(&mut t, input, "1", "v1:128");
            assert_eq!(t, base);
        }
    }

    #[test]
    fn max_ac_report_keeps_vent_bits_separate_from_steering_heat() {
        let max = 1 << 21;
        let aa = format!("2,{},{max},100", (1 << 26) | (17 << 18));
        let (_, a) = View::parse(&aa, "v2:compact:SMART_WHEEL:-", "").unwrap();
        let (_, c) = View::parse("3,2,2,100", "", "v2:16777216").unwrap();
        for v in [a, c] {
            assert_eq!((v.shown, v.latest, v.smart), (2, 2, 2 | (1 << 17)));
        }
        assert!(View::parse("2,0,2097152,100", "1", "").is_none());
    }

    #[test]
    fn corrupt_carplay_layout_is_not_reported_as_equipment() {
        for layout in ["v1:4194304", "v2:16777218", "v1:00", "v2:0", "v1:+1"] {
            assert!(View::parse("3,2,2,100", "", layout).is_none());
        }
    }

    #[test]
    fn merged_smart_and_fixed_seats_preserve_the_axis_and_side() {
        let heat = (1 << 10) | (1 << 11);
        let first = 1 << 10;
        let packed = ((first as u64) << 22) | heat as u64;
        let (Some((_, view)), Some((_, both))) = (
            View::parse(&format!("2,{},{packed},3000", heat | (17 << 18)), "6", ""),
            View::parse(&format!("2,{},{packed},3000", heat | (1 << 18)), "6", ""),
        ) else {
            unreachable!()
        };
        assert_eq!(view.shown, (1 << 20) | (1 << 16));
        assert_eq!(view.first, 1 << 20);
        assert_eq!(both.shown, view.shown | 1 << 15);
        let readings = "seat.driver.reason=ready\nseat.driver.vent=3\nseat.passenger.reason=no_state\nseat.passenger.heat=2\nseat.rear_left.reason=rear_locked\n";
        let f = Conditions {
            report: readings,
            known: ALL,
            gear: ALL,
            blocked: 0,
            write: true,
        };
        assert_eq!(f.reason(&view, 15, "aa"), 's');
        assert_eq!(f.reason(&view, 20, "aa"), 'r');
        assert_eq!(f.reason(&view, 16, "aa"), 'm');
        let rear = View {
            shown: 1 << 18,
            ..View::default()
        };
        assert_eq!(f.reason(&rear, 18, "aa"), 'l');
    }

    #[test]
    fn response_wait_never_promises_a_command() {
        let f = Conditions {
            report: "",
            known: 0,
            gear: 0,
            blocked: 0,
            write: false,
        };
        let mut v = View {
            shown: ALL,
            ..View::default()
        };
        assert_eq!(f.reason(&v, 17, "aa"), 'p');
        v.elapsed = 3000;
        assert_eq!(f.reason(&v, 17, "aa"), 'u');
        assert_eq!(f.reason(&v, 7, "aa"), 'm');
        v.saved = 1 << 7;
        v.shown = 0;
        assert_eq!(f.reason(&v, 7, "aa"), 'a');
        assert_eq!(f.reason(&v, 8, "aa"), '-');
    }
}
