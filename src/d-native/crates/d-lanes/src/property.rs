// SPDX-License-Identifier: GPL-3.0-or-later
//! The same property decoder runs in GPM, DiPO and Navi. The JVM supplies
//! bounded UTF-16 units, the current monotonic time and comparison results.
//! No cached global writer, token or ignition state is held by the DSO.
mod offer;
use super::arrival::{LIMIT_MS, SHOW_MS};
use d_kitkat_rt::digits::{hex16, integer, signed, unsigned};
const RECEIPT: i32 = 51;
const CONTINUES: i32 = 52;
const FINISH: i32 = 53;
const PUBLISH: i32 = 54;
const STRIP: i32 = 55;

const AA: i32 = 1;
const CP: i32 = 2;
const ARRIVAL_MS: i64 = LIMIT_MS + SHOW_MS + 500;
const ACTIVE: i32 = 0;
const ARRIVAL: i32 = 2;
const PEER: i32 = 3;
const CLEAR_VETO: i32 = 4;
const FOCUS: i32 = 7;
const WRITER: i32 = 8;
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
            ACTIVE => same && self.active,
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
        p.store(header);
        return Some(1);
    }
    Some(0)
}
fn join(h: i32, l: i32) -> i64 {
    (i64::from(h) << 32) | i64::from(l as u32)
}

fn continues(v: &[i32]) -> Option<i32> {
    // Two active CP receipts. Keep the PID width to distinguish leading zeros.
    let &[a, wa, sh, sl, th, tl, b, wb, nh, nl, bh, bl] = v else {
        return None;
    };
    Some(i32::from(
        a == b
            && wa == wb
            && sh > 0
            && sh == nh
            && (sl as u32) < (nl as u32)
            && join(th, tl) <= join(bh, bl),
    ))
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
    *out = [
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
    fields.next().is_none().then_some(1)
}

// GPM ramp, fork and turn icons. The packed high byte is the arrow class.
fn legacy_owner(code: i64) -> i32 {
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

fn remain(v: &mut [i32], meters: i64) -> Option<i32> {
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

pub(super) fn dispatch(op: i32, v: &mut [i32], now: i64, aux: i64) -> Option<i32> {
    match op {
        RECEIPT => receipt(v, now),
        CONTINUES => continues(v),
        FINISH => finish(v, now, aux),
        PUBLISH => {
            let &[generation, cycle, meters, display, symbol] = &*v else {
                return None;
            };
            Some(i32::from(
                generation >= 0
                    && generation == cycle
                    && (0..=60).contains(&meters)
                    && (0..=meters).contains(&display)
                    && (112..=114).contains(&symbol),
            ))
        }
        STRIP => strip(v),
        56 => hint(v, now),
        57 => Some(legacy_owner(aux)),
        58 => remain(v, aux),
        59 => meters(now, aux),
        60..=63 => offer::dispatch(op, v, now, aux),
        64 => Some(junction_text(v, aux)),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{vec, vec::Vec};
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
    fn owner_uses_exact_pid_width_and_valid_elapsed_time() {
        let r = text("1;2;001234;4294967298;860;1");
        let p = Receipt::parse(&r, 860).unwrap();
        assert_eq!((p.width, p.pid, p.writer_end), (6, 1234, 11));
        assert!(Receipt::parse(&r, 859).is_none());
        assert!(Receipt::parse(&text("1;1;2147483648;1;2;0"), 100).is_none());
        assert_eq!(
            continues(&[1234, 6, 1, 2, 0, 860, 1234, 4, 1, 3, 0, 861]),
            Some(0)
        );
        assert_eq!(
            continues(&[1234, 6, 1, 2, 0, 860, 1234, 6, 1, 3, 0, 861]),
            Some(1)
        );
        assert_eq!(
            continues(&[1234, 6, 1, 2, 0, 860, 1234, 6, 2, 3, 0, 861]),
            Some(0)
        );
        let key = text("H3;900;1;1;32;2;800;1");
        assert_eq!(finish(&key, 19400, 3), Some(7));
        assert_eq!(finish(&key, 19401, 3), None);
        assert_eq!(finish(&key, 910, 2), None);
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
