// SPDX-License-Identifier: GPL-3.0-or-later
//! The same property decoder runs in GPM, DiPO and Navi. The JVM supplies
//! bounded UTF-16 units, the current monotonic time and comparison results.
//! No cached global writer, token or ignition state is held by the DSO.
mod offer;
use super::arrival::{LIMIT_MS, SHOW_MS};
use d_kitkat_rt::digits::{hex16, integer, signed, unsigned};
const HOLD_AA: i32 = 50;
const RECEIPT: i32 = 51;
const CONTINUES: i32 = 52;
const FINISH: i32 = 53;
const PUBLISH: i32 = 54;
const STRIP: i32 = 55;

const AA: i32 = 1;
const CP: i32 = 2;
const ARRIVAL_MS: i64 = LIMIT_MS + SHOW_MS + 500;
const ACTIVE: i32 = 0;
const CLEARED: i32 = 1;
const ARRIVAL: i32 = 2;
const PEER: i32 = 3;
const CLEAR_VETO: i32 = 4;
const FOCUS: i32 = 7;
const WRITER: i32 = 8;
const HELD: i32 = 9;
const RETIRED: i32 = 1;
const UNPUBLISHED: i32 = 2;
const SAME: i32 = 4;
const BEFORE: i32 = 8;
const SEMI: i32 = 59;

fn nav_revision(v: &[i32]) -> Option<i64> {
    let [49, 46, revision @ .., 46] = v else {
        return None;
    };
    hex16(revision)
}

#[derive(Clone, Copy)]
struct Receipt {
    role: i32,
    pid: i32,
    width: i32,
    serial: i64,
    stamp: i64,
    active: bool,
    writer_end: i32,
}
impl Receipt {
    fn parse(text: &[i32], now: i64) -> Option<Self> {
        if text.len() > 90 {
            return None;
        }
        let mut fields = text.split(|&x| x == SEMI);
        let schema = fields.next()?;
        let path = fields.next()?;
        let writer = fields.next()?;
        let role = i32::try_from(unsigned(path)?).ok()?;
        let pid = i32::try_from(unsigned(writer)?).ok()?;
        let serial = unsigned(fields.next()?)?;
        let stamp = unsigned(fields.next()?)?;
        let active = unsigned(fields.next()?)?;
        if fields.next().is_some()
            || unsigned(schema)? != 1
            || !matches!(role, AA | CP)
            || pid == 0
            || serial == 0
            || stamp > now
            || active > 1
        {
            return None;
        }
        Some(Self {
            role,
            pid,
            width: writer.len() as i32,
            serial,
            stamp,
            active: active != 0,
            writer_end: schema
                .len()
                .wrapping_add(path.len())
                .wrapping_add(writer.len())
                .wrapping_add(3) as i32,
        })
    }
    fn permits(self, mode: i32, role: i32, now: i64) -> bool {
        let same = self.role == role;
        match mode {
            ACTIVE | HELD => same && self.active,
            CLEARED => same && !self.active,
            ARRIVAL | FOCUS => {
                same && self.active == (role == AA)
                    && (mode != FOCUS || now.saturating_sub(self.stamp) <= ARRIVAL_MS)
            }
            PEER => !same && self.active,
            WRITER => self.active,
            _ => false,
        }
    }
    fn store(self, v: &mut [i32; 8]) {
        *v = [
            self.pid,
            self.width,
            (self.serial >> 32) as i32,
            self.serial as i32,
            (self.stamp >> 32) as i32,
            self.stamp as i32,
            self.writer_end,
            self.role,
        ];
    }
}
fn receipt(v: &mut [i32], now: i64) -> Option<i32> {
    let (header, text) = v.split_first_chunk_mut::<8>()?;
    let [mode, role, flags, ..] = *header;
    if mode == WRITER && !matches!(text, [49, 59, 49 | 50, 59, ..]) {
        return Some(0);
    }
    if matches!(mode, ACTIVE | CLEARED) && flags & (UNPUBLISHED | RETIRED) != 0 {
        return Some(0);
    }
    let parsed = Receipt::parse(text, now);
    if mode == CLEAR_VETO {
        // Cleanup has an independent local-write precondition. A failed
        // publication cannot retire its owner until a different valid
        // receipt appears. Observing that later writer permanently vetoes.
        return Some(if flags & RETIRED != 0 {
            0
        } else if parsed.is_none()
            || flags & SAME != 0
            || flags & (BEFORE | UNPUBLISHED) == BEFORE | UNPUBLISHED
        {
            1
        } else {
            2
        });
    }
    if let Some(p) = parsed.filter(|p| p.permits(mode, role, now)) {
        if mode == HELD {
            let stopped = join(header[3], header[4]);
            return Some(i32::from(
                now.saturating_sub(p.stamp) <= 600_000i64.saturating_add(stopped),
            ));
        }
        p.store(header);
        return Some(1);
    }
    Some(0)
}
fn join(h: i32, l: i32) -> i64 {
    (i64::from(h) << 32) | i64::from(l as u32)
}

// Publish only after the OEM write completed. CP starts its next interval
// at the next multiple of 2^32. Wrap to one, never to the reserved zero.
fn issue(v: &mut [i32], now: i64, serial: i64) -> Option<i32> {
    let (header, out) = v.split_first_chunk_mut::<30>()?;
    let [role @ (AA | CP), pid @ 1..=i32::MAX, active @ (0 | 1), fresh @ (0 | 1), ..] = *header
    else {
        return None;
    };
    if now < 0 || serial < 0 {
        return None;
    }
    let previous = if fresh == 1 {
        serial | i64::from(u32::MAX)
    } else {
        serial
    };
    let next = previous.checked_add(1).unwrap_or(1);
    let mut buf = [0; 90];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
    line.field(b"1;", role)?;
    line.field(b";", pid)?;
    line.add(b";")?;
    line.long(next)?;
    line.add(b";")?;
    line.long(now)?;
    line.field(b";", active)?;
    let n = line.pack(out)?;
    header[0] = (next >> 32) as i32;
    header[1] = next as i32;
    Some(n)
}

// Compare the two wire receipts at one instant. A CP interval occupies a
// nonzero upper word. PID text width and the entire timestamp matter.
fn continues(v: &[i32], now: i64, split: usize) -> Option<i32> {
    let (before, after) = v.split_at_checked(split)?;
    let a = Receipt::parse(before, now)?;
    let b = Receipt::parse(after, now)?;
    let interval = a.serial >> 32;
    Some(i32::from(
        a.permits(ACTIVE, CP, now)
            && b.permits(ACTIVE, CP, now)
            && a.pid == b.pid
            && a.width == b.width
            && interval > 0
            && interval == b.serial >> 32
            && a.serial < b.serial
            && a.stamp <= b.stamp,
    ))
}

// Pair the writer and reader. Never truncate the original writer receipt
// (including leading zeroes), reuse a CP receipt, or publish over 90 bytes.
fn hold_aa(v: &mut [i32], now: i64, generation: i64) -> Option<i32> {
    let [length, tail @ ..] = &*v else { return None };
    let original = tail.get(..*length as usize)?;
    let owner = Receipt::parse(original, now)?;
    if generation < 0 || owner.role != AA || !owner.active {
        return None;
    }
    let mut buf = [0; 90];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
    line.add(b"H")?;
    line.long(generation)?;
    line.add(b";")?;
    line.long(now)?;
    line.add(b";")?;
    for &unit in original {
        line.add(&[unit as u8])?;
    }
    line.pack(v.get_mut(30..)?)
}
fn finish(v: &[i32], now: i64, generation: i64) -> Option<i32> {
    let [72, tail @ ..] = v else { return None };
    let mut fields = tail.splitn(3, |&x| x == SEMI);
    let gen = signed(fields.next()?)?;
    let begin = signed(fields.next()?)?;
    let token = fields.next()?;
    let p = Receipt::parse(token, now)?;
    if gen < 0
        || gen != generation
        || begin < 0
        || !(0..=ARRIVAL_MS).contains(&now.saturating_sub(begin))
        || p.role != AA
        || !p.active
    {
        return None;
    }
    Some(v.len().wrapping_sub(token.len()) as i32)
}

// GPM -> Navi. Use the owner that accepted the actual main output, never
// a separately sampled PID, and preserve the receiver's full 64-bit counters.
// A capped buffer makes overlength KitKat properties an all-or-nothing write.
fn issue_strip(v: &mut [i32], epoch: i64, step: i64) -> Option<i32> {
    let [2, generation @ 0..=i32::MAX, signal @ 0..=9, flags @ 0..=3, meters @ 1..=i32::MAX, high, low, min, max, n, rev, data @ ..] =
        &*v
    else {
        return None;
    };
    let measured = join(*high, *low);
    let (main, extra) = data.split_at_checked(*n as usize)?;
    let owner = Receipt::parse(main, i64::MAX)?;
    if !owner.permits(ACTIVE, AA, i64::MAX) || measured <= 0 {
        return None;
    }
    let revision = extra.get(..*rev as usize)?;
    if !revision.is_empty() {
        hex16(revision)?;
    }
    let mut buf = [0; 91];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
    line.field(b"3;", *generation)?;
    line.field(b";", owner.pid)?;
    for part in [owner.serial, epoch, step] {
        line.add(b";")?;
        line.long(part)?;
    }
    line.field(b";", *signal)?;
    line.field(b";", *meters)?;
    line.add(b";")?;
    line.long(measured)?;
    line.field(b";", *min)?;
    line.field(b";", *max)?;
    line.field(b";", *flags)?;
    line.add(b";")?;
    for &c in revision {
        line.add(&[c as u8])?;
    }
    line.pack(v.get_mut(30..)?)
}

fn strip(v: &mut [i32]) -> Option<i32> {
    let (meta, text) = v.split_first_chunk_mut::<29>()?;
    if text.len() > 91 {
        return None;
    }
    let [stock, speed, generation, owner, width, wh, wl, ah, al, nav, ..] = *meta;
    let mut f = text.split(|&x| x == SEMI);
    if f.next()? != [51] {
        return None;
    }
    let cycle = integer(f.next()?)?;
    let pid_text = f.next()?;
    let pid = integer(pid_text)?;
    let serial = signed(f.next()?)?;
    let epoch = signed(f.next()?)?;
    let step = signed(f.next()?)?;
    let [direction] = f.next()? else { return None };
    let signal = direction.wrapping_sub(48);
    if !(0..=9).contains(&signal) {
        return None;
    }
    let meters = integer(f.next()?)?;
    let measured = signed(f.next()?)?;
    let min = integer(f.next()?)?;
    let max = integer(f.next()?)?;
    let [mark] = f.next()? else { return None };
    let revision = f.next()?;
    if f.next().is_some() {
        return None;
    }
    let rev = if revision.is_empty() {
        if nav != 0 {
            return None;
        }
        0
    } else {
        let value = hex16(revision)?;
        if nav < 19 || nav_revision(meta.get(10..)?)? != value {
            return None;
        }
        value
    };
    let same = pid == owner && pid_text.len() as i32 == width && !matches!(pid_text, [43 | 45, ..]);
    *meta.first_chunk_mut::<26>()? = [
        stock,
        speed,
        generation,
        cycle,
        pid,
        (serial >> 32) as i32,
        serial as i32,
        (epoch >> 32) as i32,
        epoch as i32,
        (step >> 32) as i32,
        step as i32,
        signal,
        meters,
        (measured >> 32) as i32,
        measured as i32,
        min,
        max,
        mark.wrapping_sub(48),
        i32::from(!revision.is_empty()),
        (rev >> 32) as i32,
        rev as i32,
        i32::from(same),
        wh,
        wl,
        ah,
        al,
    ];
    Some(1)
}

// sys.danpung.{aa,cp}. The liveness clock may advance independently of
// the last lane receipt. Keep all 64 bits across uptime wrap boundaries.
fn hint(v: &mut [i32], now: i64) -> Option<i32> {
    let (out, text) = v.split_first_chunk_mut::<12>()?;
    *out = decode_hint(text, now)?;
    Some(1)
}

fn decode_hint(text: &[i32], now: i64) -> Option<[i32; 12]> {
    let mut fields = text.split(|&x| x == SEMI);
    if fields.next()? != [49] {
        return None;
    }
    let up = signed(fields.next()?)?;
    let live = integer(fields.next()?)?;
    if live != 1 || !(0..=15000).contains(&now.saturating_sub(up)) {
        return None;
    }
    let count = integer(fields.next()?)?;
    let lt = signed(fields.next()?)?;
    let result = [
        (up >> 32) as i32,
        up as i32,
        live,
        count,
        (lt >> 32) as i32,
        lt as i32,
        integer(fields.next()?)?,
        integer(fields.next()?)?,
        integer(fields.next()?)?,
        integer(fields.next()?)?,
        integer(fields.next()?)?,
        integer(fields.next()?)?,
    ];
    integer(fields.next()?)?;
    fields.next().is_none().then_some(result)
}

// The two properties have independent lifetimes. Parse each at the same
// monotonic instant, without publishing the first result or caching it
// across an OEM call. The stock output still needs the AA stamp even
// when the other phone wins the displayed strip.
fn both(text: &[i32], now: i64, split: usize) -> Option<[i32; 11]> {
    let (left, right) = text.split_at_checked(split)?;
    if left.len() > 91 || right.len() > 91 {
        return None;
    }
    let aa = decode_hint(left, now);
    let cp = decode_hint(right, now);
    let [ah, al, _, an, th, tl, .., sp] = aa.unwrap_or_default();
    let [ch, cl, _, cn, ..] = cp.unwrap_or_default();
    let updated = join(ah, al);
    let (source, n) = match (aa.is_some(), cp.is_some()) {
        (false, false) => return None,
        (true, false) => (1, an),
        (false, true) => (2, cn),
        (true, true) if super::guide::prefer_aa(an, cn, updated, join(ch, cl)) => (1, an),
        _ => (2, cn),
    };
    let ordered = aa.is_some() && join(th, tl) <= updated;
    Some([
        i32::from(cp.is_some()), i32::from(aa.is_some()), an, sp,
        if ordered { tl } else { -1 }, if ordered { th } else { -1 },
        al, ah, i32::from(ordered) | (i32::from(ordered && (1..=16).contains(&an) && join(th, tl) > 0) << 1),
        source, n,
    ])
}

#[inline(never)]
pub(super) fn properties(
    op: i32,
    array: &d_kitkat_rt::jni::IntArray<'_>,
    now: i64,
    aux: i64,
) -> Option<i32> {
    // The receipt scratch belongs to one callback. Only its initialized
    // prefix is current, never the tail left by an earlier property.
    let mut storage = [core::mem::MaybeUninit::uninit(); 182];
    if op == 187 {
        // The serial occupies aux. Return only the header and the 90
        // packed ASCII bytes, even when the scratch holds two properties.
        let values = array.read(0, storage.get_mut(..53)?).ok()?;
        let n = issue(values, now, aux)?;
        array.write(0, values).ok()?;
        return Some(n);
    }
    let split = usize::try_from(aux).ok()?;
    let len = match op {
        RECEIPT if split <= 99 => split, // eight header words + Android property
        CONTINUES | 218 => split >> 8,
        _ => return None,
    };
    let values = array.read(0, storage.get_mut(..len)?).ok()?;
    match op {
        RECEIPT => {
            let mode = *values.first()?;
            let code = receipt(values, now)?;
            if code == 1 && matches!(mode, ACTIVE | WRITER) {
                array.write(0, values.get(..8)?).ok()?;
            }
            Some(code)
        }
        CONTINUES => continues(values, now, split & 255),
        _ => {
            array.write(0, &both(values, now, split & 255)?).ok()?;
            Some(1)
        }
    }
}

// GPM ramp, fork and turn icons. The packed high byte is the arrow class.
pub(super) fn legacy_owner(code: i64) -> i32 {
    let (side, class) = match code {
        0x41 => (0, 1),
        0x42..=0x44 => (2, (code as i32).wrapping_sub(0x40)),
        0x45..=0x47 => (1, (code as i32).wrapping_sub(0x3f)),
        0x48 => (1, 5),
        0x49 => (2, 5),
        0x51 | 0xad => (2, 2),
        0x52 | 0xae => (1, 8),
        _ => (0, 0),
    };
    side | (class << 8)
}

pub(super) fn remain(v: &mut [i32], meters: i64) -> Option<i32> {
    let out = v.first_chunk_mut::<4>()?;
    let m = i32::try_from(meters).ok()?;
    let d = match m {
        0..=99 | 1000..=99999 => m,
        100..=999 => (m.wrapping_add(5) / 10).wrapping_mul(10),
        _ => return Some(0),
    };
    *out = if d < 1000 {
        [d, 0, 0, 0]
    } else {
        [d / 1000, 1, (d % 1000) / 100, 0]
    };
    Some(1)
}

fn meters(bits: i64, unit: i64) -> Option<i32> {
    let raw = f32::from_bits(bits as u32);
    if !(0.0..=1_000_000.0).contains(&raw) || !matches!(unit, 0 | 1) {
        return None;
    }
    let m = if unit == 0 { raw } else { raw * 1000.0 };
    let whole = m as i32;
    Some(whole.wrapping_add(i32::from(m - whole as f32 >= 0.5)))
}

// DiPO e/v item 2 is an instruction, not an after-road. Only a fresh ramp
// or highway change may replace the latter. OEM HUD's 78-byte LE field
// must not end in the middle of a UTF-16 pair. Return a bounded [start,end).
fn junction_text(v: &[i32], kind: i64) -> i32 {
    if !matches!(kind, 8 | 9 | 0x16 | 0x17 | 0x33..=0x35) || v.len() > 91 {
        return 0;
    }
    let mut first = None;
    let mut end = 0;
    let mut high = false;
    for (i, &unit) in v.iter().enumerate() {
        let pair = (0xdc00..=0xdfff).contains(&unit);
        if pair != high
            || !matches!(unit, 0x20..=0xfffd)
            || matches!(unit, 0x7f..=0x9f | 0x200b..=0x200f | 0x2028..=0x202e | 0x2066..=0x2069 | 0xfeff | 0xfffd)
        {
            return 0;
        }
        high = (0xd800..=0xdbff).contains(&unit);
        if matches!(
            unit,
            0x20 | 0xa0 | 0x1680 | 0x2000..=0x200a | 0x202f | 0x205f | 0x3000
        ) {
            continue;
        }
        let start = *first.get_or_insert(i);
        if !high && i.wrapping_sub(start) < 39 {
            end = i.wrapping_add(1);
        }
    }
    if high || end == 0 {
        return 0;
    }
    ((first.unwrap_or(0) as i32) << 8) | end as i32
}

#[inline(never)]
pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        HOLD_AA => hold_aa(v, now, aux),
        188 => issue_strip(v, now, aux),
        FINISH => finish(v, now, aux),
        PUBLISH => {
            let &[generation, cycle, meters, display, symbol, enabled, owner] = &*v else {
                return None;
            };
            Some(i32::from(
                enabled == 1
                    && owner == 1
                    && aux >= 0
                    && (0..=super::arrival::LATE_MS).contains(&now.saturating_sub(aux))
                    && generation >= 0
                    && generation == cycle
                    && (0..=60).contains(&meters)
                    && (0..=meters).contains(&display)
                    && (112..=114).contains(&symbol),
            ))
        }
        STRIP => strip(v),
        56 => {
            let result = hint(v, now)?;
            if aux == 1 {
                let [hi, lo, _, lanes, t_hi, t_lo, ..] = v else {
                    return None;
                };
                let stamp = join(*t_hi, *t_lo);
                if !(1..=16).contains(lanes) || stamp <= 0 || stamp > join(*hi, *lo) {
                    return None;
                }
            }
            Some(result)
        }
        57 => Some(legacy_owner(aux)),
        58 => remain(v, aux),
        59 => meters(now, aux),
        60..=63 | 65 => offer::dispatch(op, v, now, aux),
        64 => Some(junction_text(v, aux)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{vec, vec::Vec};
    #[test]
    fn last_publication_check_has_the_receivers_time_budget() {
        for elapsed in [-1, 0, 1500, 1501] {
            for flags in 0..8 {
                let mut words = [
                    7,
                    7 + (flags >> 2),
                    32,
                    30,
                    114,
                    (flags >> 1) & 1,
                    flags & 1,
                ];
                assert_eq!(
                    dispatch(PUBLISH, &mut words, 1999 + elapsed, 1999),
                    Some(i32::from(flags == 3 && (0..=1500).contains(&elapsed)))
                );
            }
        }
    }
    #[test]
    fn only_complete_exit_text_fits_the_stock_hud() {
        for kind in -1..=256 {
            let valid = matches!(kind, 8 | 9 | 22 | 23 | 51 | 52 | 53);
            assert_eq!(
                junction_text(&[0x3000, 51, 0xd6a8, 32], kind),
                if valid { 0x103 } else { 0 }
            );
        }
        for bad in [
            &[32, 32][..],
            &[10, 50],
            &[0x202e, 50],
            &[52, 0xd800],
            &[0xdc03],
            &[0xd811, 55],
            &[0],
            &[-1],
            &[0x10000],
            &[50; 92],
        ] {
            assert_eq!(junction_text(bad, 8), 0);
        }
        for (prefix, end) in [(37, 39), (38, 38), (39, 39)] {
            let mut s = vec![0xd55c; prefix];
            s.extend([0xd83d, 0xdee3, 52]);
            assert_eq!(junction_text(&s, 9), end);
        }
    }

    #[test]
    fn batch_never_lets_a_heartbeat_erase_a_claim_or_grant_it_a_younger_clock() {
        const AA: &str = "1;4294967297;1;3;4294967296;4;5;6;7;8;1;9";
        const CP: &str = "1;4294967299;1;2;4294967298;4;5;6;7;8;0;9";
        let sample = |a: &str, c: &str, now: i64| {
            let mut v = text(a);
            v.extend(text(c));
            both(&v, now, a.len())
        };
        let now = 4294967299;
        let empty_cp = CP.replace(";2;4294967298", ";0;0");
        assert_eq!(sample(AA, &empty_cp, now), Some([1, 1, 3, 1, 0, 1, 1, 1, 3, 1, 3]));
        assert_eq!(sample(AA, CP, now), Some([1, 1, 3, 1, 0, 1, 1, 1, 3, 2, 2]));
        assert_eq!(sample(AA, CP, now+14999), Some([1, 0, 0, 0, -1, -1, 0, 0, 0, 2, 2]));
        assert_eq!(sample(AA, CP, now+15001), None);
        assert_eq!(sample(AA, "invalid", now), Some([0, 1, 3, 1, 0, 1, 1, 1, 3, 1, 3]));
        let future = AA.replace("4294967296", "4294967298");
        assert_eq!(sample(&future, "", now), Some([0, 1, 3, 1, -1, -1, 1, 1, 0, 1, 3]));
        let invalid = AA.replace(";3;", ";17;");
        assert_eq!(sample(&invalid, "", now), Some([0, 1, 17, 1, 0, 1, 1, 1, 1, 1, 17]));
        assert_eq!(sample(AA, &"x".repeat(92), now), None);
        assert_eq!(both(&text(AA), now, usize::MAX), None);
    }

    #[test]
    fn lane_hint_needs_all_fields_and_original_clock() {
        for (now, result) in [
            (4294967296, None),
            (4294967297, Some(1)),
            (4294982297, Some(1)),
            (4294982298, None),
        ] {
            let mut packet = vec![0; 12];
            packet.extend(text("1;4294967297;1;3;4294967296;4;5;6;7;8;0;9"));
            assert_eq!(hint(&mut packet, now), result);
            if result.is_some() {
                assert_eq!(&packet[..12], &[1, 1, 1, 3, 1, 0, 4, 5, 6, 7, 8, 0]);
            }
        }
        for invalid in [
            "1;1;1;1;1;0;1;1;1;1;1",
            "1;1;0;1;1;0;1;1;1;1;1;0",
            "1;1;1;1;1;0;1;1;1;1;1;0;",
        ] {
            let mut packet = vec![0; 12];
            packet.extend(text(invalid));
            assert_eq!(hint(&mut packet, 1), None);
        }
    }

    fn text(s: &str) -> Vec<i32> {
        s.bytes().map(i32::from).collect()
    }
    #[test]
    fn writer_matches_reader_and_never_reuses_a_cp_interval() {
        for (role, pid, stamp, base, fresh, next) in [
            (AA, 1, 0, 0, 0, 1),
            (CP, 77, 1, 8888, 1, 1i64 << 32),
            (CP, 77, 1, 1i64 << 32, 1, 2i64 << 32),
            (AA, i32::MAX, i64::MAX, i64::MAX, 0, 1),
            (CP, 1, i64::MAX, i64::MAX - 1, 0, i64::MAX),
        ] {
            for active in 0..=1 {
                let mut row = [0; 128];
                row[..4].copy_from_slice(&[role, pid, active, fresh]);
                let n = issue(&mut row, stamp, base).unwrap() as usize;
                let units: Vec<_> = row[30..]
                    .iter()
                    .flat_map(|w| w.to_le_bytes())
                    .take(n)
                    .map(i32::from)
                    .collect();
                let got = Receipt::parse(&units, stamp).unwrap();
                assert_eq!(
                    (got.role, got.pid, got.serial, got.stamp, got.active),
                    (role, pid, next, stamp, active == 1)
                );
                assert_eq!(join(row[0], row[1]), next);
                assert!(got.permits(if active == 1 { ACTIVE } else { CLEARED }, role, stamp));
            }
        }
        let mut row = [0; 128];
        row[..4].copy_from_slice(&[AA, 7, 1, 0]);
        assert_eq!(issue(&mut row, -1, 8), None);
        assert_eq!(issue(&mut row, 0, -1), None);
        assert_eq!(issue(&mut row[..31], i64::MAX, 55), None);
    }

    #[test]
    fn held_output_uses_the_active_writer_time_plus_stopped_time() {
        let mut row = vec![HELD, AA, 0, 0, 5000, 0, 0, 0];
        row.extend(text("1;1;123;4294967299;250;1"));
        assert_eq!(receipt(&mut row, 605_250), Some(1));
        assert_eq!(receipt(&mut row, 605_251), Some(0));
        assert_eq!(receipt(&mut row, 249), Some(0));
        row[3] = 1;
        assert_eq!(receipt(&mut row, 605_251), Some(1));
        row[1] = CP;
        assert_eq!(receipt(&mut row, 605_251), Some(0));
    }

    #[test]
    fn owner_uses_exact_pid_width_and_valid_elapsed_time() {
        let r = text("1;2;001234;4294967298;860;1");
        let p = Receipt::parse(&r, 860).unwrap();
        assert_eq!((p.width, p.pid, p.writer_end), (6, 1234, 11));
        assert!(Receipt::parse(&r, 859).is_none());
        assert!(Receipt::parse(&text("1;1;2147483648;1;2;0"), 100).is_none());
        for (after, expected) in [
            ("1;2;1234;4294967299;861;1", Some(0)),
            ("1;2;001234;4294967299;861;1", Some(1)),
            ("1;2;001234;8589934595;861;1", Some(0)),
            ("1;2;001234;4294967299;859;1", Some(0)),
            ("1;2;001234;4294967299;861;0", Some(0)),
            ("1;1;001234;4294967299;861;1", Some(0)),
            ("1;2;001234;4294967299;862;1", None),
        ] {
            let pair = [&r[..], &text(after)].concat();
            assert_eq!(continues(&pair, 861, r.len()), expected, "{after}");
        }
        let key = text("H3;900;1;1;32;2;800;1");
        for (receipt, accepted) in [
            ("1;1;32;2;800;1", true),
            ("1;2;32;2;800;1", false),
            ("1;1;32;2;800;0", false),
            ("1;1;32;2;901;1", false),
        ] {
            let mut row = [0; 128];
            row[0] = receipt.len() as i32;
            row[1..=receipt.len()].copy_from_slice(&text(receipt));
            let length = dispatch(HOLD_AA, &mut row, 900, 3);
            assert_eq!(length.is_some(), accepted);
            if accepted {
                let value: Vec<_> = row[30..].iter().flat_map(|n| n.to_le_bytes())
                    .take(length.unwrap() as usize).map(i32::from).collect();
                assert_eq!(value, key);
            }
        }
        assert_eq!(finish(&key, 19400, 3), Some(7));
        assert_eq!(finish(&key, 19401, 3), None);
        assert_eq!(finish(&key, 910, 2), None);
    }
    #[test]
    fn issue_strip_round_trips_and_stale_owners_cannot_publish() {
        fn make(token: &str, revision: &str) -> [i32; 128] {
            let mut row = [0; 128];
            row[..11].copy_from_slice(&[
                2,
                6,
                9,
                3,
                75,
                0,
                1570,
                -120,
                80,
                token.len() as i32,
                revision.len() as i32,
            ]);
            for (dst, src) in row[11..]
                .iter_mut()
                .zip(token.bytes().chain(revision.bytes()))
            {
                *dst = i32::from(src);
            }
            row
        }
        const ACTIVE_AA: &str = "1;1;123;10;1600;1";
        for rev in ["", "fedcba9812345678"] {
            let mut v = make(ACTIVE_AA, rev);
            let n = dispatch(188, &mut v, 1, 7).unwrap() as usize;
            let words: Vec<_> = v[30..]
                .iter()
                .flat_map(|w| w.to_le_bytes())
                .take(n)
                .map(i32::from)
                .collect();
            assert_eq!(
                words,
                text(&std::format!("3;6;123;10;1;7;9;75;1570;-120;80;3;{rev}"))
            );
            let mut read = std::vec![0;29];
            read[..9].copy_from_slice(&[60, 0, 6, 123, 3, 0, 10, 0, 1600]);
            if !rev.is_empty() {
                read[9] = 19;
                read[10..].copy_from_slice(&text(&std::format!("1.{rev}.")));
            }
            read.extend(words);
            assert_eq!(strip(&mut read), Some(1));
            assert_eq!((read[11], read[12], read[21]), (9, 75, 1));
        }
        for token in [
            "",
            "1;1;123;10;1600;0",
            "1;2;123;10;1600;1",
            "1;1;123;10;1600;1;",
        ] {
            assert!(issue_strip(&mut make(token, ""), 1, 7).is_none());
        }
        for (i, x) in [
            (0, 1),
            (1, -1),
            (2, 10),
            (3, 4),
            (4, 0),
            (6, 0),
            (9, 128),
            (9, -1),
            (10, 17),
        ] {
            let mut v = make(ACTIVE_AA, "");
            v[i] = x;
            assert_eq!(issue_strip(&mut v, 1, 7), None);
        }
        let mut too_big = make(
            "1;1;2147483647;9223372036854775807;1700;1",
            "fedcba9812345678",
        );
        let before = too_big;
        assert_eq!(issue_strip(&mut too_big, i64::MAX, i64::MAX), None);
        assert_eq!(too_big, before);
    }
    #[test]
    fn a_lane_strip_is_bound_to_the_generation_writer_and_settings() {
        let mut v = Vec::from([60, 0, 6, 123, 3, 0, 10, 0, 1600, 60]);
        v.extend(text("1.fedcba9812345678."));
        v.extend(text("3;6;123;10;1;7;9;75;1570;-120;80;3;fedcba9812345678"));
        let mut wrong = v.clone();
        wrong[12] = 48;
        assert_eq!(strip(&mut wrong), None);
        assert_eq!(strip(&mut v), Some(1));
        assert_eq!(v[11], 9);
        assert_eq!(v[21], 1);
        assert_eq!(v[19] as u32, 0xfedcba98);
    }
}
