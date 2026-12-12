// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) shilapi (xcertplay)
// Copyright (C) shihabal3amri and DiPlay contributors
// 단풍 변경 (2026-12-06). /info 표시 항목의 크기·주사율 필드를 독립 서브트리로 작성.
#![no_std]

use d_kitkat_rt::FallibleVec;
use dcp_bplist::{encode, CodecErr, Value};
use dcp_geometry::{AirPlayDisplaySettings, Millimeters, Pixels};

/// /info의 displays 항목에 병합할 기하·주사율 필드.
pub fn display_geometry(
    pixels: Pixels,
    mm: Millimeters,
    fps: i32,
) -> Result<FallibleVec<u8>, CodecErr> {
    if pixels.width <= 0 || pixels.height <= 0 {
        return Err(CodecErr::Size);
    }
    let fields = [
        (
            "maxFPS",
            Value::Unsigned(AirPlayDisplaySettings::sanitize_fps(fps) as u64),
        ),
        ("widthPixels", Value::Unsigned(pixels.width as u64)),
        ("heightPixels", Value::Unsigned(pixels.height as u64)),
        (
            "widthPhysical",
            Value::Unsigned(mm.width.clamp(1, 2000) as u64),
        ),
        (
            "heightPhysical",
            Value::Unsigned(mm.height.clamp(1, 2000) as u64),
        ),
    ];
    encode(&Value::Dict(&fields))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_subtree_contains_all_five_fields() -> Result<(), CodecErr> {
        let bytes = display_geometry(
            Pixels {
                width: 1280,
                height: 720,
            },
            Millimeters {
                width: 200,
                height: 113,
            },
            60,
        )?;
        for key in [
            "maxFPS",
            "widthPixels",
            "heightPixels",
            "widthPhysical",
            "heightPhysical",
        ] {
            assert!(bytes
                .windows(key.len())
                .any(|field| field == key.as_bytes()));
        }
        Ok(())
    }
}
