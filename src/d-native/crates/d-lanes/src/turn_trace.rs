// SPDX-License-Identifier: GPL-3.0-or-later
//! Numeric GPM turn diagnostics. No text from roads, destinations or
//! exceptions enters the native history. Callback indexes match turn_history.
use d_kitkat_rt::{numeric_fields, numeric_line::Line, words::Record};

fn branch(line: &mut Line<'_>, val: i32) -> Option<()> {
    let byte = u8::try_from(val).ok()?;
    if !(32..127).contains(&byte) {
        return None;
    }
    line.add(&[byte])
}
fn action(line: &mut Line<'_>, pass: i32) -> Option<()> {
    line.add(if pass == 1 {
        b" act=pass"
    } else {
        b" act=drop"
    })
}

#[inline(never)]
pub(super) fn dispatch(op: i32, data: &mut [i32], now: i64, kind: i64) -> Option<i32> {
    if op == 164 {
        let at = i64::get(&mut data.iter())?;
        if at > 0 && now.saturating_sub(at) < 60_000 {
            return Some(0);
        }
        now.put(&mut data.iter_mut())?;
        return Some(i32::from(at > 0));
    }
    let (v, out) = data.split_first_chunk_mut::<30>()?;
    let mut buf = [0u8; 256];
    let mut line = Line(&mut buf, 0);
    match kind {
        1 if v[5] != 0 => {
            line.add(b"flip ts=")?;
            line.long(now)?;
            line.add(b" from=")?;
            line.hex32(v[5])?;
            line.add(b" to=")?;
            line.hex32(v[1])?;
            line.add(b" src=")?;
            branch(&mut line, v[6])?;
            line.add(b"->")?;
            branch(&mut line, v[4])?;
            numeric_fields!(line," dnear="=>v[7]," dfar="=>v[8]);
        }
        2 if v[10] > 0 => {
            line.add(if v[10] == 1 {
                b"arm ts="
            } else {
                b"disarm ts="
            })?;
            line.long(now)?;
            line.add(match v[10] {
                1 => b"",
                2 => b" why=noflip",
                3 => b" why=starve",
                _ => b" why=nofresh",
            })?;
        }
        3 => {
            line.add(b"replay sig=")?;
            line.hex32(v[20])?;
            line.field(b" m=", v[17])?;
        }
        4 | 5 => {
            line.add(if kind == 4 { b"turn ts=" } else { b"dist ts=" })?;
            line.long(now)?;
            line.field(b" seq=", v[23])?;
            line.add(b" b=")?;
            branch(&mut line, v[3])?;
            line.add(b" src=")?;
            branch(&mut line, v[4])?;
            if kind == 4 {
                numeric_fields!(line," ev="=>v[24]," side="=>v[25]," ang="=>v[26]," num="=>v[27]);
                action(&mut line, v[0])?;
                line.field(b" arm=", v[9])?;
                line.add(b" sig=")?;
                line.hex32(v[1])?;
            } else {
                numeric_fields!(line," m="=>v[24]," unit="=>v[25]);
                line.add(b" sig=")?;
                if v[1] == 0 {
                    line.add(b"-")?;
                } else {
                    line.hex32(v[1])?;
                }
                action(&mut line, v[0])?;
                line.add(b" attr=")?;
                line.add(match v[21] {
                    1 => b"pair",
                    2 => b"pair-new",
                    3 => b"cont",
                    _ => b"none",
                })?;
                if v[21] == 3 {
                    line.field(b" d=", v[22])?;
                } else {
                    line.add(b" d=-")?;
                }
            }
        }
        6 => {
            numeric_fields!(line,"turnstat n_N="=>v[0]," n_L="=>v[1]," flips="=>v[2]);
            line.add(b" armed_s=")?;
            let ms = (i64::from(v[9]) << 32) | i64::from(v[8] as u32);
            // Drop the three decimal millisecond digits without introducing
            // an ARM 64-bit division helper.
            if ms >= 1000 {
                line.long(ms)?;
                line.1 = line.1.checked_sub(3)?;
            } else {
                line.num(0)?;
            }
            numeric_fields!(line," drops="=>v[3]," replays="=>v[4]," attr_pair="=>v[5],
                           " attr_cont="=>v[6]," attr_none="=>v[7]);
        }
        _ => return Some(0),
    }
    line.pack(out)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn unsigned_signature_timestamp_and_seconds() {
        let mut v = [0; 128];
        let mut line = |kind: i64| {
            v[0] = 1;
            v[1] = -3;
            v[3] = 65;
            v[4] = 78;
            v[9] = 1;
            v[21] = 2;
            let n = dispatch(163, &mut v, 4294967296, kind).unwrap();
            std::string::String::from_utf8(
                v[30..]
                    .iter()
                    .copied()
                    .flat_map(i32::to_le_bytes)
                    .take(n as usize)
                    .collect(),
            )
            .unwrap()
        };
        assert_eq!(
            line(5),
            "dist ts=4294967296 seq=0 b=A src=N m=0 unit=0 sig=fffffffd act=pass attr=pair-new d=-"
        );
        assert!(line(6).contains(" armed_s=4294967 drops=65"));
        let mut s = [0; 2];
        for (t, expected) in [(1, 0), (60000, 0), (60001, 1), (60002, 0)] {
            assert_eq!(dispatch(164, &mut s, t, 0), Some(expected));
        }
    }
}
