// SPDX-License-Identifier: GPL-3.0-or-later
//! DiPO creates an inode for a single service. The ARM publisher updates
//! its eight little-endian words. Only a torn commit can merit a retry.

pub const DPS1: u32 = 0x4450_5331;
pub const PAGE_BYTES: usize = 32;
pub const SCREEN_CLOSED: u32 = 32;
pub enum Sample {
    Torn,
    Stable(i32, i32, i32),
}
pub fn seed(nonce: i64) -> Option<[u8; PAGE_BYTES]> {
    if nonce == 0 {
        return None;
    }
    let mut page = [0; PAGE_BYTES];
    *page.first_chunk_mut::<4>()? = DPS1.to_le_bytes();
    *page.get_mut(4..)?.first_chunk_mut::<8>()? = nonce.to_le_bytes();
    Some(page)
}

pub fn inspect(bytes: &[u8], nonce: i64) -> Option<Sample> {
    let (rows, tail) = bytes.as_chunks::<4>();
    let rows: &[[u8; 4]; 8] = rows.try_into().ok()?;
    let [magic, low, high, begin, offer, stream, flags, end] = rows.map(i32::from_le_bytes);
    let seen = (i64::from(high) << 32) | i64::from(low as u32);
    if !tail.is_empty() || magic as u32 != DPS1 || nonce == 0 || seen != nonce || begin <= 0 {
        return None;
    }
    if begin & 1 != 0 || begin != end {
        return Some(Sample::Torn);
    }
    if offer <= 0
        || stream < 0
        || flags as u32 > SCREEN_CLOSED
        || (stream == 0 && flags != 0 && flags as u32 != SCREEN_CLOSED)
    {
        return None;
    }
    Some(Sample::Stable(offer, stream, flags))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn pages_are_bound_to_the_complete_session_nonce() {
        let nonce = -0x1234_5678_0000_002a_i64;
        let mut page = seed(nonce).unwrap();
        assert!(seed(0).is_none());
        assert!(inspect(&page, nonce).is_none());
        let mut test = |seq, offer, stream, flags, end| {
            for (slot, word) in page[12..]
                .chunks_exact_mut(4)
                .zip([seq, offer, stream, flags, end])
            {
                slot.copy_from_slice(&i32::to_le_bytes(word));
            }
            inspect(&page, nonce)
        };
        for (seq, end) in [(1, 1), (1, 2), (2, 3), (2, 4)] {
            assert!(matches!(test(seq, 4, 1, 3, end), Some(Sample::Torn)));
        }
        for (id, stream, flags) in [(0, 1, 3), (4, -1, 1), (4, 0, 1), (4, 1, 33), (4, 0, -1)] {
            assert!(test(2, id, stream, flags, 2).is_none());
        }
        assert!(matches!(
            test(2, 5, 0, 32, 2),
            Some(Sample::Stable(5, 0, 32))
        ));
        assert!(matches!(test(2, 4, 1, 3, 2), Some(Sample::Stable(4, 1, 3))));
        assert!(inspect(&page, nonce ^ 1 << 32).is_none());
        assert!(inspect(&page, nonce ^ 1).is_none());
        assert!(inspect(&page[..31], nonce).is_none());
    }
}
