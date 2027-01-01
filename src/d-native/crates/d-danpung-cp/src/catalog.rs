// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 배포 VSPI의 객체 참조만 걸러내고, 유지된 `512`·`1024` 액세서리의 동적 `"version"`을 각인한다.
//! 원본에 있는 바이너리 데이터와 비공조 액세서리는 보존한다.

use super::{version, STANDARD_VSPI, ULTRA_VSPI};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Catalog {
    Standard,
    Ultra,
    /// Explicit S2 opt-in only. All artwork travels on demand over Vehicle State.
    UltraDemo,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum CatalogError {
    Unready,
    Capacity,
    Layout,
}

type Result<T> = core::result::Result<T, CatalogError>;

const GROUPS: [u16; 22] = [
    515, 516, 517, 518, 532, 563, 566, 523, 527, 529, 537, 540, 544, 548, 558, 1025, 1029, 570,
    1033, 1037, 1041, 1045,
];

fn group(iid: u16) -> Option<usize> {
    GROUPS.iter().position(|&item| item == iid)
}

fn mask_has_bit(mask: u32, bit: usize) -> bool {
    u32::try_from(bit)
        .ok()
        .and_then(|shift| 1u32.checked_shl(shift))
        .is_some_and(|flag| mask & flag != 0)
}

// Low tags contain a literal run. High tags are 4..=131 bytes copied
// from a completed prefix (standard) or the decoded standard (variants).
fn expand(mut input: &[u8], dictionary: Option<&[u8]>, output: &mut [u8]) -> Result<()> {
    let mut pos = 0usize;
    while let Some((&tag, rest)) = input.split_first() {
        let (done, tail) = output
            .split_at_mut_checked(pos)
            .ok_or(CatalogError::Layout)?;
        let run = if tag & 0x80 != 0 {
            let (raw, next) = rest.split_first_chunk().ok_or(CatalogError::Layout)?;
            input = next;
            let start = usize::from(u16::from_le_bytes(*raw));
            let length = usize::from(tag & 127).saturating_add(4);
            dictionary
                .unwrap_or(done)
                .get(start..)
                .and_then(|s| s.get(..length))
                .ok_or(CatalogError::Layout)?
        } else {
            if tag == 0 {
                return Err(CatalogError::Layout);
            }
            let (data, next) = rest
                .split_at_checked(usize::from(tag))
                .ok_or(CatalogError::Layout)?;
            input = next;
            data
        };
        let dst = tail.get_mut(..run.len()).ok_or(CatalogError::Layout)?;
        for (dest, byte) in dst.iter_mut().zip(run) {
            *dest = *byte;
        }
        pos = pos.checked_add(run.len()).ok_or(CatalogError::Layout)?;
    }
    (pos == output.len())
        .then_some(())
        .ok_or(CatalogError::Layout)
}

// Reconstruct the exact big-endian object table before any accessor reads it.
fn restore_offsets(image: &mut [u8]) -> Result<()> {
    let table = Plist::new(image)?.table;
    let end = image.len().checked_sub(32).ok_or(CatalogError::Layout)?;
    let words = image.get_mut(table..end).ok_or(CatalogError::Layout)?;
    let mut offset = 0u16;
    let (pairs, tail) = words.as_chunks_mut::<2>();
    if !tail.is_empty() {
        return Err(CatalogError::Layout);
    }
    for dst in pairs {
        let gap = u16::from_be_bytes(*dst);
        offset = offset.checked_add(gap).ok_or(CatalogError::Layout)?;
        if gap == 0 || offset < 8 || usize::from(offset) >= table {
            return Err(CatalogError::Layout);
        }
        *dst = offset.to_be_bytes();
    }
    Ok(())
}

impl Catalog {
    /// Encoded size on the wire, independent of the selected controls.
    pub const fn wire_len(self) -> usize {
        match self {
            Self::Standard => STANDARD_VSPI.len(),
            Self::Ultra => ULTRA_VSPI.len(),
            Self::UltraDemo => include_bytes!("vspi-demo.bplist").len(),
        }
    }

    /// The standard template expands directly into the response. Only
    /// the two variants borrow a standard-sized dictionary during SETUP.
    pub const fn scratch_len(self) -> usize {
        match self {
            Self::Standard => 0,
            _ => STANDARD_VSPI.len(),
        }
    }

    fn restore(self, image: &mut [u8], scratch: &mut [u8]) -> Result<()> {
        let standard = include_bytes!(concat!(env!("OUT_DIR"), "/standard.delta"));
        match self {
            Self::Standard => expand(standard, None, image)?,
            Self::Ultra | Self::UltraDemo => {
                let base = scratch
                    .get_mut(..STANDARD_VSPI.len())
                    .ok_or(CatalogError::Capacity)?;
                expand(standard, None, base)?;
                let variant: &[u8] = match self {
                    Self::Ultra => include_bytes!(concat!(env!("OUT_DIR"), "/ultra.delta")),
                    _ => include_bytes!(concat!(env!("OUT_DIR"), "/demo.delta")),
                };
                expand(variant, Some(base), image)?;
            }
        }
        restore_offsets(image)
    }

    pub fn write_compact(self, mask: i32, out: &mut [u8], scratch: &mut [u8]) -> Result<usize> {
        let mask = u32::try_from(mask).map_err(|_| CatalogError::Unready)?;
        let image = out
            .get_mut(..self.wire_len())
            .ok_or(CatalogError::Capacity)?;
        self.restore(image, scratch)?;
        let mut pending = Pending {
            changes: [0; EDIT_LIMIT],
            len: 0,
        };
        collect(image, mask, &mut pending)?;
        pending.apply(image)?;
        Ok(image.len())
    }
}

impl Catalog {
    #[must_use]
    pub const fn bytes(self) -> &'static [u8] {
        match self {
            Self::Standard => STANDARD_VSPI,
            Self::Ultra => ULTRA_VSPI,
            Self::UltraDemo => include_bytes!("vspi-demo.bplist"),
        }
    }

    /// 마스크 하위 22비트는 장비·선택, 다음 7비트는 시트·핸들 단수다.
    /// `mask & 0x1fff_ffff == 0x1fff_ffff`일 때도 조기 반환하지 않고 동적 `"version"`을 각인한다.
    /// 성공 시 앞쪽 반환 길이만 유효하다. 이 카탈로그가 쓰는 16비트 참조와 오프셋을 확인한다.
    pub fn write_filtered(self, caps_mask: i32, output: &mut [u8]) -> Result<usize> {
        filter_vspi_bytes(self.bytes(), caps_mask, output)
    }
}

// The standard session has no expansion allocation. Read the whole image
// before editing shared temperatures and reference lists. The upper bound
// counts each writable byte once per possible write (including repeated
// temperature edits). tests/climate/test_cp_catalog.py verifies all images.
const EDIT_LIMIT: usize = 192;

trait Edits {
    fn write(&mut self, at: usize, bytes: &[u8]) -> Result<()>;
}

// The public reference path may also be used on other valid images.
impl Edits for [u8] {
    fn write(&mut self, at: usize, bytes: &[u8]) -> Result<()> {
        let dst = self
            .get_mut(at..at.saturating_add(bytes.len()))
            .ok_or(CatalogError::Layout)?;
        for (target, byte) in dst.iter_mut().zip(bytes) {
            *target = *byte;
        }
        Ok(())
    }
}

struct Pending {
    changes: [u32; EDIT_LIMIT],
    len: usize,
}

impl Edits for Pending {
    fn write(&mut self, at: usize, bytes: &[u8]) -> Result<()> {
        let end = self
            .len
            .checked_add(bytes.len())
            .ok_or(CatalogError::Capacity)?;
        let rows = self
            .changes
            .get_mut(self.len..end)
            .ok_or(CatalogError::Capacity)?;
        let pos = u16::try_from(at).map_err(|_| CatalogError::Layout)?;
        for (i, (word, byte)) in rows.iter_mut().zip(bytes).enumerate() {
            *word = ((u32::from(pos).saturating_add(i as u32)) << 8) | u32::from(*byte);
        }
        self.len = end;
        Ok(())
    }
}

impl Pending {
    fn apply(&self, out: &mut [u8]) -> Result<()> {
        for &word in self.changes.get(..self.len).ok_or(CatalogError::Capacity)? {
            *out.get_mut((word >> 8) as usize)
                .ok_or(CatalogError::Layout)? = word as u8;
        }
        Ok(())
    }
}

pub(crate) fn filter_vspi_bytes(src: &[u8], caps_mask: i32, output: &mut [u8]) -> Result<usize> {
    let mask = u32::try_from(caps_mask).map_err(|_| CatalogError::Unready)?;
    let out = output.get_mut(..src.len()).ok_or(CatalogError::Capacity)?;
    out.copy_from_slice(src);
    collect(src, mask, out)?;
    Ok(src.len())
}

fn collect<E: Edits + ?Sized>(src: &[u8], mask: u32, out: &mut E) -> Result<()> {
    let p = Plist::new(src)?;
    let mut integers = [None; 3];
    for id in 0..p.count {
        if let Some(n @ 1..=3) = p.integer(id)? {
            *integers
                .get_mut(usize::from(n.saturating_sub(1)))
                .ok_or(CatalogError::Layout)? = Some(id);
        }
    }
    let plugins = p.entries(p.field(p.root, b"pluginConfigs")?, 0xa)?;
    for i in 0..plugins.count {
        let plugin = plugins.reference(src, i)?;
        let accessories = p.field(plugin, b"accessories")?;
        p.filter_array(accessories, out, &mut |accessory, out| {
            let iid = p.iid(accessory)?;
            if !matches!(iid, 512 | 1024) {
                return Ok(true);
            }
            let services = p.field(accessory, b"services")?;
            let kept = p.filter_array(services, out, &mut |service, out| {
                let sid = p.iid(service)?;
                let bit = group(sid);
                if bit.is_some_and(|b| !mask_has_bit(mask, b)) {
                    return Ok(false);
                }
                if matches!(sid, 518 | 532) && version::temperature_bits(mask) != 0 {
                    let chars = p.entries(p.field(service, b"characteristics")?, 0xa)?;
                    for j in 0..chars.count {
                        let ch = chars.reference(src, j)?;
                        if p.iid(ch)? == sid.saturating_add(2) {
                            p.temperature(ch, mask, out)?;
                            return Ok(true);
                        }
                    }
                    return Err(CatalogError::Layout);
                }
                if sid != 513 && !bit.is_some_and(|b| b >= 15) {
                    return Ok(true);
                }
                let chars = p.field(service, b"characteristics")?;
                p.filter_array(chars, out, &mut |ch, out| {
                    let cid = p.iid(ch)?;
                    if sid == 513 {
                        return Ok(!group(cid).is_some_and(|b| !mask_has_bit(mask, b)));
                    }
                    if cid == sid.saturating_add(1) {
                        let b = bit.ok_or(CatalogError::Layout)?;
                        let extra = usize::from(mask_has_bit(mask, b.saturating_add(7)));
                        let maximum = (if b == 17 { 1usize } else { 2 }).saturating_add(extra);
                        let id = integers
                            .get(maximum.saturating_sub(1))
                            .copied()
                            .flatten()
                            .ok_or(CatalogError::Layout)?;
                        // 숫자 객체는 공유된다. 이 특성의 maximumValue 참조 하나만 바꾼다.
                        out.write(p.field_ref(ch, b"maximumValue")?, &id.to_be_bytes())?;
                    }
                    Ok(true)
                })
            })?;
            if kept {
                p.stamp_accessory_version(accessories, accessory, iid, mask, out)?;
            }
            Ok(kept)
        })?;
    }
    Ok(())
}

// 아래 판독기는 내장 카탈로그 형식을 검증·편집한다.
struct Plist<'a> {
    src: &'a [u8],
    table: usize,
    count: u16,
    root: u16,
}

struct Entries {
    tag_offset: usize,
    data_offset: usize,
    count: usize,
}

impl Entries {
    fn reference(&self, src: &[u8], index: usize) -> Result<u16> {
        read_word(
            src,
            self.data_offset.saturating_add(index.saturating_mul(2)),
        )
    }
}

fn word_offset(base: usize, index: usize) -> usize {
    base.saturating_add(index.saturating_mul(2))
}

fn read_word(src: &[u8], pos: usize) -> Result<u16> {
    let word = src
        .get(pos..)
        .and_then(<[u8]>::first_chunk::<2>)
        .ok_or(CatalogError::Layout)?;
    Ok(u16::from_be_bytes(*word))
}

impl<'a> Plist<'a> {
    fn new(src: &'a [u8]) -> Result<Self> {
        let trailer = src.last_chunk::<32>().ok_or(CatalogError::Layout)?;
        if !src.starts_with(b"bplist00") || trailer.get(6) != Some(&2) || trailer.get(7) != Some(&2)
        {
            return Err(CatalogError::Layout);
        }
        let number = |i: usize| -> Result<u16> {
            let field = trailer
                .get(i..)
                .and_then(<[u8]>::first_chunk::<8>)
                .ok_or(CatalogError::Layout)?;
            u16::try_from(u64::from_be_bytes(*field)).map_err(|_| CatalogError::Layout)
        };
        let table = usize::from(number(24)?);
        let count = number(8)?;
        let root = number(16)?;
        if root >= count || word_offset(table, usize::from(count)) != src.len().saturating_sub(32) {
            return Err(CatalogError::Layout);
        }
        Ok(Self {
            src,
            table,
            count,
            root,
        })
    }

    fn offset(&self, id: u16) -> Result<usize> {
        if id >= self.count {
            return Err(CatalogError::Layout);
        }
        let pos = usize::from(read_word(
            self.src,
            word_offset(self.table, usize::from(id)),
        )?);
        if !(8..self.table).contains(&pos) {
            return Err(CatalogError::Layout);
        }
        Ok(pos)
    }

    fn integer(&self, id: u16) -> Result<Option<u16>> {
        let pos = self.offset(id)?;
        let at = pos.saturating_add(1);
        match self.src.get(pos) {
            Some(0x10) => Ok(self.src.get(at).copied().map(u16::from)),
            Some(0x11) => Ok(Some(read_word(self.src, at)?)),
            _ => Ok(None),
        }
    }

    fn entries(&self, id: u16, kind: u8) -> Result<Entries> {
        let tag_offset = self.offset(id)?;
        let tag = *self.src.get(tag_offset).ok_or(CatalogError::Layout)?;
        if tag >> 4 != kind {
            return Err(CatalogError::Layout);
        }
        let mut data_offset = tag_offset.saturating_add(1);
        let mut count = usize::from(tag & 15);
        if count == 15 {
            // 두 배포본의 긴 키와 공조 서비스 배열은 1바이트 길이 객체를 쓴다.
            if self.src.get(data_offset) != Some(&0x10) {
                return Err(CatalogError::Layout);
            }
            count = usize::from(
                *self
                    .src
                    .get(data_offset.saturating_add(1))
                    .ok_or(CatalogError::Layout)?,
            );
            data_offset = data_offset.saturating_add(2);
        }
        Ok(Entries {
            tag_offset,
            data_offset,
            count,
        })
    }

    fn field_ref(&self, dict: u16, key: &[u8]) -> Result<usize> {
        let fields = self.entries(dict, 0xd)?;
        for i in 0..fields.count {
            let name = self.entries(fields.reference(self.src, i)?, 5)?;
            if self
                .src
                .get(name.data_offset..name.data_offset.saturating_add(name.count))
                == Some(key)
            {
                return Ok(word_offset(
                    fields.data_offset,
                    fields.count.saturating_add(i),
                ));
            }
        }
        Err(CatalogError::Layout)
    }

    fn field(&self, dict: u16, key: &[u8]) -> Result<u16> {
        read_word(self.src, self.field_ref(dict, key)?)
    }

    fn iid(&self, dict: u16) -> Result<u16> {
        self.integer(self.field(dict, b"iid")?)?
            .ok_or(CatalogError::Layout)
    }

    // Both embedded plists share the two target endpoints across 520/534
    // only. Check the original tag and exact old value before overwriting.
    fn temperature<E: Edits + ?Sized>(&self, ch: u16, mask: u32, out: &mut E) -> Result<()> {
        let (lo, hi) = match version::temperature_bits(mask) >> 29 {
            1 => (16.5_f64, 27.5_f64),
            2 => (17.0, 32.0),
            3 => (17.0, 27.0),
            _ => return Err(CatalogError::Layout),
        };
        for (key, original, value) in [
            (b"minimumValue", 16.0_f64, lo),
            (b"maximumValue", 32.5_f64, hi),
        ] {
            let tag = self.offset(self.field(ch, key)?)?;
            let at = tag.saturating_add(1);
            let end = at.saturating_add(8);
            if self.src.get(tag) != Some(&0x23)
                || self.src.get(at..end) != Some(original.to_be_bytes().as_slice())
                || end > self.table
            {
                return Err(CatalogError::Layout);
            }
            out.write(at, &value.to_be_bytes())?;
        }
        Ok(())
    }

    fn version_ref_is_shared(&self, accessories_id: u16, owner: u16, ver_id: u16) -> Result<bool> {
        let list = self.entries(accessories_id, 0xa)?;
        for i in 0..list.count {
            let other = list.reference(self.src, i)?;
            if other != owner && self.field(other, b"version").ok() == Some(ver_id) {
                return Ok(true);
            }
        }
        Ok(false)
    }

    fn stamp_accessory_version<E: Edits + ?Sized>(
        &self,
        accessories_id: u16,
        accessory: u16,
        iid: u16,
        mask: u32,
        out: &mut E,
    ) -> Result<()> {
        let ver_id = self.field(accessory, b"version")?;
        let ver_entry = self.entries(ver_id, 5)?;
        if !(3..=7).contains(&ver_entry.count) {
            return Err(CatalogError::Layout);
        }
        let mut buf = [0x0f; 7];
        let len = version::format_accessory_version(iid, mask, &mut buf);
        if ver_entry.count < 7
            && (len > ver_entry.count
                || self.version_ref_is_shared(accessories_id, accessory, ver_id)?)
        {
            return Ok(());
        }
        if ver_entry.data_offset != ver_entry.tag_offset.saturating_add(1) {
            return Err(CatalogError::Layout);
        }
        let tag = 0x50 | u8::try_from(len).map_err(|_| CatalogError::Layout)?;
        out.write(ver_entry.tag_offset, &[tag])?;
        buf.get_mut(len..).ok_or(CatalogError::Layout)?.fill(0x0f);
        out.write(
            ver_entry.data_offset,
            buf.get(..ver_entry.count).ok_or(CatalogError::Layout)?,
        )
    }

    fn filter_array<E: Edits + ?Sized>(
        &self,
        id: u16,
        out: &mut E,
        keep: &mut impl FnMut(u16, &mut E) -> Result<bool>,
    ) -> Result<bool> {
        let list = self.entries(id, 0xa)?;
        let mut kept = 0usize;
        for i in 0..list.count {
            let child = list.reference(self.src, i)?;
            if keep(child, out)? {
                if i != kept {
                    out.write(word_offset(list.data_offset, kept), &child.to_be_bytes())?;
                }
                kept = kept.saturating_add(1);
            }
        }
        if kept != list.count {
            let (length_field, tag) = if list.count < 15 {
                (list.tag_offset, 0xa0)
            } else {
                (list.data_offset.saturating_sub(1), 0)
            };
            out.write(
                length_field,
                &[tag | u8::try_from(kept).map_err(|_| CatalogError::Layout)?],
            )?;
            for i in kept..list.count {
                out.write(word_offset(list.data_offset, i), &[0x0f; 2])?;
            }
        }
        Ok(kept != 0)
    }
}

#[cfg(test)]
#[allow(
    clippy::unwrap_used,
    clippy::expect_used,
    clippy::indexing_slicing,
    clippy::arithmetic_side_effects,
    clippy::panic
)]
mod tests {
    extern crate std;

    use super::*;
    use crate::bplist::{decode_validate, BplistValue, DEFAULT_BUDGET_BYTES, MAX_DECODED_BYTES};
    use std::vec::Vec;

    #[test]
    fn packed_variants_serialize_like_originals_without_overwriting_neighbors() {
        for kind in [Catalog::Standard, Catalog::Ultra, Catalog::UltraDemo] {
            let n = kind.wire_len();
            let extra = kind.scratch_len();
            let mut temp = std::vec![0x5a; extra + 1];
            let mut compact = std::vec![0xee; n + 1];
            let mut orig = compact.clone();
            kind.restore(&mut compact[..n], &mut temp).unwrap();
            assert_eq!(&compact[..n], kind.bytes());
            assert_eq!(
                kind.write_compact(0, &mut compact[..n - 1], &mut temp),
                Err(CatalogError::Capacity)
            );
            assert_eq!(
                kind.write_compact(-1, &mut compact, &mut temp),
                Err(CatalogError::Unready)
            );
            if extra > 0 {
                assert_eq!(
                    kind.write_compact(0, &mut compact, &mut temp[..extra - 1]),
                    Err(CatalogError::Capacity)
                );
            }
            for mask in [0, 1, 0x003fffff, 0x1fffffff, i32::MAX]
                .into_iter()
                .chain((0..31).flat_map(|b| [1 << b, i32::MAX ^ (1 << b)]))
            {
                assert_eq!(kind.write_filtered(mask, &mut orig), Ok(n));
                assert_eq!(kind.write_compact(mask, &mut compact, &mut temp), Ok(n));
                assert_eq!(compact, orig);
                assert_eq!(temp[extra], 0x5a);
                assert_eq!(compact[n], 0xee);
            }
        }
        let mut dst = [0x55; 12];
        assert_eq!(
            expand(&[4, 1, 2, 3, 4, 128, 0, 0], None, &mut dst[..8]),
            Ok(())
        );
        assert_eq!(&dst[..8], &[1, 2, 3, 4, 1, 2, 3, 4]);
        assert_eq!(
            expand(&[128, 1, 0], Some(&[1, 2, 3, 4, 5]), &mut dst[..4]),
            Ok(())
        );
        assert_eq!(&dst[..4], &[2, 3, 4, 5]);
        for invalid in [
            &[][..],
            &[1],
            &[0, 0],
            &[0, 128],
            &[128, 0],
            &[128, 255, 255],
            &[4, 0, 1, 2, 3, 128, 1, 0],
            &[128, 0, 0],
            &[2, 0, 1, 2],
            &[1, 0, 1, 0],
        ] {
            assert_eq!(
                expand(invalid, None, &mut dst[..8]),
                Err(CatalogError::Layout)
            );
            assert_eq!(&dst[8..], &[0x55; 4]);
        }
        for pos in [0, 1, u16::MAX] {
            let [lo, hi] = pos.to_le_bytes();
            assert_eq!(
                expand(&[128, lo, hi], Some(&[1, 2, 3]), &mut dst[..4]),
                Err(CatalogError::Layout)
            );
        }
        for gap in [0u16, 1, 7, u16::MAX] {
            let mut damaged = STANDARD_VSPI.to_vec();
            let at = Plist::new(&damaged).unwrap().table;
            damaged[at..at + 2].copy_from_slice(&gap.to_be_bytes());
            assert_eq!(restore_offsets(&mut damaged), Err(CatalogError::Layout));
        }
    }

    /// 2바이트 참조·2바이트 오프셋 테이블을 사용하는 합성 VSPI bplist00 빌더.
    fn build_plist_2x2(objects: &[Vec<u8>], root: u16) -> Vec<u8> {
        let mut out = b"bplist00".to_vec();
        let mut offsets = Vec::with_capacity(objects.len());
        for obj in objects {
            offsets.push(u16::try_from(out.len()).unwrap());
            out.extend_from_slice(obj);
        }
        let table = u16::try_from(out.len()).unwrap();
        for off in offsets {
            out.extend_from_slice(&off.to_be_bytes());
        }
        out.extend_from_slice(&[0u8; 6]);
        out.push(2); // offset_size = 2
        out.push(2); // ref_size = 2
        out.extend_from_slice(&(objects.len() as u64).to_be_bytes());
        out.extend_from_slice(&u64::from(root).to_be_bytes());
        out.extend_from_slice(&u64::from(table).to_be_bytes());
        out
    }

    fn ascii_obj(s: &[u8]) -> Vec<u8> {
        let mut v = Vec::with_capacity(3 + s.len());
        if s.len() < 15 {
            v.push(0x50 | (s.len() as u8));
        } else {
            v.push(0x5f);
            v.push(0x10);
            v.push(u8::try_from(s.len()).unwrap());
        }
        v.extend_from_slice(s);
        v
    }

    fn int_obj(n: u16) -> Vec<u8> {
        if n <= 0xff {
            std::vec![0x10, n as u8]
        } else {
            let [hi, lo] = n.to_be_bytes();
            std::vec![0x11, hi, lo]
        }
    }

    fn array_obj(refs: &[u16]) -> Vec<u8> {
        assert!(refs.len() < 15);
        let mut v = std::vec![0xa0 | (refs.len() as u8)];
        for r in refs {
            v.extend_from_slice(&r.to_be_bytes());
        }
        v
    }

    fn dict_obj(pairs: &[(u16, u16)]) -> Vec<u8> {
        assert!(pairs.len() < 15);
        let mut v = std::vec![0xd0 | (pairs.len() as u8)];
        for (k, _) in pairs {
            v.extend_from_slice(&k.to_be_bytes());
        }
        for (_, val) in pairs {
            v.extend_from_slice(&val.to_be_bytes());
        }
        v
    }

    /// 7바이트 전용 버전 슬롯(`"1.00512"`, `"1.01024"`)과 `"1.0"` 스타일(`768`)을 갖춘 합성 카탈로그.
    fn synthetic_vspi(ver_512: &[u8], ver_1024: &[u8]) -> Vec<u8> {
        let mut objs: Vec<Vec<u8>> = Vec::new();
        let mut push = |o: Vec<u8>| -> u16 {
            let id = u16::try_from(objs.len()).unwrap();
            objs.push(o);
            id
        };
        let k_plugins = push(ascii_obj(b"pluginConfigs"));
        let k_acc = push(ascii_obj(b"accessories"));
        let k_iid = push(ascii_obj(b"iid"));
        let k_ver = push(ascii_obj(b"version"));
        let k_srv = push(ascii_obj(b"services"));
        let k_chr = push(ascii_obj(b"characteristics"));
        let k_max = push(ascii_obj(b"maximumValue"));

        let i_1 = push(int_obj(1));
        let i_2 = push(int_obj(2));
        let i_3 = push(int_obj(3));

        // Service 513 with char 515 (bit 0) and 516 (bit 1), plus steering 570 -> char 571 (bit 17).
        let i_513 = push(int_obj(513));
        let i_515 = push(int_obj(515));
        let i_516 = push(int_obj(516));
        let c_515 = push(dict_obj(&[(k_iid, i_515)]));
        let c_516 = push(dict_obj(&[(k_iid, i_516)]));
        let cs_513 = push(array_obj(&[c_515, c_516]));
        let s_513 = push(dict_obj(&[(k_iid, i_513), (k_chr, cs_513)]));

        let i_570 = push(int_obj(570));
        let i_571 = push(int_obj(571));
        let c_571 = push(dict_obj(&[(k_iid, i_571), (k_max, i_2)]));
        let cs_570 = push(array_obj(&[c_571]));
        let s_570 = push(dict_obj(&[(k_iid, i_570), (k_chr, cs_570)]));

        let i_512 = push(int_obj(512));
        let v_512 = push(ascii_obj(ver_512));
        let ss_512 = push(array_obj(&[s_513, s_570]));
        let acc_512 = push(dict_obj(&[(k_iid, i_512), (k_ver, v_512), (k_srv, ss_512)]));

        // Seat 1024: service 1025 -> char 1026 (bit 15).
        let i_1025 = push(int_obj(1025));
        let i_1026 = push(int_obj(1026));
        let c_1026 = push(dict_obj(&[(k_iid, i_1026), (k_max, i_3)]));
        let cs_1025 = push(array_obj(&[c_1026]));
        let s_1025 = push(dict_obj(&[(k_iid, i_1025), (k_chr, cs_1025)]));

        let i_1024 = push(int_obj(1024));
        let v_1024 = push(ascii_obj(ver_1024));
        let ss_1024 = push(array_obj(&[s_1025]));
        let acc_1024 = push(dict_obj(&[
            (k_iid, i_1024),
            (k_ver, v_1024),
            (k_srv, ss_1024),
        ]));

        // Non-climate accessory 768 with version "1.0" (must never change).
        let i_768 = push(int_obj(768));
        let v_768 = push(ascii_obj(b"1.0"));
        let acc_768 = push(dict_obj(&[(k_iid, i_768), (k_ver, v_768)]));

        // Keep i_1 referenced or in table (already in table for integer lookup).
        let _ = i_1;

        let accessories = push(array_obj(&[acc_512, acc_1024, acc_768]));
        let plugin = push(dict_obj(&[(k_acc, accessories)]));
        let plugins = push(array_obj(&[plugin]));
        let root = push(dict_obj(&[(k_plugins, plugins)]));
        build_plist_2x2(&objs, root)
    }

    fn read_accessory_version<'a>(
        doc: &'a crate::bplist::BplistDoc<'a>,
        target_iid: i64,
    ) -> Option<&'a str> {
        let root = doc.root();
        let plugins = doc.dict_get(root, "pluginConfigs")?;
        let plugin = doc.array_get(plugins, 0)?;
        let accessories = doc.dict_get(plugin, "accessories")?;
        let count = doc.array_len(accessories)?;
        for idx in 0..count {
            let acc = doc.array_get(accessories, idx)?;
            if doc.dict_get_i64(acc, "iid") == Some(target_iid) {
                if let Some(BplistValue::Str(s)) = doc.dict_get_value(acc, "version") {
                    return s.as_str();
                }
            }
        }
        None
    }

    #[test]
    fn dynamic_version_stamps_even_on_full_mask_and_pads_short_codes_with_0x0f() {
        let src = synthetic_vspi(b"1.00512", b"1.01024");
        let mut out = std::vec![0u8; src.len()];

        // Full 29-bit mask MUST NOT early-return before stamping dynamic versions!
        assert_eq!(
            filter_vspi_bytes(&src, 0x1fff_ffff, &mut out),
            Ok(src.len())
        );
        let doc = decode_validate(&out, DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(read_accessory_version(&doc, 512), Some("2.63250"));
        assert_eq!(read_accessory_version(&doc, 1024), Some("1.21592"));
        assert_eq!(read_accessory_version(&doc, 768), Some("1.0"));

        // Find a mask that yields a 1-digit (3-byte "1.x") version code on 512 to verify 0x0f padding!
        let short_mask = (1u32..50_000)
            .find(|&m| (m & 1 != 0) && version::accessory_version_code(512, m) < 10)
            .expect("1-digit version mask exists");
        let mut expected = [0u8; 7];
        let exp_len = version::format_accessory_version(512, short_mask, &mut expected);
        assert_eq!(exp_len, 3);

        assert_eq!(
            filter_vspi_bytes(&src, i32::try_from(short_mask).unwrap(), &mut out),
            Ok(src.len())
        );
        let doc_short = decode_validate(&out, DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(
            read_accessory_version(&doc_short, 512),
            Some(core::str::from_utf8(&expected[..3]).unwrap())
        );
        // Verify trailing 4 bytes of the 7-byte slot were filled with 0x0f.
        let p = Plist::new(&src).unwrap();
        let plugins = p
            .entries(p.field(p.root, b"pluginConfigs").unwrap(), 0xa)
            .unwrap();
        let plugin = plugins.reference(&src, 0).unwrap();
        let accs = p
            .entries(p.field(plugin, b"accessories").unwrap(), 0xa)
            .unwrap();
        let acc_512 = accs.reference(&src, 0).unwrap();
        let ver_entry = p.entries(p.field(acc_512, b"version").unwrap(), 5).unwrap();
        assert_eq!(out[ver_entry.tag_offset], 0x53);
        assert_eq!(
            &out[ver_entry.data_offset..ver_entry.data_offset + 3],
            &expected[..3]
        );
        assert_eq!(
            &out[ver_entry.data_offset + 3..ver_entry.data_offset + 7],
            &[0x0f; 4]
        );
    }

    #[test]
    fn short_or_invalid_synthetic_version_slots_follow_layout_rules() {
        // 3-byte "1.0" slot leaves version untouched when dynamic version is > 3 bytes.
        let src_3 = synthetic_vspi(b"1.0", b"1.0");
        let mut out_3 = std::vec![0u8; src_3.len()];
        assert_eq!(
            filter_vspi_bytes(&src_3, 0x1fff_ffff, &mut out_3),
            Ok(src_3.len())
        );
        let doc_3 = decode_validate(&out_3, DEFAULT_BUDGET_BYTES).unwrap();
        assert_eq!(read_accessory_version(&doc_3, 512), Some("1.0"));
        assert_eq!(read_accessory_version(&doc_3, 1024), Some("1.0"));

        // < 3 bytes ("1.") returns CatalogError::Layout.
        let src_2 = synthetic_vspi(b"1.", b"1.01024");
        let mut out_2 = std::vec![0u8; src_2.len()];
        assert_eq!(
            filter_vspi_bytes(&src_2, 0x1fff_ffff, &mut out_2),
            Err(CatalogError::Layout)
        );
    }

    #[test]
    fn temperature_range_updates_both_targets_and_only_the_hvac_version() {
        for kind in [Catalog::Standard, Catalog::Ultra, Catalog::UltraDemo] {
            let mut out = std::vec![0u8; kind.bytes().len()];
            for (tag, min, max, ver) in [
                (1, 16.5, 27.5, "2.42418"),
                (2, 17., 32., "2.18513"),
                (3, 17., 27., "2.65265"),
            ] {
                let mask = 0x1fff_ffff | (tag << 29);
                assert_eq!(kind.write_filtered(mask, &mut out), Ok(kind.bytes().len()));
                let d = decode_validate(&out, MAX_DECODED_BYTES).unwrap();
                assert_eq!(read_accessory_version(&d, 512), Some(ver));
                assert_eq!(read_accessory_version(&d, 1024), Some("1.21592"));
                let plugins = d.dict_get(d.root(), "pluginConfigs").unwrap();
                let plugin = d.array_get(plugins, 0).unwrap();
                let list = d.dict_get(plugin, "accessories").unwrap();
                let mut seen = std::vec![];
                for i in 0..d.array_len(list).unwrap() {
                    let a = d.array_get(list, i).unwrap();
                    if d.dict_get_i64(a, "iid") != Some(512) {
                        continue;
                    }
                    let services = d.dict_get(a, "services").unwrap();
                    for j in 0..d.array_len(services).unwrap() {
                        let s = d.array_get(services, j).unwrap();
                        let chars = d.dict_get(s, "characteristics").unwrap();
                        for k in 0..d.array_len(chars).unwrap() {
                            let ch = d.array_get(chars, k).unwrap();
                            if let Some(iid @ (520 | 534)) = d.dict_get_i64(ch, "iid") {
                                seen.push(iid);
                                assert!(
                                    matches!(d.dict_get_value(ch, "minimumValue"), Some(BplistValue::Real(n)) if n == min)
                                );
                                assert!(
                                    matches!(d.dict_get_value(ch, "maximumValue"), Some(BplistValue::Real(n)) if n == max)
                                );
                            }
                        }
                    }
                }
                assert_eq!(seen, [520, 534]);
            }
        }
    }

    #[test]
    fn embedded_standard_and_ultra_catalogs_filter_all_22_groups_and_steps() {
        for kind in [Catalog::Standard, Catalog::Ultra, Catalog::UltraDemo] {
            let original = kind.bytes();
            let mut bytes = std::vec![0u8; original.len()];
            assert_eq!(
                kind.write_filtered(-1, &mut bytes),
                Err(CatalogError::Unready)
            );
            assert_eq!(kind.write_filtered(0, &mut []), Err(CatalogError::Capacity));
            assert_eq!(
                kind.write_filtered(0x1fff_ffff, &mut bytes),
                Ok(original.len())
            );

            let orig_doc = decode_validate(original, MAX_DECODED_BYTES).unwrap();
            let has_7byte_slots =
                read_accessory_version(&orig_doc, 512).is_some_and(|v| v.len() == 7);

            let full_doc = decode_validate(&bytes, MAX_DECODED_BYTES).unwrap();
            if has_7byte_slots {
                assert_eq!(read_accessory_version(&full_doc, 512), Some("2.63250"));
                assert_eq!(read_accessory_version(&full_doc, 1024), Some("1.21592"));
            }

            for (bit, &gid) in GROUPS.iter().enumerate() {
                for high_step in [false, true] {
                    let mut mask = 1i32 << bit;
                    if bit >= 15 && high_step {
                        mask |= 1 << (bit + 7);
                    }
                    assert_eq!(kind.write_filtered(mask, &mut bytes), Ok(original.len()));
                    let doc = decode_validate(&bytes, MAX_DECODED_BYTES).unwrap();
                    let keep_id = if gid >= 1024 { 1024 } else { 512 };
                    let drop_id = if keep_id == 512 { 1024 } else { 512 };
                    assert!(read_accessory_version(&doc, keep_id).is_some());
                    assert!(read_accessory_version(&doc, drop_id).is_none());
                    if has_7byte_slots {
                        let mut ver_buf = [0u8; 7];
                        let n = version::format_accessory_version(
                            keep_id as u16,
                            mask as u32,
                            &mut ver_buf,
                        );
                        assert_eq!(
                            read_accessory_version(&doc, keep_id),
                            Some(core::str::from_utf8(&ver_buf[..n]).unwrap())
                        );
                    }
                }
            }

            assert_eq!(kind.write_filtered(0, &mut bytes), Ok(original.len()));
            let zero_doc = decode_validate(&bytes, MAX_DECODED_BYTES).unwrap();
            assert!(read_accessory_version(&zero_doc, 512).is_none());
            assert!(read_accessory_version(&zero_doc, 1024).is_none());
            assert!(read_accessory_version(&zero_doc, 768).is_some());
        }
    }
}
