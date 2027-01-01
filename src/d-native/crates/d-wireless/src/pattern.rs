// SPDX-License-Identifier: GPL-3.0-or-later
//! Parked cluster test policy. Only the DPT1 resource of the DCore-pinned
//! JAR is read. No Android intent or command line can supply a frame.
use crate::wire::Output;

const TYPES: [&str; 6] = ["lane", "tbt", "clunew", "remain", "sub", "trap"];

fn type_mask(csv: &str) -> Option<u8> {
    csv.split(',').try_fold(1u8, |mask, name| {
        let bit = TYPES.iter().position(|&value| value == name)?;
        Some(mask | 1u8.checked_shl(bit as u32)?)
    })
}

fn type_names(mask: u8, out: &mut Output<'_>) -> Option<()> {
    let mut comma = false;
    for (i, s) in TYPES.iter().enumerate() {
        if mask & 1u8.checked_shl(i as u32)? != 0 {
            if comma {
                out.bytes(b",")?;
            }
            out.bytes(s.as_bytes())?;
            comma = true;
        }
    }
    Some(())
}

// The leading GPM/DiPO no-service value is -1. A failed Binder read (-2)
// takes priority. Never infer parking or a disconnected source from an error.
pub(super) fn gate(gear: i32, gpm: i32, dipo: i32, cps: i32) -> i32 {
    if [gear, gpm, dipo, cps].iter().any(|&n| n < -1) {
        4
    } else if gear != 1 {
        1
    } else if gpm >= 3 {
        2
    } else if (2..=4).contains(&dipo) || cps > 0 {
        3
    } else {
        0
    }
}

// 0 finishes the step. A negative value below -1 requires a new gate
// snapshot before repeating the same calls. -1 is reserved for JNI failure.
pub(super) fn delay(remaining: i64, since: i64) -> i32 {
    if remaining <= 0 {
        return 0;
    }
    if since < 0 {
        return -1;
    }
    if since >= 2500 && remaining > 300 {
        return -2;
    }
    let wait = if remaining <= 300 {
        remaining
    } else {
        remaining.min(2500i64.saturating_sub(since))
    };
    i32::try_from(wait).unwrap_or(-1)
}

/// The DCore runner consumes this exact grammar. A failure to produce a
/// verifiable receipt never reports success, even if the last ping worked.
#[inline(never)]
pub(super) fn reply(
    verb: i32, letter: i32, index: i32, words: &mut [i32], pid: i64, ms: i64,
) -> Option<i64> {
    let &[check, gear, gpm, dipo, cps, calls, ok, fail, sends, ..] = &*words else { return None };
    let mut buf = [0; 192];
    let mut line = d_kitkat_rt::numeric_line::Line(&mut buf, 0);
    let status = match verb {
        2..=4 => {
            if verb == 2 {
                line.add(b"GATE ")?;
            } else if verb == 3 {
                let id = u8::try_from(letter).ok()?;
                if !id.is_ascii_lowercase() || !(1..=255).contains(&index) {
                    return None;
                }
                line.add(b"STEP ")?;
                line.add(&[id])?;
                line.field(b" ", index)?;
                line.add(b" ")?;
            } else {
                line.add(b"CLEAR ")?;
            }
            if check == 1 && verb != 4 {
                let reason = gate(gear, gpm, dipo, cps);
                if verb == 3 && reason == 0 {
                    return None;
                }
                line.add(if reason == 0 { b"ok" } else { b"REFUSED" })?;
                line.field(b" reason=", reason)?;
                line.fields(b" gear=\0 gpm=\0 dipo=\0 cps=\0", &[gear, gpm, dipo, cps])?;
                if reason == 0 { 0 } else { 4 }
            } else {
                if verb == 2 || check != 0 || pid < 0 || ms < 0 || calls < 0 || ok < 0 || fail < 0
                    || sends < 0 || calls < ok || (fail == 0 && (calls != ok || calls < 2
                    || (verb == 3 && sends == 0))) {
                    return None;
                }
                line.add(if fail == 0 { b"ok pid=" } else { b"FAIL pid=" })?;
                line.long(pid)?;
                line.fields(b" calls=\0 ok=\0 fail=\0", &[calls, ok, fail])?;
                if verb == 3 {
                    line.field(b" sends=", sends)?;
                    line.add(b" ms=")?;
                    line.long(ms)?;
                }
                i64::from(fail != 0)
            }
        }
        _ => {
            line.add(match verb {
                5 => b"STEP FAIL bad-arguments",
                6 => b"CLEAR FAIL bad-types",
                _ => b"FAIL usage: list | gate | step C I | clear TYPES",
            })?;
            2
        }
    };
    for (dst, &byte) in words.get_mut(..line.1)?.iter_mut().zip(line.0.iter()) {
        *dst = i32::from(byte);
    }
    Some(((line.1 as i64) << 3) | status)
}

struct Table<'a>(&'a [u8]);

impl<'a> Table<'a> {
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (row, tail) = self.0.split_at_checked(n)?;
        self.0 = tail;
        Some(row)
    }
    fn byte(&mut self) -> Option<u8> {
        self.take(1)?.first().copied()
    }
    fn call(&mut self, keep: bool, out: &mut Output<'_>) -> Option<u8> {
        let kind = self.byte()?;
        let (mask, words, len) = match kind {
            1 => (1, 0, 81),
            2 => (2, 7, 36),
            3 | 4 => (4, 5, 20),
            5 => (8, 4, 16),
            6 => (16, 9, 36),
            7 => (32, 22, 88),
            _ => return None,
        };
        let data = self.take(len)?;
        if keep {
            out.bytes(&[kind, words])?;
            out.bytes(data)?;
        }
        Some(mask)
    }
}

// A request selects exactly one step or one cleanup. Validate the entire
// catalogue before exposing even the first call to the Binder adapter.
fn number(value: u8, out: &mut Output<'_>) -> Option<()> {
    let mut buf=[0;4];
    let mut n=d_kitkat_rt::numeric_line::Line(&mut buf,0);
    n.num(i32::from(value))?;
    out.bytes(n.0.get(..n.1)?)
}

pub(super) fn timer(which:i32)->i32 {
    match which {
        0=>3000, // one step
        1=>1000, // wait before the final clear
        2=>25,   // OEM merges same-type calls closer than 10 ms
        _=>-1,
    }
}

// Return one typed verb and two scalar arguments. Reject any excess argv
// before opening Binder, including unknown types in a clear request.
fn command(data:&[u8],out:&mut Output<'_>)->Option<()> {
    let mut args=crate::wire::Fields::new(data);
    let request=match args.take()?? {
        "list" => [1,0,0],
        "gate" => [2,0,0],
        "step" => {
            let letter=args.take()??.as_bytes();
            let index=args.take()??.parse::<u8>().ok();
            match (letter,index) {
                ([id],Some(i)) if id.is_ascii_lowercase() && i>0 => [3,i32::from(*id),i32::from(i)],
                _=>[5,0,0],
            }
        }
        "clear"=>match type_mask(args.take()??) {
            Some(mask)=>[4,i32::from(mask),0],
            None=>[6,0,0],
        },
        _=>return None,
    };
    if !args.empty(){return None;}
    for n in request {out.int(n)?;}
    Some(())
}

fn plan(op: i32, a: i32, b: i32, data: &[u8], out: &mut Output<'_>) -> Option<()> {
    let mut input = Table(data);
    if input.take(4)? != b"DPT1" {
        return None;
    }
    let count = input.byte()?;
    if !(1..=26).contains(&count) {
        return None;
    }
    if op == 706 {
        out.bytes(b"LIST ")?;
        number(count,out)?;
        out.bytes(b"\n")?;
    }
    let mut seen = 0u32;
    let mut selected = false;
    for _ in 0..count {
        let id = input.byte()?;
        let steps = input.byte()?;
        let mask = input.byte()?;
        if !id.is_ascii_lowercase() || steps == 0 {
            return None;
        }
        let bit = 1u32.checked_shl(u32::from(id.checked_sub(b'a')?))?;
        if seen & bit != 0 {
            return None;
        }
        seen |= bit;
        if op == 701 {
            out.bytes(&[id, steps, mask])?;
        } else if op == 706 {
            out.bytes(&[id,b' '])?;
            number(id.checked_sub(b'a')?.checked_add(1)?,out)?;
            out.bytes(b" ")?;
            number(steps,out)?;
            out.bytes(b" ")?;
            type_names(mask,out)?;
            out.bytes(b"\n")?;
        }
        let mut actual = 1;
        for index in 1..=steps {
            let n = input.byte()?;
            if n == 0 {
                return None;
            }
            let keep = op == 702 && i32::from(id) == a && i32::from(index) == b;
            for _ in 0..n {
                actual |= input.call(keep, out)?;
            }
            selected |= keep;
        }
        if actual != mask {
            return None;
        }
    }
    let clear = input.byte()?;
    if clear == 0 {
        return None;
    }
    let mut cleared = 0;
    for i in 0..clear {
        let mask = input.byte()?;
        let keep = op == 703 && (a | 1) & i32::from(mask) != 0;
        if (i == 0 && mask != 1) || mask != input.call(keep, out)? {
            return None;
        }
        cleared |= mask;
    }
    if !input.0.is_empty() || cleared != 63 {
        return None;
    }
    (op != 702 || selected).then_some(())
}

pub(super) fn packet(op: i32, a: i32, b: i32, data: &[u8], out: &mut Output<'_>) -> Option<()> {
    match op {
        700 if a == 0 && b == 0 => out.bytes(&[type_mask(core::str::from_utf8(data).ok()?)?]),
        705 if a == 0 && b == 0 => command(data,out),
        701 | 706 if a == 0 && b == 0 => plan(op, a, b, data, out),
        702 => plan(op, a, b, data, out),
        703 if (0..64).contains(&a) && b == 0 => plan(op, a, b, data, out),
        704 if (0..64).contains(&a) && b == 0 && data.is_empty() => type_names(a as u8, out),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn bounded_commands_check_arity_before_binder_work() {
        let mut data = [0;12];
        let mut out=Output::new(&mut data);
        assert!(command(b"\0\x04step\0\x01b\0\x010\0\x01x",&mut out).is_none());
        assert!(out.slice().is_empty());
        command(b"\0\x04step\0\x01b\0\x0210",&mut out).unwrap();
        assert_eq!(out.slice(),b"\0\0\0\x03\0\0\0b\0\0\0\n");
        assert_eq!([timer(0),timer(1),timer(2),timer(3)],[3000,1000,25,-1]);
    }
    #[test]
    fn status_matches_the_runner_and_never_certifies_an_empty_step() {
        let cases = [
            (2, [1,1,-1,0,-1,0,0,0,0], 0, "GATE ok reason=0 gear=1 gpm=-1 dipo=0 cps=-1"),
            (3, [1,0,0,0,0,1,1,0,0], 4, "STEP b 12 REFUSED reason=1 gear=0 gpm=0 dipo=0 cps=0"),
            (3, [0,0,0,0,0,0,0,1,0], 1, "STEP b 12 FAIL pid=79 calls=0 ok=0 fail=1 sends=0 ms=0"),
            (3, [0,0,0,0,0,3,3,0,2], 0, "STEP b 12 ok pid=79 calls=3 ok=3 fail=0 sends=2 ms=0"),
            (4, [0,0,0,0,0,3,3,0,0], 0, "CLEAR ok pid=79 calls=3 ok=3 fail=0"),
            (4, [0,0,0,0,0,4,2,2,0], 1, "CLEAR FAIL pid=79 calls=4 ok=2 fail=2"),
            (5, [0;9], 2, "STEP FAIL bad-arguments"),
            (6, [0;9], 2, "CLEAR FAIL bad-types"),
        ];
        for (verb, fields, code, text) in cases {
            let mut words = [0;192];
            words[..9].copy_from_slice(&fields);
            let result = reply(verb, 98, 12, &mut words, 79, 0).unwrap();
            assert_eq!(result & 7, code);
            assert_eq!(words[..(result >> 3) as usize].iter().map(|&n| n as u8).collect::<std::vec::Vec<_>>(), text.as_bytes());
        }
        for bad in [[0;9], [1,1,0,0,0,0,0,0,0], [0,0,0,0,0,1,1,0,1], [0,0,0,0,0,2,2,0,0]] {
            let mut words = [0;192];
            words[..9].copy_from_slice(&bad);
            assert_eq!(reply(3, 98, 1, &mut words, 79, 0), None);
        }
        assert_eq!(reply(2, 0, 0, &mut [0;192], 0, 0), None);
    }
    #[test]
    fn names_reject_empty_segments_and_unknown_identifiers() {
        for mask in 0..64 {
            let mut buf = [0; 48];
            let mut out = Output::new(&mut buf);
            type_names(mask, &mut out).unwrap();
            let csv = core::str::from_utf8(out.slice()).unwrap();
            assert_eq!(type_mask(csv), (mask != 0).then_some(mask | 1));
        }
        for csv in [
            "",
            ",",
            "lane,",
            "tbt, sub",
            "ALL",
            "TRAP",
            "lane,,tbt",
            "tbt\0",
        ] {
            assert_eq!(type_mask(csv), None);
        }
        assert_eq!(type_mask("sub,tbt,tbt"), Some(19));
    }
    #[test]
    fn parked_gate_owns_order_and_refresh_deadlines() {
        for gear in -2..=3 {
            for gpm in -2..=5 {
                for di in -2..=6 {
                    for cp in -2..=5 {
                        let result = gate(gear, gpm, di, cp);
                        let expected = match (gear, gpm, di, cp) {
                            (-2, ..) | (_, -2, ..) | (_, _, -2, _) | (_, _, _, -2) => 4,
                            (1, 3.., _, _) => 2,
                            (1, _, 2..=4, _) | (1, _, _, 1..) => 3,
                            (1, ..) => 0,
                            _ => 1,
                        };
                        assert_eq!(result, expected);
                    }
                }
            }
        }
        assert_eq!(gate(1, i32::MIN, 0, 0), 4);
        for (rem, age, want) in [
            (0, 2500, 0),
            (301, 2500, -2),
            (300, 2500, 300),
            (302, 2499, 1),
            (2950, 0, 2500),
            (1, -1, -1),
        ] {
            assert_eq!(delay(rem, age), want);
        }
    }
    #[test]
    fn truncated_or_aliased_plan_never_reaches_binder() {
        let mut data = std::vec::Vec::new();
        for line in include_str!("../../d-core/src/ctl/pattern/catalog.hex").lines() {
            for pair in line.as_bytes().chunks_exact(2) {
                data.push(u8::from_str_radix(core::str::from_utf8(pair).unwrap(), 16).unwrap());
            }
        }
        let mut dst = [0; 2048];
        for n in 0..data.len() {
            assert_eq!(
                plan(702, 97, 1, &data[..n], &mut Output::new(&mut dst)),
                None
            );
        }
        for (letter, step, ok) in [
            (97, 1, true),
            (97, 11, true),
            (97, 12, false),
            (97, 0, false),
            (122, 1, false),
        ] {
            assert_eq!(
                plan(702, letter, step, &data, &mut Output::new(&mut dst)).is_some(),
                ok
            );
        }
        data.push(0);
        assert!(plan(703, 63, 0, &data, &mut Output::new(&mut dst)).is_none());
    }
}
