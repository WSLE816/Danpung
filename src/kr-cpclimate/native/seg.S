@ SPDX-License-Identifier: GPL-3.0-or-later
@ Danpung CarPlay Core Micro-ABI v2 trampoline for KR libCarPlayCore 320.17.10.
@ From CarPlay Ultra-Lite 1.0.0 native/seg.S (GPL-3.0-or-later), modified 2026-12-08 for
@ Danpung r2: every hook only reproduces the replaced OEM instructions and, when libDCarPlay.so
@ has published DAnchorV2.ctx, calls one DCarPlayOpsV2 entry with that ctx as first argument.
@ ctx == NULL keeps the stock path. nav_alloc always reserves the 72 B DCarPlayNavTailV2.
@ Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
#include "cpc.h"
#include "d_micro_abi_v2.h"

    .syntax unified
    .thumb
    .fpu neon
    .section .text.entry, "ax", %progbits

    .macro entry label
    .global \label
    .hidden \label
    .thumb_func
\label:
    .endm

@ anchor.ctx (Acquire pairs with dmb ish after the NULL check). Clobbers reg and tmp only.
    .macro cp_ctx reg, tmp
    adr.w   \reg, cp_footer
    ldr.w   \tmp, [\reg, #28]
    add     \reg, \tmp
    ldr.w   \reg, [\reg, #16]
    .endm

@ Mid-function sites keep OEM integer flags, GP and VFP caller-saved registers.
    .macro link_save
    push    {r0-r3, r12, lr}
    mrs     r12, apsr
    push    {r4, r12}
    vpush   {d0-d7}
    .endm
    .macro link_restore
    vpop    {d0-d7}
    pop     {r4, r12}
    msr     APSR_nzcvq, r12
    pop     {r0-r3, r12, lr}
    .endm

    .balign 4
    .global cpc_table
    .hidden cpc_table
cpc_table:
    .rept T_COUNT
    .word   0                       @ filled by the native porter: target - cpc_table
    .endr
    .ascii  "DCE1"
    .word   cpc_display_complete - cpc_table

@ _requestProcessInfo: b.w replaces "bl AirPlayCopyServerInfo".
    entry cpc_stub_info
    push    {r4, r5}
    mov     r5, r0                  @ session
    adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_ORIG_INFO * 4)]
    add     r3, r12
    blx     r3
    mov     r4, r0
    cbz     r0, 1f
    cp_ctx  r3, r12
    cbz     r3, 1f
    dmb     ish
    mov     r0, r3
    mov     r1, r4                  @ /info dictionary
    mov     r2, r5
    ldr     r3, [r0, #D_CP_OPS_INFO_OFF]
    blx     r3
1:  mov     r0, r4
    pop     {r4, r5}
    adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_RET_INFO * 4)]
    add     r3, r12
    bx      r3

@ SETUP: request [sp, #0x70], reply [sp, #0x58], session fp.
    entry cpc_stub_setup
    push    {r4, lr}
    cp_ctx  r4, r12
    cbz     r4, 1f
    dmb     ish
    mov     r0, r4
    ldr     r1, [sp, #(8 + 0x70)]
    ldr     r2, [sp, #(8 + 0x58)]
    mov     r3, fp
    ldr     r12, [r4, #D_CP_OPS_SETUP_OFF]
    blx     r12
1:  pop     {r4, lr}
    adr.w   r12, cpc_table
    ldr     r0, [r12, #(T_LOGCAT * 4)]
    add     r0, r12                 @ what the two replaced instructions computed
    ldr     r3, [r12, #(T_RET_SETUP * 4)]
    add     r3, r12
    bx      r3                      @ "ldr r3, [r0]"

@ Handled: next stream; not handled: DiPO's own unsupported path.
    entry cpc_stub_stream
    push    {r4, lr}
    cp_ctx  r4, r12
    movs    r0, #0
    cbz     r4, 1f
    dmb     ish
    sub     sp, #8
    str.w   sl, [sp]                @ stream type
    ldr     r3, [sp, #(16 + 0x58)]  @ reply
    mov     r0, r4
    mov     r1, fp                  @ session
    mov     r2, r7                  @ stream request
    ldr     r12, [r4, #D_CP_OPS_STREAM_OFF]
    blx     r12
    add     sp, #8
1:  pop     {r4, lr}
    adr.w   r12, cpc_table
    cbnz    r0, 2f
    ldr     r0, [r12, #(T_LOGCAT * 4)]
    add     r0, r12
    ldr     r3, [r12, #(T_RET_STREAM_STOCK * 4)]
    add     r3, r12
    bx      r3                      @ "ldr r6, [r0]"
2:  ldr     r3, [r12, #(T_RET_STREAM_DONE * 4)]
    add     r3, r12
    bx      r3

@ SetNightMode pins the session in r9 and night in r10. Preserve the OEM command call.
    entry cpc_stub_appearance
    push    {r0-r3, r4, lr}
    cp_ctx  r4, r12
    cbz     r4, 1f
    dmb     ish
    mov     r0, r4
    mov     r1, r9
    mov     r2, r10
    ldr     r12, [r4, #D_CP_OPS_APPEARANCE_CHANGED_OFF]
    blx     r12
1:  pop     {r0-r3, r4, lr}
    adr.w   r12, cpc_table
    push    {r4, lr}
    ldr     r4, [r12, #(T_SEND_COMMAND * 4)]
    add     r4, r12
    blx     r4
    pop     {r4, pc}

@ RECORD periodic worker (session r8) calls UpTicks: tail-call it for its exact 64-bit result.
    entry cpc_stub_appearance_tick
    push    {r4, lr}
    cp_ctx  r4, r12
    cbz     r4, 1f
    dmb     ish
    mov     r0, r4
    mov     r1, r8
    ldr     r12, [r4, #D_CP_OPS_APPEARANCE_TICK_OFF]
    blx     r12
1:  pop     {r4, lr}
    adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_UPTICKS * 4)]
    add     r3, r12
    bx      r3

@ SendCommand completion adapter libDCarPlay passes to the OEM. V039 _SendCommandCompletion
@ calls it at worker + 446; only at that return address does r6 own an HTTPMessage.
    entry cpc_display_complete
    adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_COMMAND_ON_QUEUE * 4)]
    add     r3, r12
    addw    r3, r3, #448
    cmp     lr, r3
    bne     1f
    cbz     r6, 1f
    ldr.w   r3, [r6, #1144]
    b       2f
1:  movs    r3, #0
2:  push    {r4, lr}
    cp_ctx  r4, r12
    cbz     r4, 3f
    dmb     ish
    sub     sp, #8
    str     r3, [sp]                @ http status
    mov     r3, r2                  @ context
    mov     r2, r1                  @ response
    mov     r1, r0                  @ status
    mov     r0, r4
    ldr     r12, [r4, #D_CP_OPS_DISPLAY_COMPLETE_OFF]
    blx     r12
    add     sp, #8
3:  pop     {r4, pc}

@ RTPJitterBufferInit: "calloc(count, 1504)" always reserves the zeroed jitter tail.
    entry cpc_stub_nav_alloc
    movw    r2, #1504
    cmp     r1, r2
    bne     1f
    umull   r1, r3, r0, r2
    cbnz    r3, 1f
    adds    r1, #D_CP_NAV_TAIL_BYTES
    bcs     1f
    movs    r0, #1
    adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_CALLOC * 4)]
    add     r3, r12
    bx      r3
1:  movs    r0, #0
    bx      lr

    entry cpc_stub_nav_initialized
    str.w   r0, [r9]                @ original init status
    cmp     r0, #0
    bne     2f
    link_save
    cp_ctx  r1, r12
    cbz     r1, 1f
    dmb     ish
    mov     r0, r1
    mov     r1, r6                  @ audio stream
    ldr     r12, [r0, #D_CP_OPS_NAV_INITIALIZED_OFF]
    blx     r12
1:  link_restore
2:  bx      lr

    entry cpc_stub_nav_begin
    link_save
    cp_ctx  r1, r12
    cbz     r1, 1f
    dmb     ish
    mov     r0, r1
    mov     r1, r4                  @ locked jitter object
    mov     r2, r5                  @ requested bytes
    ldr     r12, [r0, #D_CP_OPS_NAV_BEGIN_OFF]
    blx     r12
1:  link_restore
    ldrb.w  r3, [r4, #185]          @ original refill flag
    bx      lr

@ "bl pthread_cond_signal": the stock holds the q+24 mutex; jitter object r6.
    entry cpc_stub_nav_signal
    cp_ctx  r2, r3
    cbz     r2, 1f
    dmb     ish
    mov     r1, r0
    mov     r0, r2
    mov     r2, r6
    ldr     r12, [r0, #D_CP_OPS_NAV_SIGNAL_OFF]
    bx      r12
1:  adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_COND_SIGNAL * 4)]
    add     r3, r12
    bx      r3

@ "bl pthread_cond_wait(cond, mutex)": jitter object r5.
    entry cpc_stub_nav_wait
    cp_ctx  r2, r3
    cbz     r2, 1f
    dmb     ish
    mov     r3, r1
    mov     r1, r0
    mov     r0, r2
    mov     r2, r3
    mov     r3, r5
    ldr     r12, [r0, #D_CP_OPS_NAV_WAIT_OFF]
    bx      r12
1:  adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_COND_WAIT * 4)]
    add     r3, r12
    bx      r3

@ "bl memcpy(out, in, n)": jitter object r4 becomes the fifth argument.
    entry cpc_stub_nav_copy
    cp_ctx  r3, r12
    cbz     r3, 1f
    dmb     ish
    push    {r4, lr}
    mov     r12, r3
    mov     r3, r2
    mov     r2, r1
    mov     r1, r0
    mov     r0, r12
    ldr     r12, [r0, #D_CP_OPS_NAV_COPY_OFF]
    blx     r12
    pop     {r4, pc}
1:  adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_MEMCPY * 4)]
    add     r3, r12
    bx      r3

@ Shortfall: nonzero resumes after the OEM flag write (lr + 6), else the stock refill deadline.
    entry cpc_stub_nav_short
    link_save
    cp_ctx  r1, r12
    cbz     r1, 1f
    dmb     ish
    mov     r0, r1
    mov     r1, r4
    mov     r2, r5                  @ shortage in decoded frames
    mov     r3, r8                  @ first short timestamp
    ldr     r12, [r0, #D_CP_OPS_NAV_SHORT_OFF]
    blx     r12
    cbnz    r0, 2f
1:  ldrd    r2, r3, [sp, #80]       @ saved r2, r3
    strd    r2, r3, [r4, #176]
    b       3f
2:  ldr     r0, [sp, #92]           @ saved lr
    adds    r0, #6
    str     r0, [sp, #92]
3:  link_restore
    bx      lr

    entry cpc_stub_nav_reset
    link_save
    cp_ctx  r1, r12
    cbz     r1, 1f
    dmb     ish
    mov     r0, r1
    mov     r1, r4
    ldr     r12, [r0, #D_CP_OPS_NAV_RESET_OFF]
    blx     r12
1:  link_restore
    ldr.w   r3, [r4, #168]          @ original RTP clock read
    bx      lr

@ "bl free(pool)": jitter object r4.
    entry cpc_stub_nav_free
    cp_ctx  r2, r3
    cbz     r2, 1f
    dmb     ish
    mov     r1, r0
    mov     r0, r2
    mov     r2, r4
    ldr     r12, [r0, #D_CP_OPS_NAV_FREE_OFF]
    bx      r12
1:  adr.w   r12, cpc_table
    ldr     r3, [r12, #(T_FREE * 4)]
    add     r3, r12
    bx      r3

@ ProcessFrames header read: replaces "ldr r3, [sp, #72]; blx r4". Arguments are captured
@ before any push: OEM sp (deadlines at +48/+64, record at +248..308), screen r6, NetSocket r9.
    entry cpc_stub_screen_header
    ldr     r3, [sp, #72]           @ checked OEM header destination
    push    {r0, r1}
    cp_ctx  r12, r1
    pop     {r0, r1}
    cmp     r12, #0
    bne     1f
    bx      r4                      @ stock reader, return address unchanged
1:  dmb     ish
    push    {r4, lr}
    sub     sp, #8
    str     r3, [sp]
    add     r2, sp, #16             @ OEM sp
    mov     r3, r9
    mov     r1, r6
    mov     r0, r12
    ldr     r12, [r0, #D_CP_OPS_SCREEN_HEADER_OFF]
    blx     r12
    add     sp, #8
    pop     {r4, pc}

@ ProcessFrames body read: replaces "mov r2, r4; blx r5". r3 is the OEM-allocated body.
    entry cpc_stub_screen_body
    push    {r0, r1}
    cp_ctx  r12, r1
    pop     {r0, r1}
    cmp     r12, #0
    bne     1f
    mov     r2, r4
    bx      r5
1:  dmb     ish
    push    {r4, lr}
    sub     sp, #8
    str     r3, [sp]
    add     r2, sp, #16             @ OEM sp
    mov     r3, r9
    mov     r1, r6
    mov     r0, r12
    ldr     r12, [r0, #D_CP_OPS_SCREEN_BODY_OFF]
    blx     r12
    add     sp, #8
    pop     {r4, pc}

@ r0 = DCarPlayLinkEventV2.kind, r1..r3 = args[0..2]; args[3..14] are zero. The event is
@ built on an 8-byte aligned stack slot. Clobbers r0-r3, r12 like an ordinary call.
    entry cp_link_emit
    push    {r4, r5, r6, lr}
    cp_ctx  r4, r12
    cbz     r4, 1f
    dmb     ish
    mov     r5, sp
    sub     r6, r5, #64
    bic     r6, r6, #7
    mov     sp, r6
    stmia   r6!, {r0-r3}
    movs    r0, #0
    movs    r1, #0
    movs    r2, #0
    movs    r3, #0
    stmia   r6!, {r0-r3}
    stmia   r6!, {r0-r3}
    stmia   r6!, {r0-r3}
    mov     r0, r4
    mov     r1, sp
    ldr     r12, [r4, #D_CP_OPS_LINK_EVENT_OFF]
    blx     r12
    mov     sp, r5
1:  pop     {r4, r5, r6, pc}

#include "link_seg.inc"

    .section .dp.footer, "a", %progbits
    .balign 8
    .global cp_footer
    .hidden cp_footer
cp_footer:
    .ascii  "DPTRMP02"
    .word   2, D_TARGET_CARPLAY_CORE    @ D_MICRO_ABI_VERSION (2u is not an assembler literal)
    .ascii  CPC_BUILD_LABEL
    .word   cpc_table - cp_footer
    .word   0                       @ anchor_rel_off: written by the native porter
