// SPDX-License-Identifier: GPL-3.0-or-later
//! Length-bounded AA navigation and CarControl protobuf input. Each parent sets its own duplicate-field policy.

// The semantic reader and the independent field counter share only this
// bounded unframing primitive. Neither can advance the other one's cursor.
pub(crate) fn varint(buf: &mut &[u8]) -> Option<u64> {
    let mut v = 0u64;
    for shift in (0..=63).step_by(7) {
        let (&b, next) = buf.split_first()?;
        *buf = next;
        if shift == 63 && b > 1 {
            return None;
        }
        v |= u64::from(b & 127) << shift;
        if b < 128 {
            return Some(v);
        }
    }
    None
}

// A Reader consumes exactly one length-delimited submessage. All readers of one
// packet borrow the same field budget; only statically known levels are traversed.
pub(crate) struct Reader<'a, 'b> {
    pub(crate) buf: &'a [u8],
    budget: &'b mut usize,
    seen: u32,
}

pub(crate) enum Wire<'a> {
    Var(u64),
    Blob(&'a [u8]),
    Fixed32(u32),
    Fixed64,
}

impl<'a> Wire<'a> {
    pub(crate) fn bytes(self) -> Option<&'a [u8]> {
        if let Self::Blob(b) = self {
            Some(b)
        } else {
            None
        }
    }
}

impl<'a, 'b> Reader<'a, 'b> {
    pub(crate) fn new(buf: &'a [u8], budget: &'b mut usize) -> Self {
        Self {
            buf,
            budget,
            seen: 0,
        }
    }

    pub(crate) fn message(&mut self, field: Wire<'a>) -> Option<Reader<'a, '_>> {
        Some(Reader::new(field.bytes()?, self.budget))
    }
    fn take(&mut self, n: usize) -> Option<&'a [u8]> {
        let (data, next) = self.buf.split_at_checked(n)?;
        self.buf = next;
        Some(data)
    }
    pub(crate) fn var(&mut self) -> Option<u64> {
        varint(&mut self.buf)
    }
    pub(crate) fn next(&mut self, singular: u32) -> Option<(u32, Wire<'a>)> {
        *self.budget = self.budget.checked_sub(1)?;
        let tag = u32::try_from(self.var()?).ok()?;
        let id = tag >> 3;
        let bit = singular & 1u32.checked_shl(id).unwrap_or(0);
        if id == 0 || self.seen & bit != 0 {
            return None;
        }
        self.seen |= bit;
        let value = match tag & 7 {
            0 => Wire::Var(self.var()?),
            2 => {
                let n = usize::try_from(self.var()?).ok()?;
                Wire::Blob(self.take(n)?)
            }
            1 => {
                self.take(8)?;
                Wire::Fixed64
            }
            5 => Wire::Fixed32(u32::from_le_bytes(self.take(4)?.try_into().ok()?)),
            _ => return None,
        };
        Some((id, value))
    }
}
