// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) shilapi (xcertplay)
// Copyright (C) shihabal3amri and DiPlay contributors
// 단풍 변경 (2026-12-06). 진단용 TLV8 프래그먼트 작성기를 실패 가능한 버퍼로 이식.
#![no_std]

use d_kitkat_rt::{AllocErr, FallibleVec};

/// 연속된 같은 타입 사이에는 빈 0xff 구분자를 기록한다.
pub fn encode_tlv8(items: &[(u8, &[u8])]) -> Result<FallibleVec<u8>, AllocErr> {
    let mut out = FallibleVec::try_with_capacity(0)?;
    let mut previous = None;
    for &(tag, bytes) in items {
        if previous == Some(tag) {
            out.try_extend_from_slice(&[0xff, 0])?;
        }
        if bytes.is_empty() {
            out.try_extend_from_slice(&[tag, 0])?;
        }
        for part in bytes.chunks(255) {
            out.try_extend_from_slice(&[tag, part.len() as u8])?;
            out.try_extend_from_slice(part)?;
        }
        previous = Some(tag);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fragments_and_separates_repeated_tags() -> Result<(), AllocErr> {
        let bytes = [42u8; 256];
        let result = encode_tlv8(&[(7, &bytes), (7, &[]), (2, &[13])])?;
        assert_eq!(result.get(..2), Some(&[7, 255][..]));
        assert_eq!(
            result.get(257..),
            Some(&[7, 1, 42, 255, 0, 7, 0, 2, 1, 13][..])
        );
        Ok(())
    }
}
