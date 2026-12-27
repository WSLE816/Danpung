// SPDX-License-Identifier: GPL-3.0-or-later
//! One 0x5204 item 2. A rejected row is never a partial lane. Preserve
//! observations accumulated before failure for the existing diagnostics.
pub(crate) const MAX_BYTES: usize = 4096;
pub(crate) const WORDS: usize = 18;
const INFO: i32 = 0x10000;
const HIGHLIGHT: i32 = 0x100;

// DanpungCpLaneSet.WHY_* codes. Zero alone means a publishable row.
const ANGLES: i32 = 2;
const BLOB: i32 = 3;
const SHORT: i32 = 5;
const OVERRUN: i32 = 6;
const TRAILING: i32 = 7;
const NO_ARROW: i32 = 8;
const POSITION: i32 = 9;
const INVALID: i32 = 12;
const WIDTH: i32 = 14;
const DUPLICATE: i32 = 15;

#[derive(Default)]
struct List {
    values: [i32; 3],
    len: usize,
}

impl List {
    fn push(&mut self, value: i32) -> Result<(), i32> {
        *self.values.get_mut(self.len).ok_or(ANGLES)? = value;
        self.len = self.len.saturating_add(1);
        Ok(())
    }

    fn append(&self, arrows: &mut [i32; 3], mark: i32) -> Result<(), i32> {
        append_angles(self.values.get(..self.len).ok_or(ANGLES)?, arrows, mark).map_err(|_| INVALID)
    }
}

fn append_angles(values: &[i32], arrows: &mut [i32; 3], mark: i32) -> Result<(), i32> {
    for &angle in values {
        let icon = direction(angle).ok_or(1)?;
        // Preserve the order of the first occurrences. Merge a highlight
        // even if that branch was absent from the ordinary list.
        let slot = arrows
            .iter_mut()
            .find(|v| **v == 0 || **v & 0xff == icon)
            .ok_or(2)?;
        *slot |= icon | mark;
    }
    Ok(())
}

pub(crate) const MAX_ANGLES: usize = 64;

/// The OEM callback supplies two optional integer arrays. Its reason
/// numbers differ from those in the raw item-2 decoder.
pub(crate) fn from_callback(old: i32, status: i32, ordinary: &[i32], marked: &[i32]) -> [i32; 4] {
    let raw = if (0..=254).contains(&status) {
        status.wrapping_add(1)
    } else {
        0
    };
    let head = (old & 255) | INFO | (raw << 8);
    let reject = |reason: i32| [head | 0x20000 | (reason << 18), 0, 0, 0];
    if ordinary.len() > MAX_ANGLES || marked.len() > MAX_ANGLES {
        return reject(4);
    }
    let mut arrows = [0; 3];
    if let Err(reason) = append_angles(ordinary, &mut arrows, 0)
        .and_then(|()| append_angles(marked, &mut arrows, HIGHLIGHT))
    {
        return reject(reason);
    }
    let [a, b, c] = arrows;
    if a == 0 {
        reject(3)
    } else {
        [head, a, b, c]
    }
}

pub(crate) fn direction(angle: i32) -> Option<i32> {
    if !(-180..=360).contains(&angle) {
        return None;
    }
    let n = if angle > 180 {
        angle.wrapping_sub(360)
    } else {
        angle
    };
    Some(match n {
        -157..=-113 => 6,
        -112..=-68 => 7,
        -67..=-23 => 8,
        -22..=22 => 1,
        23..=67 => 2,
        68..=112 => 3,
        113..=157 => 4,
        _ => 5,
    })
}

fn value(bytes: &[u8], signed: bool) -> Result<i32, i32> {
    Ok(match *bytes {
        [v] if signed => i32::from(v as i8),
        [v] => i32::from(v),
        [a, b] if signed => i32::from(i16::from_be_bytes([a, b])),
        [a, b] => i32::from(u16::from_be_bytes([a, b])),
        [a, b, c, d] => i32::from_be_bytes([a, b, c, d]),
        _ => return Err(WIDTH),
    })
}

#[derive(Default)]
struct Lane {
    position: Option<i32>,
    status: Option<i32>,
    ordinary: List,
    highlighted: List,
    unknown: i32,
    first_id: i32,
    first_length: i32,
    widths: i32,
}

impl Lane {
    fn read(&mut self, mut blob: &[u8]) -> Result<[i32; 4], i32> {
        if blob.len() > MAX_BYTES {
            return Err(BLOB);
        }
        while !blob.is_empty() {
            let [a, b, c, d, ..] = *blob else {
                return Err(TRAILING);
            };
            let length = usize::from(u16::from_be_bytes([a, b]));
            let id = u16::from_be_bytes([c, d]);
            if length < 4 {
                return Err(SHORT);
            }
            let (entry, rest) = blob.split_at_checked(length).ok_or(OVERRUN)?;
            blob = rest;
            if id > 3 {
                if self.unknown == 0 {
                    self.first_id = i32::from(id);
                    self.first_length = length as i32;
                }
                self.unknown = self.unknown.saturating_add(1);
                continue;
            }
            let payload = entry.get(4..).ok_or(SHORT)?;
            let v = value(payload, id >= 2)?;
            self.widths |= payload.len() as i32;
            match id {
                0 if self.position.is_some() => return Err(POSITION),
                0 => self.position = Some(v),
                1 if self.status.is_some() => return Err(DUPLICATE),
                // The Java reader treats a 4-byte unsigned status with its
                // high bit set as "other", not an absent status.
                1 => self.status = Some(if v < 0 { i32::MAX } else { v }),
                2 => self.ordinary.push(v)?,
                _ => self.highlighted.push(v)?,
            }
        }
        if self.ordinary.len == 0 && self.highlighted.len == 0 {
            return Err(NO_ARROW);
        }
        let mut arrows = [0; 3];
        self.ordinary.append(&mut arrows, 0)?;
        self.highlighted.append(&mut arrows, HIGHLIGHT)?;
        let raw = match self.status {
            Some(v @ 0..=254) => v.wrapping_add(1),
            _ => 0,
        };
        Ok([INFO | (raw << 8) | 1, arrows[0], arrows[1], arrows[2]])
    }
}

/// The frame caller owns one work area. Words 0..4 are the row, 4..14 are
/// status/position, list sizes and raw angles, 14..18 are parse diagnostics.
pub(crate) fn parse(blob: &[u8]) -> (i32, [i32; WORDS]) {
    let mut lane = Lane::default();
    let (why, row) = match lane.read(blob) {
        Ok(row) => (0, row),
        Err(why) => (why, [0; 4]),
    };
    let [a, b, c] = lane.ordinary.values;
    let [h, i, j] = lane.highlighted.values;
    (
        why,
        [
            row[0],
            row[1],
            row[2],
            row[3],
            lane.status.unwrap_or(-1),
            lane.position.unwrap_or(-1),
            lane.ordinary.len as i32,
            lane.highlighted.len as i32,
            a,
            b,
            c,
            h,
            i,
            j,
            lane.unknown,
            lane.first_id,
            lane.first_length,
            lane.widths,
        ],
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ordinary_order_highlight_union_and_observations() {
        let blob = [
            0, 6, 0, 3, 255, 211, // -45, highlighted
            0, 4, 0x12, 0x34, 0, 5, 0, 1, 2, 0, 5, 0, 2, 0, 0, 5, 0, 2,
            207, // -49, same glyph
            0, 5, 0, 3, 90, 0, 7, 0, 9, 1, 2, 3, 0, 8, 0, 0, 0, 0, 1, 2,
        ];
        assert_eq!(
            parse(&blob),
            (
                0,
                [0x10301, 1, 0x108, 0x103, 2, 258, 2, 2, 0, -49, 0, -45, 90, 0, 2, 0x1234, 4, 7]
            )
        );
        assert_eq!(
            parse(&[0, 8, 0, 1, 255, 255, 255, 255, 0, 6, 0, 3, 1, 104]).1[4],
            i32::MAX
        );
        assert_eq!(parse(&[0, 6, 0, 3, 1, 104]).1[1], 0x101);
    }

    #[test]
    fn complete_or_nothing() {
        for (bytes, reason) in [
            (&[][..], NO_ARROW),
            (&[0, 4, 0], TRAILING),
            (&[0, 3, 0, 1], SHORT),
            (&[0, 6, 0, 3, 0], OVERRUN),
            (&[0, 7, 0, 2, 0, 0, 0], WIDTH),
            (&[0, 5, 0, 0, 1, 0, 5, 0, 0, 1], POSITION),
            (&[0, 8, 0, 1, 255, 255, 255, 255, 0, 5, 0, 1, 0], DUPLICATE),
            (&[0, 6, 0, 2, 1, 105], INVALID),
            (&[0, 6, 0, 2, 255, 75], INVALID),
            (
                &[
                    0, 5, 0, 2, 0, 0, 5, 0, 2, 45, 0, 5, 0, 2, 90, 0, 5, 0, 2, 90,
                ],
                ANGLES,
            ),
            (
                &[
                    0, 5, 0, 2, 0, 0, 5, 0, 2, 45, 0, 5, 0, 2, 90, 0, 5, 0, 3, 211,
                ],
                INVALID,
            ),
            (&[0; MAX_BYTES + 1], BLOB),
        ] {
            let (why, words) = parse(bytes);
            assert_eq!(why, reason);
            assert_eq!(words.get(..4), Some(&[0; 4][..]));
        }
        let mut bytes = std::vec::Vec::new();
        for _ in 0..1024 {
            bytes.extend_from_slice(&[0, 4, 255, 255]);
        }
        let (why, words) = parse(&bytes);
        assert_eq!(why, NO_ARROW);
        assert_eq!(words[14], 1024);
    }
}
