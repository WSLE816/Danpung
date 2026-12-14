@ SPDX-License-Identifier: GPL-3.0-or-later
@ Observers of original Core instructions (Micro-ABI v2). Only the optional SETUP
@ low-power offer below can select an alternative stock branch. The non-call
@ sites retain the OEM integer flags, volatile GP/VFP registers and stack alignment; the
@ anchor is loaded only inside link_save/link_restore (cp_link_emit). Each site emits one
@ DCarPlayLinkEventV2 {kind, args[0..2]} to DCarPlayOpsV2.link_event.

    entry cpc_stub_link_offer
    strd    r0, r1, [fp, #592]
    link_save
    movs    r0, #D_CP_LINK_OFFER
    mov     r1, fp                  @ session
    bl      cp_link_emit
    link_restore
    bx      lr

    entry cpc_stub_link_result
    link_save
    mov     r2, r0                  @ OEM result
    movs    r0, #D_CP_LINK_RESULT
    mov     r1, r5
    bl      cp_link_emit
    link_restore
    ldr     r2, [r5, #80]
    cbnz    r2, 1f
    add.w   lr, lr, #12
1:  bx      lr

@ Whole teardown before timer cancellation. Preserve the original MOVS flags.
    entry cpc_stub_link_timer_end
    link_save
    movs    r0, #D_CP_LINK_TIMER_END
    mov     r1, r5                  @ session
    bl      cp_link_emit
    link_restore
    ldr     r0, [r5, #124]
    movs    r4, #0
    bx      lr

    entry cpc_stub_link_begin
    str.w   fp, [sl]
    link_save
    movs    r0, #D_CP_LINK_BEGIN
    mov     r1, fp                  @ session
    bl      cp_link_emit
    link_restore
    bx      lr

    entry cpc_stub_link_bind
    link_save
    movs    r0, #D_CP_LINK_BIND
    mov     r1, r5                  @ session
    ldr     r2, [r4, #8]            @ screen
    bl      cp_link_emit
    link_restore
    ldr     r0, [r4, #8]
    add     r1, sp, #12
    bx      lr

    entry cpc_stub_link_final
    link_save
    mov     r1, r0
    movs    r0, #D_CP_LINK_FINAL
    bl      cp_link_emit
    link_restore
    mov     r4, r0
    cmp     r2, #30
    bx      lr

@ The first hook sees the HTTP connection before there is a session. All three replace
@ "bl SocketSetKeepAlive" and preserve its arguments and return value.
    .macro link_keep name, key, kind
    entry cpc_stub_link_\name
    push    {r4-r6, lr}
    mov     r5, \key
    adr.w   r4, cpc_table
    ldr     r12, [r4, #(T_LINK_KEEPALIVE * 4)]
    add     r12, r4
    blx     r12
    mov     r6, r0
    mov     r2, r0                  @ OEM result
    movs    r0, #\kind
    mov     r1, r5                  @ connection key
    bl      cp_link_emit
    mov     r0, r6
    pop     {r4-r6, pc}
    .endm
    link_keep ka_init, r4, D_CP_LINK_KA_INIT
    link_keep ka_active, sl, D_CP_LINK_KA_ACTIVE
    link_keep ka_idle, sl, D_CP_LINK_KA_IDLE

@ LP_SELECT extends the LP event at the initial SETUP only. args[2] points to
@ two caller-owned words {request, decline}, valid for the synchronous call.
@ No binding or an older DSO leaves decline zero. Keep the OEM 64-bit value
@ intact in r0/r1. Only the ORRS result selecting the optional beacon changes.
    .equ D_CP_LINK_LP_SELECT, (D_CP_LINK_LP | 0x80)
    entry cpc_stub_link_lp
    link_save
    sub     sp, #8
    ldr     r3, [sp, #(96 + 8 + 0x70)]
    str     r3, [sp]
    movs    r3, #0
    str     r3, [sp, #4]
    mov     r3, sp
    orr     r2, r0, r1
    movs    r0, #D_CP_LINK_LP_SELECT
    mov     r1, fp
    bl      cp_link_emit
    ldr     r7, [sp, #4]
    add     sp, #8
    link_restore
    cbnz    r7, 1f
    orrs.w  r7, r0, r1
    bx      lr
1:  movs    r7, #0
    bx      lr

    entry cpc_stub_link_disconnect
    link_save
    movs    r0, #D_CP_LINK_DISCONNECT
    mov     r1, r4                  @ r2 holds the OEM reason for SessionTearDown
    bl      cp_link_emit
    link_restore
    mov     r0, r4
    mov     r3, r1
    bx      lr

    entry cpc_stub_link_died
    link_save
    movs    r0, #D_CP_LINK_DIED
    mov     r1, r4
    mov.w   r2, #-1                 @ sessionDied server dispatch carries no socket errno
    bl      cp_link_emit
    link_restore
    mov     r0, r4
    ldr     r1, [r4, #72]
    bx      lr

    entry cpc_stub_link_teardown_in
    link_save
    mov     r1, r0
    movs    r0, #D_CP_LINK_TEARDOWN_IN
    bl      cp_link_emit
    link_restore
    mov     r1, r4
    movs    r2, #0
    bx      lr

    entry cpc_stub_link_teardown_out
    ldrb.w  r2, [sp, #120]          @ the OEM outDone result, never re-parse peer input
    link_save
    movs    r0, #D_CP_LINK_TEARDOWN_OUT
    mov     r1, r5
    bl      cp_link_emit
    link_restore
    bx      lr

    entry cpc_stub_link_rtsp
    str.w   r2, [r6, #544]
    link_save
    movs    r0, #D_CP_LINK_RTSP
    mov     r1, r6                  @ session
    mov     r2, r4                  @ request
    bl      cp_link_emit
    link_restore
    bx      lr

    entry cpc_stub_link_audio
    str.w   r3, [r6, #536]
    link_save
    movs    r0, #D_CP_LINK_AUDIO
    mov     r1, r6
    bl      cp_link_emit
    link_restore
    bx      lr

    entry cpc_stub_link_frame
    strd    r0, r1, [sp, #48]
    link_save
    movs    r0, #D_CP_LINK_FRAME
    mov     r1, r6                  @ screen
    mov     r2, r4                  @ delivered frame
    bl      cp_link_emit
    link_restore
    bx      lr

@ 60초 송신 무활동 만료, OEM 로그 비활성 분기의 하위 상태 워드 복원.
    entry cpc_stub_link_inactive
    link_save
    movs    r0, #D_CP_LINK_INACTIVE
    mov     r1, r6                  @ screen
    movs    r2, #0
    bl      cp_link_emit
    link_restore
    movw    r4, #0xe5be
    bx      lr

@ 동일 만료의 OEM 로그 활성 분기는 로그 호출 후 상위 상태 워드를 복원한다.
    entry cpc_stub_link_inactive_log
    link_save
    movs    r0, #D_CP_LINK_INACTIVE
    mov     r1, r6                  @ screen
    movs    r2, #1
    bl      cp_link_emit
    link_restore
    movt    r4, #0xffff
    bx      lr
