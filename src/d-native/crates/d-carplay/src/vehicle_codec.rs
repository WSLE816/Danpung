// SPDX-License-Identifier: GPL-3.0-or-later
//! VehicleState OPACK adapter, derived from the climate-only CarPlay
//! Ultra-Lite codec (cp-climate contributors) and LIVI by Lasse Heitgres.
//! Keep the VehicleState depth, visit, object and reference limits distinct
//! from the smaller UI Sync scratch buffer. Both use the same wire scalars
//! and writer. Java owns the ordered containers, not the wire format.
use core::{ffi::c_void, mem::MaybeUninit};
use d_danpung_cp::opack::{self, OpackValue, OpackWriter, MAX_OUTPUT_BYTES, MAX_VISITS};
use d_kitkat_rt::{
    jni::{ByteArray, JniEnv, JniLocalFrameGuard, PrimitiveArray},
    FallibleVec,
};

const DEPTH: usize = 64;
const NULL: i32 = 0;
const YES: i32 = 1;
const NO: i32 = 2;
const INTEGER: i32 = 3;
const NUMERIC: i32 = 4;
const UUID: i32 = 5;
const TEXT: i32 = 6;
const DATA: i32 = 7;
const ARRAY: i32 = 8;
const MAP: i32 = 9;
const REF: i32 = 10;
const RAW: i32 = 11;
const BAD: i32 = -1;
const VISITS: i32 = -2;
const BUDGET: i32 = -3;
const DEEP: i32 = -4;

// One preorder triple per visited value. Variable-length leaves refer to
// the original packet. A reference identifies the earlier scalar node,
// preserving object identity even for reference-equality byte[] keys.
struct Reader<'a> {
    bytes: &'a [u8],
    at: usize,
    remaining: usize,
    nodes: FallibleVec<i32>,
    seen: FallibleVec<(i32, usize)>,
}
impl Reader<'_> {
    fn take(&mut self) -> Result<u8, i32> {
        let c = *self.bytes.get(self.at).ok_or(BAD)?;
        self.at = self.at.wrapping_add(1);
        Ok(c)
    }
    fn charge(&mut self, n: usize) -> Result<(), i32> {
        self.remaining = self.remaining.checked_sub(n).ok_or(BUDGET)?;
        Ok(())
    }
    fn add(&mut self, record: [i32; 3]) -> Result<(), i32> {
        self.nodes
            .try_extend_from_slice(&record)
            .map_err(|_| BUDGET)
    }
    fn leaf(&mut self, start: usize) -> Result<(), i32> {
        let (item, end) = opack::decode_leaf_at(self.bytes, start).map_err(|_| BAD)?;
        let number = |kind, n: i64| [kind, n as i32, (n >> 32) as i32];
        let span = |kind, len: usize| [kind, end.wrapping_sub(len) as i32, len as i32];
        let (node, charge) = match item {
            OpackValue::Int(x) => (number(INTEGER, x), 8),
            OpackValue::Float64(x) => (number(NUMERIC, x.to_bits() as i64), 8),
            OpackValue::Float32(x) => (number(NUMERIC, f64::from(x).to_bits() as i64), 8),
            OpackValue::Uuid(_) => (span(UUID, 16), 16),
            OpackValue::Data(bytes) => {
                (span(DATA, bytes.len()), 16usize.saturating_add(bytes.len()))
            }
            OpackValue::Str(s) => (span(TEXT, s.len()), 16usize.saturating_add(s.len())),
            _ => return Err(BAD),
        };
        self.at = end;
        self.charge(charge)?;
        self.seen
            .try_push(((self.nodes.len() / 3) as i32, charge))
            .map_err(|_| BUDGET)?;
        self.add(node)
    }
    fn container(&mut self, tag: u8, depth: usize) -> Result<(), i32> {
        let map = tag >= 0xe0;
        let count = usize::from(tag & 15);
        let open = count == 15;
        let pos = self.nodes.len().wrapping_add(1);
        self.charge(16)?;
        self.add([if map { MAP } else { ARRAY }, 0, 0])?;
        let mut n = 0usize;
        while open || n < count {
            if open && self.bytes.get(self.at) == Some(&3) {
                self.take()?;
                break;
            }
            self.charge(16)?;
            self.value(depth.wrapping_add(1))?;
            if map {
                self.value(depth.wrapping_add(1))?
            }
            n = n.wrapping_add(1);
        }
        *self.nodes.get_mut(pos).ok_or(BAD)? = n as i32;
        Ok(())
    }
    fn value(&mut self, depth: usize) -> Result<(), i32> {
        if depth > DEPTH {
            return Err(DEEP);
        }
        if self.nodes.len() >= 3 * MAX_VISITS {
            return Err(VISITS);
        }
        let start = self.at;
        let tag = self.take()?;
        let plain = match tag {
            1 => [YES, 0, 0],
            2 => [NO, 0, 0],
            4 => [NULL, 0, 0],
            8..=0x2f => [INTEGER, i32::from(tag.wrapping_sub(8)), 0],
            0xa0..=0xc4 => {
                let index =
                    opack::back_reference(self.bytes, &mut self.at, tag).map_err(|_| BAD)?;
                let &(node, charge) = self.seen.get(index).ok_or(BAD)?;
                self.charge(charge)?;
                return self.add([REF, node, 0]);
            }
            0xd0..=0xef => return self.container(tag, depth),
            _ => return self.leaf(start),
        };
        self.charge(8)?;
        self.add(plain)
    }
}

fn decode(bytes: &[u8]) -> Result<FallibleVec<i32>, i32> {
    if bytes.len() > MAX_OUTPUT_BYTES {
        return Err(BUDGET);
    }
    let mut p = Reader {
        bytes,
        at: 0,
        remaining: MAX_OUTPUT_BYTES,
        nodes: FallibleVec::try_with_capacity(48).map_err(|_| BUDGET)?,
        seen: FallibleVec::try_new().map_err(|_| BUDGET)?,
    };
    p.value(1)?;
    if p.at != bytes.len() {
        return Err(BAD);
    }
    Ok(p.nodes)
}

struct Encoder<'a> {
    fields: core::slice::Iter<'a, [i32; 3]>,
    pool: &'a [u8],
    used: usize,
}
impl Encoder<'_> {
    fn value(&mut self, out: &mut OpackWriter<'_>, depth: usize) -> Option<()> {
        if depth > DEPTH {
            return None;
        }
        let &[kind, a, b] = self.fields.next()?;
        let number = (i64::from(b) << 32) | i64::from(a as u32);
        match kind {
            NULL => out.write_null().ok()?,
            YES | NO => out.write_bool(kind == YES).ok()?,
            INTEGER => out.write_int(number).ok()?,
            NUMERIC => out.write_f64(f64::from_bits(number as u64)).ok()?,
            DATA | TEXT | UUID | RAW => {
                let from = usize::try_from(a).ok()?;
                if from != self.used {
                    return None;
                }
                self.used = from.checked_add(usize::try_from(b).ok()?)?;
                let bytes = self.pool.get(from..self.used)?;
                match kind {
                    DATA => out.write_data(bytes).ok()?,
                    TEXT => out.write_str(core::str::from_utf8(bytes).ok()?).ok()?,
                    UUID => out.write_uuid(bytes.try_into().ok()?).ok()?,
                    _ => out.write_raw(bytes).ok()?,
                }
            }
            ARRAY | MAP => {
                let count = usize::try_from(a).ok()?;
                let children = if kind == MAP {
                    count.checked_mul(2)?
                } else {
                    count
                };
                if children > self.fields.len() {
                    return None;
                }
                let open = out
                    .begin_container(if kind == MAP { 0xe0 } else { 0xd0 }, count)
                    .ok()?;
                for _ in 0..children {
                    self.value(out, depth.wrapping_add(1))?
                }
                out.end_container(open).ok()?
            }
            _ => return None,
        }
        Some(())
    }
}
fn encode(words: &[i32], pool: &[u8]) -> Option<(FallibleVec<u8>, usize)> {
    let (nodes, tail) = words.as_chunks::<3>();
    if !tail.is_empty()
        || nodes.is_empty()
        || nodes.len() > MAX_VISITS
        || pool.len() > MAX_OUTPUT_BYTES
    {
        return None;
    }
    // At most nine wire bytes in addition to a leaf's span. The writer
    // checks the exact end for every field. No borrowed span may be reused.
    let capacity = pool
        .len()
        .checked_add(nodes.len().checked_mul(9)?)?
        .min(MAX_OUTPUT_BYTES);
    let mut out = FallibleVec::try_with_capacity(capacity).ok()?;
    const ZERO: [u8; 512] = [0; 512];
    while out.len() < capacity {
        let n = capacity.wrapping_sub(out.len()).min(ZERO.len());
        out.try_extend_from_slice(ZERO.get(..n)?).ok()?;
    }
    let mut source = Encoder {
        fields: nodes.iter(),
        pool,
        used: 0,
    };
    let mut writer = OpackWriter::new(out.as_mut_slice());
    source.value(&mut writer, 1)?;
    if !source.fields.as_slice().is_empty() || source.used != pool.len() {
        return None;
    }
    let written = writer.position();
    Some((out, written))
}

// Input arrays are copied in bounded regions. Never pin the Dalvik heap
// across allocation or recursively walking a variable-sized message.
fn copy<T: Copy>(src: PrimitiveArray<'_, T>, limit: usize) -> Option<FallibleVec<T>> {
    let size = usize::try_from(src.length()).ok()?;
    if size > limit {
        return None;
    }
    let mut values = FallibleVec::try_with_capacity(size).ok()?;
    let mut scratch = [MaybeUninit::uninit(); 512];
    while values.len() < size {
        let n = size.wrapping_sub(values.len()).min(scratch.len());
        let input = src.read(values.len() as i32, scratch.get_mut(..n)?).ok()?;
        values.try_extend_from_slice(input).ok()?;
    }
    Some(values)
}
pub(super) unsafe extern "system" fn native_opack_decode(
    env: JniEnv,
    _: *mut c_void,
    bytes: *mut c_void,
) -> *mut c_void {
    let run = || {
        // SAFETY: the registered byte[] input belongs to this JNI invocation.
        let (frame, input) = unsafe { JniLocalFrameGuard::with_bytes(&env, bytes) }.ok()?;
        let packet = copy(input, MAX_OUTPUT_BYTES)?;
        match decode(&packet) {
            Ok(words) => frame.return_words(&words).ok(),
            Err(error) => frame.return_words(&[error]).ok(),
        }
    };
    run().unwrap_or(core::ptr::null_mut())
}
pub(super) unsafe extern "system" fn native_opack_encode(
    env: JniEnv,
    _: *mut c_void,
    nodes: *mut c_void,
    bytes: *mut c_void,
) -> *mut c_void {
    let run = || {
        // SAFETY: these int[] and byte[] references are the two actual
        // arguments of this call. Both reads finish before the result.
        let (frame, array) = unsafe { JniLocalFrameGuard::with_words(&env, nodes) }.ok()?;
        // SAFETY: the live byte[] and its JNI thread are covered by frame.
        let pool = unsafe { ByteArray::open(&env, bytes) }.ok()?;
        let words = copy(array, 3 * MAX_VISITS)?;
        let input = copy(pool, MAX_OUTPUT_BYTES)?;
        let (out, n) = encode(&words, &input)?;
        frame.return_bytes(out.get(..n)?).ok()
    };
    run().unwrap_or(core::ptr::null_mut())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::vec;
    #[test]
    fn ordered_map_containers_and_signed_words() {
        let doc = [0xe1, 0x41, b'a', 0xd2, 0x30, 0xf0, 0x04];
        let words = decode(&doc).unwrap();
        assert_eq!(
            &*words,
            &[MAP, 1, 0, TEXT, 2, 1, ARRAY, 2, 0, INTEGER, -16, -1, NULL, 0, 0]
        );
        let input = [
            MAP, 1, 0, TEXT, 0, 1, ARRAY, 2, 0, INTEGER, -16, -1, NULL, 0, 0,
        ];
        let (bytes, end) = encode(&input, b"a").unwrap();
        assert_eq!(bytes.get(..end), Some(doc.as_slice()));
    }
    #[test]
    fn reference_preserves_original_node_and_charges_each_use() {
        let words = decode(&[0xd4, 9, 0x71, 7, 0xa0, 0xc1, 0]).unwrap();
        assert_eq!(words.get(9..), Some([REF, 2, 0, REF, 2, 0].as_slice()));
        let mut source = vec![0xdf, 0x92, 0, 4];
        source.resize(1028, 8);
        source.resize(4000, 0xa0);
        source.push(3);
        assert_eq!(decode(&source).err(), Some(BUDGET));
        assert_eq!(decode(&[0xa0]).err(), Some(BAD));
    }
    #[test]
    fn container_and_value_limits_are_independent() {
        let mut source = vec![0xd1; DEPTH - 1];
        source.push(4);
        assert!(decode(&source).is_ok());
        source.insert(0, 0xd1);
        assert_eq!(decode(&source).err(), Some(DEEP));
        let mut flat = vec![0xdf];
        flat.resize(MAX_VISITS, 1);
        flat.push(3);
        assert!(decode(&flat).is_ok());
        flat.insert(1, 1);
        assert_eq!(decode(&flat).err(), Some(VISITS));
        assert!(encode(&[MAP, 1, 0, ARRAY, 0, 0], b"").is_none());
        assert!(encode(&[RAW, 1, 3], b"abcd").is_none());
        assert!(encode(&[DATA, 0, 1, DATA, 0, 1], b"x").is_none());
    }
}
