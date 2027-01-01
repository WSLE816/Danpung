// SPDX-License-Identifier: GPL-3.0-or-later
//! Build length-delimited protobuf messages from the tail. Child lengths are
//! known when their header is written. No backpatch, heap or child buffers.

pub(super) const DIR_LIST: i32 = 6;

pub(crate) struct Writer<'a> {
    buffer: &'a mut [u8],
    start: usize,
}

impl<'a> Writer<'a> {
    pub(crate) fn new(buffer: &'a mut [u8]) -> Self {
        Self {
            start: buffer.len(),
            buffer,
        }
    }

    pub(crate) fn finish(self) -> Option<&'a [u8]> {
        self.buffer.get(self.start..)
    }

    pub(crate) fn prepend(&mut self, data: &[u8]) -> Option<()> {
        let start = self.start.checked_sub(data.len())?;
        let region = self.buffer.get_mut(start..self.start)?;
        if region.len() != data.len() {
            return None;
        }
        // Keep the no-panic guarantee independent of cross-crate inlining
        // of slice::copy_from_slice on ARMv7 (size-optimized release).
        for (dst, &byte) in region.iter_mut().zip(data) {
            *dst = byte;
        }
        self.start = start;
        Some(())
    }

    fn byte(&mut self, v: u8) -> Option<()> {
        self.start = self.start.checked_sub(1)?;
        *self.buffer.get_mut(self.start)? = v;
        Some(())
    }

    pub(super) fn var(&mut self, mut n: u64) -> Option<()> {
        if n < 128 {
            return self.byte(n as u8);
        }
        let mut data = [0u8; 10];
        let mut used = 0usize;
        for byte in &mut data {
            used = used.wrapping_add(1);
            *byte = n as u8 & 127;
            n >>= 7;
            if n == 0 {
                return self.prepend(data.get(..used)?);
            }
            *byte |= 128;
        }
        None
    }

    // The largest field number in the channel-13 schema is 15. Int32 negatives
    // must be sign extended to ten bytes, including -26/-27 and seat cooling.
    pub(crate) fn number(&mut self, field: u8, value: i32) -> Option<()> {
        self.var(value as u64)?;
        self.byte(field << 3)
    }

    pub(crate) fn message(
        &mut self,
        field: u8,
        body: impl FnOnce(&mut Self) -> Option<()>,
    ) -> Option<()> {
        let end = self.start;
        body(self)?;
        self.var(end.checked_sub(self.start)? as u64)?;
        self.var((u64::from(field) << 3) | 2)
    }

    pub(crate) fn bytes(&mut self, field: u8, data: &[u8]) -> Option<()> {
        self.message(field, |w| w.prepend(data))
    }

    pub(super) fn value(&mut self, kind: i32, raw: i32) -> Option<()> {
        match kind {
            1 => self.number(1, raw),
            2 => {
                self.prepend(&raw.to_le_bytes())?;
                self.byte(0x15)
            }
            3 => self.number(3, i32::from(raw != 0)),
            DIR_LIST => self.message(6, |w| w.bytes(1, super::catalog::FAN_DIRECTIONS)),
            _ => None,
        }
    }

    pub(super) fn event(
        &mut self,
        property: &[u8],
        kind: i32,
        raw: i32,
        status: i32,
    ) -> Option<()> {
        self.number(3, status)?;
        if kind != 0 {
            self.message(2, |w| w.value(kind, raw))?;
        }
        self.bytes(1, property)?;
        self.prepend(&[0x80, 5])
    }

    pub(super) fn set_reply(&mut self, request: &[u8], parsed: &[i32], status: i32) -> Option<()> {
        let &[start, end, _, _, id, id_end] = parsed.first_chunk::<6>()?;
        if id >= 0 {
            self.bytes(3, request.get(id as usize..id_end as usize)?)?;
        }
        self.number(2, status)?;
        self.bytes(1, request.get(start as usize..end as usize)?)?;
        self.prepend(&[0x80, 2])
    }

    pub(super) fn listen_reply(
        &mut self,
        request: &[u8],
        spans: &[i32],
        status: &[i32],
    ) -> Option<()> {
        let (pairs, tail) = spans.as_chunks::<2>();
        if !tail.is_empty() || pairs.len() != status.len() {
            return None;
        }
        for (&[a, b], &code) in pairs.iter().zip(status).rev() {
            let property = request.get(a as usize..b as usize)?;
            self.message(1, |w| {
                w.number(2, code)?;
                w.bytes(1, property)
            })?;
        }
        self.prepend(&[0x80, 4])
    }
}
