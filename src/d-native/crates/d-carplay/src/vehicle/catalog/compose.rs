// SPDX-License-Identifier: GPL-3.0-or-later
//! OPACK projection of the checked-in catalogue. No packet from the phone
//! supplies offsets, IDs, type tags or value encodings. The generator checks
//! the shape of each editable node. Offsets are relative to the named record.
//! Derived from CarPlay Ultra-Lite / LIVI (see the parent module).
use super::{characteristic, short, size, table, take, unpack, version};
use core::mem::MaybeUninit;
use d_danpung_cp::opack::OpackWriter;
use d_kitkat_rt::{
    jni::{ByteArray, IntArray},
    numeric_line::Line,
    FallibleVec,
};

const CLIMATE: &[u8] = include_bytes!("climate-spans.bin");
const DEMO: &[u8] = include_bytes!("demo-spans.bin");
const STANDARD: &[u8] = include_bytes!("style-spans.bin");
const ULTRA: &[u8] = include_bytes!("style-dbx-spans.bin");
const INDEX: usize = 80;
const WRITE: i32 = 1 << 16;

fn octet(input: &mut &[u8]) -> Option<usize> {
    Some(usize::from(*take(input, 1)?.first()?))
}

// OPACK arrays of 15 or more elements use a separate terminator. All
// edited arrays are compact by construction, including the two overlays.
fn count(input: &mut &[u8]) -> Option<usize> {
    octet(input)?.checked_sub(0xd0).filter(|n| *n < 15)
}

fn increment(out: &mut Line<'_>, at: usize) -> Option<()> {
    let byte = out.0.get_mut(at)?;
    if !(0xd0..0xde).contains(byte) {
        return None;
    }
    *byte = byte.checked_add(1)?;
    Some(())
}

fn load(id: i64) -> Option<FallibleVec<u8>> {
    let src = table(id)?;
    let n = size(&mut &*src)?;
    let mut buf = FallibleVec::try_zeroed(n).ok()?;
    unpack(src, n, |at, chunk| {
        let range = buf.get_mut(at as usize..)?.get_mut(..chunk.len())?;
        for (to, from) in range.iter_mut().zip(chunk) {
            *to = *from;
        }
        Some(())
    })?;
    Some(buf)
}

struct Output<'a> {
    bytes: Line<'a>,
    // Additional initial values from the selected accessories. This map
    // stays local to the Java state store and is never part of the phone reply.
    values: Line<'a>,
    index: &'a mut [i32; INDEX],
    used: usize,
    mask: i32,
    steps: i32,
}

impl Output<'_> {
    fn default(&mut self, id: i32, data: &[u8]) -> Option<()> {
        let key = i16::try_from(id).ok()?.to_le_bytes();
        self.values.add(&[0x31, key[0], key[1]])?;
        self.values.add(data)
    }
    // Negative entries withdraw a characteristic from every index. Positive
    // entries add a trim-specific name and, where supported, write permission.
    fn note(&mut self, entry: i32) -> Option<()> {
        *self.index.get_mut(self.used)? = entry;
        self.used = self.used.checked_add(1)?;
        Some(())
    }

    fn revision(&mut self, code: i32) -> Option<()> {
        let mut text = [0; 12];
        let mut line = Line(&mut text, 0);
        line.num(code >> 16)?;
        line.add(b".")?;
        line.num(code & 65535)?;
        self.bytes.add(&[0x40u8.checked_add(line.1 as u8)?])?;
        self.bytes.add(line.0.get(..line.1)?)
    }

    fn climate(&mut self, aid: usize, mut data: &[u8], spans: &mut &[u8]) -> Option<()> {
        let begin = self.bytes.1;
        let v = octet(spans)?;
        let to_list = octet(spans)?;
        let mut header = take(&mut data, to_list)?;
        self.bytes.add(take(&mut header, v)?)?;
        take(&mut header, 8)?;
        self.revision(version(aid as i64, self.mask, self.steps)?)?;
        self.bytes.add(header)?;
        let groups = self.bytes.1;
        self.bytes.add(&[0xd0])?;
        for _ in 0..count(&mut data)? {
            let sid = short(spans)? as i32;
            let start = self.bytes.1;
            self.bytes.add(take(&mut data, octet(spans)?)?)?;
            let chars = self.bytes.1;
            self.bytes.add(&[0xd0])?;
            let first = self.bytes.1;
            for _ in 0..count(&mut data)? {
                // Low 12 bits identify the characteristic. The high four bits
                // describe offsets present in this generated record.
                let shape = short(spans)?;
                let cid = (shape & 0xfff) as i32;
                let raw = take(&mut data, short(spans)?)?;
                let temp = shape & 0x1000 != 0;
                let levels = shape & 0x2000 != 0;
                let dynamic = shape & 0x4000 != 0;
                let writable = shape & 0x8000 != 0;
                let lo = if temp { octet(spans)? } else { 0 };
                let hi = if temp || levels { octet(spans)? } else { 0 };
                let init = if dynamic { octet(spans)? } else { 0 };
                let width = if dynamic { octet(spans)? } else { 0 };
                let flags = characteristic(self.mask, sid, cid, i64::from(self.steps))?;
                if flags & 1 == 0 {
                    self.note(cid.checked_neg()?)?;
                    continue;
                }
                if dynamic {
                    if flags & 2 == 0 {
                        return None;
                    }
                    self.default(cid, raw.get(init..)?.get(..width)?)?;
                    self.note(cid | if writable { WRITE } else { 0 })?;
                }
                increment(&mut self.bytes, chars)?;
                let pos = self.bytes.1;
                self.bytes.add(raw)?;
                let item = self.bytes.0.get_mut(pos..self.bytes.1)?;
                if flags & 4 != 0 {
                    for (offset, shift) in [(lo, 8), (hi, 16)] {
                        let [tag, bytes @ ..] = item.get_mut(offset..)?.get_mut(..9)? else {
                            return None;
                        };
                        if *tag != 0x36 {
                            return None;
                        }
                        let value = f64::from((flags >> shift) & 255) * 0.5;
                        for (v, b) in bytes.iter_mut().zip(value.to_le_bytes()) {
                            *v = b;
                        }
                    }
                } else if levels {
                    let cap = (flags >> 3) & 3;
                    if cap == 0 {
                        return None;
                    }
                    *item.get_mut(hi)? = 8 | cap as u8;
                }
            }
            if self.bytes.1 == first {
                self.bytes.1 = start;
            } else {
                increment(&mut self.bytes, groups)?;
            }
        }
        if !data.is_empty() {
            return None;
        }
        if self.bytes.0.get(groups) == Some(&0xd0) {
            self.bytes.1 = begin;
        }
        Some(())
    }

    fn overlay(
        &mut self,
        aid: usize,
        data: &mut &[u8],
        spans: &mut &[u8],
        title: &[u8],
    ) -> Option<()> {
        if short(spans)? != aid {
            return None;
        }
        let raw = take(data, short(spans)?)?;
        let mut cursor = 0;
        for _ in 0..octet(spans)? {
            let id = short(spans)? as i32;
            let from = short(spans)?;
            let n = short(spans)?;
            self.bytes.add(raw.get(cursor..from)?)?;
            let original = raw.get(from..)?.get(..n)?;
            let value = if title.is_empty() { original } else { title };
            self.bytes.add(value)?;
            self.default(id, value)?;
            cursor = from.checked_add(n)?;
        }
        self.bytes.add(raw.get(cursor..)?)
    }

    fn project(&mut self, mode: i32, model: &str) -> Option<()> {
        let (style, mut overlay) = match mode {
            0 => (0, &[][..]),
            1 | 5 => (5, ULTRA),
            3 => (3, DEMO),
            4 => (4, STANDARD),
            _ => return None,
        };
        let mut title = [0u8; 1028];
        let title = if model.is_empty() {
            &[][..]
        } else {
            if style != 5 {
                return None;
            }
            let mut writer = OpackWriter::new(&mut title);
            writer.write_str(model).ok()?;
            let len = writer.position();
            title.get(..len)?
        };
        let other = if style != 0 {
            load(style)?
        } else {
            FallibleVec::try_new().ok()?
        };
        let mut patch = other.as_slice();
        if style != 0 && count(&mut patch)? != if style == 3 { 2 } else { 1 } {
            return None;
        }
        self.values.add(&[0xef])?;
        if mode == 4 || mode == 5 {
            self.bytes.add(&[0xd1])?;
            self.overlay(768, &mut patch, &mut overlay, title)?;
        } else {
            self.note(-1043)?;
            self.note(-1047)?;
            let base = load(0)?;
            let mut data = base.as_slice();
            let mut spans = CLIMATE;
            self.bytes.add(&[0xd0])?;
            for _ in 0..count(&mut data)? {
                let aid = short(&mut spans)?;
                let raw = take(&mut data, short(&mut spans)?)?;
                let start = self.bytes.1;
                match aid {
                    512 | 1024 => self.climate(aid, raw, &mut spans)?,
                    1280 if mode == 3 => self.overlay(aid, &mut patch, &mut overlay, title)?,
                    768 if style != 0 => self.overlay(aid, &mut patch, &mut overlay, title)?,
                    _ => self.bytes.add(raw)?,
                }
                if self.bytes.1 != start {
                    increment(&mut self.bytes, 0)?;
                }
            }
            if !spans.is_empty() || !data.is_empty() {
                return None;
            }
        }
        if !overlay.is_empty() || !patch.is_empty() {
            return None;
        }
        self.values.add(&[3])?;
        self.index[0] = i32::try_from(self.values.1).ok()?;
        self.index[1] = i32::try_from(self.used).ok()?;
        Some(())
    }
}

// A single allocation bounds both outputs. JVM buffers are filled only
// after the complete catalogue and all local defaults have been validated.
pub(in crate::vehicle) fn publish(
    bytes: &ByteArray<'_>,
    fields: &IntArray<'_>,
    n: i64,
) -> Option<i32> {
    let mut label = [MaybeUninit::uninit(); 1024];
    let mut scratch = [MaybeUninit::uninit(); INDEX];
    let index: &mut [i32; INDEX] = fields.read_all(&mut scratch).ok()?.try_into().ok()?;
    let [mask, steps, mode, ..] = *index;
    let model = core::str::from_utf8(
        bytes
            .read(0, label.get_mut(..usize::try_from(n).ok()?)?)
            .ok()?,
    )
    .ok()?;
    let limit = usize::try_from(bytes.length()).ok()?;
    if limit > 49152 {
        return None;
    }
    let mut storage = FallibleVec::try_zeroed(limit).ok()?;
    let extra: usize = if mode == 3 {
        4096
    } else if mode >= 4 {
        256
    } else {
        1024
    };
    let config = limit.checked_sub(extra.checked_add(model.len().checked_mul(3)?)?)?;
    let (out, patch) = storage.as_mut_slice().split_at_mut_checked(config)?;
    let mut doc = Output {
        bytes: Line(out, 0),
        values: Line(patch, 0),
        index,
        used: 2,
        mask,
        steps,
    };
    doc.project(mode, model)?;
    let size = i32::try_from(doc.bytes.1).ok()?;
    bytes.write(0, doc.bytes.0.get(..doc.bytes.1)?).ok()?;
    bytes.write(size, doc.values.0.get(..doc.values.1)?).ok()?;
    fields.write(0, index).ok()?;
    Some(size)
}
