// SPDX-License-Identifier: GPL-3.0-or-later
//! Map-role focus control and explicit developer tests. The app owns its receiver,
//! activity and OEM handler. State belongs to exactly one connection.
const AA: i32 = 1;
const CP: i32 = 2;
const TEST: i32 = 1;
const FOCUS: i32 = 3; // old developer selection
// Not a selectable test ID. A release must not complete a developer
// press in normal mode or vice versa, even though both use key 23.
const SHARED: i32 = 0x100 | FOCUS;
const KNOB: i32 = 1;
const KNOB_WITH_TEST_KEYS: i32 = 3;
const STATION: i32 = 4;
const VERTICAL: i32 = 5;
const HORIZONTAL: i32 = 6;
const BACK: i32 = 7;
const CP_HOME: i32 = 9;
const CP_ZOOM: i32 = 10;
const TUNE_UP: i32 = 223;
const TUNE_DOWN: i32 = 224;
const ENTER: i32 = 243;
const OBSERVE: i64 = 1;
const SKIP: i64 = 2;
const HOLD: i64 = 3;
const UNSUPPORTED: i64 = 4;
const RECONNECT: i64 = 5;
const CLICK: i64 = 6;
const ROTATE: i64 = 7;
const SELECT: i64 = 8;
const NEAR: i64 = 9;
const RELEASE: i64 = 10;
const CANCEL: i64 = 11;
const MAP_LEVEL: i64 = 12;
const AA_DECLARED: i32 = 11;

fn choice(first: i32, electric: i32, developer: i32, second: i32, focus: i64, source: i64) -> i32 {
    // First and second code unit, EV module, developer mode, saved
    // preference, protocol. A stale experiment never runs in normal mode.
    if !matches!(focus, 0 | 1) || !matches!(source, 0..=2) || !matches!(developer, 0 | 1) {
        return 0;
    }
    let regular = if focus == 1 { SHARED } else { 0 };
    if developer == 0 || (matches!(first, 0 | 48) && second == 0) {
        return regular;
    }
    let choice = match (first.saturating_sub(48), second, electric) {
        (1, 48, 0 | 1) => CP_ZOOM,
        (mode @ (TEST | FOCUS | VERTICAL..=BACK | CP_HOME), 0, 0 | 1) => mode,
        (STATION, 0, 1) => STATION,
        _ => return 0,
    };
    if regular != 0 && source == i64::from(AA) && choice >= VERTICAL {
        return regular; // a CP-only experiment does not take the AA control
    }
    choice
}

fn proof(mode: i32, key: i32) -> i32 {
    match (mode, key) {
        (STATION, ENTER) => 1, // station list revision and input identity
        (FOCUS | SHARED | VERTICAL..=BACK | CP_HOME, ENTER) => 2,
        _ => 0,
    }
}

fn one(key: &core::ffi::CStr) -> bool {
    let mut buf = [0u8; 128];
    super::hub::property(key, &mut buf) == 1 && buf[0] == b'1'
}

fn developer() -> bool {
    one(c"sys.danpung.diag")
}

fn electric() -> bool {
    one(c"sys.danpung.evm")
}

fn focus() -> bool {
    one(c"persist.danpung.knob.focus")
}

fn capabilities(dev: i32, regular: i32) -> i32 {
    // CarPlay creates the receiver before the scenario page can open.
    match (dev, regular) {
        (1, 0 | 1) => KNOB_WITH_TEST_KEYS,
        (0, 1) => KNOB,
        _ => 0,
    }
}

fn input_plan(source: i32, key: i32, dev: bool, ev: bool, regular: bool, value: &[u8]) -> i32 {
    if !matches!(source, AA | CP) || !matches!(key, TUNE_UP | TUNE_DOWN | ENTER) {
        return 0;
    }
    // Read the literal setting. Never turn malformed text into a new action.
    let (first, second) = match value {
        [] => (0, 0),
        [x] => (i32::from(*x), 0),
        [x, y] => (i32::from(*x), i32::from(*y)),
        _ => (-1, 0),
    };
    let mode = choice(
        first,
        ev.into(),
        dev.into(),
        second,
        regular.into(),
        source.into(),
    );
    (proof(mode, key) << 16) | mode
}

fn current_plan(source: i32, key: i32) -> Option<i32> {
    let dev = developer();
    let mut slot = [0u8; 128];
    let n = if dev {
        super::hub::property(c"sys.danpung.lab", &mut slot)
    } else {
        0
    };
    Some(input_plan(
        source, key, dev, dev && electric(), focus(), slot.get(..n)?,
    ))
}

#[inline(never)]
pub(crate) fn decide(op: i32, a: i32, b: i32, c: i32, d: i32, t: i64, u: i64) -> i32 {
    // Verify the reserved owner and delivery deadline independently of
    // the click mode. Delayed EV searches also work with the knob off.
    if matches!(op, 305 | 312) {
        let allowed = match op {
            312 => b == 3 && electric() && developer(),
            _ => b == 15,
        };
        return i32::from(
            matches!(a, AA | CP)
                && allowed
                && c == 0
                && d == 0
                && (0..=1_200).contains(&t.saturating_sub(u)),
        );
    }
    // A synchronous OEM send can re-enter the session hooks. Release only
    // on the same live registration. A relative AA step has no release.
    if op == 307 && t == 0 && u == 0 {
        return i32::from(
            d == 1
                && match (a, i64::from(b)) {
                    (AA, CLICK) => c == 0,
                    (CP, CLICK | ROTATE) => true,
                    _ => false,
                },
        );
    }
    if op == 308 && t == 0 && u == 0 && d == 0 {
        return match (a, b, c) {
            (AA, -18, _) => 2,
            (AA | CP, 0, 0) => 1,
            (AA | CP, 0, _) => 3,
            _ => 0,
        };
    }
    if op == 304 {
        return choice(a, b, c, d, t, u);
    }
    // Read a fresh decision before foreground checks, before sending and
    // immediately before a station selection. No settings survive a key.
    if op == 309 && c == 0 && d == 0 && t == 0 && u == 0 {
        return current_plan(a, b).unwrap_or(0);
    }
    if matches!(op, 310 | 311) && (a, b, c, d, t, u) == (0, 0, 0, 0, 0, 0) {
        if op == 311 {
            return i32::from(electric());
        }
        let dev = i32::from(developer());
        let regular = i32::from(focus());
        // One settings observation per receiver registration. AA uses bits
        // 0/1 and CP declares the capability mask from the upper bits.
        return dev | (regular << 1) | (capabilities(dev, regular) << 2);
    }
    if d != 0 || t != 0 || u != 0 {
        return 0;
    }
    if op == 301 && b == CP {
        return capabilities(a, c);
    }
    if c != 0 {
        return 0;
    }
    match op {
        // Only logical map keys are eligible. Volume, power and generic rotary
        // keys are left to the car, including after a physical button swap.
        300 => i32::from(matches!(a, TUNE_UP | TUNE_DOWN | ENTER) && matches!(b, 0 | 1)),
        306 => proof(a, b),
        // Native AA input returns -18 for a missing key binding.
        303 if a == -18 => 2,
        303 if a == 0 && b != 0 => 3,
        303 if a == 0 => 1,
        _ => 0,
    }
}

pub(crate) fn evaluate(
    op: i32,
    a: i32,
    b: i32,
    c: i32,
    words: &mut [i32],
    x: i64,
    y: i64,
) -> Option<i64> {
    match op {
        300 if matches!(a, AA | CP) => {
            // A turn can be interleaved between press and release. Cancel the
            // click but do not give the OEM an orphan release from our hold.
            let (state, extra) = words.split_at_mut_checked(6)?;
            let (text, journal) = extra.split_at_mut_checked(36)?;
            let [held, high, valid, lo, hi, event] = journal else {
                return None;
            };
            // Even a release with no report reuses the argument words. A nested
            // callback invalidates its caller's report, not its OEM key-up.
            *event = event.wrapping_add(1);
            // A positive foreground check cannot prove that DOWN and UP
            // still refer to the same phone, AA window or native input.
            let stale_release = matches!(y, 3 | 5 | 7) && *held == b && b != 0;
            let plan = key(a, b, c, state, x, y)?;
            let [code, action, flags, _, start, value] = state else {
                return None;
            };
            if *held != b || y != 1 || x < 0 || *flags < 0 || *flags & (0x20 | 0x80 | 0x4000) != 0 {
                *held = 0;
            }
            if plan == HOLD {
                *held = b;
                *high = (x >> 32) as i32;
                let ticket = watch(text);
                *valid = i32::from(ticket.is_some());
                let id = ticket.unwrap_or_default();
                *lo = id as i32;
                *hi = (id >> 32) as i32;
            }
            if *code == ENTER && *action == 1 {
                let ours = core::mem::take(held) != 0;
                let at = (i64::from(*high) << 32) | i64::from(*start as u32);
                let fresh = (0..=1_000).contains(&x.saturating_sub(at));
                let id = (u64::from(*hi as u32) << 32) | u64::from(*lo as u32);
                let matches = plan != NEAR || (*valid == 1 && watch(text) == Some(id));
                *valid = 0;
                if stale_release || (ours && (plan == SKIP || !fresh || !matches)) {
                    return Some(CANCEL);
                }
                if matches!(plan, CLICK | NEAR) && !ours {
                    return Some(SKIP);
                }
            }
            if a == CP && matches!(plan, CLICK | ROTATE) {
                // The OEM OnKnob ABI is button/home/back, X, Y, wheel. Use
                // a full signed deflection and return every report to neutral.
                let [select, home, back, dx, dy, turn, ..] = text else {
                    return None;
                };
                [*select, *home, *back, *dx, *dy, *turn] = match (plan, *value) {
                    (ROTATE, amount) => [0, 0, 0, 0, 0, amount],
                    (CLICK, 23) => [1, 0, 0, 0, 0, 0],
                    (CLICK, 3) => [0, 1, 0, 0, 0, 0],
                    (CLICK, 4) => [0, 0, 1, 0, 0, 0],
                    (CLICK, 19) => [0, 0, 0, 0, -127, 0],
                    (CLICK, 20) => [0, 0, 0, 0, 127, 0],
                    (CLICK, 21) => [0, 0, 0, -127, 0, 0],
                    (CLICK, 22) => [0, 0, 0, 127, 0, 0],
                    _ => return None,
                };
            }
            Some(plan)
        }
        // Register exactly the two events used by focus and selection. The
        // registration, like the CP knob, lives across scenario changes.
        301 if matches!((a, c), (1, 0 | 1) | (0, 1)) && b == 9 && x == 0 && y == 0 => {
            let [88, 87, 84, 91, 65538, 126, 127, 65537, 65540, wheel, select] = words else {
                return None;
            };
            *wheel = 65536;
            *select = 23;
            Some(i64::from(AA_DECLARED))
        }
        // The low bit indicates a retired callback. A current callback
        // carries its originating mode, even if a reentrant send changed it.
        303 if matches!(a, AA | CP) && y & 1 == 0 => {
            let mode = i32::try_from(y >> 1).ok()?;
            if !matches!(mode, 0 | TEST | FOCUS..=BACK | CP_HOME | CP_ZOOM | SHARED) {
                return None;
            }
            result(a, i64::from(b), c, words, x, mode != SHARED)
        }
        // A retired action may consume a sent key but must not publish
        // diagnostics or a station selection over a newer event or phone.
        303 if matches!(a, AA | CP) && y == 1 => Some(i64::from(
            (a == CP && i64::from(b) == MAP_LEVEL) || (matches!(i64::from(b), CLICK | ROTATE) && (a == AA || matches!(c, 1 | 3))),
        )),
        _ => None,
    }
}

fn key(
    source: i32,
    mode: i32,
    registered: i32,
    words: &mut [i32],
    now: i64,
    active: i64,
) -> Option<i64> {
    let [code, action, flags, pending, start, value] = words else {
        return None;
    };
    *value = 0;
    let (code, action, flags) = (*code, *action, *flags);
    if !matches!(code, TUNE_UP | TUNE_DOWN | ENTER) || !matches!(action, 0 | 1) {
        return Some(0);
    }
    let was = *pending;
    *pending = 0;
    if !matches!(mode, TEST | FOCUS..=BACK | CP_HOME | CP_ZOOM | SHARED) {
        return Some(0);
    }
    if active != 1 || now < 0 || flags < 0 || flags & (0x20 | 0x80 | 0x4000) != 0 {
        return Some(SKIP);
    }
    if mode == TEST {
        return Some(OBSERVE);
    }
    // Release never sends a second event. Only claim a matching release
    // for a down we already owned, even when a mode changes between them.
    if code != ENTER && action != 0 {
        return Some(if was == code { RELEASE } else { 0 });
    }
    let bound = match (source, mode) {
        (_, STATION) => true,
        (AA, VERTICAL | HORIZONTAL | BACK | CP_HOME | CP_ZOOM) => return Some(UNSUPPORTED),
        (CP, SHARED | FOCUS) => matches!(registered, KNOB | KNOB_WITH_TEST_KEYS),
        (CP, _) => registered == KNOB_WITH_TEST_KEYS,
        (AA, _) => registered == AA_DECLARED,
        _ => false,
    };
    if !bound {
        if mode == SHARED { return Some(SKIP); }
        if source == AA && action == 0 {
            *pending = code;
        }
        return Some(RECONNECT);
    }
    if mode == CP_ZOOM && code == ENTER {
        return Some(OBSERVE);
    }
    if code == ENTER {
        if action == 0 {
            // A second DOWN is a repeat. Never turn the following release
            // into a short click or reuse a stale press from a different mode.
            *pending = if matches!(was, 0 | TUNE_UP | TUNE_DOWN) {
                mode
            } else {
                -1
            };
            *start = now as i32;
            return Some(HOLD);
        }
        if was != mode || (now as u32).wrapping_sub(*start as u32) > 1_000 {
            return Some(SKIP);
        }
        if mode == STATION {
            return Some(NEAR);
        }
        *value = match mode {
            BACK => 4,
            CP_HOME => 3,
            _ => 23,
        };
        return Some(CLICK);
    }
    if mode == STATION {
        *pending = code;
        return Some(SELECT);
    }
    if matches!(mode, VERTICAL | HORIZONTAL) {
        *pending = code;
        *value = match (mode, code == TUNE_UP) {
            (VERTICAL, true) => 20,
            (VERTICAL, false) => 19,
            (HORIZONTAL, true) => 22,
            _ => 21,
        };
        return Some(CLICK);
    }
    let count = match flags & 0xf0000 {
        0 | 0x10000 => 1,
        0x20000 => 2,
        0x40000 => 3,
        0x80000 if flags >> 20 > 0 => (flags >> 20).min(8),
        _ => return Some(SKIP),
    };
    *pending = code;
    if mode == CP_ZOOM {
        // One direct request per physical DOWN. Do not multiply accelerated
        // wheel deltas or submit a HID press or release alongside the request.
        *value = if code == TUNE_UP { 1 } else { -1 };
        return Some(MAP_LEVEL);
    }
    let count = if matches!(mode, BACK | CP_HOME) {
        1
    } else {
        count
    };
    *value = if code == TUNE_UP {
        count
    } else {
        count.saturating_neg()
    };
    Some(ROTATE)
}

// Kept in the JNI session so that a new connection never inherits a down.
// Bits 0..2 are consume, publish and pick. The remaining bits are the length
// of the ASCII event starting at words[6]. No user input is copied to logs.
fn result(source: i32, op: i64, status: i32, words: &mut [i32], seq: i64, publish: bool) -> Option<i64> {
    let (args, rest) = words.split_at_mut_checked(6)?;
    let out = rest.get_mut(..36)?;
    let [code, action, _, pending, _, value] = args else {
        return None;
    };
    if !matches!(*code, TUNE_UP | TUNE_DOWN | ENTER) || !matches!(*action, 0 | 1) {
        return None;
    }
    let aa = source == AA;
    let (name, take): (&[u8], bool) = match op {
        OBSERVE => (b"input", true),
        SKIP => (b"blocked", false),
        HOLD => (b"hold", true),
        UNSUPPORTED => (b"unsupported", false),
        RECONNECT => (b"reconnect", aa),
        // A valid developer AA key belongs to the experiment. Passing it
        // through on native rejection only triggers stock's unsupported OSD.
        CLICK | ROTATE => match status {
            1 if op == ROTATE => (b"rotate", true),
            1 if *value == 3 => (b"home", true),
            1 if *value == 4 => (b"back", true),
            1 if matches!(*value, 19 | 20) => (b"vertical", true),
            1 if matches!(*value, 21 | 22) => (b"horizontal", true),
            1 => (b"click", true),
            2 => (b"unbound", aa),
            3 => (b"partial", true),
            _ => (b"failed", aa),
        },
        MAP_LEVEL if source == CP => match status {
            1 if *value == 1 => (b"mapin", true),
            1 => (b"mapout", true),
            2 => (b"mapbusy", true),
            _ => (b"mapnone", true),
        },
        SELECT => (b"select", true),
        NEAR => (b"near", true),
        CANCEL => (b"cancel", true),
        RELEASE => return Some(1),
        _ => return Some(0),
    };
    if !take {
        *pending = 0;
    }
    if !publish {
        return Some(i64::from(take));
    }
    let mut n = 0usize;
    let mut append = |s: &[u8]| -> Option<()> {
        for &byte in s {
            *out.get_mut(n)? = byte.into();
            n = n.checked_add(1)?;
        }
        Some(())
    };
    append(if aa { b"aa," } else { b"cp," })?;
    append(match *code {
        TUNE_UP => b"223,",
        TUNE_DOWN => b"224,",
        _ => b"243,",
    })?;
    append(if *action == 0 { b"down," } else { b"up," })?;
    let mut digits = [0u8; 8];
    let mut value = seq as u32 & 0x00ff_ffff;
    let mut i = digits.len();
    loop {
        i = i.checked_sub(1)?;
        *digits.get_mut(i)? = b'0'.wrapping_add((value % 10) as u8);
        value /= 10;
        if value == 0 {
            break;
        }
    }
    append(digits.get(i..)?)?;
    append(b",")?;
    append(name)?;
    Some((n as i64) << 3 | 2 | i64::from(take) | if op == NEAR { 4 } else { 0 })
}

fn nibble(c: u8) -> Option<u8> {
    match c {
        b'0'..=b'9' => Some(c.wrapping_sub(b'0')),
        b'a'..=b'f' => Some(c.wrapping_sub(b'a').wrapping_add(10)),
        _ => None,
    }
}

/// Describe the actual receiver stage before DCore releases a place name.
pub(super) fn hello(source: i32, token: i32) -> Option<&'static [u8]> {
    Some(match (source, token) {
        (CP, ..=0) => b"nosession\n",
        (AA, -6) => b"owner\n",
        (AA, -5) => b"classic\n",
        (AA, -4) => b"register\n",
        (AA, -3) => b"disabled\n",
        (AA, -2) => b"notready\n",
        (AA, 0) => b"notopen\n",
        (AA | CP, 1..) => b"ready\n",
        _ => return None,
    })
}

pub(super) fn lease(source: i32, text: &[u8]) -> bool {
    let prefix: &[u8] = match source {
        AA => b"aa.",
        CP => b"cp.",
        _ => return false,
    };
    text.strip_prefix(prefix)
        .is_some_and(|id| id.len() == 16 && id.iter().all(|&b| nibble(b).is_some()))
}

fn watch(text: &[i32]) -> Option<u64> {
    let mut id = 0u64;
    for word in text.get(..16)? {
        id = (id << 4) | u64::from(nibble(u8::try_from(*word).ok()?)?);
    }
    Some(id)
}

// Only the local, UID-checked DCore socket can supply a go record. The
// payload is UTF-8 search text. Never accept a URI scheme from the caller.
pub(super) fn destination(source: i32, raw: &[u8], out: &mut super::wire::Output) -> Option<()> {
    let (op,hex) = raw.split_at_checked(3)?;
    let (prefix, suffix): (&[u8], &[u8]) = match (source,op) {
        (AA,b"go ") => (b"geo:0,0?q=",b""),
        (CP,b"go ") => (b"https://maps.apple.com/directions?destination=", b"&mode=driving"),
        (CP,b"gg ") => (b"comgooglemaps://?daddr=",b"&directionsmode=driving"),
        (CP,b"nm ") => (b"nmap://search?query=",b"&appname=kr.danpung.manager"),
        (CP,b"kk ") => (b"kakaomap://search?q=",b""),
        _ => return None,
    };
    if hex.is_empty() || hex.len() & 1 != 0 {
        return None;
    }
    let mut buf = [0; 160];
    let name = buf.get_mut(..hex.len() >> 1)?;
    let (pairs, tail) = hex.as_chunks::<2>();
    if !tail.is_empty() {
        return None;
    }
    for (v, [a, b]) in name.iter_mut().zip(pairs) {
        *v = (nibble(*a)? << 4) | nibble(*b)?;
    }
    let s = core::str::from_utf8(name).ok()?;
    if s.trim().is_empty() || s.chars().any(char::is_control) {
        return None;
    }
    let plain = |b: u8| b.is_ascii_alphanumeric() || b"-._~".contains(&b);
    let n = name.iter().fold(prefix.len(), |n, &b| {
        n.saturating_add(if plain(b) { 1 } else { 3 })
    });
    if source == AA {
        // 0x8001, CarIntentNotification {type: NAVIGATE, metadata: geo URI}
        out.bytes(&[0x80, 0x01, 0x08, 0x01, 0x12])?;
        if n >= 128 {
            out.bytes(&[(n as u8) | 0x80, (n >> 7) as u8])?;
        } else {
            out.bytes(&[n as u8])?;
        }
    }
    out.bytes(prefix)?;
    let digits = b"0123456789ABCDEF";
    for &b in name.iter() {
        if plain(b) {
            out.bytes(&[b])?;
        } else {
            out.bytes(&[
                b'%',
                *digits.get(usize::from(b >> 4))?,
                *digits.get(usize::from(b & 15))?,
            ])?;
        }
    }
    out.bytes(suffix)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{format, vec::Vec};

    #[test]
    fn knob_and_selection_proof_are_one_validated_decision() {
        for source in [AA, CP] {
            for key in [ENTER, TUNE_UP, TUNE_DOWN] {
                for dev in 0..=1 {
                    for ev in 0..=1 {
                        for focus in 0..=1 {
                            for a in -1..=60 {
                                for d in [0, 48, 49] {
                                    let mode = decide(304, a, ev, dev, d, focus, i64::from(source));
                                    let need = decide(306, mode, key, 0, 0, 0, 0);
                                    let bytes = [a as u8, d as u8];
                                    let value = if d == 0 { &bytes[..1] } else { &bytes[..] };
                                    assert_eq!(input_plan(source, key, dev == 1, ev == 1, focus == 1, value),
                                               mode | (need << 16));
                                }
                            }
                        }
                    }
                }
            }
        }
        for (source, key) in [(0, ENTER), (CP, 24), (AA, -1), (3, ENTER), (AA, i32::MAX)] {
            assert_eq!(input_plan(source, key, true, true, true, b"3"), 0);
        }
        for malformed in [b"001".as_slice(), b" 1", b"+1", b"10 ", b"1234"] {
            assert_eq!(input_plan(CP, ENTER, true, true, true, malformed), 0);
            assert_eq!(input_plan(CP, ENTER, false, true, false, malformed), 0);
        }
        assert_eq!(input_plan(AA, TUNE_UP, false, false, false, b""), 0);
        assert_eq!(input_plan(AA, TUNE_UP, false, false, true, b"10"), SHARED);
        assert_eq!(input_plan(CP, ENTER, true, true, false, b"4"), STATION | (1 << 16));
    }

    #[test]
    fn retired_reports_never_release_or_publish_to_the_next_registration() {
        for source in [AA, CP] {
            for action in 0..12 {
                for first in [-18, -1, 0, 1] {
                    let allowed = source == AA && action == 6 && first == 0
                        || source == CP && matches!(action, 6 | 7);
                    assert_eq!(
                        decide(307, source, action, first, 1, 0, 0),
                        i32::from(allowed)
                    );
                    assert_eq!(decide(307, source, action, first, 0, 0, 0), 0);
                }
                for status in 0..4 {
                    let mut words = [55; 48];
                    let take = matches!(action, 6 | 7) && (source == AA || matches!(status, 1 | 3));
                    assert_eq!(
                        evaluate(303, source, action, status, &mut words, 5, 1),
                        Some(i64::from(take))
                    );
                    assert_eq!(words, [55; 48]);
                }
            }
            assert_eq!(decide(308, source, 0, 0, 0, 0, 0), 1);
            assert_eq!(decide(308, source, 0, -1, 0, 0, 0), 3);
            assert_eq!(
                decide(308, source, -18, 0, 0, 0, 0),
                if source == AA { 2 } else { 0 }
            );
        }
        assert_eq!(decide(306, STATION, ENTER, 0, 0, 0, 0), 1);
        for mode in [FOCUS, SHARED, VERTICAL, HORIZONTAL, BACK, CP_HOME] {
            assert_eq!(decide(306, mode, ENTER, 0, 0, 0, 0), 2);
            assert_eq!(decide(306, mode, TUNE_UP, 0, 0, 0, 0), 0);
        }
        for mode in [0, TEST, CP_ZOOM] {
            assert_eq!(decide(306, mode, ENTER, 0, 0, 0, 0), 0);
        }
    }

    #[test]
    fn changed_input_takes_only_an_owned_release_and_clears_the_ticket() {
        for (source, keys) in [(AA, AA_DECLARED), (CP, KNOB_WITH_TEST_KEYS)] {
            for mode in [FOCUS, SHARED, STATION] {
                for facts in [3, 5, 7] {
                    let mut row = [0; 48];
                    row[0] = ENTER;
                    let mut press = |action, evidence| {
                        row[1] = action;
                        evaluate(300, source, mode, keys, &mut row, 50, evidence)
                    };
                    assert_eq!(press(1, facts), Some(SKIP));
                    assert_eq!(press(0, 1), Some(HOLD));
                    assert_eq!(press(1, facts), Some(CANCEL));
                    assert_eq!(press(1, 1), Some(SKIP));
                    assert_eq!(press(0, facts), Some(SKIP));
                    assert_eq!(press(1, 1), Some(SKIP));
                }
            }
        }
    }
    #[test]
    fn direct_map_zoom_is_one_cp_request_and_never_a_hid_event() {
        assert_eq!(decide(304, 49, 0, 1, 48, 0, 0), CP_ZOOM);
        for (first, second, dev) in [(49,49,1),(49,48,0),(48,49,1),(58,0,1)] {
            assert_eq!(decide(304, first, 1, dev, second, 0, 0), 0);
        }
        for (code, dir) in [(TUNE_UP, 1), (TUNE_DOWN, -1)] {
            let mut w = [code,0,0x680000,0,0,0];
            assert_eq!(key(AA,CP_ZOOM,AA_DECLARED,&mut w,44,1),Some(UNSUPPORTED));
            assert_eq!(key(CP,CP_ZOOM,FOCUS,&mut w,44,0),Some(SKIP));
            assert_eq!(key(CP,CP_ZOOM,FOCUS,&mut w,44,1),Some(MAP_LEVEL));
            assert_eq!(w[5],dir);
            w[1]=1;
            assert_eq!(key(CP,CP_ZOOM,FOCUS,&mut w,45,1),Some(RELEASE));
        }
    }

    #[test]
    fn ordinary_control_never_arms_other_actions_or_publishes_test_events() {
        for (protocol, registered) in [(AA, AA_DECLARED), (CP, KNOB)] {
            let source = i64::from(protocol);
            for old in 0..=255 {
                for ev in 0..=1 {
                    assert_eq!(decide(304, old, ev, 0, 0, 0, source), 0);
                    assert_eq!(decide(304, old, ev, 0, 0, 1, source), SHARED);
                }
            }
            assert_eq!(decide(304, 48, 0, 1, 0, 1, source), SHARED);
            assert_eq!(decide(304, 49, 0, 1, 0, 1, source), TEST);
            assert_eq!(decide(304, 49, 0, 1, 48, 1, source), if protocol == CP { CP_ZOOM } else { SHARED });
            let mut row = [0; 48];
            for key in 0..=511 {
                row.fill(0);
                row[0] = key;
                let op = evaluate(300, protocol, SHARED, registered, &mut row, 800, 1).unwrap();
                assert_eq!(op, match key { TUNE_UP | TUNE_DOWN => ROTATE, ENTER => HOLD, _ => 0 });
                if op > 0 {
                    assert_eq!(evaluate(303, protocol, op as i32, 1, &mut row, 7, i64::from(SHARED) << 1), Some(1));
                }
            }
            for (from, to) in [(SHARED, FOCUS), (FOCUS, SHARED)] {
                row.fill(0);
                row[0] = ENTER;
                assert_eq!(evaluate(300, protocol, from, registered, &mut row, 1, 1), Some(HOLD));
                row[1] = 1;
                assert_ne!(evaluate(300, protocol, to, registered, &mut row, 11, 1), Some(CLICK));
            }
        }
    }

    #[test]
    fn declarations_follow_saved_focus_or_developer_capability_not_the_previous_mode() {
        let base = [88, 87, 84, 91, 65538, 126, 127, 65537, 65540, 0, 0];
        for (diag, len) in [(0, 9), (2, 9), (1, 8), (1, 10)] {
            let mut keys = base;
            assert_eq!(evaluate(301, diag, len, 0, &mut keys, 0, 0), None);
            assert_eq!(keys, base);
        }
        let mut keys = base;
        assert_eq!(evaluate(301, 1, 9, 0, &mut keys, 0, 0), Some(11));
        assert_eq!(
            keys,
            [88, 87, 84, 91, 65538, 126, 127, 65537, 65540, 65536, 23]
        );
        keys[2] = 83;
        assert_eq!(evaluate(301, 1, 9, 0, &mut keys, 0, 0), None);
        assert_eq!(decide(301, 1, CP, 0, 0, 0, 0), KNOB_WITH_TEST_KEYS);
        assert_eq!(decide(301, 0, CP, 0, 0, 0, 0), 0);
        assert_eq!(decide(301, 2, CP, 0, 0, 0, 0), 0);
        for mode in 0..=4 {
            assert_eq!(decide(304, 48 + mode, 1, 0, 0, 0, 0), 0);
            assert_eq!(
                decide(304, 48 + mode, 1, 1, 0, 0, 0),
                if mode == 2 { 0 } else { mode }
            );
        }
        assert_eq!(decide(304, 52, 0, 1, 0, 0, 0), 0);
        assert_eq!(decide(304, i32::MIN, 0, 1, 0, 0, 0), 0);
    }

    #[test]
    fn only_focus_moves_the_android_cursor_and_retired_modes_stay_off() {
        for m in 0..10 {
            let enabled = if matches!(m, 2 | 8) { 0 } else { m };
            assert_eq!(decide(304, 48 + m, 1, 1, 0, 0, 0), enabled);
            assert_eq!(
                decide(304, 48 + m, 0, 1, 0, 0, 0),
                if m == 4 { 0 } else { enabled }
            );
            assert_eq!(decide(304, 48 + m, 1, 0, 0, 0, 0), 0);
        }
        for m in [VERTICAL, HORIZONTAL, BACK, CP_HOME] {
            let mut w = [223, 0, 0, 0, 0, 0];
            assert_eq!(key(AA, m, AA_DECLARED, &mut w, 100, 1), Some(UNSUPPORTED));
        }
        for source in [AA, CP] {
            let mut w = [224, 0, 0, 0, 0, 0];
            assert_eq!(key(source, 8, AA_DECLARED, &mut w, 10, 1), Some(0));
        }
    }

    #[test]
    fn axis_and_button_reports_do_not_carry_a_previous_wheel_turn() {
        for (m, code, wire) in [
            (3, 223, [0, 0, 0, 0, 0, 3]),
            (3, 224, [0, 0, 0, 0, 0, -3]),
            (5, 223, [0, 0, 0, 0, 127, 0]),
            (5, 224, [0, 0, 0, 0, -127, 0]),
            (6, 223, [0, 0, 0, 127, 0, 0]),
            (6, 224, [0, 0, 0, -127, 0, 0]),
            (7, 223, [0, 0, 0, 0, 0, 1]),
            (9, 224, [0, 0, 0, 0, 0, -1]),
            (5, 243, [1, 0, 0, 0, 0, 0]),
            (7, 243, [0, 0, 1, 0, 0, 0]),
            (9, 243, [0, 1, 0, 0, 0, 0]),
        ] {
            let mut r = [0; 48];
            r[0] = code;
            r[2] = if code == 243 { 0 } else { 0x380000 };
            r[6..12].fill(42);
            let op = evaluate(300, CP, m, 3, &mut r, 100, 1);
            if code == 243 {
                assert_eq!(op, Some(HOLD));
                r[1] = 1;
                assert_eq!(evaluate(300, CP, m, 3, &mut r, 140, 1), Some(CLICK));
            } else {
                assert!(matches!(op, Some(ROTATE | CLICK)));
            }
            assert_eq!(&r[6..12], &wire);
        }
    }

    #[test]
    fn only_logical_tune_single_down_and_matching_short_click() {
        for ignored in [24, 25, 91, 232, 235, 236, 237, 238, 260, 279] {
            assert_eq!(decide(300, ignored, 0, 0, 0, 0, 0), 0);
        }
        for src in [AA, CP] {
            let reg = if src == AA { AA_DECLARED } else { FOCUS };
            let mut w = [TUNE_DOWN, 0, 0x380000, 0, 0, 0];
            assert_eq!(key(src, 0, 0, &mut w, 1, 1), Some(0));
            assert_eq!(key(src, 1, 0, &mut w, 1, 1), Some(OBSERVE));
            assert_eq!(key(src, 3, 0, &mut w, 1, 1), Some(RECONNECT));
            assert_eq!(key(src, 3, reg, &mut w, 1, 0), Some(SKIP));
            assert_eq!(key(src, 3, reg, &mut w, 1, 1), Some(ROTATE));
            assert_eq!(w.last(), Some(&-3));
            let mut click = [243, 0, 0, 0, 0, 0];
            assert_eq!(key(src, 4, 0, &mut click, 100, 1), Some(HOLD));
            click[1] = 1;
            assert_eq!(key(src, 4, 0, &mut click, 200, 1), Some(NEAR));
            assert_eq!(key(src, 4, 0, &mut click, 220, 1), Some(SKIP));
            for (cancel, time, active) in
                [(0x80, 220, 1), (0x20, 250, 1), (0, 1201, 1), (0, 260, 0)]
            {
                let mut w = [ENTER, 0, 0, 0, 0, 0];
                assert_eq!(key(src, 3, reg, &mut w, 100, 1), Some(HOLD));
                w[1] = 1;
                w[2] = cancel;
                assert_eq!(key(src, 3, reg, &mut w, time, active), Some(SKIP));
            }
        }
        let mut w = [223, 0, 0x10000, 0, 0, 0];
        assert_eq!(key(CP, 2, 2, &mut w, 10, 1), Some(0));
        assert_eq!(key(AA, 2, AA_DECLARED, &mut w, 10, 1), Some(0));
        assert_eq!(w.last(), Some(&0));
    }

    #[test]
    fn interleaved_turn_cancels_owned_station_press_and_preserves_receipts() {
        let mut data = [0; 48];
        for (code, act, flags, expected) in [
            (ENTER, 0, 0, HOLD),
            (TUNE_UP, 0, 0x180000, SELECT),
            (TUNE_UP, 1, 0x182000, RELEASE),
            (ENTER, 1, 0, CANCEL),
            (ENTER, 1, 0, SKIP),
        ] {
            data[..3].copy_from_slice(&[code, act, flags]);
            assert_eq!(
                evaluate(300, AA, STATION, AA_DECLARED, &mut data, 300, 1),
                Some(expected)
            );
            let result = evaluate(303, AA, expected as i32, 0, &mut data, -1, 0).unwrap();
            assert_eq!(
                result & 7,
                match expected {
                    RELEASE => 1,
                    SKIP => 2,
                    _ => 3,
                }
            );
            if expected == CANCEL {
                let record: Vec<u8> = data[6..]
                    .iter()
                    .take((result >> 3) as usize)
                    .map(|v| *v as u8)
                    .collect();
                assert_eq!(record, b"aa,243,up,16777215,cancel");
            }
        }
    }

    fn encode(src: i32, payload: &[u8]) -> Option<Vec<u8>> {
        let mut dst = [0; 640];
        let mut out = super::super::wire::Output::new(&mut dst);
        destination(src, payload, &mut out)?;
        Some(out.slice().to_vec())
    }

    #[test]
    fn tickets_and_elapsed_high_word_belong_to_the_down_event() {
        for (age, replace, plan) in [
            (999, false, NEAR),
            (1000, false, NEAR),
            (1001, false, CANCEL),
            (1, true, CANCEL),
            ((1i64 << 32) + 1, false, CANCEL),
            (-1, false, CANCEL),
        ] {
            let mut row = [0; 48];
            row[0] = ENTER;
            row[6..22].fill(97);
            let start = (1i64 << 32) - 8;
            assert_eq!(
                evaluate(300, AA, STATION, 0, &mut row, start, 1),
                Some(HOLD)
            );
            row[1] = 1;
            if replace {
                row[21] = 98;
            }
            assert_eq!(
                evaluate(300, AA, STATION, 0, &mut row, start + age, 1),
                Some(plan)
            );
        }
        for age in [-1, 0, 1_200, 1_201] {
            for flags in 0..16 {
                assert_eq!(
                    decide(305, CP, flags, 0, 0, 5 + age, 5),
                    i32::from(flags == 15 && (0..=1_200).contains(&age))
                );
            }
        }
    }

    #[test]
    fn lease_is_process_specific_and_has_a_complete_id() {
        assert!(lease(CP, b"cp.0123456789abcdef"));
        assert!(lease(AA, b"aa.0123456789abcdef"));
        for bad in [
            "aa.0123456789abcdef",
            "cp.0123456789abcde",
            "cp.0123456789ABCDEF",
            "cp.0123456789abcdef0",
            "cp.0123456789abcde/",
            "cp.0123456789abcde\0",
        ] {
            assert!(!lease(CP, bad.as_bytes()));
        }
    }

    #[test]
    fn authenticated_search_is_always_escaped_and_bounded() {
        let e = b"go 41";
        assert_eq!(
            encode(AA, e).as_deref(),
            Some(&b"\x80\x01\x08\x01\x12\x0bgeo:0,0?q=A"[..])
        );
        assert_eq!(
            encode(CP, b"go eab08020263f232f").as_deref(),
            Some(&b"https://maps.apple.com/directions?destination=%EA%B0%80%20%26%3F%23%2F&mode=driving"[..])
        );
        for op in ["gg", "kk", "nm"] {
            assert_eq!(encode(AA, format!("{op} 41").as_bytes()), None);
            assert_eq!(encode(CP, format!("{op} {}", "61".repeat(161)).as_bytes()), None);
            assert_eq!(encode(CP, format!("{op} 0a").as_bytes()), None);
            let u = encode(CP, format!("{op} {}", "23".repeat(160)).as_bytes()).unwrap();
            assert!(core::str::from_utf8(&u).unwrap().contains(&"%23".repeat(160)));
        }
        let long = format!("go {}", "23".repeat(160));
        let encoded = encode(AA, long.as_bytes()).unwrap_or_default();
        assert_eq!(encoded.get(..7), Some(&b"\x80\x01\x08\x01\x12\xea\x03"[..]));
        assert_eq!(encoded.len(), 497);
        let url = encode(CP, long.as_bytes()).unwrap();
        assert_eq!(url, format!("https://maps.apple.com/directions?destination={}&mode=driving", "%23".repeat(160)).as_bytes());
        assert_eq!(encode(CP, format!("{long}23").as_bytes()), None);
        for invalid in [
            "go ",
            "go 20",
            "go 27f",
            "go 41zz",
            "go ff",
            "go 41420d",
            "do 41",
        ] {
            assert_eq!(encode(CP, invalid.as_bytes()), None);
        }
        assert_eq!(encode(AA, format!("{long}23").as_bytes()), None);
        assert_eq!(encode(3, e), None);
    }
}
