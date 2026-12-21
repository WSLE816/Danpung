// SPDX-License-Identifier: GPL-3.0-or-later
//! AA structural diagnostics. Scan envelopes independently of the route parser.
//! Keep only the counters written to navdiag, even for malformed prefixes.

use crate::protobuf::varint;
use core::{ffi::c_void, mem::MaybeUninit, ptr};
use d_kitkat_rt::jni::{ByteArray, JniEnv, JniLocalFrameGuard};

const STATE: i32 = 0x8006;
const POSITION: i32 = 0x8007;
const MAX_BYTES: usize = 16_384;
const MAX_FIELDS: i32 = 4096;
const MAX_STEPS: usize = 64;
const MAX_PER_PARENT: i32 = 16;
const MAX_UNKNOWN: usize = 32;
const HEADER: usize = 12;
const MAX_WORDS: usize = HEADER + MAX_STEPS + 4 * MAX_UNKNOWN;
const ROOT: i32 = 0;
const STEP: i32 = 1;
const LANE: i32 = 2;
const DIRECTION: i32 = 3;
const COMPLETE: i32 = 1;
const MALFORMED: i32 = 2;
const LIMIT: i32 = 3;

#[derive(Clone, Copy)]
struct TagCount {
    level: i32,
    number: i32,
    wire: i32,
    count: i32,
}

struct Shape {
    fields: i32,
    steps: i32,
    destinations: i32,
    unknown: i32,
    overflow: bool,
    directions: i32,
    shapes: i32,
    recommendations: i32,
    lanes: [i32; MAX_STEPS],
    tags: [TagCount; MAX_UNKNOWN],
    used: usize,
}

#[derive(Clone, Copy)]
struct Field {
    number: i32,
    wire: i32,
}

type Failure = (i32, i32);
type Scan<T> = Result<T, Failure>;

struct Cursor<'a> {
    rest: &'a [u8],
    level: i32,
}

// AA tags and lengths commonly fit in one byte. Keep that case in the
// traversal loop. The bounded reader still handles all longer varints.
#[inline(always)]
fn short_varint(data: &mut &[u8]) -> Option<u64> {
    if let Some((&v @ 0..=127, tail)) = data.split_first() {
        *data = tail;
        return Some(u64::from(v));
    }
    varint(data)
}

impl<'a> Cursor<'a> {
    #[inline(always)]
    fn take(&mut self, size: usize) -> Scan<&'a [u8]> {
        let (data, rest) = self
            .rest
            .split_at_checked(size)
            .ok_or((MALFORMED, self.level))?;
        self.rest = rest;
        Ok(data)
    }

    #[inline(always)]
    fn tag(&mut self, shape: &mut Shape) -> Scan<Field> {
        if shape.fields >= MAX_FIELDS {
            return Err((LIMIT, self.level));
        }
        let tag = short_varint(&mut self.rest)
            .and_then(|n| u32::try_from(n).ok())
            .ok_or((MALFORMED, self.level))?;
        let field = Field {
            number: (tag >> 3) as i32,
            wire: (tag & 7) as i32,
        };
        if field.number == 0 || !matches!(field.wire, 0 | 1 | 2 | 5) {
            return Err((MALFORMED, self.level));
        }
        shape.fields = shape.fields.saturating_add(1);
        Ok(field)
    }

    #[inline(always)]
    fn wire(&self, field: Field, expected: i32) -> Scan<()> {
        if field.wire != expected {
            return Err((MALFORMED, self.level));
        }
        Ok(())
    }

    #[inline(always)]
    fn blob(&mut self) -> Scan<&'a [u8]> {
        let size = short_varint(&mut self.rest)
            .and_then(|n| usize::try_from(n).ok())
            .ok_or((MALFORMED, self.level))?;
        self.take(size)
    }

    #[inline(always)]
    fn child(&mut self, field: Field, level: i32) -> Scan<Self> {
        self.wire(field, 2)?;
        Ok(Self {
            rest: self.blob()?,
            level,
        })
    }

    #[inline(always)]
    fn skip(&mut self, field: Field) -> Scan<()> {
        match field.wire {
            0 => {
                short_varint(&mut self.rest).ok_or((MALFORMED, self.level))?;
            }
            1 => {
                self.take(8)?;
            }
            2 => {
                self.blob()?;
            }
            5 => {
                self.take(4)?;
            }
            _ => return Err((MALFORMED, self.level)),
        }
        Ok(())
    }
}

impl Shape {
    const EMPTY: Self = Self {
        fields: 0,
        steps: 0,
        destinations: 0,
        unknown: 0,
        overflow: false,
        directions: 0,
        shapes: 0,
        recommendations: 0,
        lanes: [0; MAX_STEPS],
        tags: [TagCount {
            level: 0,
            number: 0,
            wire: 0,
            count: 0,
        }; MAX_UNKNOWN],
        used: 0,
    };

    fn note(&mut self, level: i32, field: Field) {
        self.unknown = self.unknown.saturating_add(1);
        for tag in self.tags.iter_mut().take(self.used) {
            if (tag.level, tag.number, tag.wire) == (level, field.number, field.wire) {
                tag.count = tag.count.saturating_add(1);
                return;
            }
        }
        if let Some(item) = self.tags.get_mut(self.used) {
            *item = TagCount {
                level,
                number: field.number,
                wire: field.wire,
                count: 1,
            };
            self.used = self.used.saturating_add(1);
        } else {
            self.overflow = true;
        }
    }

    fn root(&mut self, kind: i32, body: &[u8]) -> Scan<()> {
        let mut cur = Cursor {
            rest: body,
            level: ROOT,
        };
        while !cur.rest.is_empty() {
            let field = cur.tag(self)?;
            if kind == STATE && field.number == 1 {
                let index = self.steps as usize;
                // Count the observed tag even if the child is invalid or over budget.
                self.steps = self.steps.saturating_add(1);
                if index >= MAX_STEPS {
                    return Err((LIMIT, ROOT));
                }
                self.step(cur.child(field, STEP)?, index)?;
            } else {
                if field.number == 2 || (kind == POSITION && matches!(field.number, 1 | 3)) {
                    cur.wire(field, 2)?;
                    if field.number == 2 {
                        self.destinations = self.destinations.saturating_add(1);
                    }
                } else {
                    self.note(ROOT, field);
                }
                cur.skip(field)?;
            }
        }
        Ok(())
    }

    fn step(&mut self, mut cur: Cursor, index: usize) -> Scan<()> {
        while !cur.rest.is_empty() {
            let field = cur.tag(self)?;
            if field.number == 3 {
                let lanes = self.lanes.get_mut(index).ok_or((LIMIT, ROOT))?;
                *lanes = lanes.saturating_add(1);
                if *lanes > MAX_PER_PARENT {
                    return Err((LIMIT, STEP));
                }
                self.lane(cur.child(field, LANE)?)?;
            } else {
                match field.number {
                    1 | 2 | 4 => cur.wire(field, 2)?,
                    _ => self.note(STEP, field),
                }
                cur.skip(field)?;
            }
        }
        Ok(())
    }

    fn lane(&mut self, mut cur: Cursor) -> Scan<()> {
        let mut count = 0i32;
        while !cur.rest.is_empty() {
            let field = cur.tag(self)?;
            if field.number == 1 {
                self.directions = self.directions.saturating_add(1);
                count = count.saturating_add(1);
                if count > MAX_PER_PARENT {
                    return Err((LIMIT, LANE));
                }
                self.direction(cur.child(field, DIRECTION)?)?;
            } else {
                self.note(LANE, field);
                cur.skip(field)?;
            }
        }
        Ok(())
    }

    fn direction(&mut self, mut cur: Cursor) -> Scan<()> {
        while !cur.rest.is_empty() {
            let field = cur.tag(self)?;
            match field.number {
                1 => {
                    self.shapes = self.shapes.saturating_add(1);
                    cur.wire(field, 0)?;
                }
                2 => {
                    self.recommendations = self.recommendations.saturating_add(1);
                    cur.wire(field, 0)?;
                }
                _ => self.note(DIRECTION, field),
            }
            cur.skip(field)?;
        }
        Ok(())
    }

    fn write<'a>(
        &self,
        status: i32,
        level: i32,
        dest: &'a mut [i32; MAX_WORDS],
    ) -> Option<&'a [i32]> {
        let steps = self.lanes.get(..(self.steps as usize).min(MAX_STEPS))?;
        let (header, body) = dest.split_first_chunk_mut::<HEADER>()?;
        *header = [
            status,
            level,
            self.fields,
            self.steps,
            self.unknown,
            self.destinations,
            i32::from(self.overflow),
            self.directions,
            self.shapes,
            self.recommendations,
            steps.len() as i32,
            self.used as i32,
        ];
        let (lanes, rest) = body.split_at_mut_checked(steps.len())?;
        for (slot, count) in lanes.iter_mut().zip(steps) {
            *slot = *count;
        }
        for (row, tag) in rest
            .as_chunks_mut::<4>()
            .0
            .iter_mut()
            .zip(self.tags.iter().take(self.used))
        {
            *row = [tag.level, tag.number, tag.wire, tag.count];
        }
        dest.get(
            ..HEADER
                .checked_add(steps.len())?
                .checked_add(self.used.checked_mul(4)?)?,
        )
    }
}

fn inspect<'a>(kind: i32, body: &[u8], out: &'a mut [i32; MAX_WORDS]) -> Option<&'a [i32]> {
    if !matches!(kind, STATE | POSITION) || body.len() > MAX_BYTES {
        return None;
    }
    let mut shape = Shape::EMPTY;
    let (status, level) = shape.root(kind, body).err().unwrap_or((COMPLETE, -1));
    shape.write(status, level, out)
}

// Keep the 16 KiB maximum input slot off the stack of routine short messages.
// No pinning, JNI calls during the scan, or borrowed data past this entry.
#[inline(never)]
fn read<const N: usize>(
    kind: i32,
    input: ByteArray<'_>,
    out: &mut [i32; MAX_WORDS],
) -> Option<usize> {
    let mut storage = [MaybeUninit::uninit(); N];
    let slot = storage.get_mut(..usize::try_from(input.length()).ok()?)?;
    let data = input.read(0, slot).ok()?;
    Some(inspect(kind, data, out)?.len())
}

pub(crate) unsafe extern "system" fn native_nav_shape(
    env: JniEnv,
    _: *mut c_void,
    kind: i32,
    packet: *mut c_void,
) -> *mut c_void {
    let run = || -> Option<*mut c_void> {
        // SAFETY: packet is the byte[] parameter of this registered static method.
        let (frame, input) = unsafe { JniLocalFrameGuard::with_bytes(&env, packet) }.ok()?;
        let mut out = [0; MAX_WORDS];
        let n = if input.length() <= 1024 {
            read::<1024>(kind, input, &mut out)?
        } else {
            read::<MAX_BYTES>(kind, input, &mut out)?
        };
        frame.return_words(out.get(..n)?).ok()
    };
    run().unwrap_or(ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec::Vec;

    fn count(kind: i32, payload: &[u8]) -> Vec<i32> {
        let mut out = [0; MAX_WORDS];
        inspect(kind, payload, &mut out).map_or_else(Vec::new, <[i32]>::to_vec)
    }

    #[test]
    fn observes_only_structure_and_keeps_both_parsers_independent() {
        let state = [10, 8, 26, 6, 10, 4, 8, 5, 16, 1, 18, 2, 8, 26];
        let expected = [1, -1, 6, 1, 0, 1, 0, 1, 1, 1, 1, 0, 1];
        assert_eq!(count(STATE, &state), expected);
        let other = [10, 8, 26, 6, 10, 4, 8, 127, 16, 0, 18, 2, 99, 99];
        assert_eq!(count(STATE, &other), expected);
        assert_eq!(
            count(POSITION, &state),
            [1, -1, 2, 0, 0, 1, 0, 0, 0, 0, 0, 0]
        );
        assert!(count(0x8008, &state).is_empty());
        assert!(count(STATE, &[0; MAX_BYTES + 1]).is_empty());
    }

    #[test]
    fn structural_failure_keeps_exact_prefix_and_parent() {
        assert_eq!(
            count(STATE, &[10, 1, 26]),
            [2, 1, 2, 1, 0, 0, 0, 0, 0, 0, 1, 0, 1]
        );
        assert_eq!(
            count(STATE, &[10, 5, 26, 3, 10, 1, 10]),
            [2, 3, 4, 1, 0, 0, 0, 1, 1, 0, 1, 0, 1]
        );
        assert_eq!(count(STATE, &[8]), [2, 0, 1, 1, 0, 0, 0, 0, 0, 0, 1, 0, 0]);
        assert_eq!(
            count(STATE, &[0xff; 10]),
            [2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0]
        );
    }

    #[test]
    fn repeated_unknowns_group_by_level_tag_and_wire() {
        let input = [40, 5, 40, 8, 42, 0, 10, 2, 40, 7];
        assert_eq!(
            count(STATE, &input),
            [1, -1, 5, 1, 4, 0, 0, 0, 0, 0, 1, 3, 0, 0, 5, 0, 2, 0, 5, 2, 1, 1, 5, 0, 1]
        );
        let mut payload = Vec::new();
        for i in 0..33 {
            payload.extend_from_slice(&[0x80 | ((i & 15) << 3), 1 + (i >> 4), 7]);
        }
        payload.extend_from_slice(&[0x80, 1, 3]);
        let got = count(STATE, &payload);
        assert!(got.starts_with(&[1, -1, 34, 0, 34, 0, 1, 0, 0, 0, 0, 32, 0, 16, 0, 2]));
        assert_eq!(got.len(), HEADER + 32 * 4);
    }

    #[test]
    fn hard_limits_are_accounted_separately_from_semantics() {
        let fields = [32, 0].repeat(4097);
        assert!(count(STATE, &fields).starts_with(&[3, 0, 4096, 0, 4096]));
        assert!(count(STATE, &[10, 0].repeat(65)).starts_with(&[3, 0, 65, 65]));
        let mut lanes = std::vec![10, 34];
        lanes.extend([26, 0].repeat(17));
        assert_eq!(
            count(STATE, &lanes),
            [3, 1, 18, 1, 0, 0, 0, 0, 0, 0, 1, 0, 17]
        );
        let mut dirs = std::vec![10, 36, 26, 34];
        dirs.extend([10, 0].repeat(17));
        assert_eq!(
            count(STATE, &dirs),
            [3, 2, 19, 1, 0, 0, 0, 17, 0, 0, 1, 0, 1]
        );
    }
}
