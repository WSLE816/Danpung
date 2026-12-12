// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI)
#![no_std]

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
        let cipher_bytes = unsafe {
            core::slice::from_raw_parts(
                core::ptr::from_ref(&cipher).cast::<u8>(),
                core::mem::size_of_val(&cipher),
            )
        };
        assert!(cipher_bytes.iter().all(|&b| b == 0));

        let ui = super::UiSyncState::new();
        assert_eq!(ui.phone_pref(), super::ui_sync::PREF_NONE);
        let ui_bytes = unsafe {
            core::slice::from_raw_parts(
                core::ptr::from_ref(&ui).cast::<u8>(),
                core::mem::size_of_val(&ui),
            )
        };
        assert!(ui_bytes.iter().all(|&b| b == 0));
    }
}
