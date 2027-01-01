// SPDX-License-Identifier: GPL-3.0-or-later
//! Fixed-schema CP diagnostics. Only integer fields may leave this encoder.
//! The property always precedes the corresponding log line, separated by LF.
const INFO: [i32; 13] = [999999, 99, 1, 9, 9999, 9999, 9999, 9999, 9, 1, 1, 1, 1];
const SETUP: [i32; 4] = [15, 15, 1, 1];
const MAX: i32 = 99_999_999;
pub(crate) mod gate;

struct Row {
    buf: [u8; 768],
    n: usize,
}

impl Row {
    fn add(&mut self, text: &[u8]) -> Option<()> {
        let end = self.n.checked_add(text.len())?;
        for (dst, byte) in self.buf.get_mut(self.n..end)?.iter_mut().zip(text) {
            *dst = *byte;
        }
        self.n = end;
        Some(())
    }

    fn number(&mut self, value: i32) -> Option<()> {
        if value < 0 {
            self.add(b"-")?;
        }
        let mut x = value.unsigned_abs();
        let mut digits = [0; 10];
        let mut at = digits.len();
        loop {
            at = at.checked_sub(1)?;
            *digits.get_mut(at)? = b'0'.wrapping_add((x % 10) as u8);
            x /= 10;
            if x == 0 {
                break;
            }
        }
        self.add(digits.get(at..)?)
    }

    fn render(&mut self, schema: &'static [u8], values: &[i32]) -> Option<()> {
        let mut parts = schema.split(|&ch| ch == b'#');
        self.add(parts.next()?)?;
        for &x in values {
            self.number(x)?;
            self.add(parts.next()?)?;
        }
        parts.next().is_none().then_some(())
    }

    fn property(&mut self, session: i32, event: i32, values: &[i32]) -> Option<()> {
        self.render(b"v1;#;#", &[session, event])?;
        for &x in values {
            self.add(b";")?;
            self.number(x)?;
        }
        self.add(b"\n")
    }

    fn heading(&mut self, seq: i32, event: i32, session: i32) -> Option<()> {
        self.render(b" seq=# ev=# n=#", &[seq, event, session])
    }

    fn display_frame(&mut self, values: &[i32], id: i32) -> Option<()> {
        let &[src, mode, _, _, ch, v4, v6, bytes, rf] = values.first_chunk::<9>()?;
        self.render(
            b"stage=1 src=# mode=# ch=# rf=# v4=# v6=# bytes=# id=#",
            &[src, mode, ch, rf, v4, v6, bytes, id].map(|v| v.clamp(-MAX, MAX)),
        )
    }

    fn publish(self, output: &mut [i32], tx: i32) -> Option<i64> {
        let (header, dest) = output.split_first_mut()?;
        if dest.len().checked_mul(4)? < self.n {
            return None;
        }
        *header = tx;
        for (cell, bytes) in dest.iter_mut().zip(self.buf.as_chunks::<4>().0) {
            *cell = i32::from_le_bytes(*bytes);
        }
        Some(self.n as i64)
    }
}

fn fields<const N: usize>(data: &[i32], start: usize, limits: [i32; N]) -> [i32; N] {
    let mut out = [-1; N];
    for ((value, max), slot) in data.iter().skip(start).zip(limits).zip(&mut out) {
        *slot = (*value).max(0).min(max);
    }
    out
}

fn layout(row: &mut Row, seq: i32, event: i32, session: i32, input: &[i32]) -> Option<i32> {
    let (&[previous, ni @ (0 | 14 | 18), ns @ (0 | 5 | 14), nr @ (0 | 1 | 10)], tail) =
        input.split_first_chunk::<4>()?
    else {
        return None;
    };
    let (info, tail) = tail.split_at_checked(ni as usize)?;
    let (setup, tail) = tail.split_at_checked(ns as usize)?;
    let stream = tail.get(..nr as usize)?;
    let has_info = i32::from(!info.is_empty());
    let has_setup = i32::from(!setup.is_empty());
    let bits = match stream {
        [bits] | [_, bits, ..] => (*bits).clamp(0, 127),
        _ => -1,
    };
    let common = fields(info, 1, INFO);
    let offers = fields(setup, 1, SETUP);
    let mut compact = [0; 20];
    let [present, a @ ..] = &mut compact;
    *present = has_info;
    let (head, rest) = a.split_first_chunk_mut::<13>()?;
    *head = common;
    let [valid, offer, en, sg, sp, mask] = rest else {
        return None;
    };
    *valid = has_setup;
    [*offer, *en, *sg, *sp] = offers;
    *mask = bits;
    row.property(session, event, &compact)?;
    row.add(b"cplayout v=2")?;
    row.heading(seq, event, session)?;
    row.render(b" info=#", &[has_info])?;
    row.render(b" vspi=# panels=# area=# edge=# w=# h=# wmm=# hmm=# disp=# tgate=# treply=# theme=# only=#",&common)?;
    let extra = if info.first() == Some(&2) {
        fields(info, 14, [3, 1, 2, 1])
    } else {
        [-1; 4]
    };
    row.render(b" il=# iv=# ia=# ifst=#", &extra)?;
    row.render(b" setup=#", &[has_setup])?;
    row.render(b" offer=# en=# sg=# sp=#", &offers)?;
    let extra = if setup.first() == Some(&2) && setup.len() == 14 {
        fields(setup, 5, [4, 1, 7, 3, 1])
    } else {
        [-1; 5]
    };
    row.render(b" sb=# lt=# ls=# lg=# lw=#", &extra)?;
    let tx = match setup {
        [2, .., 1, rx, tx, result] if ns == 14 && tx <= rx && *rx <= 9999 && *result <= 6 => *tx,
        _ => -1,
    };
    let delta = if previous >= 0 && tx >= previous && tx < 9999 {
        tx.checked_sub(previous)?
    } else {
        -1
    };
    row.render(
        b" lo=# tx=# streams=#",
        &[
            if ns == 14 && setup.first() == Some(&2) {
                offers[0]
            } else {
                -1
            },
            delta,
            bits,
        ],
    )?;
    let mut latencies = [-1; 4];
    if let [_, _, pairs @ ..] = stream {
        for (&[live, age], v) in pairs.as_chunks::<2>().0.iter().zip(&mut latencies) {
            let age = age.clamp(0, 3);
            *v = if age == 0 {
                0
            } else {
                live.clamp(0, 1).wrapping_mul(10).wrapping_add(age)
            };
        }
    }
    row.render(b" s0=# s1=# s2=# s3=#", &latencies)?;
    Some(tx)
}

// A single crossing for the entire session. Channel counters and depth
// arrive untruncated so only Rust decides the public units and limits.
fn session(io: &mut [i32]) -> Option<()> {
    let [_, _, _, _, _, _, _, _, _, alt, sync, ah, al, sh, sl, key, resets, ready,
        messages, retries, missed, guard, event, owner, changed, dh, dl, has_alt, has_sync] =
        *io.first_chunk::<29>()?;
    if !matches!(has_alt,0|1) || !matches!(has_sync,0|1) { return None; }
    let count = |present, v: i32, high| if present == 1 {v.clamp(0,high)} else {-1};
    let bytes = |hi,lo| (i64::from(hi)<<32)|i64::from(lo as u32);
    let kib = |present,hi,lo| if present == 1 {
        (bytes(hi,lo)/1024).clamp(0,999999) as i32
    } else { -1 };
    let depth = bytes(dh,dl);
    io.get_mut(9..25)?.copy_from_slice(&[
        count(has_alt,alt,99),count(has_sync,sync,99),kib(has_alt,ah,al),kib(has_sync,sh,sl),
        if has_sync == 1 {key.clamp(-1,1)} else {-1}, count(has_sync,resets,99), ready,
        count(has_sync,messages,9999),retries.clamp(0,9999),missed.clamp(0,9999),guard,event,
        owner,changed,i32::from(depth>0), depth.clamp(0,9999) as i32,
    ]);
    Some(())
}

pub(crate) fn encode(op: i32, a: i32, b: i32, c: i32, io: &mut [i32]) -> Option<i64> {
    let mut row = Row {
        buf: [0; 768],
        n: 0,
    };
    let mut tx = -1;
    match op {
        502 => {
            let (fields, tail) = io.split_first_chunk_mut::<25>()?;
            let &[guard, wall, offered, enabled, ..] = &*tail else {
                return None;
            };
            if fields[0] != 1 {
                return None;
            }
            fields[2] = a;
            fields[3] = wall;
            fields[4] = b;
            fields[5] = c;
            fields[18] = guard;
            fields[24] = if offered < 0 || enabled < 0 {
                -1
            } else {
                offered.checked_mul(100)?.checked_add(enabled)?
            };
            for (i, &cell) in fields.iter().enumerate() {
                if i != 0 {
                    row.add(b" ")?;
                }
                row.number(cell.clamp(-1, 99_999_999))?;
            }
        }
        75 => tx = layout(&mut row, a, b, c, io)?,
        76 => {
            session(io)?;
            row.property(c, b, io.get(..17)?)?;
            row.add(b"cpsess v=2")?;
            row.heading(a, b, c)?;
            row.render(b" tr=# up=# st=# why=# id=# cr=# trd=# rp=# dur=# c32=# c35=# k32=# k35=# sk=# sr=# sy=# sm=# kr=# ka=# gd=# ge=# ow=# sw=# hd=# gn=#",io.get(..25)?)?;
        }
        77 => {
            // Keep the numeric-only fragment contract when c == 0. For
            // live reports return sequence and text as one transaction.
            if c != 0 {
                tx = crate::owner_log::scalar(663, MAX, 0, b.into());
                row.render(b"cpdisp v=1 seq=# ", &[tx])?;
            }
            if a == 1 && c == 10 {
                row.display_frame(io, *io.get(9)?)?;
                return row.publish(io, tx);
            }
            let (schema, n): (&[u8], usize) = match a {
                2 => (
                    b"stage=2 ev=# ord=# hook=# ps=# cs=# wl=# ad=# la=# of=# ap=# st=#",
                    11,
                ),
                3 => (
                    b"stage=3 ev=# mode=# px=#x# mm=#x# scale=# edge=# fps=# navdb=#",
                    10,
                ),
                4 => (b"stage=4 lane=# op=# iids=# ok=# miss=# bytes=#", 6),
                5 => (b"stage=5 ev=# ssn=# rx=# tx=# pref=#", 5),
                _ => return None,
            };
            if c != 0 && c != n as i32 {
                return None;
            }
            let values = io.get_mut(..n)?;
            for v in values.iter_mut() {
                *v = (*v).clamp(-MAX, MAX);
            }
            row.render(schema, values)?;
        }
        78 => {
            let &[src, mode, vendor, cfg, ch, v4, v6, bytes, rf] = io.first_chunk::<9>()?;
            row.render(
                b" src=# mode=# vendor=# cfg5703=# channel=# rf=# v4=# v6=# port=# bytes=# id=#",
                &[src, mode, vendor, cfg, ch, rf, v4, v6, b, bytes, a],
            )?;
            if c == 0 {
                row.add(b"\n")?;
                row.display_frame(io, a)?;
            }
        }
        776 => {
            let &[att, state, why, up, first, changes, ..] = &*io else {
                return None;
            };
            if b == 3 && !(1..=3).contains(&c) {
                return None;
            }
            if b != 3 {
                row.render(b"v1;#;#;#;#;#;#", &[att, state, why, up, first, changes])?;
            }
            row.render(
                b"\ncptheme v=2 seq=# ev=# up=# st=# why=# att=# first=# n=# wk=#",
                &[
                    a,
                    b,
                    if b == 1 { att } else { up },
                    state,
                    why,
                    att,
                    first,
                    changes,
                    c,
                ],
            )?;
        }
        79 => {
            let values = io.get(..4)?;
            row.property(c, b, values)?;
            row.add(b"cpreq v=1")?;
            row.heading(a, b, c)?;
            row.render(b" rec=# rx=# tx=# last=#", values)?;
        }
        _ => return None,
    }
    row.publish(io, tx)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{string::String, vec::Vec};

    fn unpack(io: &[i32], len: i64) -> String {
        String::from_utf8(
            io.iter()
                .skip(1)
                .flat_map(|v| v.to_le_bytes())
                .take(len as usize)
                .collect::<Vec<_>>(),
        )
        .unwrap()
    }

    #[test]
    fn display_counter_wrap_and_frame_fields_are_atomic() {
        let mut r = [0; 193];
        r[..10].copy_from_slice(&[1, 2, 3, 4, 5, 6, 7, 8, 9, 42]);
        let n = encode(77, 1, MAX, 10, &mut r).unwrap();
        assert_eq!(r[0], 1);
        assert_eq!(unpack(&r, n), "cpdisp v=1 seq=1 stage=1 src=1 mode=2 ch=5 rf=9 v4=6 v6=7 bytes=8 id=42");
        r[..6].copy_from_slice(&[0, 1, 2, 3, -4, i32::MAX]);
        let n = encode(77, 4, MAX - 1, 6, &mut r).unwrap();
        assert_eq!(r[0], MAX);
        assert_eq!(unpack(&r, n), "cpdisp v=1 seq=99999999 stage=4 lane=0 op=1 iids=2 ok=3 miss=-4 bytes=99999999");
        assert_eq!(encode(77, 2, 1, 10, &mut r), None);
        assert_eq!(encode(77, 4, 1, 5, &mut r), None);
        assert_eq!(encode(77, 5, 1, 6, &mut r), None);
    }

    #[test]
    fn report_bytes_match_the_legacy_reader_and_v2_counts() {
        let mut io = [0; 193];
        let n = encode(75, 4, 3, 15, &mut io).unwrap();
        let text = unpack(&io, n);
        assert!(text.starts_with("v1;15;3;0;-1;"));
        assert!(text.contains("\ncplayout v=2 seq=4 ev=3 n=15 info=0 vspi=-1"));
        assert!(text.ends_with(" tx=-1 streams=-1 s0=-1 s1=-1 s2=-1 s3=-1"));
        assert_eq!(io[0], -1);
        io.fill(0);
        io[..4].copy_from_slice(&[8, 18, 14, 10]);
        io[4] = 2;
        io[22] = 2;
        io[32..36].copy_from_slice(&[1, 12, 11, 2]);
        io[36..46].copy_from_slice(&[2, 15, 1, 2, 1, 0, 0, 3, 0, 1]);
        let size = encode(75, 1, 2, 3, &mut io).unwrap();
        assert_eq!(io[0], 11);
        assert!(unpack(&io, size).ends_with(" tx=3 streams=15 s0=12 s1=0 s2=3 s3=1"));
        assert_eq!(encode(75, 0, 0, 0, &mut [0; 12]), None);
        assert_eq!(encode(75, 0, 0, 0, &mut [0, 18, 25, 10]), None);
    }

    #[test]
    fn session_absent_channels_and_high_words_are_distinct() {
        let mut io = [0;29];
        io[9..].copy_from_slice(&[120,70,1,0,0,2048,5,50,1,12,100000,-3,1,2,1,0,1,7,1,1]);
        session(&mut io).unwrap();
        assert_eq!(&io[9..25], &[99,70,999999,2,1,50,1,12,9999,0,1,2,1,0,1,9999]);
        let mut empty = [0;29];
        empty[17] = -1;
        session(&mut empty).unwrap();
        assert_eq!(&empty[9..17], &[-1;8]);
        assert_eq!(session(&mut io[..28]), None);
    }

    #[test]
    fn properties_and_display_diagnostics_use_exact_field_order() {
        let mut io = [0; 193];
        io[..4].copy_from_slice(&[1, 23, 17, 2]);
        let n = encode(79, 4, 2, 1, &mut io).unwrap();
        assert_eq!(
            unpack(&io, n),
            "v1;1;2;1;23;17;2\ncpreq v=1 seq=4 ev=2 n=1 rec=1 rx=23 tx=17 last=2"
        );
        io[..10].copy_from_slice(&[2, 1, 1920, 720, 275, 102, 3, 2, 60, 0]);
        let n = encode(77, 3, 0, 0, &mut io).unwrap();
        assert_eq!(
            unpack(&io, n),
            "stage=3 ev=2 mode=1 px=1920x720 mm=275x102 scale=3 edge=2 fps=60 navdb=0"
        );
    }
}
