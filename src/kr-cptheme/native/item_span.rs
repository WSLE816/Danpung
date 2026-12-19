// SPDX-License-Identifier: GPL-3.0-or-later
//! iAP2 0x5204 검증기. DSO가 아직 연결되지 않았어도 순정 알림 전에 실행한다.
//! ARM 조각에 정적으로 연결하므로 할당기, libc, 패닉 경로를 사용하지 않는다.
#![no_std]
#![deny(unsafe_op_in_unsafe_fn)]

use core::slice;

const MAX_PAYLOAD: usize = 65_535;
const LANE_INFORMATION: u16 = 2;
const HEADER: usize = 4;

#[repr(i32)]
#[derive(Debug, PartialEq, Eq)]
pub enum SpanResult {
    Ok = 0,
    Argument = 1,
    Limit = 2,
    Header = 3,
    Length = 4,
}

/// 한 항목을 꺼낼 때 헤더를 포함한 길이와 남은 범위를 함께 검사한다.
#[inline(always)]
fn next<'a>(remaining: &mut &'a [u8]) -> Result<(u16, &'a [u8]), SpanResult> {
    let [hi, lo, id_hi, id_lo, data @ ..] = *remaining else {
        return Err(SpanResult::Header);
    };
    let len = usize::from(u16::from_be_bytes([*hi, *lo]));
    let size = len.checked_sub(HEADER).ok_or(SpanResult::Length)?;
    let (body, rest) = data.split_at_checked(size).ok_or(SpanResult::Length)?;
    *remaining = rest;
    Ok((u16::from_be_bytes([*id_hi, *id_lo]), body))
}

fn count(mut bytes: &[u8], limit: usize) -> Result<usize, SpanResult> {
    let mut n = 0;
    while !bytes.is_empty() {
        next(&mut bytes)?;
        if n == limit {
            return Err(SpanResult::Limit);
        }
        n = n.wrapping_add(1);
    }
    Ok(n)
}

fn validate(mut bytes: &[u8]) -> Result<usize, SpanResult> {
    let mut n = 0usize;
    let mut valid = Ok(());
    // 상위 구조 오류가 우선이다. 하위의 첫 오류를 저장하고 상위 검사는 끝까지 진행한다.
    while !bytes.is_empty() {
        let (id, body) = next(&mut bytes)?;
        if id == LANE_INFORMATION && valid.is_ok() {
            valid = if body.len() < HEADER {
                Err(SpanResult::Length)
            } else {
                count(body, body.len() >> 2).map(|_| ())
            };
        }
        n = n.wrapping_add(1);
    }
    valid.map(|()| n)
}

/// # Safety
/// null이 아닌 입력은 size 바이트 동안 읽을 수 있어야 한다. 출력은 별도 정렬된 size_t다.
#[no_mangle]
pub unsafe extern "C" fn dp_check_item_span(
    bytes: *const u8,
    size: usize,
    byte_limit: usize,
    item_limit: usize,
    item_count: *mut usize,
) -> SpanResult {
    let Some(output) = (unsafe { item_count.as_mut() }) else {
        return SpanResult::Argument;
    };
    *output = 0;
    if bytes.is_null() && size != 0 {
        return SpanResult::Argument;
    }
    if size > byte_limit || size > isize::MAX as usize {
        return SpanResult::Limit;
    }
    if size == 0 {
        return SpanResult::Ok;
    }
    // SAFETY: 영 길이와 null은 위에서 처리했으며 size는 슬라이스의 최대 길이 이하다.
    match count(unsafe { slice::from_raw_parts(bytes, size) }, item_limit) {
        Ok(n) => {
            *output = n;
            SpanResult::Ok
        }
        Err(reason) => reason,
    }
}

/// # Safety
/// payload는 payload_len 바이트의 읽기 전용 입력, top_count는 별도 정렬된 size_t다.
#[no_mangle]
pub unsafe extern "C" fn dp_validate_lane_guidance(
    payload: *const u8,
    payload_len: i32,
    top_count: *mut usize,
) -> SpanResult {
    let Some(output) = (unsafe { top_count.as_mut() }) else {
        return SpanResult::Argument;
    };
    *output = 0;
    if payload_len <= 0 {
        return SpanResult::Length;
    }
    if payload.is_null() {
        return SpanResult::Argument;
    }
    if payload_len as usize > MAX_PAYLOAD {
        return SpanResult::Limit;
    }
    // SAFETY: 양의 길이는 최대 65535이며 입력 버퍼는 호출 동안 유효하다.
    match validate(unsafe { slice::from_raw_parts(payload, payload_len as usize) }) {
        Ok(n) => {
            *output = n;
            SpanResult::Ok
        }
        Err(reason) => reason,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use core::ptr;

    fn lane(bytes: &[u8]) -> (SpanResult, usize) {
        let mut out = usize::MAX;
        let status =
            unsafe { dp_validate_lane_guidance(bytes.as_ptr(), bytes.len() as i32, &mut out) };
        (status, out)
    }

    #[test]
    fn nested_groups_and_error_precedence() {
        assert_eq!(lane(&[]), (SpanResult::Length, 0));
        assert_eq!(lane(&[0, 4, 0, 2]), (SpanResult::Length, 0));
        assert_eq!(lane(&[0, 8, 0, 2, 0, 5, 0, 0]), (SpanResult::Length, 0));
        assert_eq!(lane(&[0, 9, 0, 2, 0, 4, 0, 0, 0]), (SpanResult::Header, 0));
        assert_eq!(lane(&[0, 4, 0, 2, 0]), (SpanResult::Header, 0));
        assert_eq!(
            lane(&[0, 4, 0, 2, 0, 9, 0, 2, 0, 4, 0, 0, 0]),
            (SpanResult::Length, 0)
        );
        assert_eq!(
            lane(&[0, 8, 0, 2, 0, 4, 0, 2, 0, 4, 0, 3]),
            (SpanResult::Ok, 2)
        );
    }

    #[test]
    fn payload_and_item_limits_are_independent() {
        let mut bytes = [0u8; MAX_PAYLOAD + 1];
        bytes[..8].copy_from_slice(&[255, 255, 0, 2, 255, 251, 0, 3]);
        assert_eq!(lane(&bytes), (SpanResult::Limit, 0));
        assert_eq!(lane(&bytes[..MAX_PAYLOAD]), (SpanResult::Ok, 1));
        for part in bytes.chunks_exact_mut(4) {
            part.copy_from_slice(&[0, 4, 0, 1]);
        }
        assert_eq!(lane(&bytes[..65_532]), (SpanResult::Ok, 16_383));
        for (size, limit, items, code, expected) in [
            (8, 8, 2, SpanResult::Ok, 2),
            (8, 7, 2, SpanResult::Limit, 0),
            (8, 8, 1, SpanResult::Limit, 0),
            (7, 8, 1, SpanResult::Header, 0),
        ] {
            let mut n = usize::MAX;
            let status = unsafe { dp_check_item_span(bytes.as_ptr(), size, limit, items, &mut n) };
            assert_eq!((status, n), (code, expected));
        }
    }

    #[test]
    fn null_and_signed_boundaries_never_publish_partial_counts() {
        let mut n = usize::MAX;
        unsafe {
            assert_eq!(
                dp_check_item_span(ptr::null(), 0, 0, 0, &mut n),
                SpanResult::Ok
            );
            assert_eq!(n, 0);
            assert_eq!(
                dp_check_item_span(ptr::null(), 1, 0, 0, &mut n),
                SpanResult::Argument
            );
            assert_eq!(
                dp_check_item_span(ptr::null(), 0, 0, 0, ptr::null_mut()),
                SpanResult::Argument
            );
            assert_eq!(
                dp_validate_lane_guidance(ptr::null(), 0, ptr::null_mut()),
                SpanResult::Argument
            );
            assert_eq!(
                dp_validate_lane_guidance(ptr::null(), 1, &mut n),
                SpanResult::Argument
            );
            n = 1;
            assert_eq!(
                dp_validate_lane_guidance(ptr::null(), -1, &mut n),
                SpanResult::Length
            );
        }
        assert_eq!(n, 0);
    }
}
