// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
#![no_std]
#![cfg_attr(not(test), deny(unsafe_op_in_unsafe_fn, clippy::undocumented_unsafe_blocks))]

pub mod bplist;
pub mod catalog;
pub mod chacha_poly;
pub mod opack;
pub mod ui_sync;
pub mod version;

pub use catalog::{Catalog, CatalogError};
pub use chacha_poly::StreamCipher;
pub use ui_sync::{UiSyncError, UiSyncState};
pub use version::{accessory_version_code, format_accessory_version};

/// 표준 무선 CarPlay 세션(S1)의 VSPI 카탈로그.
pub const STANDARD_VSPI: &[u8] = include_bytes!("../../../../kr-cpclimate/data/vspi.bplist");

/// Ultra 테마 세션(S2)의 전체 액세서리와 스타일 특성을 담은 VSPI 카탈로그.
pub const ULTRA_VSPI: &[u8] = include_bytes!("../../../../kr-cptheme/data/vspi-theme.bplist");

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

    use super::{STANDARD_VSPI, ULTRA_VSPI};
    use std::{fs, path::Path};

    #[test]
    fn published_catalogs_match_the_standard_and_ultra_assets() -> std::io::Result<()> {
        let src = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../..");
        for (published, asset) in [
            (STANDARD_VSPI, "kr-cpclimate/data/vspi.bplist"),
            (ULTRA_VSPI, "kr-cptheme/data/vspi-theme.bplist"),
        ] {
            assert_eq!(published, fs::read(src.join(asset))?);
        }
        Ok(())
    }

    #[test]
    fn stream_cipher_and_ui_sync_const_initializers_are_all_zero_for_bss() {
        let cipher = super::StreamCipher::new();
        assert!(cipher.cleared_for_test());
        let ui = super::UiSyncState::new();
        assert_eq!(ui.phone_pref(), super::ui_sync::PREF_NONE);
        assert!(ui.cleared_for_test());
    }
}
