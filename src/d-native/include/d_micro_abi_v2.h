/* SPDX-License-Identifier: GPL-3.0-or-later */
/* danpung_contract.toml 자동 생성 */
#ifndef D_MICRO_ABI_V2_H
#define D_MICRO_ABI_V2_H

#define D_MICRO_ABI_VERSION 2u

#define D_TRAMPOLINE_FOOTER_MAGIC 0x3230504d52545044ULL
#ifndef __ASSEMBLER__
struct DTrampolineFooter {
    __UINT64_TYPE__ magic;
    __UINT32_TYPE__ abi_ver;
    __UINT32_TYPE__ target_id;
    __UINT64_TYPE__ build_hash;
    __INT32_TYPE__ table_rel_off;
    __INT32_TYPE__ anchor_rel_off;
};
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DTrampolineFooter, magic) == 0, "magic");
_Static_assert(__builtin_offsetof(struct DTrampolineFooter, abi_ver) == 8, "abi_ver");
_Static_assert(__builtin_offsetof(struct DTrampolineFooter, target_id) == 12, "target_id");
_Static_assert(__builtin_offsetof(struct DTrampolineFooter, build_hash) == 16, "build_hash");
_Static_assert(__builtin_offsetof(struct DTrampolineFooter, table_rel_off) == 24, "table_rel_off");
_Static_assert(__builtin_offsetof(struct DTrampolineFooter, anchor_rel_off) == 28, "anchor_rel_off");
_Static_assert(sizeof(struct DTrampolineFooter) == 32, "DTrampolineFooter");
_Static_assert(_Alignof(struct DTrampolineFooter) == 8, "DTrampolineFooter alignment");
#endif
#endif

#define D_ANCHOR_V2_MAGIC 0x323048434e415044ULL
#ifndef __ASSEMBLER__
struct DAnchorV2 {
    __UINT64_TYPE__ bound_magic;
    __UINT32_TYPE__ abi_ver;
    __UINT32_TYPE__ flags;
    const void * ctx;
    __UINT32_TYPE__ bind_epoch;
    __UINT32_TYPE__ diag_drops;
    __UINT32_TYPE__ reserved;
};
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DAnchorV2, bound_magic) == 0, "bound_magic");
_Static_assert(__builtin_offsetof(struct DAnchorV2, abi_ver) == 8, "abi_ver");
_Static_assert(__builtin_offsetof(struct DAnchorV2, flags) == 12, "flags");
_Static_assert(__builtin_offsetof(struct DAnchorV2, ctx) == 16, "ctx");
_Static_assert(__builtin_offsetof(struct DAnchorV2, bind_epoch) == 20, "bind_epoch");
_Static_assert(__builtin_offsetof(struct DAnchorV2, diag_drops) == 24, "diag_drops");
_Static_assert(__builtin_offsetof(struct DAnchorV2, reserved) == 28, "reserved");
_Static_assert(sizeof(struct DAnchorV2) == 32, "DAnchorV2");
_Static_assert(_Alignof(struct DAnchorV2) == 8, "DAnchorV2 alignment");
#endif
#endif
#define D_TARGET_CARPLAY_CORE 1
#define D_TARGET_IAP2_SESSION 2
#define D_CP_REL_WORDS 43
#define D_IAP2_REL_WORDS 10
#define D_CP_DNAV_MAGIC 0x444e4156
#define D_CP_NAV_TAIL_BYTES 72
#define D_CP_NAV_MAGIC_OFFSET 0
#define D_CP_LATCH_MAGIC 0x44504c34
#define D_CP_SESSION_VERSION 4
#define D_CP_MODE_S0 0
#define D_CP_MODE_S1 1
#define D_CP_MODE_S2 2
#define D_CP_LINK_OFFER 1
#define D_CP_LINK_RESULT 2
#define D_CP_LINK_TIMER_END 3
#define D_CP_LINK_BEGIN 4
#define D_CP_LINK_BIND 5
#define D_CP_LINK_FINAL 6
#define D_CP_LINK_KA_INIT 7
#define D_CP_LINK_KA_ACTIVE 8
#define D_CP_LINK_KA_IDLE 9
#define D_CP_LINK_LP 10
#define D_CP_LINK_DISCONNECT 11
#define D_CP_LINK_DIED 12
#define D_CP_LINK_TEARDOWN_IN 13
#define D_CP_LINK_TEARDOWN_OUT 14
#define D_CP_LINK_RTSP 15
#define D_CP_LINK_AUDIO 16
#define D_CP_LINK_FRAME 17
#define D_CP_LINK_INACTIVE 18

#ifndef __ASSEMBLER__
struct DCarPlayLinkEventV2 { __UINT32_TYPE__ kind, args[15]; };
_Static_assert(sizeof(struct DCarPlayLinkEventV2) == 64, "link event");
struct DCarPlayNavTailV2 { __UINT32_TYPE__ magic, state[17]; } __attribute__((aligned(8)));
_Static_assert(sizeof(struct DCarPlayNavTailV2) == D_CP_NAV_TAIL_BYTES, "jitter tail");
_Static_assert(__builtin_offsetof(struct DCarPlayNavTailV2, magic) == D_CP_NAV_MAGIC_OFFSET, "DNAV");
#endif

#ifndef __ASSEMBLER__
struct DCarPlayCtxV2;
#endif
#define D_CP_OPS_INFO_OFF 0
#define D_CP_OPS_SETUP_OFF 4
#define D_CP_OPS_STREAM_OFF 8
#define D_CP_OPS_APPEARANCE_CHANGED_OFF 12
#define D_CP_OPS_APPEARANCE_TICK_OFF 16
#define D_CP_OPS_DISPLAY_COMPLETE_OFF 20
#define D_CP_OPS_NAV_INITIALIZED_OFF 24
#define D_CP_OPS_NAV_BEGIN_OFF 28
#define D_CP_OPS_NAV_SIGNAL_OFF 32
#define D_CP_OPS_NAV_WAIT_OFF 36
#define D_CP_OPS_NAV_COPY_OFF 40
#define D_CP_OPS_NAV_SHORT_OFF 44
#define D_CP_OPS_NAV_RESET_OFF 48
#define D_CP_OPS_NAV_FREE_OFF 52
#define D_CP_OPS_SCREEN_HEADER_OFF 56
#define D_CP_OPS_SCREEN_BODY_OFF 60
#define D_CP_OPS_LINK_EVENT_OFF 64
#ifndef __ASSEMBLER__
struct DCarPlayOpsV2 {
    void (*info)(const struct DCarPlayCtxV2 *ctx, const void * info, const void * session);
    void (*setup)(const struct DCarPlayCtxV2 *ctx, const void * request, void * reply, const void * session);
    __INT32_TYPE__ (*stream)(const struct DCarPlayCtxV2 *ctx, void * session, const void * stream, void * reply, __INT32_TYPE__ kind);
    void (*appearance_changed)(const struct DCarPlayCtxV2 *ctx, const void * session, __INT32_TYPE__ night);
    void (*appearance_tick)(const struct DCarPlayCtxV2 *ctx, const void * session);
    void (*display_complete)(const struct DCarPlayCtxV2 *ctx, __INT32_TYPE__ status, const void * response, void * context, __UINT32_TYPE__ http_status);
    void (*nav_initialized)(const struct DCarPlayCtxV2 *ctx, void * stream);
    void (*nav_begin)(const struct DCarPlayCtxV2 *ctx, void * queue, __UINT32_TYPE__ bytes);
    __INT32_TYPE__ (*nav_signal)(const struct DCarPlayCtxV2 *ctx, void * cond, void * queue);
    __INT32_TYPE__ (*nav_wait)(const struct DCarPlayCtxV2 *ctx, void * cond, void * mutex, void * queue);
    void * (*nav_copy)(const struct DCarPlayCtxV2 *ctx, void * out, const void * source, __UINT32_TYPE__ bytes, void * queue);
    __INT32_TYPE__ (*nav_short)(const struct DCarPlayCtxV2 *ctx, void * queue, __UINT32_TYPE__ missing, __UINT32_TYPE__ first_missing);
    void (*nav_reset)(const struct DCarPlayCtxV2 *ctx, void * queue);
    void (*nav_free)(const struct DCarPlayCtxV2 *ctx, void * pool, void * queue);
    __INT32_TYPE__ (*screen_header)(const struct DCarPlayCtxV2 *ctx, void * screen, const void * connected, __INT32_TYPE__ * sock_fd, unsigned char * hdr_buf);
    __INT32_TYPE__ (*screen_body)(const struct DCarPlayCtxV2 *ctx, void * screen, const void * connected, __INT32_TYPE__ * sock_fd, unsigned char * body_buf);
    void (*link_event)(const struct DCarPlayCtxV2 *ctx, const struct DCarPlayLinkEventV2 * event);
};
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, info) == D_CP_OPS_INFO_OFF, "info");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, setup) == D_CP_OPS_SETUP_OFF, "setup");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, stream) == D_CP_OPS_STREAM_OFF, "stream");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, appearance_changed) == D_CP_OPS_APPEARANCE_CHANGED_OFF, "appearance_changed");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, appearance_tick) == D_CP_OPS_APPEARANCE_TICK_OFF, "appearance_tick");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, display_complete) == D_CP_OPS_DISPLAY_COMPLETE_OFF, "display_complete");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_initialized) == D_CP_OPS_NAV_INITIALIZED_OFF, "nav_initialized");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_begin) == D_CP_OPS_NAV_BEGIN_OFF, "nav_begin");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_signal) == D_CP_OPS_NAV_SIGNAL_OFF, "nav_signal");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_wait) == D_CP_OPS_NAV_WAIT_OFF, "nav_wait");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_copy) == D_CP_OPS_NAV_COPY_OFF, "nav_copy");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_short) == D_CP_OPS_NAV_SHORT_OFF, "nav_short");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_reset) == D_CP_OPS_NAV_RESET_OFF, "nav_reset");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, nav_free) == D_CP_OPS_NAV_FREE_OFF, "nav_free");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, screen_header) == D_CP_OPS_SCREEN_HEADER_OFF, "screen_header");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, screen_body) == D_CP_OPS_SCREEN_BODY_OFF, "screen_body");
_Static_assert(__builtin_offsetof(struct DCarPlayOpsV2, link_event) == D_CP_OPS_LINK_EVENT_OFF, "link_event");
_Static_assert(sizeof(struct DCarPlayOpsV2) == 68, "DCarPlayOpsV2");
#endif
#endif
#define D_CP_HOST_RELATIVE_TABLE_OFF 0
#define D_CP_HOST_CF_STRING_GET_C_STRING_OFF 4
#define D_CP_HOST_CF_STRING_CREATE_WITH_BYTES_OFF 8
#define D_CP_HOST_CF_DATA_CREATE_OFF 12
#define D_CP_HOST_CF_DATA_GET_BYTE_PTR_OFF 16
#define D_CP_HOST_CF_DATA_GET_LENGTH_OFF 20
#define D_CP_HOST_CF_BINARY_PLIST_V0_CREATE_WITH_DATA_OFF 24
#define D_CP_HOST_CF_BOOLEAN_TRUE_OFF 28
#define D_CP_HOST_CF_BOOLEAN_FALSE_OFF 32
#define D_CP_HOST_DICTIONARY_KEY_CALLBACKS_OFF 36
#define D_CP_HOST_DICTIONARY_VALUE_CALLBACKS_OFF 40
#define D_CP_HOST_ARRAY_CALLBACKS_OFF 44
#ifndef __ASSEMBLER__
struct DCarPlayHostV2 {
    const __INT32_TYPE__ * relative_table;
    unsigned char (*cf_string_get_c_string)(const void * string, unsigned char * buffer, __INT32_TYPE__ capacity, __UINT32_TYPE__ encoding);
    const void * (*cf_string_create_with_bytes)(const void * allocator, const unsigned char * bytes, __INT32_TYPE__ length, __UINT32_TYPE__ encoding, unsigned char external);
    const void * (*cf_data_create)(const void * allocator, const unsigned char * bytes, __INT32_TYPE__ length);
    const unsigned char * (*cf_data_get_byte_ptr)(const void * data);
    __INT32_TYPE__ (*cf_data_get_length)(const void * data);
    const void * (*cf_binary_plist_v0_create_with_data)(const unsigned char * bytes, __UINT32_TYPE__ length, __INT32_TYPE__ * status);
    const void * cf_boolean_true;
    const void * cf_boolean_false;
    const void * dictionary_key_callbacks;
    const void * dictionary_value_callbacks;
    const void * array_callbacks;
};
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, relative_table) == D_CP_HOST_RELATIVE_TABLE_OFF, "relative_table");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_string_get_c_string) == D_CP_HOST_CF_STRING_GET_C_STRING_OFF, "cf_string_get_c_string");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_string_create_with_bytes) == D_CP_HOST_CF_STRING_CREATE_WITH_BYTES_OFF, "cf_string_create_with_bytes");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_data_create) == D_CP_HOST_CF_DATA_CREATE_OFF, "cf_data_create");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_data_get_byte_ptr) == D_CP_HOST_CF_DATA_GET_BYTE_PTR_OFF, "cf_data_get_byte_ptr");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_data_get_length) == D_CP_HOST_CF_DATA_GET_LENGTH_OFF, "cf_data_get_length");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_binary_plist_v0_create_with_data) == D_CP_HOST_CF_BINARY_PLIST_V0_CREATE_WITH_DATA_OFF, "cf_binary_plist_v0_create_with_data");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_boolean_true) == D_CP_HOST_CF_BOOLEAN_TRUE_OFF, "cf_boolean_true");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, cf_boolean_false) == D_CP_HOST_CF_BOOLEAN_FALSE_OFF, "cf_boolean_false");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, dictionary_key_callbacks) == D_CP_HOST_DICTIONARY_KEY_CALLBACKS_OFF, "dictionary_key_callbacks");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, dictionary_value_callbacks) == D_CP_HOST_DICTIONARY_VALUE_CALLBACKS_OFF, "dictionary_value_callbacks");
_Static_assert(__builtin_offsetof(struct DCarPlayHostV2, array_callbacks) == D_CP_HOST_ARRAY_CALLBACKS_OFF, "array_callbacks");
_Static_assert(sizeof(struct DCarPlayHostV2) == 48, "DCarPlayHostV2");
#endif
#endif
#define D_CP_CTX_HOST_OFF 68
#ifndef __ASSEMBLER__
struct DCarPlayCtxV2 { struct DCarPlayOpsV2 ops; struct DCarPlayHostV2 host; };
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DCarPlayCtxV2, host) == D_CP_CTX_HOST_OFF, "host");
_Static_assert(sizeof(struct DCarPlayCtxV2) == 116, "DCarPlayCtxV2");
#endif
#endif

#ifndef __ASSEMBLER__
struct DIap2CtxV2;
#endif
#define D_IAP2_OPS_FEATURES_OFF 0
#define D_IAP2_OPS_GROUP_OFF 4
#define D_IAP2_OPS_VALUE_OFF 8
#define D_IAP2_OPS_THEME_NOTIFY_OFF 12
#define D_IAP2_OPS_LANE_GUIDANCE_OFF 16
#ifndef __ASSEMBLER__
struct DIap2OpsV2 {
    __UINT32_TYPE__ (*features)(const struct DIap2CtxV2 *ctx, __UINT16_TYPE__ id, __UINT16_TYPE__ kind, void * key);
    const void * (*group)(const struct DIap2CtxV2 *ctx, __UINT16_TYPE__ id, __UINT16_TYPE__ kind, __UINT32_TYPE__ * count, void * key, __INT32_TYPE__ * more);
    void * (*value)(const struct DIap2CtxV2 *ctx, __UINT16_TYPE__ id, __UINT16_TYPE__ kind, __UINT32_TYPE__ * count, void * key, __INT32_TYPE__ * more);
    __UINT32_TYPE__ (*theme_notify)(const struct DIap2CtxV2 *ctx, __UINT32_TYPE__ link, __UINT32_TYPE__ session, const unsigned char * params, __UINT32_TYPE__ length);
    __UINT32_TYPE__ (*lane_guidance)(const struct DIap2CtxV2 *ctx, __UINT32_TYPE__ link, __UINT32_TYPE__ session, const unsigned char * params, __INT32_TYPE__ length);
};
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DIap2OpsV2, features) == D_IAP2_OPS_FEATURES_OFF, "features");
_Static_assert(__builtin_offsetof(struct DIap2OpsV2, group) == D_IAP2_OPS_GROUP_OFF, "group");
_Static_assert(__builtin_offsetof(struct DIap2OpsV2, value) == D_IAP2_OPS_VALUE_OFF, "value");
_Static_assert(__builtin_offsetof(struct DIap2OpsV2, theme_notify) == D_IAP2_OPS_THEME_NOTIFY_OFF, "theme_notify");
_Static_assert(__builtin_offsetof(struct DIap2OpsV2, lane_guidance) == D_IAP2_OPS_LANE_GUIDANCE_OFF, "lane_guidance");
_Static_assert(sizeof(struct DIap2OpsV2) == 20, "DIap2OpsV2");
#endif
#endif
#define D_IAP2_HOST_RELATIVE_TABLE_OFF 0
#define D_IAP2_HOST_ORIGINAL_FEATURES_OFF 4
#define D_IAP2_HOST_ORIGINAL_GROUP_OFF 8
#define D_IAP2_HOST_ORIGINAL_VALUE_OFF 12
#ifndef __ASSEMBLER__
struct DIap2HostV2 {
    const __INT32_TYPE__ * relative_table;
    __UINT32_TYPE__ (*original_features)(__UINT16_TYPE__ id, __UINT16_TYPE__ kind, void * key);
    const void * (*original_group)(__UINT16_TYPE__ id, __UINT16_TYPE__ kind, __UINT32_TYPE__ * count, void * key, __INT32_TYPE__ * more);
    void * (*original_value)(__UINT16_TYPE__ id, __UINT16_TYPE__ kind, __UINT32_TYPE__ * count, void * key, __INT32_TYPE__ * more);
};
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DIap2HostV2, relative_table) == D_IAP2_HOST_RELATIVE_TABLE_OFF, "relative_table");
_Static_assert(__builtin_offsetof(struct DIap2HostV2, original_features) == D_IAP2_HOST_ORIGINAL_FEATURES_OFF, "original_features");
_Static_assert(__builtin_offsetof(struct DIap2HostV2, original_group) == D_IAP2_HOST_ORIGINAL_GROUP_OFF, "original_group");
_Static_assert(__builtin_offsetof(struct DIap2HostV2, original_value) == D_IAP2_HOST_ORIGINAL_VALUE_OFF, "original_value");
_Static_assert(sizeof(struct DIap2HostV2) == 16, "DIap2HostV2");
#endif
#endif
#define D_IAP2_CTX_HOST_OFF 20
#ifndef __ASSEMBLER__
struct DIap2CtxV2 { struct DIap2OpsV2 ops; struct DIap2HostV2 host; };
#if __SIZEOF_POINTER__ == 4
_Static_assert(__builtin_offsetof(struct DIap2CtxV2, host) == D_IAP2_CTX_HOST_OFF, "host");
_Static_assert(sizeof(struct DIap2CtxV2) == 36, "DIap2CtxV2");
#endif
#endif

#endif
