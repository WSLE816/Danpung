// SPDX-License-Identifier: GPL-3.0-or-later
//! 판독에는 dcp-bplist를 사용해 배포 VSPI 편집기와 독립적으로 트리를 검사한다.

use d_danpung_cp::{Catalog, CatalogError};
use dcp_bplist::{decode, CodecErr, Decoded};
use std::vec;

fn children<'a, 'b>(item: &'b Decoded<'a>, key: &str) -> &'b [Decoded<'a>] {
    match item.get(key) {
        Some(Decoded::Array(children)) => children,
        _ => &[],
    }
}

fn iid(item: &Decoded<'_>) -> Option<u64> {
    match item.get("iid")? {
        Decoded::Unsigned(v) => Some(*v),
        _ => None,
    }
}

fn entry<'a, 'b>(list: &'b [Decoded<'a>], id: u64) -> Option<&'b Decoded<'a>> {
    list.iter().find(|item| iid(item) == Some(id))
}

fn accessories<'a, 'b>(doc: &'b Decoded<'a>) -> Option<&'b [Decoded<'a>]> {
    Some(children(
        children(doc, "pluginConfigs").first()?,
        "accessories",
    ))
}

#[test]
fn standard_and_ultra_keep_full_catalog_bytes_and_style() -> Result<(), CodecErr> {
    for kind in [Catalog::Standard, Catalog::Ultra, Catalog::UltraDemo] {
        let original = kind.bytes();
        let mut bytes = vec![0u8; original.len()];
        assert_eq!(
            kind.write_filtered(-1, &mut bytes),
            Err(CatalogError::Unready)
        );
        assert_eq!(kind.write_filtered(0, &mut []), Err(CatalogError::Capacity));
        assert_eq!(
            kind.write_filtered(0x1fff_ffff, &mut bytes),
            Ok(original.len())
        );
        let doc = decode(&bytes)?;
        let items = accessories(&doc).ok_or(CodecErr::Unsupported)?;
        assert_eq!(items.len(), 12);
        let hvac = entry(items, 512).ok_or(CodecErr::Unsupported)?;
        let seat = entry(items, 1024).ok_or(CodecErr::Unsupported)?;
        assert!(matches!(hvac.get("version"), Some(Decoded::Ascii("2.63250"))));
        assert!(matches!(seat.get("version"), Some(Decoded::Ascii("1.21592"))));
        let style = entry(items, 768).ok_or(CodecErr::Unsupported)?;
        let chars = children(
            entry(children(style, "services"), 769).ok_or(CodecErr::Unsupported)?,
            "characteristics",
        );
        match kind {
            Catalog::Standard => {
                assert_eq!(original.len(), 14_372);
                assert_eq!(chars.len(), 1);
                assert!(matches!(
                    entry(chars, 770)
                        .ok_or(CodecErr::Unsupported)?
                        .get("initialValue"),
                    Some(Decoded::Ascii("5Seater"))
                ));
            }
            Catalog::Ultra | Catalog::UltraDemo => {
                let demo = kind == Catalog::UltraDemo;
                let resources = entry(children(style, "services"), 776);
                assert_eq!(resources.is_some(), demo);
                let page = entry(items, 1280).ok_or(CodecErr::Unsupported)?;
                assert_eq!(entry(children(page, "services"), 1313).is_some(), demo);
                if demo {
                    let images = resources.ok_or(CodecErr::Unsupported)?;
                    assert!(entry(children(images, "controls"), 778).is_some());
                    assert!(matches!(style.get("version"), Some(Decoded::Ascii("1.2"))));
                } else {
                    assert_eq!(original.len(), 14_480);
                    assert!(matches!(style.get("version"), Some(Decoded::Ascii("1.1"))));
                }
                for id in 770..=772 {
                    assert!(matches!(
                        entry(chars, id)
                            .ok_or(CodecErr::Unsupported)?
                            .get("initialValue"),
                        Some(Decoded::Ascii("DBX"))
                    ));
                }
            }
        }
    }
    Ok(())
}

#[test]
fn trim_filters_each_group_and_changes_only_its_steps() -> Result<(), CodecErr> {
    // Java CpClimateCatalog 순서에 따라 각 제어를 단독 선택해 C 필터와 별도로 검사한다.
    let groups = [
        515, 516, 517, 518, 532, 563, 566, 523, 527, 529, 537, 540, 544, 548, 558, 1025, 1029, 570,
        1033, 1037, 1041, 1045,
    ];
    for kind in [Catalog::Standard, Catalog::Ultra, Catalog::UltraDemo] {
        let mut bytes = vec![0u8; kind.bytes().len()];
        for (bit, id) in groups.iter().copied().enumerate() {
            for high_step in [false, true] {
                let mut mask = 1i32 << bit;
                if bit >= 15 && high_step {
                    mask |= 1 << bit.saturating_add(7);
                }
                assert_eq!(
                    kind.write_filtered(mask, &mut bytes),
                    Ok(kind.bytes().len())
                );
                let doc = decode(&bytes)?;
                let items = accessories(&doc).ok_or(CodecErr::Unsupported)?;
                assert!(entry(items, 768).is_some());
                let accessory_id = if id >= 1024 { 1024 } else { 512 };
                let other_accessory_id = if accessory_id == 512 { 1024 } else { 512 };
                assert!(entry(items, other_accessory_id).is_none());
                let services = children(
                    entry(items, accessory_id).ok_or(CodecErr::Unsupported)?,
                    "services",
                );
                assert_eq!(services.len(), 1, "bit {bit}");
                let service = services.first().ok_or(CodecErr::Unsupported)?;
                if bit < 3 {
                    assert_eq!(iid(service), Some(513));
                    let chars = children(service, "characteristics");
                    assert_eq!(chars.len(), 1);
                    assert_eq!(iid(chars.first().ok_or(CodecErr::Unsupported)?), Some(id));
                } else {
                    assert_eq!(iid(service), Some(id));
                }
                if bit >= 15 {
                    let chars = children(service, "characteristics");
                    let level = entry(chars, id.saturating_add(1)).ok_or(CodecErr::Unsupported)?;
                    let expected = if bit == 17 { 1 } else { 2 } + u64::from(high_step);
                    assert!(
                        matches!(level.get("maximumValue"), Some(Decoded::Unsigned(n)) if *n == expected)
                    );
                }
            }
        }
        assert_eq!(kind.write_filtered(0, &mut bytes), Ok(kind.bytes().len()));
        let doc = decode(&bytes)?;
        let items = accessories(&doc).ok_or(CodecErr::Unsupported)?;
        assert_eq!(items.len(), 10);
        assert!(entry(items, 512).is_none() && entry(items, 1024).is_none());
    }
    Ok(())
}
