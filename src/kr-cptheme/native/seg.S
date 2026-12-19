@ SPDX-License-Identifier: GPL-3.0-or-later
@ Danpung DIP2 Micro-ABI v2 trampoline for KR libiap2session.so (Iap2ServerApp).
@ Each hook calls one DIap2OpsV2 entry once libDCarPlay.so publishes DAnchorV2.ctx; with
@ ctx == NULL the stock entry runs. The 0x5204 LaneGuidanceInformation span check always
@ runs inline (item_span.rs) before the OEM handler, bound or not.
@ The original-entry adapters have no PC-relative instruction in the replaced span.
#include "theme.h"
#include "item_span.h"
#if DP_SPAN_SUCCESS != 0
#error "lane_guidance_notify uses cbz for success"
#endif
#include "d_micro_abi_v2.h"
    .syntax unified
    .thumb
    .section .text.entry, "ax", %progbits

    .macro entry label
    .global \label
    .hidden \label
    .thumb_func
\label:
    .endm

    .macro ip_ctx reg, tmp
    adr.w   \reg, ip_footer
    ldr.w   \tmp, [\reg, #28]
    add     \reg, \tmp
    ldr.w   \reg, [\reg, #16]
    .endm

    .balign 4
    .global theme_table
    .hidden theme_table
theme_table:
    .rept T_COUNT
    .word 0
    .endr
    .ascii  "DIE1"
    .word   theme_original_features - theme_table
    .word   theme_original_group - theme_table
    .word   theme_original_value - theme_table

    entry theme_original_group
    push    {r3, r4, r5, lr}
    ldr     r4, [sp, #16]
    adr.w   r12, theme_table
    ldr     lr, [r12, #(T_GROUP_RESUME * 4)]
    add     lr, r12
    bx      lr

    entry theme_original_value
    push    {r0, r1, r2, r4, r5, lr}
    mov     r4, r3
    adr.w   r12, theme_table
    ldr     lr, [r12, #(T_VALUE_RESUME * 4)]
    add     lr, r12
    bx      lr

    entry theme_original_features
    push.w  {r0, r1, r2, r4, r5, r6, r7, r8, r9, r10, r11, lr}
    adr.w   r12, theme_table
    ldr     lr, [r12, #(T_FEATURES_RESUME * 4)]
    add     lr, r12
    bx      lr

@ group/value(id, kind, count, key, more@[sp]) -> ops(ctx, id, kind, count, key, more).
    .macro row_hook name, op, original
    entry \name
    push    {r4, lr}
    ip_ctx  r4, r12
    cbz     r4, 1f
    dmb     ish
    ldr     r12, [sp, #8]           @ more
    sub     sp, #8
    str     r3, [sp]                @ key
    str.w   r12, [sp, #4]
    mov     r3, r2
    mov     r2, r1
    mov     r1, r0
    mov     r0, r4
    ldr     r12, [r4, #\op]
    blx     r12
    add     sp, #8
    pop     {r4, pc}
1:  pop     {r4, lr}
    b.w     \original
    .endm
    row_hook theme_group, D_IAP2_OPS_GROUP_OFF, theme_original_group
    row_hook theme_value, D_IAP2_OPS_VALUE_OFF, theme_original_value

    entry theme_features
    ip_ctx  r3, r12
    cbz     r3, 1f
    dmb     ish
    mov     r12, r3
    mov     r3, r2
    mov     r2, r1
    mov     r1, r0
    mov     r0, r12
    ldr     r12, [r0, #D_IAP2_OPS_FEATURES_OFF]
    bx      r12
1:  b.w     theme_original_features

@ Dispatch row 0x4300 (link, session, params, len). Unbound: theme stays stock (S0).
    entry theme_notify
    push    {r4, lr}
    ip_ctx  r4, r12
    cbz     r4, 1f
    dmb     ish
    sub     sp, #8
    str     r3, [sp]
    mov     r3, r2
    mov     r2, r1
    mov     r1, r0
    mov     r0, r4
    ldr     r12, [r4, #D_IAP2_OPS_THEME_NOTIFY_OFF]
    blx     r12
    add     sp, #8
    pop     {r4, pc}
1:  movs    r0, #0
    pop     {r4, pc}

@ Dispatch row 0x5204 (link, session, params, signed len). A malformed span returns 0
@ before any OEM allocation or partial notify.
    entry lane_guidance_notify
    push    {r0-r3, r4, lr}
    sub     sp, #8
    mov     r0, r2
    mov     r1, r3
    mov     r2, sp
    bl      dp_validate_lane_guidance
    add     sp, #8
    mov     r4, r0
    pop     {r0-r3}
    cbz     r4, 1f
    movs    r0, #0
    pop     {r4, pc}
1:  ip_ctx  r4, r12
    cbz     r4, 2f
    dmb     ish
    sub     sp, #8
    str     r3, [sp]
    mov     r3, r2
    mov     r2, r1
    mov     r1, r0
    mov     r0, r4
    ldr     r12, [r4, #D_IAP2_OPS_LANE_GUIDANCE_OFF]
    blx     r12
    add     sp, #8
    pop     {r4, pc}
2:  adr.w   r4, theme_table
    ldr     r12, [r4, #(T_LANE_GUIDANCE_ORIG * 4)]
    add     r12, r4
    pop     {r4, lr}
    bx      r12

    .section .dp.footer, "a", %progbits
    .balign 8
    .global ip_footer
    .hidden ip_footer
ip_footer:
    .ascii  "DPTRMP02"
    .word   2, D_TARGET_IAP2_SESSION    @ D_MICRO_ABI_VERSION
    .ascii  THEME_BUILD_LABEL
    .word   theme_table - ip_footer
    .word   0                           @ anchor_rel_off: written by the native porter
