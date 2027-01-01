// SPDX-License-Identifier: GPL-3.0-or-later
//! Protobuf input on channel 13. Offsets refer to the *original* packet so an
//! acknowledgement can echo the phone's bytes, including unknown fields.

use crate::protobuf::{Reader, Wire};

#[cfg(test)]
mod tests;

pub(super) const MAX_MESSAGE: usize = 8192;
pub(super) const MAX_LISTENERS: usize = 64;
const SET: i32 = 0x8001;
const LISTEN: i32 = 0x8003;
const ACTION: i32 = 0x8006;

fn normalize_empty(id: i32, area: i32) -> i32 {
    match (area, id & 0x0f00_0000) {
        (0x0300_0000, _) | (1 | 3, 0x0300_0000) => 2,
        (0x0500_0000, _) | (2 | 5, 0x0500_0000) => 3,
        (0x0100_0000, _) | (1, 0x0500_0000) => 0,
        _ => area,
    }
}

#[derive(Default)]
struct Area {
    global: Option<i32>,
    // CarAreaId fields 2..6. The slot and canonical area type use different numberings.
    ids: [i32; 5],
}

impl Area {
    const TYPES: [i32; 5] = [3, 2, 4, 6, 5];

    // None means truncated or malformed. Only a different, well-formed wire type
    // can trigger the single-wrapper fallback below.
    fn parse(&mut self, mut r: Reader<'_, '_>) -> Option<bool> {
        while !r.buf.is_empty() {
            let (id, value) = r.next(0)?;
            match (id, value) {
                (1, Wire::Var(v)) => self.global = Some(v as i32),
                (2..=6, value) => {
                    let bits = self.ids.get_mut(id.wrapping_sub(2) as usize)?;
                    if let Wire::Var(v) = value {
                        *bits |= v as i32;
                    } else if let Wire::Blob(_) = value {
                        let mut packed = r.message(value)?;
                        while !packed.buf.is_empty() {
                            *bits |= packed.var()? as i32;
                        }
                    } else {
                        return Some(false);
                    }
                }
                (1, _) => return Some(false),
                _ => {}
            }
        }
        Some(true)
    }

    fn decode(&self, property: i32) -> (i32, i32, i32) {
        let mut count = 0usize;
        let (mut last, mut bits, mut other) = (0, 0, 0);
        for (kind, value) in Self::TYPES.into_iter().zip(self.ids) {
            if value == 0 {
                continue;
            }
            count = count.wrapping_add(1);
            last = kind;
            if self.global == Some(kind) {
                bits = value;
            } else {
                other |= value;
            }
        }
        match (self.global, count) {
            (area, 0) => (normalize_empty(property, area.unwrap_or(0)), 0, 0),
            (None, 1) => (last, other, 0),
            (Some(area), 1) if area == last => (last, bits, 0),
            // The mixed-area marker is part of the result. It prevents this value
            // from authorizing either an actuator command or a subscription.
            (area, _) => (
                area.unwrap_or(last),
                bits,
                if other == 0 { 1 } else { other },
            ),
        }
    }
}

fn span(end: usize, r: &Reader<'_, '_>, value: &[u8]) -> Option<(usize, usize)> {
    let to = end.checked_sub(r.buf.len())?;
    Some((to.checked_sub(value.len())?, to))
}

enum Shape {
    Property([i32; 7]),
    MaybeWrapped,
}

fn direct(bytes: &[u8], from: usize, to: usize) -> Option<Shape> {
    let mut budget = bytes.len();
    let mut r = Reader::new(bytes, &mut budget);
    let (mut id, mut area) = (0, Area::default());
    while !r.buf.is_empty() {
        match r.next(0)? {
            (1, Wire::Var(v)) => id = v as i32,
            (2, field @ Wire::Blob(_)) => {
                area = Area::default();
                if !area.parse(r.message(field)?)? {
                    return Some(Shape::MaybeWrapped);
                }
            }
            (1 | 2, _) => return Some(Shape::MaybeWrapped),
            _ => {}
        }
    }
    let (kind, bits, mixed) = area.decode(id);
    Some(Shape::Property([
        id,
        kind,
        bits,
        mixed,
        kind,
        from as i32,
        to as i32,
    ]))
}

pub(super) fn property(bytes: &[u8], from: usize) -> Option<[i32; 7]> {
    let to = from.checked_add(bytes.len())?;
    if let Shape::Property(raw) = direct(bytes, from, to)? {
        return Some(raw);
    }
    // One optional wrapper only. A malformed property must never recurse.
    let mut budget = bytes.len();
    let mut r = Reader::new(bytes, &mut budget);
    let mut inner = None;
    while !r.buf.is_empty() {
        if let (1, value) = r.next(0)? {
            let b = value.bytes()?;
            inner = Some((b, span(to, &r, b)?));
        }
    }
    let (b, (start, end)) = inner?;
    match direct(b, start, end)? {
        Shape::Property([0, ..]) | Shape::MaybeWrapped => None,
        Shape::Property(fields) => Some(fields),
    }
}

fn oneof(mut r: Reader<'_, '_>) -> Option<(i32, i32)> {
    let mut out = (0, 0);
    while !r.buf.is_empty() {
        out = match r.next(0)? {
            (1, Wire::Var(v)) => (1, v as i32),
            (2, Wire::Fixed32(v)) => (2, v as i32),
            (3, Wire::Var(v)) => (3, if v > 1 { -1 } else { v as i32 }),
            (1..=3, _) => return None,
            (id @ 4..=8, _) => (id as i32, 0),
            _ => continue,
        };
    }
    Some(out)
}

// [property start/end, kind, raw value, opaque request ID start/end].
fn set(mut r: Reader<'_, '_>, end: usize) -> Option<[i32; 6]> {
    let mut prop = None;
    let (mut kind, mut raw, mut id, mut id_end) = (0, 0, -1, -1);
    while !r.buf.is_empty() {
        match r.next(0)? {
            (1, value) => prop = Some(span(end, &r, value.bytes()?)?),
            (2, value) => (kind, raw) = oneof(r.message(value)?)?,
            (3, value) => {
                let (a, b) = span(end, &r, value.bytes()?)?;
                (id, id_end) = (a as i32, b as i32);
            }
            _ => {}
        }
    }
    let (a, b) = prop?;
    Some([a as i32, b as i32, kind, raw, id, id_end])
}

fn action(mut r: Reader<'_, '_>) -> Option<i32> {
    let mut value = 0;
    while !r.buf.is_empty() {
        if let (1, field) = r.next(0)? {
            let mut row = r.message(field)?;
            while !row.buf.is_empty() {
                if let (1, Wire::Var(v)) = row.next(0)? {
                    value = v as i32;
                }
            }
        }
    }
    Some(value)
}

fn listen(
    mut r: Reader<'_, '_>,
    end: usize,
    limit: usize,
    out: &mut [i32],
) -> Option<(i32, usize)> {
    let mut pairs = out.as_chunks_mut::<2>().0.iter_mut();
    let mut count = 0usize;
    while !r.buf.is_empty() {
        if let (1, value) = r.next(0)? {
            let (a, b) = span(end, &r, value.bytes()?)?;
            if count == limit {
                return Some((-2, 0));
            }
            *pairs.next()? = [a as i32, b as i32];
            count = count.wrapping_add(1);
        }
    }
    Some((count as i32, count.wrapping_mul(2)))
}

/// Caller supplies one bounded slice. Only the successful prefix is published to Java.
pub(super) fn read(
    kind: i32,
    bytes: &[u8],
    from: usize,
    max: usize,
    out: &mut [i32],
) -> Option<(i32, usize)> {
    let end = from.checked_add(bytes.len())?;
    if end > MAX_MESSAGE {
        return None;
    }
    if kind == 0 {
        let fields = property(bytes, from)?;
        let n = match out.len() {
            0..=3 => return None,
            4 => 4,
            5 | 6 => 5,
            _ => 7,
        };
        for (target, value) in out.iter_mut().take(n).zip(fields) {
            *target = value;
        }
        return Some((1, n));
    }
    let mut budget = bytes.len();
    let r = Reader::new(bytes.get(2..)?, &mut budget);
    match kind {
        SET => {
            *out.first_chunk_mut::<6>()? = set(r, end)?;
            Some((1, 6))
        }
        LISTEN => listen(r, end, max.min(MAX_LISTENERS), out),
        ACTION => Some((action(r)?, 0)),
        _ => None,
    }
}

// The caller may supply a large dropped packet. Read at most the type
// before queue admission and never use the navigation channel's tags.
pub(crate) fn header(input: &d_kitkat_rt::jni::ByteArray<'_>) -> Option<i32> {
    if input.length() < 2 {
        return Some(0);
    }
    let mut header = [core::mem::MaybeUninit::uninit(); 2];
    let data = input.read(0, &mut header).ok()?;
    Some(i32::from(u16::from_be_bytes(data.try_into().ok()?)))
}

pub(crate) fn incoming(frame: &mut [i32], input: &d_kitkat_rt::jni::ByteArray<'_>) -> Option<i32> {
    let kind = header(input)?;
    let len = input.length();
    let prefix = len >= 2;
    let action = if prefix && kind == ACTION && len <= MAX_MESSAGE as i32 {
        decode_action(input)
    } else {
        None
    };
    route(frame, len, kind, action)
}

#[inline(never)]
fn decode_action(input: &d_kitkat_rt::jni::ByteArray<'_>) -> Option<i32> {
    let mut scratch = [core::mem::MaybeUninit::uninit(); MAX_MESSAGE];
    let payload = input.read_all(&mut scratch).ok()?;
    read(ACTION, payload, 0, 0, &mut []).map(|v| v.0)
}

fn route(frame: &mut [i32], len: i32, kind: i32, action: Option<i32>) -> Option<i32> {
    let line: &mut [i32; 4] = frame.try_into().ok()?;
    let body = || [12, kind, len, 1];
    *line = match (len, kind, action) {
        (0..=1, ..) => body(),
        (_, _, _) if len < 0 || len > MAX_MESSAGE as i32 => return None,
        (_, LISTEN, _) => return Some(1),
        (_, SET, _) => return Some(2),
        (_, ACTION, Some(id)) if id >= 0 => [10, id, 0, 0],
        (_, ACTION, _) => body(),
        _ => [12, kind, len, 2],
    };
    Some(0)
}
