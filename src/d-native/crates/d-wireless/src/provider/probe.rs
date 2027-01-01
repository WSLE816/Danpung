// SPDX-License-Identifier: GPL-3.0-or-later
//! USB and stock radio observations. No files, keys or Android
//! references cross this interface. The JVM owns all system calls.
use super::{Fields, Output};

pub(super) fn plan(op: i32, a: i32, b: i32, c: i32, _: i32, now: i64, last: i64) -> i32 {
    match op {
        // The caller closes an idle pipe on a park event. Only start a new
        // observer if this pulse is still current after the stock lookup.
        417 => match (a, b, c) {
            (7, _, _) => 3,
            (0..=6, 0, 1) => 2,
            (0..=6, 0, 0) if last < 0 || now.saturating_sub(last) >= 3000 => 1,
            _ => 0,
        },
        // Pending or superseded work is not a reason to poll the kernel again.
        418 => i32::from(a > 0 && b == 0),
        // Both forms of the control endpoint require socket ownership.
        // A generic host also has to prove an allowed control directory.
        419 => i32::from(a & 7 == 7 && (b == 0 || a & 8 != 0)),
        420 => i32::from(a == 0 && b == 1),
        // A stock daemon must never participate in the external roster.
        421 => i32::from(a == 1 || b == 1),
        _ => -1,
    }
}

// Pull the interface and control directory from one accepted configuration.
// A command-line override is authoritative only for a generic AP. A GRT
// launch with a different layout can be retried via ordinary discovery.
pub(super) fn endpoint(fast: bool, valid_pass: bool, raw: &[u8], out: &mut Output) -> Option<()> {
    use super::{approved, ctrl, security, INVALID, READY};
    let row = Fields::read::<10>(raw)?;
    let [override_name, iface, control, expected, ..] = row;
    if fast != expected.is_some() || fast && override_name.is_some() {
        return None;
    }
    let Some(name) = override_name
        .or(iface)
        .filter(|s| d_common::wireless_iface(s.as_bytes()))
    else {
        return out.int(if fast { 9 } else { INVALID });
    };
    if !security(row.get(4..)?, valid_pass) {
        return out.int(INVALID);
    }
    let dir = control.and_then(ctrl);
    if fast && dir != expected {
        return out.int(-1);
    }
    if control.is_some() && !dir.is_some_and(approved) {
        return out.int(INVALID);
    }
    out.int(READY)?;
    out.field(Some(name))?;
    out.field(dir)
}

// Java supplies observations of the physical line and just the trimmed key.
// Do not copy values, comment bodies or malformed non-assignment lines.
pub(super) fn value_end(
    flags: i32,
    equal: i32,
    length: i32,
    data: &[u8],
    out: &mut Output,
) -> Option<()> {
    if !(0..16).contains(&flags) || length < 0 || equal < -1 || equal >= length {
        return None;
    }
    let [key] = Fields::read::<1>(data)?;
    if flags & 1 != 0 || (flags & 2 != 0 && equal < 0) {
        return out.int(-1);
    }
    let key = key?.as_bytes();
    if flags & 10 != 0
        || equal <= 0
        || key.is_empty()
        || key.len() > equal as usize
        || !key
            .iter()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'[' | b']'))
    {
        return None;
    }
    let end = length.checked_sub(i32::from(flags & 4 != 0))?;
    (end > equal).then_some(())?;
    out.int(end)
}

pub(super) fn observe(op: i32, flags: i32, raw: &[u8], out: &mut Output) -> Option<()> {
    let [name] = Fields::read::<1>(raw)?;
    let s = name.unwrap_or("");
    let result = match op {
        // Java passes only a filename and the results of filesystem checks.
        429 => i32::from(flags == 31 && matches!(s, "bin" | "grt-runtime")),
        // A sentinel must occupy the whole reply. A malformed prefix never
        // authorizes a switch to a different source of AP evidence.
        430 => i32::from(matches!(
            s,
            "UNKNOWN COMMAND" | "UNKNOWN COMMAND\n" | "UNKNOWN COMMAND\r\n"
        )),
        431 => match (flags, s) {
            (1, "ap") => 1,
            (1, "sta") => 2,
            (0, _) => 3,
            _ => 0,
        },
        432 => i32::from(flags == 1 && matches!(s, "sh" | "/system/bin/sh")),
        _ => return None,
    };
    out.int(result)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn reply(op: i32, flags: i32, text: &str) -> i32 {
        let mut src = [0u8; 128];
        let mut dst = [0u8; 4];
        let mut fields = Output::new(&mut src);
        fields.field(Some(text)).unwrap();
        observe(op, flags, fields.slice(), &mut Output::new(&mut dst)).unwrap();
        i32::from_be_bytes(dst)
    }
    #[test]
    fn a_stale_observer_must_not_write_after_starting_a_child() {
        for role in 0..=7 {
            for age in [1, 2999, 3000, 3001] {
                let parked = role == 7;
                assert_eq!(plan(417, role, 1, 1, 0, age, 0), if parked { 3 } else { 0 });
                assert_eq!(
                    plan(417, role, 0, 0, 0, age, 0),
                    if parked { 3 } else { i32::from(age >= 3000) }
                );
                assert_eq!(plan(417, role, 0, 1, 0, age, 0), if parked { 3 } else { 2 });
            }
        }
    }
    #[test]
    fn control_reports_and_helper_eligibility_have_explicit_grammars() {
        for facts in 0..32 {
            assert_eq!(reply(429, facts, "bin"), i32::from(facts == 31));
            assert_eq!(reply(429, facts, "grt-runtime"), i32::from(facts == 31));
            assert_eq!(reply(429, facts, "other"), 0);
            assert_eq!(plan(419, facts, 1, 0, 0, 0, 0) == 1, facts & 15 == 15);
        }
        for value in [
            "UNKNOWN COMMAND",
            "UNKNOWN COMMAND\n",
            "UNKNOWN COMMAND\r\n",
        ] {
            assert_eq!(reply(430, 0, value), 1);
        }
        for value in [
            "UNKNOWN COMMAND\nstate=DISABLED",
            "UNKNOWN COMMAND X",
            "UNKNOWN COMMAND\0",
        ] {
            assert_eq!(reply(430, 0, value), 0);
        }
        assert_eq!(reply(431, 1, "sta"), 2);
        assert_eq!(reply(431, 1, "ap"), 1);
        assert_eq!(reply(432, 1, "sh"), 1);
        assert_eq!(reply(432, 0, "sh"), 0);
    }
}
