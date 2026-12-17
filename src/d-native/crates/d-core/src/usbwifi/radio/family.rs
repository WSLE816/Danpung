// SPDX-License-Identifier: GPL-3.0-or-later
//! USB driver family hints. Never use a hardware ID to select an AP or to grant access.
//! Source packages, identifiers and limitations: docs/technical/usb-wifi-packages.md.
const RTL8812AU: &[u32] = &[0x0bda_8812, 0x0bda_881a, 0x0bda_881b, 0x0bda_881c];
const RTL8821CU: &[u32] = &[0x0bda_8811, 0x0bda_c811, 0x0bda_c820, 0x0bda_c821];
const RTL8188EU: &[u32] = &[0x0bda_8179];
const RTL8851BU: &[u32] = &[
    0x0bda_b831,
    0x0bda_b851,
    0x2001_332a,
    0x2c4e_0128,
    0x3625_010b,
    0x7392_e611,
];
// Linux 6.19 rtw89/rtw8852bu.c. Identity hints only. A package's naming
// of the loader is insufficient to infer the number of spatial streams.
const RTL8852BU: &[u32] = &[
    0x0586_3428,
    0x0b05_1a62,
    0x0b05_1cb6,
    0x0bda_a85b,
    0x0bda_b832,
    0x0bda_b83a,
    0x0bda_b852,
    0x0bda_b85a,
    0x0db0_6931,
    0x2001_3327,
    0x3574_6121,
    0x35bc_0100,
    0x35bc_0108,
    0x7392_6822,
];
const RTL88X2BU: &[u32] = &[
    0x04ca_8602,
    0x056e_4011,
    0x0846_9055,
    0x0b05_1841,
    0x0b05_184c,
    0x0b05_1870,
    0x0b05_1874,
    0x0b05_19aa,
    0x0bda_2102,
    0x0bda_b812,
    0x0bda_b81a,
    0x0bda_b820,
    0x0bda_b82b,
    0x0bda_b82c,
    0x0e66_0025,
    0x13b1_0043,
    0x13b1_0045,
    0x2001_331c,
    0x2001_331e,
    0x2001_331f,
    0x20f4_805a,
    0x20f4_808a,
    0x2357_0115,
    0x2357_0116,
    0x2357_0117,
    0x2357_012d,
    0x2357_012e,
    0x2357_0138,
    0x2c4e_0107,
    0x7392_b822,
    0x7392_c822,
    0x7392_d822,
    0x7392_e822,
    0x7392_f822,
];
const ATH9K_HTC: &[u32] = &[
    0x040d_3801,
    0x0411_017f,
    0x0411_0197,
    0x04ca_4605,
    0x04da_3904,
    0x057c_8403,
    0x07d1_3a10,
    0x083a_a704,
    0x0846_9018,
    0x0846_9030,
    0x0cf3_1006,
    0x0cf3_20ff,
    0x0cf3_7010,
    0x0cf3_7015,
    0x0cf3_9271,
    0x0cf3_b002,
    0x0cf3_b003,
    0x13d3_3327,
    0x13d3_3328,
    0x13d3_3346,
    0x13d3_3348,
    0x13d3_3349,
    0x13d3_3350,
    0x1668_1200,
];
const RTL8811AU: &[u32] = &[
    0x0411_0242,
    0x0411_029b,
    0x04bb_0953,
    0x056e_4007,
    0x056e_400e,
    0x056e_400f,
    0x0846_9052,
    0x0bda_0811,
    0x0bda_0820,
    0x0bda_0821,
    0x0bda_0823,
    0x0bda_8822,
    0x0bda_a811,
    0x0e66_0023,
    0x2001_3314,
    0x2001_3318,
    0x2019_ab32,
    0x20f4_804b,
    0x2357_011e,
    0x2357_011f,
    0x2357_0120,
    0x3823_6249,
    0x7392_a811,
    0x7392_a812,
    0x7392_a813,
    0x7392_b611,
];

const FAMILIES: &[(&str, &[u32])] = &[
    ("rtl8812au", RTL8812AU),
    ("rtl8821cu", RTL8821CU),
    ("rtl8188eu", RTL8188EU),
    ("rtl8851bu", RTL8851BU),
    ("rtl8852bu", RTL8852BU),
    ("rtl88x2bu", RTL88X2BU),
    ("ath9k_htc", ATH9K_HTC),
    ("rtl8811au", RTL8811AU),
];

pub(super) fn by_id((vendor, product): (u16, u16)) -> Option<&'static str> {
    let pair = (u32::from(vendor) << 16) | u32::from(product);
    FAMILIES
        .iter()
        .find_map(|(family, ids)| ids.binary_search(&pair).ok().map(|_| *family))
}

pub(super) fn by_driver(name: &str) -> Option<&'static str> {
    Some(match name {
        "88x2bu" | "rtl88x2bu" | "rtl8812bu" | "rtl8822bu" | "rtw_8822bu" => "rtl88x2bu",
        "8851bu" | "rtl8851bu" | "rtl8831bu" | "rtw_8851bu" | "rtw89_8851bu" => "rtl8851bu",
        "8852bu" | "rtl8852bu" | "rtl8832bu" | "rtw_8852bu" | "rtw89_8852bu" => "rtl8852bu",
        "8812au" | "rtl8812au" => "rtl8812au",
        "8811au" | "rtl8811au" | "rtl8821au" => "rtl8811au",
        "8821cu" | "rtl8821cu" | "rtw_8821cu" => "rtl8821cu",
        "r8188eu" | "rtl8188eu" | "8188eu" => "rtl8188eu",
        "ath9k_htc" => "ath9k_htc",
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::BTreeSet;

    #[test]
    fn unique_sorted_usb_ids() {
        let mut all = BTreeSet::new();
        for (family, ids) in FAMILIES {
            assert!(ids.windows(2).all(|rows| rows[0] < rows[1]));
            for &id in *ids {
                assert!(all.insert(id));
                assert_eq!(by_id(((id >> 16) as u16, id as u16)), Some(*family));
            }
        }
        assert_eq!(all.len(), 113);
        assert_eq!(by_id((0x0bda, 0xb832)), Some("rtl8852bu"));
        assert_eq!(by_id((0x0bda, 0x1a2b)), None); // Mass storage mode is not a radio.
        assert_eq!(by_id((0x0bda, 0xb812)), Some("rtl88x2bu"));
        assert_eq!(by_id((0x2357, 0x012e)), Some("rtl88x2bu"));
        assert_eq!(by_id((0x3625, 0x010b)), Some("rtl8851bu"));
        assert_eq!(by_id((0x2357, 0x011e)), Some("rtl8811au"));
    }
}
