// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
//! 액세서리별 위치 스키마와 활성 서비스·특성·단수 마스크에 결속된 CAF `"version"` 계산.
//!
//! iOS `carkitd`는 액세서리 `(iid, version)` 쌍으로 CAF 스키마를 캐시하므로, 공조(`512`) 또는
//! 시트(`1024`)의 노출 항목이나 단수(`maximumValue`)가 달라질 때마다 버전 문자열이 함께 바뀌어야 한다.
//!
//! ### 결정적 계산식 (Java `VehicleState` 대조 기준)
//! 1. 액세서리별 유효 마스크(`effective: u32`):
//!    - `iid == 512` (HVAC): 서비스 비트 `0..=14`, 핸들 열선(`570`) 비트 `17`, 핸들 단수 비트 `24`(`17 + 7`)
//!      → `caps_mask & 0x0102_7fff` 및 선택한 온도 범위(29..30)
//!    - `iid == 1024` (Seat): 시트 서비스 비트 `15, 16, 18, 19, 20, 21`(`0x003d_8000`) +
//!      시트 단수 비트 `22, 23, 25, 26, 27, 28`(`0x1ec0_0000`)
//!      → `caps_mask & 0x1efd_8000`
//!    - 그 외 `iid`: `caps_mask & 0x1fff_ffff`
//! 2. 32비트 FNV-1a:
//!    - 초기값 `h = 0x811c_9dc5`
//!    - `iid.to_le_bytes()`(2 B) 이어서 `effective.to_le_bytes()`(4 B) 순서로 각 바이트 `b`마다
//!      `h = (h ^ u32::from(b)).wrapping_mul(0x0100_0193)`
//! 3. 16비트 접기(`1..=65535`):
//!    - `folded = ((h >> 16) ^ (h & 0xffff)) as u16`
//!    - `code = if folded == 0 { 1 } else { folded }`
//! 4. 앞좌석 공용 AUTO·상체·하체 송풍 중 하나라도 포함한 HVAC는 `"2.<code>"`,
//!    그 외에는 `"1.<code>"`를 사용한다. 두 형식 모두 3~7바이트다.

/// HVAC 액세서리 IID.
pub const HVAC_IID: u16 = 512;
/// 시트 액세서리 IID.
pub const SEAT_IID: u16 = 1024;

/// HVAC(`512`) 액세서리에 영향을 주는 `caps_mask` 비트(`0..=14`, `17`, `24`).
pub const HVAC_EFFECTIVE_MASK: u32 = 0x0002_7fff | (1 << 24);
/// 시트(`1024`) 액세서리에 영향을 주는 `caps_mask` 비트(`15, 16, 18..=21`, `22, 23, 25..=28`).
pub const SEAT_EFFECTIVE_MASK: u32 = 0x1efd_8000;
/// 전체 29비트(`22`개 제어 + `7`개 단수) 유효 마스크.
pub const ALL_CAPS_MASK: u32 = 0x1fff_ffff;
/// 온도 그룹이 실제로 선택된 DCP2에서만 범위를 추가한다.
/// 0=기존 카탈로그, 1=신형, 2=구형, 3=공통 수치 구간.
pub(crate) const fn temperature_bits(mask: u32) -> u32 {
    if mask & (1 << 31) == 0 && mask & 0x18 != 0 {
        mask & 0x6000_0000
    } else {
        0
    }
}

const FNV1A_OFFSET_BASIS: u32 = 0x811c_9dc5;
const FNV1A_PRIME: u32 = 0x0100_0193;

/// 주어진 액세서리 `iid`의 스키마에 실제로 반영되는 `caps_mask` 부분집합을 반환한다.
#[must_use]
pub const fn effective_caps_mask(iid: u16, caps_mask: u32) -> u32 {
    match iid {
        HVAC_IID => (caps_mask & HVAC_EFFECTIVE_MASK) | temperature_bits(caps_mask),
        SEAT_IID => caps_mask & SEAT_EFFECTIVE_MASK,
        _ => caps_mask & ALL_CAPS_MASK,
    }
}

/// `(iid, caps_mask)`로부터 `1..=65535` 범위의 결정적 FNV-1a 버전 코드를 계산한다.
#[must_use]
pub const fn accessory_version_code(iid: u16, caps_mask: u32) -> u16 {
    let effective = effective_caps_mask(iid, caps_mask);
    let [i0, i1] = iid.to_le_bytes();
    let [m0, m1, m2, m3] = effective.to_le_bytes();
    let mut h = FNV1A_OFFSET_BASIS;
    h = (h ^ (i0 as u32)).wrapping_mul(FNV1A_PRIME);
    h = (h ^ (i1 as u32)).wrapping_mul(FNV1A_PRIME);
    h = (h ^ (m0 as u32)).wrapping_mul(FNV1A_PRIME);
    h = (h ^ (m1 as u32)).wrapping_mul(FNV1A_PRIME);
    h = (h ^ (m2 as u32)).wrapping_mul(FNV1A_PRIME);
    h = (h ^ (m3 as u32)).wrapping_mul(FNV1A_PRIME);
    let folded = ((h >> 16) ^ (h & 0xffff)) as u16;
    if folded == 0 {
        1
    } else {
        folded
    }
}

/// 차량 위치 키가 바뀐 HVAC 항목만 기존 운전석 전용 스키마와 구분한다.
pub const fn accessory_revision(iid: u16, caps_mask: u32) -> u8 {
    const SHARED_FRONT: u32 = (1 << 9) | (1 << 13) | (1 << 14);
    if iid == HVAC_IID && caps_mask & SHARED_FRONT != 0 { 2 } else { 1 }
}

pub fn format_accessory_version(iid: u16, caps_mask: u32, out: &mut [u8; 7]) -> usize {
    let code = accessory_version_code(iid, caps_mask);
    let len = format_code_into(code, out);
    out[0] = b'0'.wrapping_add(accessory_revision(iid, caps_mask));
    len
}

fn format_code_into(code: u16, out: &mut [u8; 7]) -> usize {
    let normalized = if code == 0 { 1 } else { code };
    *out = [b'1', b'.', 0, 0, 0, 0, 0];
    let mut started = false;
    let mut len = 2usize;
    let mut rem = normalized;
    for divisor in [10_000_u16, 1_000, 100, 10, 1] {
        let mut digit = 0u8;
        while rem >= divisor {
            rem = rem.wrapping_sub(divisor);
            digit = digit.wrapping_add(1);
        }
        if digit != 0 || started || divisor == 1 {
            started = true;
            if let Some(slot) = out.get_mut(len) {
                *slot = b'0'.wrapping_add(digit);
            }
            len = len.wrapping_add(1);
        }
    }
    len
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
    use std::format;

    #[test]
    fn masks_partition_all_twenty_nine_capability_bits() {
        assert_eq!(HVAC_EFFECTIVE_MASK, 0x0102_7fff);
        assert_eq!(SEAT_EFFECTIVE_MASK, 0x1efd_8000);
        assert_eq!(HVAC_EFFECTIVE_MASK & SEAT_EFFECTIVE_MASK, 0);
        assert_eq!(HVAC_EFFECTIVE_MASK | SEAT_EFFECTIVE_MASK, ALL_CAPS_MASK);
    }

    #[test]
    fn hvac_and_seat_versions_ignore_unrelated_bits_and_upper_garbage() {
        let base_hvac = 0x0002_0105_u32;
        let base_seat = (1 << 15) | (1 << 20) | (1 << 27);
        let combined = base_hvac | base_seat;

        assert_eq!(
            accessory_version_code(512, base_hvac),
            accessory_version_code(512, combined | 0xe000_0000)
        );
        assert_eq!(
            accessory_version_code(1024, base_seat),
            accessory_version_code(1024, combined | 0xe000_0000)
        );
        // Steering step bit 24 changes HVAC (512) but NOT Seat (1024).
        assert_ne!(
            accessory_version_code(512, combined),
            accessory_version_code(512, combined | (1 << 24))
        );
        assert_eq!(
            accessory_version_code(1024, combined),
            accessory_version_code(1024, combined | (1 << 24))
        );
        // Seat step bit 22 changes Seat (1024) but NOT HVAC (512).
        assert_ne!(
            accessory_version_code(1024, combined),
            accessory_version_code(1024, combined | (1 << 22))
        );
        assert_eq!(
            accessory_version_code(512, combined),
            accessory_version_code(512, combined | (1 << 22))
        );
        // Other IIDs consider all 29 bits.
        assert_ne!(
            accessory_version_code(768, base_hvac),
            accessory_version_code(768, combined)
        );
    }

    #[test]
    fn known_fnv1a_reference_vectors_and_all_65535_decimal_formats() {
        assert_eq!(accessory_version_code(512, ALL_CAPS_MASK), 63250);
        assert_eq!(accessory_version_code(1024, ALL_CAPS_MASK), 21592);

        let mut buf = [0u8; 7];
        let n512 = format_accessory_version(512, ALL_CAPS_MASK, &mut buf);
        assert_eq!(&buf[..n512], b"2.63250");
        let n1024 = format_accessory_version(1024, ALL_CAPS_MASK, &mut buf);
        assert_eq!(&buf[..n1024], b"1.21592");

        // Invalidate cached driver-only placement only for a changed shared control.
        for bit in 0..29 {
            let n = format_accessory_version(HVAC_IID, 1 << bit, &mut buf);
            assert_eq!(buf[0], if matches!(bit, 9 | 13 | 14) { b'2' } else { b'1' });
            assert!((3..=7).contains(&n));
        }

        // Zero folds to 1.
        assert_eq!(format_code_into(0, &mut buf), 3);
        assert_eq!(&buf[..3], b"1.1");

        // Exhaustively verify all 1..=65535 decimal representations and lengths 3..=7.
        for code in 1..=u16::MAX {
            let len = format_code_into(code, &mut buf);
            let expected = format!("1.{code}");
            assert!((3..=7).contains(&len));
            assert_eq!(&buf[..len], expected.as_bytes());
        }
    }
}
