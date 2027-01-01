// SPDX-License-Identifier: GPL-3.0-or-later
//! Bounded descriptions of the first 256 bytes of a lane frame.
//! Never treat a truncated table as decoded arrows.
use d_kitkat_rt::numeric_line::Line;

// At most 254 entries with comma, three decimal digits, colon and two hex digits.
pub const CAPACITY: usize = 2048;
const HEX: &[u8; 16] = b"0123456789abcdef";

fn hex(row: &mut Line, byte: u8, pad: bool) -> Option<()> {
    let pair = [
        *HEX.get(usize::from(byte >> 4))?,
        *HEX.get(usize::from(byte & 15))?,
    ];
    row.add(if pad || byte >= 16 {
        &pair
    } else {
        pair.get(1..)?
    })
}

fn table(row: &mut Line, bytes: &[u8], width: usize) -> Option<()> {
    for (lane, cells) in bytes.chunks_exact(width).enumerate() {
        row.sep(lane)?;
        for (n, &cell) in cells.iter().enumerate() {
            if n != 0 {
                row.add(b".")?;
            }
            hex(row, cell, false)?;
        }
    }
    Some(())
}

pub fn render<'a>(op: i32, f: &[u8], length: i32, buffer: &'a mut [u8]) -> Option<&'a [u8]> {
    if usize::try_from(length).ok()?.min(256) != f.len() {
        return None;
    }
    let mut r = Line(buffer, 0);
    if op == 5 {
        for &b in f {
            hex(&mut r, b, true)?;
        }
        if length > 256 {
            r.add(b"...")?;
        }
    } else {
        if op == 6 {
            r.field(b"len=", length)?;
        } else if op != 7 || f.len() < 43 {
            return None;
        }
        if let [tag, count, ..] = f {
            if op == 6 {
                r.add(b" b0=")?;
                hex(&mut r, *tag, false)?;
                r.field(b" n=", i32::from(*count))?;
            }
            let lanes = if f.len() >= 43 {
                usize::from(*count).min(8)
            } else {
                0
            };
            let status = 3..3usize.wrapping_add(lanes);
            let arrows = 19..19usize.wrapping_add(lanes.wrapping_mul(3));
            if f.len() >= 43 {
                r.add(if op == 6 { b" st=" } else { b"out.st=" })?;
                table(&mut r, f.get(status.clone())?, 1)?;
                if op == 7 {
                    r.add(b" out.b2=")?;
                    hex(&mut r, *f.get(2)?, false)?;
                    r.add(b" out.ar=")?;
                } else {
                    r.add(b" ar=")?;
                }
                table(&mut r, f.get(arrows.clone())?, 3)?;
            }
            if op == 6 {
                r.add(b" other=")?;
                let mut n = 0usize;
                for (i, &b) in f.iter().enumerate().skip(2) {
                    if b != 0 && !status.contains(&i) && !arrows.contains(&i) {
                        r.sep(n)?;
                        r.num(i as i32)?;
                        r.add(b":")?;
                        hex(&mut r, b, false)?;
                        n = n.wrapping_add(1);
                    }
                }
                if n == 0 {
                    r.add(b"-")?;
                }
            }
        }
    }
    r.0.get(..r.1)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn tables_and_clip() {
        let mut result = [0; CAPACITY];
        let mut frame = [0; 43];
        frame[0] = 10;
        frame[1] = 1;
        frame[2] = 15;
        frame[3] = 0x80;
        frame[19] = 4;
        assert_eq!(
            render(6, &frame, 43, &mut result).unwrap(),
            b"len=43 b0=a n=1 st=80 ar=4.0.0 other=2:f"
        );
        assert_eq!(
            render(7, &frame, 43, &mut result).unwrap(),
            b"out.st=80 out.b2=f out.ar=4.0.0"
        );
        assert_eq!(
            render(6, &frame[..4], 4, &mut result).unwrap(),
            b"len=4 b0=a n=1 other=2:f,3:80"
        );
        assert_eq!(render(5, &frame[..4], 4, &mut result).unwrap(), b"0a010f80");
        assert_eq!(render(7, &frame[..42], 42, &mut result), None);
        assert_eq!(render(6, &[], 0, &mut result).unwrap(), b"len=0");
        assert_eq!(render(6, &frame, 43, &mut [0; 8]), None);
        let full = [0xff; 256];
        assert_eq!(render(5, &full, 257, &mut result).unwrap().len(), 515);
        assert!(render(6, &full, i32::MAX, &mut result)
            .unwrap()
            .ends_with(b"255:ff"));
        assert!(render(6, &full, 255, &mut result).is_none());
    }
}
