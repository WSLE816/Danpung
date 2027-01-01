// SPDX-License-Identifier: GPL-3.0-or-later
//! Fixed-capacity numeric diagnostics. No format engine or heap allocation.
pub struct Line<'a>(pub &'a mut [u8], pub usize);
impl Line<'_> {
    pub fn add(&mut self, bytes: &[u8]) -> Option<()> {
        let end = self.1.checked_add(bytes.len())?;
        // Avoid retaining a slice-length panic on ARM when LTO shares this
        // copy with other, differently bounded JNI writers.
        for (dst, src) in self.0.get_mut(self.1..end)?.iter_mut().zip(bytes) {
            *dst = *src;
        }
        self.1 = end;
        Some(())
    }
    #[inline(never)]
    pub fn num(&mut self, value: i32) -> Option<()> {
        if value < 0 {
            self.add(b"-")?;
        }
        let mut scratch = [0u8; 10];
        let mut i = scratch.len();
        let mut n = value.unsigned_abs();
        loop {
            i = i.checked_sub(1)?;
            *scratch.get_mut(i)? = b'0'.wrapping_add((n % 10) as u8);
            n /= 10;
            if n == 0 {
                break;
            }
        }
        self.add(scratch.get(i..)?)
    }
    /// Timestamp counters also run on 32-bit KitKat without a 64-bit
    /// division runtime. Long division consumes two low 16-bit limbs.
    #[inline(never)]
    pub fn long(&mut self, value: i64) -> Option<()> {
        if let Ok(n) = i32::try_from(value) {
            return self.num(n);
        }
        if value < 0 {
            self.add(b"-")?;
        }
        let mut scratch = [0u8; 19];
        let mut i = scratch.len();
        let n = value.unsigned_abs();
        let (mut high, mut low) = ((n >> 32) as u32, n as u32);
        loop {
            let mid = ((high % 10) << 16) | (low >> 16);
            let tail = ((mid % 10) << 16) | (low & 65535);
            i = i.checked_sub(1)?;
            *scratch.get_mut(i)? = b'0'.wrapping_add((tail % 10) as u8);
            high /= 10;
            low = ((mid / 10) << 16) | (tail / 10);
            if high == 0 && low == 0 {
                break;
            }
        }
        self.add(scratch.get(i..)?)
    }

    /// Shared by the DiPO and iAP2 readers and the common lane writer.
    /// Callers only commit the next number after packing a complete record.
    pub fn cp_header(&mut self, prior:i64, stage:i32) -> Option<i32> {
        let seq=if (1..99_999_999).contains(&prior) {(prior as i32).saturating_add(1)} else {1};
        self.fields(b"cpdiag v=1 seq=\0 stage=\0",&[seq,stage])?;
        Some(seq)
    }

    /// Stock map property row shared by the Navi writer and PhoneProjection relay.
    pub fn map_observation(&mut self, fields:[i32;5], time:i64) -> Option<()> {
        let [seq,mode,dim,light,ui]=fields;
        self.fields(b";1;\0;\0",&[seq,mode])?;
        self.add(b";")?;
        self.long(time)?;
        self.fields(b";\0;\0;\0",&[dim,light,ui])
    }

    pub fn hex32(&mut self, number: i32) -> Option<()> {
        for shift in (0..8).rev() {
            let digit = ((number as u32 >> (shift << 2)) & 15) as u8;
            self.add(&[digit.wrapping_add(if digit < 10 { b'0' } else { b'a' - 10 })])?;
        }
        Some(())
    }

    /// Copy the completed line once. A short destination is left untouched.
    #[inline(never)]
    pub fn pack(&self, buf: &mut [i32]) -> Option<i32> {
        if self.1 > buf.len().checked_mul(4)? {
            return None;
        }
        for (word, chunk) in buf.iter_mut().zip(self.0.get(..self.1)?.chunks(4)) {
            *word = chunk
                .iter()
                .rev()
                .fold(0i32, |n, &c| n.wrapping_shl(8) | i32::from(c));
        }
        i32::try_from(self.1).ok()
    }

    /// Static labels separated by NUL. One bounded writer is shared by
    /// every schema, including the long AA display and session records.
    #[inline(never)]
    pub fn fields(&mut self, mut labels: &[u8], values: &[i32]) -> Option<()> {
        for &n in values {
            let end = labels.iter().position(|&b| b == 0)?;
            self.field(labels.get(..end)?, n)?;
            labels = labels.get(end.checked_add(1)?..)?;
        }
        labels.is_empty().then_some(())
    }

    pub fn field(&mut self, label: &[u8], n: i32) -> Option<()> {
        self.add(label)?;
        self.num(n)
    }
    pub fn sep(&mut self, count: usize) -> Option<()> {
        if count > 0 {
            self.add(b",")?;
        }
        Some(())
    }
}

/// Require one literal label per numeric value. No supplied string is a format.
#[macro_export]
macro_rules! numeric_fields {
    ($line:ident, $($label:literal => $value:expr),+ $(,)?) => {
        $line.fields(concat!($($label, "\0",)+).as_bytes(), &[$($value),+])?
    }
}

#[cfg(test)]
mod tests {
    extern crate std;
    use super::*;
    #[test]
    fn decimal_long_and_fixed_hex_cover_both_halves() {
        let mut sample = 12345u64;
        for n in [
            i64::MIN,
            -4294967296,
            -2147483649,
            -1,
            0,
            1,
            2147483648,
            4294967295,
            i64::MAX,
        ]
        .into_iter()
        .chain((0..8192).map(|_| {
            sample = sample.wrapping_mul(6364136223846793005).wrapping_add(1);
            sample as i64
        })) {
            let mut data = [0; 28];
            let mut line = Line(&mut data, 0);
            line.long(n).unwrap();
            line.hex32(n as i32).unwrap();
            let expected = std::format!("{n}{:08x}", n as u32);
            assert_eq!(&line.0[..line.1], expected.as_bytes());
            let mut packed = [77; 7];
            assert_eq!(line.pack(&mut packed[..1]), None);
            assert_eq!(packed, [77; 7]);
            assert_eq!(line.pack(&mut packed), Some(expected.len() as i32));
            assert!(packed
                .into_iter()
                .flat_map(i32::to_le_bytes)
                .take(expected.len())
                .eq(expected.bytes()));
        }
    }
}
