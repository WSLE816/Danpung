// SPDX-License-Identifier: GPL-3.0-or-later
//! 생성된 계약 상수가 컴파일되고 스키마 의미를 그대로 담는지 확인한다.
use d_common::contract_generated::{
    carplay::{self, display::ax1_kr, models, Mode},
    climate_wire, d_modules, dcc4, settings, settings_txn,
};
use d_common::Safe;
use std::collections::BTreeSet;

#[test]
fn settings_surface_is_writable_and_unique() {
    assert_eq!(settings::PUBLIC.len(), 31);
    assert_eq!(settings::KNOB_FOCUS.default, "off");
    assert_eq!(settings::AA_ROUNDABOUT.default, "auto");
    assert_eq!(settings::WARN_GUARD.default, "on");
    assert_eq!(settings::BOOT_CONFIRM.default, "off");
    assert_eq!(settings::AA_STOCK_LANES.default, "off");
    assert_eq!(settings::retired::ALL.len(), 24);
    assert_eq!(settings::retired::ALWAYS_LANES, "persist.danpung.lanes.always");
    assert!(settings::PUBLIC.iter().all(|s| s.key != "cp_vehicle"));
    assert_eq!(settings::retired::CP_VEHICLE, "persist.danpung.cp.vehicle");
    assert_eq!((settings::CP_CLIMATE.default, settings::CP_THEME.default), ("on", "on"));
    assert_eq!(settings::INTERNAL.len(), 6);
    for flag in settings::INTERNAL {
        assert!(!settings::PUBLIC.iter().any(|entry| entry.key == flag.key));
        assert_eq!(flag.default, match flag.key {
            "aa_version" => "6.1",
            "cp_keepbt" => "off",
            _ => "on",
        });
    }
    let mut all = BTreeSet::new();
    for setting in settings::PUBLIC.into_iter().chain(settings::INTERNAL) {
        assert!(setting.property.len() <= settings::MAX_WRITABLE_PROPERTY_BYTES, "{}", setting.key);
        assert!(Safe::new(setting.property).is_ok(), "{}", setting.property);
        assert!(!setting.default.is_empty(), "{}", setting.key);
        assert!(all.insert(setting.property));
    }
    for property in settings::retired::ALL {
        assert!(all.insert(property), "{property}");
    }
    assert!(all.insert(settings::CLEANUP_ALIAS));
    assert_eq!(all.len(), 62);
    let oversized: Vec<_> = all
        .iter()
        .filter(|p| p.len() > settings::MAX_WRITABLE_PROPERTY_BYTES)
        .collect();
    assert_eq!(oversized, [&settings::FILE_CLEANUP_ONLY[0]]);
}

#[test]
fn transaction_and_wire_constants() {
    assert_eq!((settings_txn::RECORD_SEPARATOR, settings_txn::FIELD_SEPARATOR), (b'\n', b'='));
    assert_eq!(settings_txn::OPERATIONS, ["set", "defaults"]);
    assert_eq!(settings_txn::REQUIRED[0], "op");
    assert_eq!(&dcc4::MAGIC, b"DCC4");
    assert_eq!(dcc4::OP_COUNT, usize::from(dcc4::ops::SET_STEER_HEAT) + 1);
    assert_eq!((dcc4::ops::READ, dcc4::ops::SET_FAN), (0, 22));
    const { assert!(climate_wire::HEADER_BYTES < climate_wire::MAX_PAYLOAD_BYTES) };
    assert_eq!((climate_wire::dcl1::HELLO, climate_wire::dcb1::CALL), (0x01, 0x40));
}

#[test]
fn carplay_modes_follow_cp_climate_and_cp_theme() {
    for wireless in [false, true] {
        for climate in [false, true] {
            for theme in [false, true] {
                let expected = match (wireless, climate, theme) {
                    (true, true, true) => Mode::S2,
                    (true, true, false) => Mode::S1,
                    _ => Mode::S0,
                };
                assert_eq!(carplay::mode(wireless, climate, theme), expected);
            }
        }
    }
    for policy in [models::NEEV_KR, models::AX1_KR, models::NX4_KR, models::CEEV_KR, models::CVEV_KR] {
        assert_eq!(policy, [Mode::S0, Mode::S1, Mode::S2]);
    }
    assert_eq!(ax1_kr::MODE_CLIMATE_SETTING, settings::CP_CLIMATE);
    assert_eq!(ax1_kr::MODE_THEME_SETTING, settings::CP_THEME);
}

#[test]
fn casper_display_contract() {
    assert_eq!(ax1_kr::PIXELS, "stock_displays0");
    assert_eq!(ax1_kr::SPLIT_SCREEN_BASIS, "Height");
    assert_eq!(ax1_kr::PHYSICAL_MM_STEP, 5);
    for bound in [ax1_kr::PHYSICAL_MM_SETTING_MIN, ax1_kr::PHYSICAL_MM_SETTING_MAX] {
        assert_eq!(bound % ax1_kr::PHYSICAL_MM_STEP, 0);
    }
    const {
        assert!(ax1_kr::PHYSICAL_MM_REPORTED_MIN <= ax1_kr::PHYSICAL_MM_SETTING_MIN);
        assert!(ax1_kr::PHYSICAL_MM_SETTING_MAX <= ax1_kr::PHYSICAL_MM_REPORTED_MAX);
        assert!(!ax1_kr::TOUCH_INVERSE_TRANSFORM);
    }
    assert_eq!(ax1_kr::TOUCH_LOGICAL_MIN, 0);
    assert_eq!(ax1_kr::TOUCH_LOGICAL_MAX, (1 << (ax1_kr::TOUCH_REPORT_BITS - 1)) - 1);
    let [panel_w, panel_h] = ax1_kr::PANEL_PIXELS;
    let [surface_w, surface_h] = ax1_kr::GPM_SURFACE_PIXELS;
    assert!(surface_w <= panel_w && surface_h <= panel_h);
}

#[test]
fn d_modules_surface_is_canonical_and_unique() {
    assert_eq!(d_modules::COUNT, 9);
    assert_eq!(d_modules::TOGGLEABLE.len(), d_modules::COUNT);
    assert_eq!(
        d_modules::TOGGLEABLE,
        [
            "D",
            "DCore",
            "DCorectl",
            "DHealth",
            "DLogd",
            "DClimate",
            "DCarPlay",
            "DLanes",
            "DAA",
        ]
    );
    assert_eq!(
        [
            d_modules::D,
            d_modules::D_CORE,
            d_modules::D_CORECTL,
            d_modules::D_HEALTH,
            d_modules::D_LOGD,
            d_modules::D_CLIMATE,
            d_modules::D_CARPLAY,
            d_modules::D_LANES,
            d_modules::D_AA,
        ],
        d_modules::TOGGLEABLE
    );
    let mut seen = BTreeSet::new();
    for module in d_modules::TOGGLEABLE {
        assert!(Safe::new(module).is_ok(), "{module}");
        assert!(seen.insert(module), "duplicate module {module}");
    }
    assert_eq!(seen.len(), d_modules::COUNT);
}
