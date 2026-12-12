// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) shilapi (xcertplay)
// Copyright (C) shihabal3amri and DiPlay contributors
// 단풍 변경 (2026-12-06). KitKat용 무힙 표시 치수 계산, 유효하지 않은 입력은 오류로 반환.
#![no_std]

pub struct AirPlayDisplaySettings;
pub struct CarPlayDisplayScale;

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Pixels {
    pub width: i32,
    pub height: i32,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct Millimeters {
    pub width: i32,
    pub height: i32,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum Basis {
    Width,
    Height,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum GeometryError {
    NonPositiveDimension,
    UnrepresentableDimension,
}

impl Pixels {
    fn positive(self) -> Result<Self, GeometryError> {
        if self.width > 0 && self.height > 0 {
            Ok(self)
        } else {
            Err(GeometryError::NonPositiveDimension)
        }
    }
}

impl AirPlayDisplaySettings {
    pub fn sanitize_fps(value: i32) -> i32 {
        snap_five(value, 30, 60)
    }

    pub fn sanitize_width_physical_mm(value: i32) -> i32 {
        snap_five(value, 100, 400)
    }

    pub fn resolve_physical_size_mm(
        current: Pixels,
        maximum: Pixels,
        reference_mm: i32,
        basis: Basis,
    ) -> Result<Millimeters, GeometryError> {
        let current = current.positive()?;
        let maximum = maximum.positive()?;
        let width = f64::from(current.width);
        let height = f64::from(current.height);
        let reference = f64::from(reference_mm.max(1));
        let (width_mm, height_mm) = match basis {
            Basis::Width => {
                let mm = reference * (width / f64::from(maximum.width));
                (mm, mm * height / width)
            }
            Basis::Height => {
                let mm = reference * (height / f64::from(maximum.height));
                (mm * width / height, mm)
            }
        };
        Ok(Millimeters {
            width: reported_mm(width_mm),
            height: reported_mm(height_mm),
        })
    }
}

fn snap_five(value: i32, min: i32, max: i32) -> i32 {
    // 두 하한은 모두 5의 배수. 2를 더한 뒤 내림하면 가장 가까운 5 단위다.
    (value.clamp(min, max).saturating_add(2) / 5).saturating_mul(5)
}

fn reported_mm(value: f64) -> i32 {
    (value.clamp(1.0, 2000.0) + 0.5) as i32
}

impl CarPlayDisplayScale {
    pub fn apply(display: Pixels, tenths: i32) -> Result<Pixels, GeometryError> {
        Self::apply_percent(display, tenths.clamp(3, 10).saturating_mul(10))
    }

    pub fn apply_percent(display: Pixels, percent: i32) -> Result<Pixels, GeometryError> {
        let display = display.positive()?;
        let factor = i64::from(percent.clamp(30, 160));
        let scale = |pixels: i32| {
            let rounded =
                (i64::from(pixels).saturating_mul(factor).saturating_add(50) / 100).max(1);
            let even = rounded.saturating_add(rounded & 1);
            i32::try_from(even).map_err(|_| GeometryError::UnrepresentableDimension)
        };
        Ok(Pixels {
            width: scale(display.width)?,
            height: scale(display.height)?,
        })
    }
}
