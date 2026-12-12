// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) shilapi (xcertplay)
// Copyright (C) shihabal3amri and DiPlay contributors
// 단풍 변경 (2026-12-06). 두 상류 치수 시험을 Rust로 이식하고 AX1 경계를 추가.
use dcp_geometry::{
    AirPlayDisplaySettings as Settings, Basis, CarPlayDisplayScale as Scale, GeometryError,
    Millimeters, Pixels,
};

fn px(width: i32, height: i32) -> Pixels {
    Pixels { width, height }
}

#[test]
fn physical_size_matches_airplay_display_settings_test() {
    for (current, basis, reference, width, height) in [
        (px(768, 800), Basis::Width, 200, 80, 83),
        (px(1920, 978), Basis::Height, 200, 356, 181),
        (px(1920, 1080), Basis::Width, 250, 250, 141),
    ] {
        assert_eq!(
            Settings::resolve_physical_size_mm(current, px(1920, 1080), reference, basis),
            Ok(Millimeters { width, height })
        );
    }
}

#[test]
fn ui_uses_five_mm_steps_and_reported_mm_has_independent_limits() {
    for (input, output) in [
        (0, 100),
        (102, 100),
        (103, 105),
        (307, 305),
        (308, 310),
        (600, 400),
    ] {
        assert_eq!(Settings::sanitize_width_physical_mm(input), output);
    }
    assert_eq!(Settings::sanitize_fps(33), 35);
    assert_eq!(
        Settings::resolve_physical_size_mm(px(1280, 720), px(1280, 720), 0, Basis::Width),
        Ok(Millimeters {
            width: 1,
            height: 1
        })
    );
    assert_eq!(
        Settings::resolve_physical_size_mm(px(1280, 720), px(1280, 720), 4000, Basis::Width),
        Ok(Millimeters {
            width: 2000,
            height: 2000
        })
    );
}

#[test]
fn tenths_and_percent_follow_upstream_even_dimension_examples() {
    assert_eq!(Scale::apply(px(1080, 2160), 5), Ok(px(540, 1080)));
    let display = px(1920, 978);
    assert_eq!(Scale::apply(display, 7), Ok(px(1344, 686)));
    assert_eq!(Scale::apply_percent(display, 55), Ok(px(1056, 538)));
    assert_eq!(Scale::apply_percent(display, 60), Scale::apply(display, 6));
    assert_eq!(Scale::apply_percent(display, 160), Ok(px(3072, 1566)));
    assert_eq!(
        Scale::apply_percent(display, 220),
        Scale::apply_percent(display, 160)
    );
    assert_eq!(Scale::apply(display, 0), Scale::apply(display, 3));
    assert_eq!(Scale::apply(display, 20), Scale::apply(display, 10));
}

#[test]
fn casper_panel_and_nonpositive_or_unrepresentable_dimensions() {
    assert_eq!(Scale::apply_percent(px(1280, 720), 150), Ok(px(1920, 1080)));
    assert_eq!(Scale::apply_percent(px(1, 1), 1), Ok(px(2, 2)));
    assert_eq!(
        Scale::apply_percent(px(i32::MAX, 1), 160),
        Err(GeometryError::UnrepresentableDimension)
    );
    assert_eq!(
        Scale::apply(px(0, 720), 5),
        Err(GeometryError::NonPositiveDimension)
    );
    assert_eq!(
        Settings::resolve_physical_size_mm(px(1, 1), px(1, 0), 200, Basis::Width),
        Err(GeometryError::NonPositiveDimension)
    );
}
