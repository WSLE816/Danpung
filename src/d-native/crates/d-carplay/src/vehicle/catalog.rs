// SPDX-License-Identifier: GPL-3.0-or-later
//! Static OPACK catalogs from cp_catalog.py and cp_demo.py. Derived from
//! CarPlay Ultra-Lite / LIVI. Only embedded bytes are accepted. JNI may select
//! a table and supply its exact output capacity, never compressed input.
//! Independent LZ4 blocks bound native scratch to one 4 KiB page.
pub(super) mod compose;
const PAGE: usize = 4096;

fn table(id: i64) -> Option<&'static [u8]> {
    match id {
        0 => Some(include_bytes!("catalog/accessories.bin")),
        1 => Some(include_bytes!("catalog/values.bin")),
        2 => Some(include_bytes!("catalog/index.bin")),
        3 => Some(include_bytes!("catalog/demo.bin")),
        4 => Some(include_bytes!("catalog/style.bin")),
        5 => Some(include_bytes!("catalog/style-dbx.bin")),
        _ => None,
    }
}

// Mode 4/5 selects a complete read-only catalogue. For full sessions
// bit 0 requests the signed variant and bit 1 permits a live demo overlay.
// The Java adapter still checks the developer setting before adding a demo.
pub(super) fn selection(model: i32, theme_only: i32, live: i32, generation: i64) -> Option<i32> {
    if !(0..=2).contains(&model) || !matches!(live, 0 | 1) {
        return None;
    }
    match theme_only {
        1 => Some(if model == 0 { 4 } else { 5 }),
        0 => Some(match model {
            0 => 0,
            2 if live == 1 && generation != 0 => 3,
            _ => 1,
        }),
        _ => None,
    }
}

pub(super) fn version(aid: i64, mask: i32, steps: i32) -> Option<i32> {
    let iid = match aid {
        512 | 1024 => aid as u16,
        0..=65535 => return Some(0),
        _ => return None,
    };
    let caps = ((steps as u32 & 511) << 22) | (mask as u32 & 0x003f_ffff);
    Some(super::version(iid, caps))
}

// Low bits are visible, dynamic, temperature. Maximum level occupies bits
// 3..4. Half-degree temperature endpoints occupy bits 8..15 and 16..23.
pub(super) fn characteristic(mask: i32, service: i32, id: i32, steps: i64) -> Option<i32> {
    let steps = i32::try_from(steps).ok()?;
    let rules = super::state::dispatch(45, mask, service, id, &[], 0, 0)?;
    if rules == 0 {
        return Some(0);
    }
    let range = (steps >> 7) & 3;
    if rules & 4 != 0 && range != 0 {
        let (lo, hi) = super::state::bounds(range);
        return Some(rules | (lo << 8) | (hi << 16));
    }
    Some((rules & !4) | (super::maximum(steps, id).max(0) << 3))
}

fn take<'a>(input: &mut &'a [u8], n: usize) -> Option<&'a [u8]> {
    let (head, tail) = input.split_at_checked(n)?;
    *input = tail;
    Some(head)
}
fn short(input: &mut &[u8]) -> Option<usize> {
    let n = u16::from_le_bytes(*take(input, 2)?.first_chunk()?);
    Some(usize::from(n))
}
fn run(input: &mut &[u8], nibble: u8) -> Option<usize> {
    let mut len = usize::from(nibble);
    if len == 15 {
        loop {
            let more = *take(input, 1)?.first()?;
            len = len.checked_add(usize::from(more))?;
            if len > PAGE {
                return None;
            }
            if more != 255 {
                break;
            }
        }
    }
    Some(len)
}

fn block(mut input: &[u8], out: &mut [u8]) -> Option<()> {
    let mut to = 0usize;
    loop {
        let token = *take(&mut input, 1)?.first()?;
        let count = run(&mut input, token >> 4)?;
        let literal = take(&mut input, count)?;
        let end = to.checked_add(count)?;
        for (d, s) in out.get_mut(to..end)?.iter_mut().zip(literal) {
            *d = *s;
        }
        to = end;
        if input.is_empty() {
            return (token & 15 == 0 && to == out.len()).then_some(());
        }
        let offset = short(&mut input)?;
        if offset == 0 || offset > to {
            return None;
        }
        let n = run(&mut input, token & 15)?.checked_add(4)?;
        // A match may overlap itself. Each source byte must already exist.
        for _ in 0..n {
            let byte = *out.get(to.checked_sub(offset)?)?;
            *out.get_mut(to)? = byte;
            to = to.checked_add(1)?;
        }
    }
}

fn size(input: &mut &[u8]) -> Option<usize> {
    let n = short(input)?;
    (1..=32768).contains(&n).then_some(n)
}

#[inline(never)]
fn unpack(
    mut bytes: &[u8],
    capacity: usize,
    mut write: impl FnMut(i32, &[u8]) -> Option<()>,
) -> Option<i32> {
    if size(&mut bytes)? != capacity {
        return None;
    }
    let mut scratch = [0u8; PAGE];
    let mut at = 0usize;
    while at < capacity {
        let len = short(&mut bytes)?;
        let crc = u32::from_le_bytes(*take(&mut bytes, 4)?.first_chunk()?);
        let page = scratch.get_mut(..capacity.checked_sub(at)?.min(PAGE))?;
        block(take(&mut bytes, len)?, page)?;
        if d_common::crc32(page) != crc {
            return None;
        }
        write(at as i32, page)?;
        at = at.checked_add(page.len())?;
    }
    bytes.is_empty().then_some(at as i32)
}

pub(super) fn transfer(id: i64, dst: &d_kitkat_rt::jni::ByteArray<'_>) -> Option<i32> {
    let mut bytes = table(id)?;
    let len = dst.length();
    if len == 0 {
        return Some(size(&mut bytes)? as i32);
    }
    send(bytes, dst)
}

fn send(bytes: &[u8], dst: &d_kitkat_rt::jni::ByteArray<'_>) -> Option<i32> {
    unpack(bytes, dst.length() as usize, |at, page| {
        dst.write(at, page).ok()
    })
}

// Never expose the image archive through the ungated table selector.
const IMAGES: &[u8] = include_bytes!("catalog/images.bin");
pub(crate) fn images(dst: &d_kitkat_rt::jni::ByteArray<'_>) -> Option<i32> {
    send(IMAGES, dst)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn themes_have_no_controls_and_equipment_versions_follow_the_same_mask() {
        for live in 0..=1 {
            for gen in [0, 1, -1] {
                for model in 0..=2 {
                    assert_eq!(
                        selection(model, 1, live, gen),
                        Some(if model == 0 { 4 } else { 5 })
                    );
                    assert_eq!(
                        selection(model, 0, live, gen),
                        Some(match model {
                            0 => 0,
                            2 if gen != 0 && live == 1 => 3,
                            _ => 1,
                        })
                    );
                }
            }
        }
        assert_eq!(selection(3, 1, 1, 8), None);
        assert_eq!(selection(2, 2, 1, 8), None);
        assert_eq!(version(768, 0, 0), Some(0));
        assert_eq!(version(65536 + 512, 1, 1), None);
        for m in [0, 131071, 4194303, -1] {
            for steps in 0..=511 {
                for aid in [512, 1024] {
                    let v = super::super::version(
                        aid as u16,
                        ((m as u32) & 4194303) | ((steps as u32) << 22),
                    );
                    assert_eq!(version(aid, m, steps), Some(v));
                }
                for svc in [513, 570, 1025, 1033, 1045] {
                    for id in [
                        super::super::DRIVER_TEMP,
                        super::super::PASS_TEMP,
                        571,
                        1026,
                        1034,
                        1046,
                    ] {
                        let rule =
                            super::super::state::dispatch(45, m, svc, id, &[], 0, 0).unwrap();
                        let got = characteristic(m, svc, id, i64::from(steps)).unwrap();
                        assert_eq!(got & 3, rule & 3);
                        if rule == 0 {
                            assert_eq!(got, 0);
                            continue;
                        }
                        if rule & 4 != 0 && steps >= 128 {
                            let (lo, hi) = super::super::state::bounds(steps >> 7);
                            assert_eq!((got & 4, (got >> 8) & 255, got >> 16), (4, lo, hi));
                        } else {
                            assert_eq!(got >> 3, super::super::maximum(steps, id).max(0));
                        }
                    }
                }
            }
        }
    }
    #[test]
    fn embedded_data_rejects_missing_bytes_wrong_size_bad_crc_and_tail() {
        for (id, n) in [
            (0, 25682),
            (1, 869),
            (2, 4450),
            (3, 8680),
            (4, 184),
            (5, 388),
        ] {
            let data = table(id).unwrap();
            let test = |src: &[u8], n| unpack(src, n, |_, _| Some(()));
            assert_eq!(test(data, n), Some(n as i32));
            for i in [0, 1, 2, 3, 6, 7, data.len() - 1] {
                assert_eq!(test(&data[..i], n), None);
            }
            for bad in [0, n - 1, n + 1, 32769] {
                assert_eq!(test(data, bad), None);
            }
            for i in [0, 2, 4, 6, data.len() - 1] {
                let mut dirty = data.to_vec();
                dirty[i] ^= 1;
                assert_eq!(test(&dirty, n), None);
            }
            let mut extra = data.to_vec();
            extra.push(0);
            assert_eq!(test(&extra, n), None);
            assert_eq!(unpack(data, n, |_, _| None), None);
        }
        for id in [-1, 6, i64::MAX] {
            assert!(table(id).is_none());
        }
    }
    #[test]
    fn demo_archive_preserves_the_original_container_and_rejects_damaged_pages() {
        let original = include_bytes!("../vehicle-images.zip");
        let size = original.len();
        assert!(IMAGES.len() < size);
        let mut bytes = std::vec::Vec::new();
        assert_eq!(
            unpack(IMAGES, size, |at, part| {
                assert_eq!(bytes.len(), at as usize);
                bytes.extend_from_slice(part);
                Some(())
            }),
            Some(size as i32)
        );
        assert_eq!(bytes.as_slice(), original);
        for bad in [0, 1, size - 1, size + 1] {
            assert_eq!(unpack(IMAGES, bad, |_, _| panic!("size gate")), None);
        }
        let mut pos = 2;
        for i in 0..size.div_ceil(PAGE) {
            let len = u16::from_le_bytes([IMAGES[pos], IMAGES[pos + 1]]) as usize;
            let mut corrupt = IMAGES.to_vec();
            corrupt[pos + 2] ^= 1;
            let mut received = 0;
            assert_eq!(
                unpack(&corrupt, size, |_, _| {
                    received += 1;
                    Some(())
                }),
                None
            );
            assert_eq!(received, i);
            pos += 6 + len;
        }
        assert_eq!(pos, IMAGES.len());
    }

    #[test]
    fn offsets_cannot_read_from_previous_page_or_from_the_future() {
        let mut out = [11; 10];
        for bad in [
            &[0u8, 1, 0, 0][..],
            &[16, 1, 0, 0, 0],
            &[240, 255],
            &[16, 0, 1],
            &[16, 1, 2, 0, 0],
        ] {
            assert_eq!(block(bad, &mut out), None);
        }
        assert_eq!(block(&[16, 7, 1, 0, 80, 2, 3, 4, 5, 6], &mut out), Some(()));
        assert_eq!(out, [7, 7, 7, 7, 7, 2, 3, 4, 5, 6]);
    }
}
