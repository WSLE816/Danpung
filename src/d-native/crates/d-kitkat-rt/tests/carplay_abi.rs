// SPDX-License-Identifier: GPL-3.0-or-later
use core::mem::{align_of, offset_of, size_of, size_of_val};
use d_kitkat_rt::abi_generated::*;

// 호스트에서는 네이티브 포인터의 슬롯 번호를 검사한다. ARM32 산출물의 실제 바이트
// 오프셋은 abi_generated.rs의 컴파일 단언과 C 헤더의 _Static_assert가 대조한다.
macro_rules! check_table {
    ($table:ty; $($field:ident),+ $(,)?) => {{
        let offsets = [$(offset_of!($table, $field)),+];
        assert_eq!(size_of::<$table>(), size_of_val(&offsets));
        for (slot, offset) in offsets.into_iter().enumerate() {
            assert_eq!(Some(offset), slot.checked_mul(size_of::<usize>()));
        }
    }};
}

#[test]
fn carplay_and_iap2_callbacks_and_hosts() {
    check_table!(DCarPlayOpsV2; info, setup, stream, appearance_changed, appearance_tick,
        display_complete, nav_initialized, nav_begin, nav_signal, nav_wait, nav_copy,
        nav_short, nav_reset, nav_free, screen_header, screen_body, link_event);
    check_table!(DCarPlayHostV2; relative_table, cf_string_get_c_string, cf_string_create_with_bytes,
        cf_data_create, cf_data_get_byte_ptr, cf_data_get_length, cf_binary_plist_v0_create_with_data,
        cf_boolean_true, cf_boolean_false, dictionary_key_callbacks, dictionary_value_callbacks, array_callbacks);
    check_table!(DIap2OpsV2; features, group, value, theme_notify, lane_guidance);
    check_table!(DIap2HostV2; relative_table, original_features, original_group, original_value);
    assert_eq!(offset_of!(DCarPlayCtxV2, ops), 0);
    assert_eq!(offset_of!(DIap2CtxV2, ops), 0);
    assert_eq!(offset_of!(DCarPlayCtxV2, host), size_of::<DCarPlayOpsV2>());
    assert_eq!(offset_of!(DIap2CtxV2, host), size_of::<DIap2OpsV2>());
}

#[test]
fn carplay_audio_tail_and_session_constants() {
    assert_eq!((D_TARGET_CARPLAY_CORE, D_TARGET_IAP2_SESSION), (1, 2));
    assert_eq!((D_CP_REL_WORDS, D_IAP2_REL_WORDS), (43, 10));
    assert_eq!(D_CP_DNAV_MAGIC.to_be_bytes(), *b"DNAV");
    assert_eq!(D_CP_NAV_TAIL_BYTES as usize, 72);
    assert_eq!(size_of::<DCarPlayNavTailV2>(), 72);
    assert_eq!(align_of::<DCarPlayNavTailV2>(), 8);
    assert_eq!(D_CP_NAV_MAGIC_OFFSET, 0);
    assert_eq!(offset_of!(DCarPlayNavTailV2, magic), 0);
    assert_eq!(D_CP_LATCH_MAGIC.to_be_bytes(), *b"DPL4");
    assert_eq!(D_CP_SESSION_VERSION, 4);
    assert_eq!([D_CP_MODE_S0, D_CP_MODE_S1, D_CP_MODE_S2], [0, 1, 2]);
    assert_eq!(size_of::<DCarPlayLinkEventV2>(), 64);
}
