// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO startup stamps are wall-clock values. A later time (clock reset)
//! still counts against the current boot. Idle checks use elapsed time.
use super::wire::Output;
use d_kitkat_rt::{digits::unsigned, numeric_line::Line};
const WINDOW: i64 = 600_000;
const STARTS: i32 = 2;
const HEALTHY_MS: i32 = 60_000;

pub(super) fn describe(code: i32, text: &mut Line<'_>) -> Option<()> {
    match code {
        1 => text.add(b"cp_climate off"),
        2 => text.add(b"gate flag absent"),
        3 => text.add(b"crash guard (file_error)"),
        4 => {
            text.add(b"crash guard (")?;
            text.num(STARTS)?;
            text.add(b" starts in ")?;
            text.long(WINDOW / 60_000)?;
            text.add(b" min, cleared after a ")?;
            text.num(HEALTHY_MS / 1000)?;
            text.add(b" s CarPlay session)")
        }
        _ => None,
    }
}

fn stamp(mut bytes: &[u8]) -> Option<Option<i64>> {
    while let [b' ' | 9, ..] = bytes {
        bytes = bytes.get(1..)?;
    }
    while let [.., b' ' | 9] = bytes {
        bytes = bytes.get(..bytes.len().checked_sub(1)?)?;
    }
    if bytes.is_empty() {
        return Some(None);
    }
    let mut digits = [0; 19];
    let text = digits.get_mut(..bytes.len())?;
    for (digit, &c) in text.iter_mut().zip(bytes) {
        *digit = i32::from(c);
    }
    Some(Some(unsigned(text)?))
}

// Big-endian count and number of bytes to retain (-1 = not releasable),
// followed by the new record only when admission is authorized.
pub(super) fn history(hi: i32, lo: i32, mut bytes: &[u8], out: &mut Output) -> Option<()> {
    let now = (i64::from(hi) << 32) | i64::from(lo as u32);
    if now < 0 || bytes.len() > 2048 {
        return None;
    }
    let (mut n, mut lines, mut first) = (0i32, 0i32, None);
    while !bytes.is_empty() {
        lines = lines.wrapping_add(1);
        if lines > 64 {
            return None;
        }
        let len = bytes
            .iter()
            .position(|b| matches!(*b, 10 | 13))
            .unwrap_or(bytes.len());
        let (line, rest) = bytes.split_at_checked(len)?;
        bytes = match rest {
            [13, 10, tail @ ..] | [_, tail @ ..] => tail,
            [] => rest,
        };
        if let Some(t) = stamp(line)? {
            if now.saturating_sub(t) < WINDOW {
                n = n.wrapping_add(1);
                first = Some(t);
            }
        }
    }
    out.int(n)?;
    if n >= STARTS {
        return out.int(-1);
    }
    let mut buf = [0; 40];
    let mut text = Line(&mut buf, 0);
    if let Some(t) = first {
        text.long(t)?;
        text.add(b"\n")?;
    }
    out.int(if first.is_some_and(|t| t >= now) {
        -1
    } else {
        text.1 as i32
    })?;
    text.long(now)?;
    text.add(b"\n")?;
    out.bytes(text.0.get(..text.1)?)
}

// The generation file belongs to the same process-private guard as the
// bounded history. A watch never advances it. Only its exact owner may
// remove a record. MAX is an invalid sentinel even after a successful read.
fn journal(action: i32, length: i32, facts: i32, revision: i64, expected: i64) -> i64 {
    if !matches!((length, revision), (0, 0) | (8, 1..=i64::MAX)) || revision == i64::MAX {
        return -1;
    }
    let allowed = match action {
        1 => facts == 1, // admission follows history inspection
        2 => facts == 7 && revision == expected && revision > 0, // owned release, no time reversal
        3 if facts == 1 => return revision, // healthy watcher
        4 => facts == 3 && revision == expected, // healthy clear
        _ => false,
    };
    if !allowed { return -1; }
    revision.checked_add(1).filter(|v| *v < i64::MAX).unwrap_or(-1)
}

// The caller holds the cross-process lease during this exchange. Validate
// both the revision and the bytes, including an equal-byte replacement.
// No path, file handle or wall clock is obtained inside the projection DSO.
pub(super) fn mutate(
    action: i32, length: i32, n: i32, input: &[u8], out: &mut Output,
) -> Option<()> {
    if !(0..=2048).contains(&n) {
        return None;
    }
    let (head, payload) = input.split_first_chunk::<32>()?;
    let &[a, b, c, d] = head.as_chunks::<8>().0 else { return None };
    let [live, expected, now, start] = [a, b, c, d].map(i64::from_be_bytes);
    let (raw, claim) = payload.split_at_checked(n as usize)?;
    let facts = match action {
        1 | 3 if claim.is_empty() => 1,
        2 if raw == claim && now >= start && start >= 0 => 7,
        4 if raw == claim => 3,
        _ => return None,
    };
    let next = journal(action, length, facts, live, expected);
    if next < 0 { return None; }
    out.bytes(&next.to_be_bytes())?;
    if action == 2 {
        // A releasable admission has exactly one terminal stamp and at most
        // one strictly older predecessor. Never trust a VM truncation length.
        let [body @ .., b'\n'] = raw else { return None };
        let mut lines = body.split(|v| *v == b'\n');
        let first = stamp(lines.next()?)??;
        let keep = if let Some(last) = lines.next() {
            if first >= start || stamp(last)?? != start || lines.next().is_some() {
                return None;
            }
            body.len().checked_sub(last.len())?
        } else {
            if first != start { return None; }
            0
        };
        return out.int(keep as i32);
    }
    let mut update = [0; 48];
    let mut history_out = Output::new(&mut update);
    history((now >> 32) as i32, now as i32, raw, &mut history_out)?;
    if action == 1 {
        let (_, stamped) = history_out.slice().split_at_checked(8)?;
        if stamped.is_empty() { return None; }
        out.bytes(stamped)?;
    }
    Some(())
}

pub(super) fn step(op: i32, a: i32, b: i32, c: i32, now: i64, start: i64) -> i32 {
    match op {
        // The start stamp may be released on park, or after five idle minutes.
        730 if b != 0 => {
            if a & 1 == 0 && (a & 4 != 0 || b == 1) {
                3
            } else {
                0
            }
        }
        730 if start < 0 => 0,
        730 if a & 3 == 1 => 1,
        730 if a & 4 == 0 && now.saturating_sub(start) >= WINDOW / 2 => 2,
        730 => 0,
        765 => HEALTHY_MS,
        731 => i32::from((0..STARTS).contains(&a)),
        732 => i32::from(a == 15 && (0..=750).contains(&now.saturating_sub(start))),
        733 => i32::from(a == 1 && b == 1 && c == 0),
        // No file mutation until setting, flag and guard are all available.
        // 5 asks the Java adapter to attempt a locked admission.
        748 => match (a, b) {
            (0 | 2 | 4 | 6, _) => 1,
            (1 | 5, _) => 2,
            (7, 0) => 5,
            (7, 1) => 0,
            (7, 2) if c >= STARTS => 4,
            _ => 3,
        },
        // A display probe may be pending. Only the pre-screen eligibility
        // check (2) can ignore width, and it still requires an enabled rail.
        749 => {
            let required = match a {
                0 => 7,                 // active setting, file and wide viewport
                1 => 127,               // pair requested
                2 => 126 | 128,         // pair allowed before viewport measurement
                3 => 7 | 32 | 64 | 128, // controls (S1 or S2)
                4 => 127 | 256,         // unguarded theme (S2)
                _ => return -1,
            };
            // 2 requests a live binding probe only for otherwise eligible
            // modes. It confers no permission, even if an earlier probe ran.
            if c == 1 && a != 0 && (b | 64) & required == required {
                return 2;
            }
            i32::from(b & required == required)
        }
        _ => -1,
    }
}

// Only an uninterrupted wireless S1 session is eligible. A healthy end
// clears previous strikes even when a phone switch happened meanwhile.
fn guard(
    strikes: i32,
    transport: i32,
    switched: i32,
    start: i64,
    at: i64,
) -> Option<i32> {
    if transport != 1 || start < 0 || !(0..=1).contains(&strikes) {
        return None;
    }
    Some(match at.checked_sub(start)? {
        60_000.. => 0,
        0..=10_000 if switched == 0 => strikes.saturating_add(1),
        _ => strikes,
    })
}

/// One boot-local record. A second end, power transition or service
/// detach consumes the start without crediting a session or a failure.
pub(super) fn standard(
    event: i32, transport: i32, flags: i32, row: &mut [i32], now: i64, cycle: i32,
) -> Option<i64> {
    let [strikes, armed, generation, hi, lo] = row else { return None };
    let old = *armed;
    *armed = 0;
    match event {
        0 => {
            if step(733, transport, flags, 0, 0, 0) == 1 {
                *armed = 1;
                *generation = cycle;
                *hi = (now.max(0) >> 32) as i32;
                *lo = now.max(0) as i32;
            }
        }
        1 if old == 1 && matches!(flags, 0 | 1) && !super::hub::interrupted(*generation, cycle) => {
            let start = (i64::from(*hi) << 32) | i64::from(*lo as u32);
            if let Some(next) = guard(*strikes, transport, flags, start, now) {
                *strikes = if next < 2 { next } else { 0 };
                return Some(i64::from(next >= 2));
            }
        }
        1 | 2 => {}
        _ => return None,
    }
    Some(0)
}

pub(super) fn trace(text: &mut Line<'_>, fields: &[i32]) -> Option<()> {
    let &[hi, lo, event, a, b] = fields else { return None; };
    text.add(b"cpcguard v=1 gen=")?;
    text.long((i64::from(hi) << 32) | i64::from(lo as u32))?;
    text.field(b" ev=", event)?;
    match event {
        1 | 4 if a == 0 && b == 0 => Some(()),
        2 if matches!(a, 0|1) && (0..=a).contains(&b) => {
            text.field(b" clean=", a)?;
            text.field(b" retired=", b)
        }
        3 if matches!(a, 1|2) && b == 0 => text.field(b" why=", a),
        _ => None,
    }
}

// State belongs to a DiPO service instance. Java serializes calls under its
// class monitor and keeps the CrashGuard and socket identities. The state here
// never crosses a service replacement, even if a timer from that service fires.
const IDLE: i32 = 0;
const OPEN: i32 = 1;
const READY: i32 = 2;
const CLEAN_END: i32 = 3;

pub(super) fn lifecycle(op: i32, value: i32, facts: i32, data: &mut [i32], now: i64) -> Option<i64> {
    let [phase, retired, parked, high, low] = data else { return None };
    if op == 0 {
        data.copy_from_slice(&[IDLE, 0, 0, -1, -1]);
        return Some(0);
    }
    if !(0..=3).contains(phase) || !(0..=2).contains(retired) || !(0..=1).contains(parked) {
        return None;
    }
    let active = matches!(*phase, OPEN | READY);
    let mut quiet = (i64::from(*high) << 32) | i64::from(*low as u32);
    let result = match op {
        // Stamp was actually written. A rejected readmission leaves it out.
        1 if matches!(value, 0 | 1) => {
            *retired = 0;
            *parked = value;
            quiet = now;
            i32::from(active)
        }
        2 if matches!(value, 0 | 1) => {
            *parked &= value;
            let why = step(730, value | (*parked << 1) | (i32::from(active) << 2), *retired, 0, now, quiet);
            if matches!(why, 1 | 2) { quiet = -1; }
            why
        }
        3 if matches!(value, 1 | 2) => {
            *retired = value;
            i32::from(active)
        }
        4 => {
            quiet = now;
            i32::from(*retired != 0)
        }
        5 => {
            quiet = -1;
            *retired = 0;
            0
        }
        // Ready at both boundaries, with no overlapping start or intervening
        // attach. A duplicate finalize, a missing end or a wired session fails.
        6 => {
            *phase = if !active && value == 1 && facts == 7 { READY } else { OPEN };
            i32::from(value == 1)
        }
        7 => {
            if !active { *phase = IDLE; }
            0
        }
        8 => {
            *phase = if *phase == READY && value == 1 { CLEAN_END } else { IDLE };
            quiet = now;
            0
        }
        9 => i32::from(*phase == CLEAN_END && facts == 63),
        10 => i32::from(active),
        11 => i32::from(active && facts == 63),
        _ => return None,
    };
    *high = (quiet >> 32) as i32;
    *low = quiet as i32;
    Some(i64::from(result))
}

/// The DCore reader expects a live PID and a decimal projection of the
/// negotiated equipment and level counts, without the temperature bits.
pub(super) fn marker(ready: i32, pid: i32, caps: i32, out: &mut Output) -> Option<()> {
    let mut data = [0; 32];
    let mut line = Line(&mut data, 0);
    if pid <= 0 { return None; }
    match (ready, caps) {
        (1, 0) => line.num(pid)?,
        (0, 0..=i32::MAX) => {
            line.field(b"1 ", pid)?;
            line.field(b" ", caps & 0x3f_ffff)?;
            line.field(b" ", (caps >> 22) & 127)?;
        }
        _ => return None,
    }
    line.add(b"\n")?;
    out.bytes(line.0.get(..line.1)?)
}

#[test]
fn equipment_and_ready_markers_are_exact() {
    let mut data = [0; 32];
    for (ready, pid, caps, text) in [
        (1, 4242, 0, b"4242\n" as &[u8]),
        (0, 4242, 321 | 5 << 22 | 3 << 29, b"1 4242 321 5\n"),
        (0, i32::MAX, i32::MAX, b"1 2147483647 4194303 127\n"),
    ] {
        let mut out = Output::new(&mut data);
        marker(ready, pid, caps, &mut out).unwrap();
        assert_eq!(out.slice(), text);
    }
    for (ready, pid, caps) in [(1,0,0), (0,1,-1), (1,11,1), (2,42,42)] {
        assert_eq!(marker(ready,pid,caps,&mut Output::new(&mut data)), None);
    }
}

// Readiness and capability publications are independent. Only the live
// owner may publish. The first write after a lost file is never skipped.
pub(super) fn publication(op: i32, flags: i32, caps: i32, cache: i32) -> i32 {
    match op {
        891 => {
            if flags & 15 != 15 || caps < 0 { return 0; }
            let cached = flags & 48 == 48 && caps == cache;
            let ready = flags & 192 == 64;
            (if cached { 1 } else { 2 }) | (i32::from(ready) << 2)
        }
        892 => match flags {
            1 | 5 => 0, // absent setting, retire any published files
            3 => 1,     // admit a new listener pair
            7 => 2,     // re-evaluate both existing sockets
            _ => -1,
        },
        _ => -1,
    }
}

// Track the actual numeric cause, independent of diagnostic text.
// 1 = entered, 2 = changed, 3..5 = recovered, 6 = healthy session.
pub(super) fn record(event: i32, state: &mut [i32]) -> Option<i64> {
    let [last, count] = state else { return None };
    if !(0..=4).contains(last) || *count < 0 {
        return None;
    }
    let action = match (event, *last) {
        (6, 3 | 4) => 6,
        (6, _) | (0, 0) => return Some(0),
        (0, 3) => 5,
        (0, 4) => 4,
        (0, _) => 3,
        (1..=4, prev) if prev == event => {
            *count = count.saturating_add(1);
            return Some(0);
        }
        (1..=4, 0) => 1,
        (1..=4, _) => 2,
        _ => return None,
    };
    *last = if event == 6 { 0 } else { event };
    *count = 0;
    Some(action)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn read(bytes: &[u8], now: i64) -> Option<(i32, i32, std::vec::Vec<u8>)> {
        let mut r = [0u8; 48];
        let mut out = Output::new(&mut r);
        history((now >> 32) as i32, now as i32, bytes, &mut out)?;
        let v = out.slice();
        Some((
            i32::from_be_bytes(v[..4].try_into().ok()?),
            i32::from_be_bytes(v[4..8].try_into().ok()?),
            v[8..].to_vec(),
        ))
    }
    #[test]
    fn guard_counts_only_quick_wireless_ends_without_a_switch() {
        assert_eq!(guard(1, 1, 0, 100, 10_100), Some(2));
        assert_eq!(guard(1, 1, 0, 100, 10_101), Some(1));
        assert_eq!(guard(1, 1, 1, 100, 10_100), Some(1));
        assert_eq!(guard(1, 1, 1, 100, 60_100), Some(0));
        assert_eq!(guard(1, 1, 0, 100, 99), Some(1));
        assert_eq!(guard(0, 0, 0, 100, 101), None);
        assert_eq!(guard(0, 1, 0, -1, 101), None);
    }

    #[test]
    fn s1_timing_cannot_be_spent_twice_or_cross_ignitions() {
        let t = i64::from(u32::MAX);
        let mut s = [0; 5];
        let mut step = |a,b,c,x,y| standard(a,b,c,&mut s,x,y);
        for _ in 0..2 {
            assert_eq!(step(0,1,1,t,7),Some(0));
            assert_eq!(step(1,1,0,t+50,8),Some(0));
        }
        assert_eq!(step(0,1,1,t,8),Some(0));
        assert_eq!(step(1,1,0,t+10_000,8),Some(0));
        assert_eq!(step(1,1,0,t+10_000,8),Some(0));
        assert_eq!(step(0,1,1,t,8),Some(0));
        assert_eq!(step(2,0,0,0,8),Some(0));
        assert_eq!(step(1,1,0,t+60_000,8),Some(0));
        assert_eq!(step(0,1,1,t,8),Some(0));
        assert_eq!(step(1,1,0,t+10_000,8),Some(1));
        assert_eq!(s[0],0);
    }

    #[test]
    fn session_clean_exit_needs_both_wireless_boundaries() {
        for start in [0, 1, 2] {
            for end in [0, 1, 2] {
                for flags in 0..8 {
                    for done in 0..64 {
                        let mut row = [0; 5];
                        lifecycle(6, start, flags, &mut row, 0).unwrap();
                        assert_eq!(lifecycle(10, 0, 0, &mut row, 0), Some(1));
                        lifecycle(7, 0, 0, &mut row, 0).unwrap();
                        lifecycle(8, end, 0, &mut row, 10).unwrap();
                        let clean = start == 1 && end == 1 && flags == 7 && done == 63;
                        assert_eq!(lifecycle(9, 0, done, &mut row, 0), Some(i64::from(clean)));
                        lifecycle(8, end, 0, &mut row, 12).unwrap();
                        assert_eq!(lifecycle(9, 0, done, &mut row, 0), Some(0));
                    }
                }
            }
        }
        for flags in 0..256 {
            for cache in [-1, 19, 21] {
                let v = publication(891, flags, 19, cache);
                assert_eq!(v > 0, flags & 15 == 15);
                if v > 0 {
                    assert_eq!(v & 1 == 1, cache == 19 && flags & 48 == 48);
                    assert_eq!(v & 4 != 0, flags & 192 == 64);
                }
                assert_eq!(publication(891, flags, -1, cache), 0);
            }
        }
    }

    #[test]
    fn release_and_readmission_keep_the_full_monotonic_clock() {
        let mut row = [0; 5];
        let t = i64::from(u32::MAX) - 50;
        assert_eq!(lifecycle(1, 0, 0, &mut row, t), Some(0));
        assert_eq!(lifecycle(2, 0, 0, &mut row, t + 299999), Some(0));
        assert_eq!(lifecycle(2, 0, 0, &mut row, t + 300000), Some(2));
        assert_eq!(lifecycle(2, 0, 0, &mut row, t + 300001), Some(0));
        assert_eq!(lifecycle(3, 2, 0, &mut row, t), Some(0));
        assert_eq!(lifecycle(4, 0, 0, &mut row, t + 400000), Some(1));
        assert_eq!(lifecycle(1, 1, 0, &mut row, t + 400000), Some(0));
        assert_eq!(lifecycle(2, 1, 0, &mut row, t + 400001), Some(0));
        assert_eq!(lifecycle(2, 0, 0, &mut row, t + 400002), Some(0));
        assert_eq!(lifecycle(2, 1, 0, &mut row, t + 400003), Some(1));
        assert_eq!(lifecycle(0, 0, 0, &mut row, 0), Some(0));
        assert_eq!(row, [0, 0, 0, -1, -1]);
    }

    #[test]
    fn listener_admission_and_marker_roles() {
        for flags in 0..512 {
            let on = |bit| flags & (1i32 << bit) != 0;
            let wanted = on(1) && on(2);
            let pair = wanted && on(3) && on(4) && on(5) && on(6);
            for (kind, enabled) in [
                on(0) && wanted,
                on(0) && pair,
                pair && on(7),
                on(0) && wanted && on(5) && on(6) && on(7),
                on(0) && pair && on(8),
            ]
            .into_iter()
            .enumerate()
            {
                assert_eq!(step(749, kind as i32, flags, 0, 0, 0), i32::from(enabled));
                if kind != 0 {
                    let start = step(749, kind as i32, flags & !64, 1, 0, 0);
                    assert_ne!(start, 1);
                    assert_eq!(start == 2 && on(6), enabled);
                }
            }
        }
        for flags in 0..=7 {
            assert_eq!(step(748, flags, 0, 0, 0, 0) == 5, flags == 7);
            assert_eq!(step(748, flags, 1, 0, 0, 0) == 0, flags == 7);
        }
        assert_eq!(step(748, 7, 2, -1, 0, 0), 3);
        assert_eq!(step(748, 7, 2, 2, 0, 0), 4);
        let mut state = [4, i32::MAX];
        assert_eq!(record(4, &mut state), Some(0));
        assert_eq!(state, [4, i32::MAX]);
        assert_eq!(record(6, &mut state), Some(6));
        assert_eq!(state, [0, 0]);
        assert_eq!(record(1, &mut state), Some(1));
        assert_eq!(record(6, &mut state), Some(0));
        assert_eq!(record(3, &mut state), Some(2));
        assert_eq!(record(0, &mut state), Some(5));
    }

    #[test]
    fn admission_and_retirement_bind_the_exact_observed_file() {
        fn run(action: i32, head: [i64; 4], file: &[u8], claim: &[u8]) -> Option<std::vec::Vec<u8>> {
            let mut input: std::vec::Vec<_> = head.into_iter().flat_map(i64::to_be_bytes).collect();
            input.extend_from_slice(file);
            input.extend_from_slice(claim);
            let mut reply = [0; 64];
            let mut out = Output::new(&mut reply);
            mutate(action, 8, file.len() as i32, &input, &mut out)?;
            Some(out.slice().to_vec())
        }
        let reply = run(1, [3,0,100,0], b" 9\r\n", b"").unwrap();
        assert_eq!(&reply[..8], &4i64.to_be_bytes());
        let trail = &reply[8..];
        assert_eq!(trail, b"9\n100\n");
        assert_eq!(&run(2, [4,4,100,100], trail, trail).unwrap()[8..], &2i32.to_be_bytes());
        assert_eq!(run(1, [4,0,200,0],trail,b""),None);
        assert_eq!(run(2, [5,4,100,100],trail,trail),None);
        assert_eq!(run(2, [4,4,99,100],trail,trail),None);
        assert_eq!(run(2, [4,4,100,99],trail,trail),None);
        assert_eq!(run(2, [4,4,100,100],b"8\n100\n",trail),None);
        assert_eq!(run(4, [4,4,0,0],b"8\n100\n",trail),None);
        assert_eq!(run(4, [4,4,0,0],trail,trail).unwrap(),5i64.to_be_bytes());
        for bad in [b"100\n100\n" as &[u8], b"9\n11\n100\n", b"101\n100\n", b"100", b""] {
            assert!(run(2,[4,4,100,100],bad,bad).is_none());
        }
        for n in 0..32 {
            assert!(mutate(1,0,0,&[0;32][..n],&mut Output::new(&mut [0;64])).is_none());
        }
    }

    #[test]
    fn journal_requires_matching_generation_content_and_clock() {
        assert_eq!(journal(1,0,1,0,0),1);
        assert_eq!(journal(3,0,1,0,0),0);
        assert_eq!(journal(3,8,1,5,0),5);
        for facts in 0..16 {
            assert_eq!(journal(2,8,facts,5,5), if facts == 7 { 6 } else { -1 });
            assert_eq!(journal(4,8,facts,5,5), if facts == 3 { 6 } else { -1 });
            assert_eq!(journal(2,8,facts,5,4), -1);
            assert_eq!(journal(4,8,facts,6,5), -1);
        }
        for (n, revision) in [(0,2), (9,1), (8,0), (8,-1), (8,i64::MAX - 1), (8,i64::MAX)] {
            assert_eq!(journal(1,n,1,revision,0), -1);
            assert_eq!(journal(4,n,3,revision,revision), -1);
        }
        assert_eq!(journal(2,0,7,0,0), -1);
    }

    #[test]
    fn strict_bounded_history_for_both_watch_and_admit() {
        assert_eq!(
            read(b"100\n101\r\n", 600100),
            Some((1, 4, b"101\n600100\n".to_vec()))
        );
        assert_eq!(read(b"101\n101\n", 600100), Some((2, -1, std::vec![])));
        assert_eq!(read(b"900\r", 899), Some((1, -1, b"900\n899\n".to_vec())));
        assert_eq!(read(b"123", 123), Some((1, -1, b"123\n123\n".to_vec())));
        assert_eq!(
            read(b"1\n", 4294967297),
            Some((0, 0, b"4294967297\n".to_vec()))
        );
        assert!(read(&[b' '; 2048], 0).is_some());
        assert!(read(&[b'\n'; 64], 0).is_some());
        for bad in [
            &[b' '; 2049][..],
            &[b'\n'; 65],
            b"-1",
            b"1\x002",
            b"9223372036854775808",
            b"2\n3\n4\n?",
        ] {
            assert!(read(bad, 123).is_none());
        }
    }
    #[test]
    fn parked_and_idle_do_not_share_a_release() {
        assert_eq!(step(730, 0, 0, 0, 300099, 100), 0);
        assert_eq!(step(730, 0, 0, 0, 300100, 100), 2);
        assert_eq!(step(730, 4, 0, 0, 300100, 100), 0);
        assert_eq!(step(730, 5, 0, 0, 99, 100), 1);
        assert_eq!(step(730, 0, 1, 0, 101, -1), 3);
        assert_eq!(step(730, 1, 1, 0, 101, -1), 0);
        assert_eq!(step(730, 0, 2, 0, 101, -1), 0);
    }
}
