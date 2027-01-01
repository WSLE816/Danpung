 
.ifndef DANPUNG_RAW_TAP
.set DANPUNG_RAW_TAP, 0
.endif
 
.macro load_session_high
    ldr.w r0, 1f
2:
    add r0, pc
    ldr r1, [r0]
    b.n 3f
    .align 2
1:
    .word danpung_session_high - (2b + 4)
3:
.endm

.if DANPUNG_RAW_TAP
/* Words in the free tail of the last RW page, after danpung_session_high. Zero at load. */
.equ RAW_ENABLED, 0
.equ RAW_STARTED, 4
.equ RAW_WI, 8                  /* written by the reader */
.equ RAW_RI, 12                 /* written by the thread */
.equ RAW_LOCK, 16
.equ RAW_LOST_RING, 20          /* written by the reader */
.equ RAW_LOST_WRITE, 24         /* written by the thread */
.equ RAW_RING, 28
.equ RAW_SLOT, 32
.equ RAW_PICKED, 36
.equ RAW_RECORDS, 40
.equ RAW_BYTES, 44
.equ RAW_TICK, 48
.equ RAW_LAST_CHECK, 52
.equ RAW_LAST_LEN, 56
.equ RAW_ERR, 60
.equ RAW_ROTATIONS, 64
.equ RAW_MASKED, 68
.equ RAW_KIND_OVER, 72
.equ RAW_FILE_BYTES, 76
.equ RAW_KINDS, 80              /* rows of key, count, first size */
.equ RAW_KIND_ROWS, 16
 
.equ RAW_TX, 272                /* HU->phone records stored */
.equ RAW_CTRL, 276             /* received channel-control records stored (danpung_raw_put, under the lock) */
.equ RAW_TX_LOST, 280          /* TX records dropped by a full ring or a busy slot */
.equ RAW_CTRL_LOST, 284        /* RX-control records dropped the same way */
.equ RAW_TX_OTHER, 288         /* outgoing messages outside the allow list: counted, never stored */
.equ RAW_EPOCH, 292            /* link counter, raised once per version request */
.equ RAW_F_TX, 0x10            /* high flag bits in the record header, free under LAR1 */
.equ RAW_F_STAGE_TX, 0x20      /* stage 1: send attempt, never delivery */
.equ RAW_F_STAGE_CTRL, 0x40    /* stage 2: received channel control */
.equ RAW_F_ENC, 0x80           /* outgoing record whose encrypt byte ([sp+4] at the BL) was set */
.equ RAW_SLOTS, 64
.equ RAW_HEADER, 24
.equ RAW_MAX_PAYLOAD, 4096
.equ RAW_SLOT_BYTES, RAW_HEADER + RAW_MAX_PAYLOAD
.equ RAW_FILE_CAP, 0x800000     /* 8 MiB, each of two files */
.equ RAW_LINE_PASSES, 300       /* an aaraw line every 30 s while recording */
.equ RAW_F_TRUNCATED, 1
.equ RAW_F_WITHHELD, 2
.equ RAW_F_RAW, 4
.equ RAW_F_MASKED, 8
.equ RAW_ST_MODE, 16            /* bionic ARM struct stat */
.equ RAW_ST_SIZE, 48
.equ RAW_ST_MTIME, 80
.equ RAW_O_TRUNC, 0x200
/* O_WRONLY | O_CREAT | O_APPEND | O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC */
.equ RAW_O_FLAGS, 0x88C41
.macro raw_state reg
    ldr.w \reg, 1f
2:
    add \reg, pc
    b.n 3f
    .align 2
1:
    .word danpung_raw_state - (2b + 4)
3:
.endm
.endif

/* anchor.ctx의 Release 게시와 짝을 이루는 ARMv7 Acquire. Thumb CBZ는
 * 낮은 레지스터만 허용하므로 검사할 때 저장해 둔 r4를 사용한다. */
.macro load_anchor_ctx reg
    ldr.w \reg, 1f
2:
    add \reg, pc
    ldr \reg, [\reg, #16]
    b.n 3f
    .balign 4
1:
    .word danpung_anchor - (2b + 4)
3:
.endm
.syntax unified
.arch armv7-a
.thumb
.text
.balign 8
.global danpung_nav_transport
.type danpung_nav_transport, %function
.thumb_func
danpung_nav_transport:
    push {r4, lr}
    load_anchor_ctx r4
    cbz r4, .Lstock_nav
    dmb ish
    sub sp, #48
    stmia sp, {r0-r3}
    add r2, sp, #56
    ldmia r2, {r0-r3}
    add r12, sp, #16
    stmia r12, {r0-r3}
    /* 0x8008은 원래 콜백과 END 이후의 세션 값을 사용한다. */
    adr.w r0, .Lhigh_address
    ldr r1, [r0]
    add r1, r0
    str r1, [sp, #32]
    ldr r2, [sp, #4]
    movw r0, #0x8006
    subs r2, r2, r0
    cmp r2, #1
    mov.w r0, #0
    bhi .Lreceiver_ready
    ldr r0, [sp]
    cbz r0, .Lreceiver_ready
    ldr r0, [r0, #0x2c]
.Lreceiver_ready:
    str r0, [sp, #44]
    mov r0, r4
    mov r1, sp
    ldr r12, [r4]
    blx r12
    add sp, #48
    pop {r4, pc}
.Lstock_nav:
    sub sp, #24
    str r1, [sp, #16]
    str r3, [sp, #20]
    ldr r4, [sp, #32]
    ldr r12, [sp, #36]
    str r4, [sp, #0]
    str r12, [sp, #4]
    ldr r4, [sp, #40]
    ldr r12, [sp, #44]
    str r4, [sp, #8]
    str r12, [sp, #12]
    bl .Loriginal_tail
.if DANPUNG_RAW_TAP
    /* Whatever the original refused, before the 0x8008 answer below changes it. */
    cmn.w r0, #253
    bne .Lstock_counted
    mov r4, r0
    ldr r0, [sp, #16]
    orr r0, r0, #0x10000
    ldr r1, [sp, #20]
    bl danpung_kind_note
    mov r0, r4
.Lstock_counted:
.endif
    /* Keep an unsupported forecast or full route from closing the navigation channel. */
    ldr r1, [sp, #16]
    movw r2, #0x8008
    subs r1, r1, r2
    cmp r1, #1
    bhi .Lstock_done
    cmn.w r0, #253
    bne .Lstock_done
    mov r4, r0
    load_session_high
    mov r0, r4
    cbz r1, .Lstock_done
    movs r0, #0
.Lstock_done:
    add sp, #24
    pop {r4, pc}
.size danpung_nav_transport, .-danpung_nav_transport

/* 두 16비트 분기가 Micro-ABI 호스트 표의 전부이다. runtime이 검증한
 * 4바이트에서 original(+0)과 emit(+2)의 Thumb 주소가 결정된다. */
.balign 4
.Lhost_table:
    b.n .Loriginal_packet
    b.n .Lhost_emit
.Loriginal_packet:
    push {r4, lr}
    mov r4, r0
    add r0, r4, #16
    ldmia r0, {r0-r3}
    push {r0-r3}
    ldmia r4, {r0-r3}
    bl .Loriginal_tail
.if DANPUNG_RAW_TAP
    cmn.w r0, #253
    bne .Lcounted
    mov r3, r0
    str r3, [sp]
    ldr r0, [r4, #4]
    orr r0, r0, #0x10000
    ldr r1, [r4, #12]
    bl danpung_kind_note
    ldr r0, [sp]
.Lcounted:
.endif
    add sp, #16
    pop {r4, pc}
.Loriginal_tail:
    adr.w r12, .Llegacy_address
    push {r3}
    ldr r3, [r12]
    add r12, r3
    pop {r3}
    bx r12
.balign 4
.Lhigh_address:
    .word danpung_session_high - .
.Llegacy_address:
    .word danpung_original_navbridge - .

/* emit(context, event, angle, number, text pointer, text length).
 * The range helper expects an initialized STLport string, including its
 * inline-buffer pointers. Use the same initializer as the existing bridge
 * for each 32-byte object, then destroy both after the callback.
 */
.align 2
.type danpung_emit, %function
.thumb_func
danpung_emit:
.Lhost_emit:
    push {r4-r7, lr}
    sub sp, #92
    mov r4, r0
    mov r5, r1
    mov r6, r2
    mov r7, r3
    add r0, sp, #16
    bl danpung_init_string
    add r0, sp, #48
    bl danpung_init_string
    add r0, sp, #16
    ldr r1, [sp, #112]
    ldr r2, [sp, #116]
    add r2, r1
    ldr r3, [r4, #24]
    blx r3
    add r0, sp, #48
    mov r1, r4
    mov r2, r4
    ldr r3, [r4, #24]
    blx r3
    add r0, sp, #48
    str r0, [sp]
    str r6, [sp, #4]
    str r7, [sp, #8]
    ldr r0, [r4, #44]
    add r1, sp, #16
    ldr r2, [r4, #4]
    mov r3, r5
    ldr r12, [r4, #16]
    blx r12
    add r0, sp, #48
    ldr r3, [r4, #28]
    blx r3
    add r0, sp, #16
    ldr r3, [r4, #28]
    blx r3
    add sp, #92
    pop {r4-r7, pc}
.size danpung_emit, .-danpung_emit

/* Tail-call the existing initializer through a relative Thumb address. */
.align 2
.type danpung_init_string, %function
.thumb_func
danpung_init_string:
    adr.w r3, .Lstring_init_address
    ldr.w r12, [r3]
    add r12, r3
    bx r12
.size danpung_init_string, .-danpung_init_string
.align 2
.Lstring_init_address:
    .word danpung_original_string_init - .

.align 2
/* Each external literal produces R_ARM_REL32 in the zero-linked feature. The
 * source chain and the on-device installer bind the same aanav_table roles. */
.macro call_plt symbol
    ldr.w r12, 1f
2:
    add r12, pc
    blx r12
    b.n 3f
    .align 2
1:
    .word \symbol - (2b + 4)
3:
.endm

.align 2
.type danpung_aa_request, %function
.thumb_func
danpung_aa_request:
    push {r4-r9, lr}
    sub sp, #20                /* 12 bytes outgoing args, 8-byte read buffer at sp+12. */
    mov r4, r0
    movs r5, #1
    movs r6, #6
    movs r7, #0
    adr.w r0, .Laa_path
    movw r1, #0x8800
    call_plt danpung_open_plt
    cmp r0, #0
    blt .Laa_fill
    mov r8, r0
    add r1, sp, #12
    movs r2, #8
    call_plt danpung_read_plt
    mov r9, r0
    mov r0, r8
    call_plt danpung_close_plt
    movs r7, #2
    cmp.w r9, #4
    bne .Laa_fill
    ldrb r0, [sp, #13]
    cmp r0, #46
    bne .Laa_fill
    ldrb r0, [sp, #15]
    cmp r0, #10
    bne .Laa_fill
    ldrb r0, [sp, #12]
    subs r0, #48
    ldrb r1, [sp, #14]
    subs r1, #48
    orr.w r2, r1, r0, lsl #8
    adr.w r3, .Laa_table
.Laa_scan:
    ldrh.w r12, [r3], #2
    cmp.w r12, #0
    beq .Laa_fill
    cmp r12, r2
    bne .Laa_scan
    mov r5, r0
    mov r6, r1
    movs r7, #1
.Laa_fill:
    movs r0, #0
    strb r0, [r4, #0]
    strb r0, [r4, #2]
    strb r0, [r4, #4]
    movs r0, #1
    strb r0, [r4, #1]          /* Message type 1, VERSION_REQUEST. */
    strb r5, [r4, #3]
    strb r6, [r4, #5]
    orr.w r2, r6, r5, lsl #8
    movw r3, #0x0501
    cmp r2, r3
    ite hs
    movhs r3, #1
    movlo r3, #0
    ldr.w r2, .Laa_high_offset
.Laa_high_pc:
    add r2, pc
    str r3, [r2]
    str r5, [sp]
    str r6, [sp, #4]
    str r7, [sp, #8]
    movs r0, #0                /* LOG_ID_MAIN */
    movs r1, #4                /* ANDROID_LOG_INFO */
    adr.w r2, .Laa_tag
    adr.w r3, .Laa_format
    call_plt danpung_log_plt
.if DANPUNG_RAW_TAP
    load_anchor_ctx r0
    cbz r0, .Llink_mark
    dmb ish
    ldr r12, [r0, #20]
    orr.w r3, r6, r5, lsl #8
    movs r0, #0
    movs r1, #0
    movs r2, #0
    blx r12
.Llink_mark:
    /* One new link: raise the epoch so the raw-tap counter line can separate sessions.
     * The raw files do not carry it per record (the 24-byte header has no room); the line does. */
    raw_state r2
    ldr r3, [r2, #RAW_EPOCH]
    adds r3, #1
    str r3, [r2, #RAW_EPOCH]
.endif
    mov r0, r5
    mov r1, r6
    add sp, #20
    pop {r4-r9, pc}
.size danpung_aa_request, .-danpung_aa_request
.align 2
.Laa_high_offset:
    .word danpung_session_high - (.Laa_high_pc + 4)
.Laa_table:
    .hword 0x0106, 0x0107, 0x0200, 0x0300, 0x0403, 0x0405, 0x0500, 0x0501, 0x0600, 0x0601, 0x0602, 0
.Laa_path:
    .asciz "/data/nemesis/danpung-control/aa_version"
.Laa_tag:
    .asciz "DanpungLane"
.Laa_format:
    .asciz "aaversion v=1 major=%d minor=%d file=%d"

.align 2
.type danpung_sink_default, %function
.thumb_func
danpung_sink_default:
.if DANPUNG_RAW_TAP
    orr r0, r7, #0x20000
    raw_state r1
    ldr r1, [r1, #RAW_LAST_LEN]
    bl danpung_kind_note
.endif
    push {r4, lr}
    load_anchor_ctx r4
    cbz r4, .Lsink_stock
    dmb ish
    load_session_high
    mov r0, r7
    ldr r12, [r4, #4]
    blx r12
    mov r7, r0
    b.n .Lsink_pop
.Lsink_stock:
    movw r0, #0x8015
    cmp r7, r0
    beq .Lsink_swallow
    subs r0, #1
    cmp r7, r0
    bne .Lsink_refuse
    load_session_high
    cbz r1, .Lsink_refuse
.Lsink_swallow:
    movs r7, #0
    b.n .Lsink_pop
.Lsink_refuse:
    mvn r7, #252
.Lsink_pop:
    pop {r4, lr}
.Lsink_return:
    ldr.w r12, .Lsink_return_offset
.Lsink_return_pc:
    add r12, pc
    bx r12
.size danpung_sink_default, .-danpung_sink_default
.align 2
.Lsink_return_offset:
    .word danpung_sink_continue - (.Lsink_return_pc + 4)

.if DANPUNG_RAW_TAP
 
.align 2
/* The source builder and the device porter both match the call sites
 * inside their named caller and verify the original callee. Never change
 * an AudioTrack write, decoder flag, timestamp, byte count or return code.
 * The caller's stack is restored before entering the original method. */
.macro av_tail symbol
    pop.w {r0-r4, lr}
    ldr.w r12, 1f
2:
    add r12, pc
    bx r12
    .balign 4
1:
    .word \symbol - (2b + 4)
.endm

.macro av_begin mask=1
    push {r0-r4, lr}
    load_anchor_ctx r4
    cbz r4, 9f
    dmb ish
    ldr r12, [r4, #24]
    /* Inactive includes a phone that never requested sync. Skip all four
     * callbacks before reading an OEM frame or walking the player chain.
     * Rust rechecks the atomic, generation and gate inside the callback. */
    ldr r4, [r4, #32]
    ldrb r4, [r4]
    tst r4, #\mask
    beq 9f
.endm

.balign 4
.type danpung_video_input, %function
.thumb_func
danpung_video_input:
    av_begin
    mov r1, r0
    movs r0, #0
    add r2, sp, #24                /* codec timestamp from queueInputBuffer */
    ldr r3, [sp, #(24 + 36)]       /* VideoFrame with the original AA PTS */
    blx r12
9:
    av_tail danpung_video_queue
.size danpung_video_input, .-danpung_video_input

.type danpung_video_output, %function
.thumb_func
danpung_video_output:
    av_begin
    cmp r2, #1
    bne 9f
    mov r1, r0
    movs r0, #1
    add r2, sp, #(24 + 32)         /* GalBufferInfo.presentationTimeUs */
    ldr r3, .Lvideo_wait
.Lvideo_wait_pc:
    add r3, pc
    blx r12
9:
    av_tail danpung_video_release
.Lvideo_wait:
    .word danpung_usleep_plt - (.Lvideo_wait_pc + 4)
.size danpung_video_output, .-danpung_video_output

/* Each player is read on its own worker. A voice callback borrows the
 * same AudioTrack as the OEM write, plus the player and the byte count.
 * Only the PCM/AAC music paths may submit a playback timestamp. */
.macro media_track thread, expected, voice
    av_begin (1 | \voice)
    .ifc \thread,r4
    ldr r1, [sp, #16]              /* caller's r4 saved before loading ctx */
    ldr r1, [r1, #24]
    .else
    ldr r1, [\thread, #24]
    .endif
    cbz r1, 9f
    mov r2, r1
    ldr r1, [r1, #16]
    cbz r1, 9f
    ldrb r1, [r1, #12]
    cmp r1, #(\expected + 1)
    bne 8f
    tst r4, #\voice
    beq 9f
    mov r1, r0
    movs r0, #(\expected + 1)
    ldr r3, [sp, #8]
    blx r12
    b 9f
8:
    cmp r1, #\expected
    bne 9f
    tst r4, #1
    beq 9f
    mov r1, r0
    movs r0, #\expected
.endm

.type danpung_aac_output, %function
.thumb_func
danpung_aac_output:
    media_track r6, 20, 4
    add r2, sp, #(24 + 88)         /* decoded audio PTS, never video input time */
    ldr r3, [sp, #(24 + 36)]
    blx r12
9:
    av_tail danpung_track_write_plt
.size danpung_aac_output, .-danpung_aac_output

.type danpung_pcm_output, %function
.thumb_func
danpung_pcm_output:
    media_track r4, 4, 2
    mov r2, r3                     /* AudioBuffer begins with the phone PTS */
    blx r12
9:
    av_tail danpung_track_write_plt
.size danpung_pcm_output, .-danpung_pcm_output

.type danpung_route_tap, %function
.thumb_func
danpung_route_tap:
    push.w {r0-r2, r4-r10, lr}
    sub sp, #12                /* timespec, then the ms value. 56 bytes in all. */
    mov r8, r1
    /* The same loads as routeMessage, each with its check. */
    ldrb r3, [r0, r1]
    cmp r3, #255
    beq .Ltap_out
    adds r3, #64
    ldr.w r3, [r0, r3, lsl #2]
    cmp r3, #0
    beq .Ltap_out
    ldr r4, [r2, #4]
    cmp r4, #0
    beq .Ltap_out
    ldr r5, [r4]
    cmp r5, #0
    beq .Ltap_out
    ldr r0, [r4, #8]
    ldr r1, [r4, #12]
    subs r6, r1, r0
    cmp r6, #2
    blt .Ltap_out
    adds r5, r5, r0
    ldrb r0, [r5, #0]
    ldrb r1, [r5, #1]
    orr.w r7, r1, r0, lsl #8
    /* Types 0 and 1 outside channel 0 are media frames: nothing more is done for them. */
    cmp r7, #2
    bhs .Ltap_keep
    cmp.w r8, #0
    bne .Ltap_out
.Ltap_keep:
    adds r5, #2
    subs r6, #2
    /* Protocol controls are handled even when raw recording is disabled.
     * Type 0/1 media frames never reach this point on media channels. */
    mov r10, r3
    cmp.w r7, #0x8000
    blo .Ltap_control_done
    load_anchor_ctx r4
    cmp r4, #0
    beq.w .Ltap_control_done
    dmb ish
    ldrb r0, [r10, #12]
    cmp r0, #3
    bne .Ltap_regular
    /* Only a new, explicitly advertised subscription on the active sensor
     * channel can be consumed. The original endpoint owns all other types. */
    movw r2, #0x8001
    cmp r7, r2
    bne .Ltap_control_done
    ldrb r0, [r10, #4]
    cmp r0, #1
    bne .Ltap_control_done
    ldrb r0, [r10, #5]
    cmp r0, r8
    bne .Ltap_control_done
    ldr r1, [sp, #12]        /* current MessageRouter */
    ldr r2, [r10, #8]
    cmp r2, r1
    bne .Ltap_control_done
    mov r2, r5
    mov r3, r6
    ldr r12, [r4, #28]
    blx r12
    cmp r0, #1
    bne .Ltap_control_done
    add sp, #12
    pop.w {r0-r2, r4-r10, lr}
    movs r0, #0
    bx lr
.Ltap_regular:
    load_session_high
    ldrb r0, [r10, #12]
    orr.w r0, r0, r1, lsl #8
    mov r1, r7
    mov r2, r5
    mov r3, r6
    ldr r12, [r4, #20]
    blx r12
.Ltap_control_done:
    mov r3, r10
    mov.w r9, #0
    /* Even a malformed forecast/route may include a private authorization
     * or encoded track. Keep only its length in LAR, even with logging on. */
    ldrb r0, [r3, #12]
    cmp r0, #23            /* Radio search text is never logged. */
    it eq
    orreq r9, r9, #RAW_F_WITHHELD
    cmp r0, #9
    bne .Ltap_not_route
    movw r0, #0x8008
    sub.w r0, r7, r0
    cmp r0, #1
    it ls
    orrls r9, r9, #RAW_F_WITHHELD
.Ltap_not_route:
    ldrb r0, [r3, #16]
    cbz r0, .Ltap_cooked
    orr r9, r9, #RAW_F_RAW
.Ltap_cooked:
    /* The phone status endpoint carries caller numbers: its length goes in, its bytes never do. */
    ldr r0, [r3]
    cmp r0, #0
    beq .Ltap_not_phone
    ldr r0, [r0, #20]
    ldr.w r1, .Ltap_phone_offset
.Ltap_phone_pc:
    add r1, pc
    cmp r0, r1
    it eq
    orreq r9, r9, #RAW_F_WITHHELD
.Ltap_not_phone:
    /* TLS handshake on channel 0: certificates. Same treatment. */
    cmp.w r8, #0
    bne .Ltap_classified
    cmp r7, #3
    it eq
    orreq r9, r9, #RAW_F_WITHHELD
.Ltap_classified:
    raw_state r4
    str r6, [r4, #RAW_LAST_LEN]
    ldr r0, [r4, #RAW_ENABLED]
    cmp r0, #0
    bne .Ltap_record
    ldr r0, [r4, #RAW_STARTED]
    cmp r0, #0
    bne .Ltap_out
    bl danpung_raw_start
    b .Ltap_out
.Ltap_record:
    /* A second reader, if a link ever overlaps, drops instead of waiting. */
1:
    ldrex r0, [r4, #RAW_LOCK]
    cmp r0, #0
    bne .Ltap_busy
    movs r1, #1
    strex r0, r1, [r4, #RAW_LOCK]
    cmp r0, #0
    bne 1b
    dmb ish
    ldr r0, [r4, #RAW_WI]
    ldr r1, [r4, #RAW_RI]
    subs r1, r0, r1
    cmp r1, #RAW_SLOTS
    bhs .Ltap_full
    movs r0, #0
    str r0, [sp]
    str r0, [sp, #4]
    movs r0, #1                /* CLOCK_MONOTONIC */
    mov r1, sp
    call_plt danpung_clock_gettime_plt
    ldr r0, [sp]
    movw r1, #1000
    mul r0, r1, r0
    ldr r1, [sp, #4]
    movw r2, #0xDE83
    movt r2, #0x431B
    umull r2, r3, r1, r2       /* nanoseconds / 1000000 */
    add.w r0, r0, r3, lsr #18
    str r0, [sp, #8]
    ldr r1, [r4, #RAW_WI]
    and r0, r1, #(RAW_SLOTS - 1)
    movw r2, #RAW_SLOT_BYTES
    mul r0, r2, r0
    ldr r2, [r4, #RAW_RING]
    add.w r10, r2, r0
    movw r0, #0x414C           /* "LAR1" */
    movt r0, #0x3152
    str.w r0, [r10, #0]
    ldr r0, [sp, #8]
    str.w r0, [r10, #4]
    movs r0, #0
    str.w r0, [r10, #8]
    str.w r6, [r10, #12]
    mov r2, r6
    tst r9, #RAW_F_WITHHELD
    beq .Ltap_size
    movs r2, #0
    b .Ltap_header
.Ltap_size:
    cmp.w r2, #RAW_MAX_PAYLOAD
    bls .Ltap_header
    mov.w r2, #RAW_MAX_PAYLOAD
    orr r9, r9, #RAW_F_TRUNCATED
.Ltap_header:
    strh.w r2, [r10, #16]
    strh.w r7, [r10, #18]
    strb.w r8, [r10, #20]
    strb.w r9, [r10, #21]
    strh.w r1, [r10, #22]      /* low bits of the record number */
    cbz r2, .Ltap_publish
    add.w r0, r10, #RAW_HEADER
    mov r1, r5
    call_plt danpung_memcpy_plt
.Ltap_publish:
    dmb ish
    ldr r0, [r4, #RAW_WI]
    adds r0, #1
    str r0, [r4, #RAW_WI]
    b .Ltap_unlock
.Ltap_full:
    ldr r0, [r4, #RAW_LOST_RING]
    adds r0, #1
    str r0, [r4, #RAW_LOST_RING]
.Ltap_unlock:
    dmb ish
    movs r0, #0
    str r0, [r4, #RAW_LOCK]
    b .Ltap_out
.Ltap_busy:
    clrex
    ldr r0, [r4, #RAW_LOST_RING]
    adds r0, #1
    str r0, [r4, #RAW_LOST_RING]
.Ltap_out:
    add sp, #12
    pop.w {r0-r2, r4-r10, lr}
    ldr.w r12, .Ltap_route_offset
.Ltap_route_pc:
    add r12, pc
    bx r12
.size danpung_route_tap, .-danpung_route_tap
.align 2
.Ltap_phone_offset:
    .word danpung_phone_status_route - (.Ltap_phone_pc + 4)
.Ltap_route_offset:
    .word danpung_route_original - (.Ltap_route_pc + 4)

.align 2
.type danpung_raw_start, %function
.thumb_func
danpung_raw_start:
    push {r5-r7, lr}
    sub sp, #120
    movs r0, #0
    str r0, [sp]
    str r0, [sp, #4]
    movs r0, #1
    mov r1, sp
    call_plt danpung_clock_gettime_plt
    ldr r0, [sp]
    movw r1, #1000
    mul r5, r1, r0
    orr r5, r5, #1             /* 0 means never */
    ldr r0, [r4, #RAW_LAST_CHECK]
    cbz r0, .Lstart_check
    subs r0, r5, r0
    cmp.w r0, #1000
    blo .Lstart_out
.Lstart_check:
    str r5, [r4, #RAW_LAST_CHECK]
    adr.w r0, .Lraw_flag
    mov r1, sp
    call_plt danpung_stat_plt
    cmp r0, #0
    bne .Lstart_out
    ldr r0, [sp, #RAW_ST_MODE]
    and r0, r0, #0xF000
    cmp.w r0, #0x8000
    bne .Lstart_out
    ldr r0, [r4, #RAW_RING]
    cbnz r0, .Lstart_thread
    movw r0, #:lower16:(RAW_SLOTS * RAW_SLOT_BYTES)
    movt r0, #:upper16:(RAW_SLOTS * RAW_SLOT_BYTES)
    call_plt danpung_malloc_plt
    cmp r0, #0
    beq .Lstart_out
    str r0, [r4, #RAW_RING]
.Lstart_thread:
    mov r0, sp
    movs r1, #0
    ldr.w r2, .Lstart_thread_offset
.Lstart_thread_pc:
    add r2, pc
    orr r2, r2, #1
    movs r3, #0
    call_plt danpung_pthread_create_plt
    cmp r0, #0
    bne .Lstart_out
    movs r0, #1
    str r0, [r4, #RAW_STARTED]
.Lstart_out:
    add sp, #120
    pop {r5-r7, pc}
.size danpung_raw_start, .-danpung_raw_start
.align 2
.Lstart_thread_offset:
    .word danpung_raw_thread - (.Lstart_thread_pc + 4)

.align 2
.type danpung_raw_thread, %function
.thumb_func
danpung_raw_thread:
.Lraw_thread_loop:             /* named: call_plt defines 1: on its literal, so 1b here would bind to that word */
    bl danpung_raw_pump
    movw r0, #0x86A0           /* 100 ms */
    movt r0, #1
    call_plt danpung_usleep_plt
    b .Lraw_thread_loop
.size danpung_raw_thread, .-danpung_raw_thread

/* One pass. The flag decides for this pass, and the file is opened and closed inside it, as Java
 * does for its own log: a save that moves the file away after removing the flag and waiting one
 * pass has it to itself. */
.align 2
.type danpung_raw_pump, %function
.thumb_func
danpung_raw_pump:
    push.w {r4-r11, lr}
    sub sp, #172               /* 14 words for the log line, stat buffer at sp+64; 36 + 172 keeps SP 8-aligned */
    raw_state r4
    adr.w r0, .Lraw_flag
    add r1, sp, #64
    call_plt danpung_stat_plt
    movs r5, #0
    cbnz r0, .Lpump_flagged
    ldr r0, [sp, #(64 + RAW_ST_MODE)]
    and r0, r0, #0xF000
    cmp.w r0, #0x8000
    it eq
    moveq r5, #1
.Lpump_flagged:
    ldr.w r11, [r4, #RAW_ENABLED]
    str r5, [r4, #RAW_ENABLED]
    dmb ish
    eor r11, r11, r5           /* the state changed: the line goes out now */
    ldr r7, [r4, #RAW_RI]
    ldr.w r8, [r4, #RAW_WI]
    dmb ish
    mov.w r9, #-1
    cmp r7, r8
    beq .Lpump_tail
    cbz r5, .Lpump_loop
    movs r0, #0
    bl danpung_raw_open
    mov r9, r0
.Lpump_loop:
    cmp r7, r8
    beq .Lpump_done
    and r0, r7, #(RAW_SLOTS - 1)
    movw r1, #RAW_SLOT_BYTES
    mul r0, r1, r0
    ldr r1, [r4, #RAW_RING]
    add.w r10, r1, r0
    cmp.w r9, #0
    blt .Lpump_lost
    ldrh.w r6, [r10, #16]
    adds r6, #RAW_HEADER
    ldr r0, [r4, #RAW_FILE_BYTES]
    adds r0, r0, r6
    cmp.w r0, #RAW_FILE_CAP
    bls .Lpump_fits
    mov r0, r9
    call_plt danpung_close_plt
    ldr r0, [r4, #RAW_SLOT]
    eor r0, r0, #1
    str r0, [r4, #RAW_SLOT]
    ldr r0, [r4, #RAW_ROTATIONS]
    adds r0, #1
    str r0, [r4, #RAW_ROTATIONS]
    mov.w r0, #RAW_O_TRUNC
    bl danpung_raw_open
    mov r9, r0
    cmp.w r9, #0
    blt .Lpump_lost
.Lpump_fits:
    ldrh.w r1, [r10, #16]
    cbz r1, .Lpump_masked
    add.w r0, r10, #RAW_HEADER
    bl danpung_raw_mask
    cbz r0, .Lpump_masked
    ldrb.w r1, [r10, #21]
    orr r1, r1, #RAW_F_MASKED
    strb.w r1, [r10, #21]
    ldr r0, [r4, #RAW_MASKED]
    adds r0, #1
    str r0, [r4, #RAW_MASKED]
.Lpump_masked:
    ldr r0, [r4, #RAW_LOST_RING]
    ldr r1, [r4, #RAW_LOST_WRITE]
    adds r0, r0, r1
    str.w r0, [r10, #8]
    mov r0, r9
    mov r1, r10
    mov r2, r6
    call_plt danpung_write_plt
    cmp r0, r6
    beq .Lpump_written
    cmp r0, #0
    bge .Lpump_lost
    bl danpung_raw_errno
.Lpump_lost:
    ldr r0, [r4, #RAW_LOST_WRITE]
    adds r0, #1
    str r0, [r4, #RAW_LOST_WRITE]
    b .Lpump_next
.Lpump_written:
    ldr r0, [r4, #RAW_RECORDS]
    adds r0, #1
    str r0, [r4, #RAW_RECORDS]
    ldr r0, [r4, #RAW_BYTES]
    adds r0, r0, r6
    str r0, [r4, #RAW_BYTES]
    ldr r0, [r4, #RAW_FILE_BYTES]
    adds r0, r0, r6
    str r0, [r4, #RAW_FILE_BYTES]
.Lpump_next:
    adds r7, #1
    dmb ish
    str r7, [r4, #RAW_RI]
    b .Lpump_loop
.Lpump_done:
    cmp.w r9, #0
    blt .Lpump_tail
    mov r0, r9
    call_plt danpung_close_plt
.Lpump_tail:
    ldr r0, [r4, #RAW_TICK]
    adds r0, #1
    cmp.w r11, #0
    bne .Lpump_line
    cmp.w r0, #RAW_LINE_PASSES
    bhs .Lpump_due
    str r0, [r4, #RAW_TICK]
    b .Lpump_return
.Lpump_due:
    cbz r5, .Lpump_quiet
.Lpump_line:
    str r5, [sp]
    ldr r0, [r4, #RAW_SLOT]
    str r0, [sp, #4]
    ldr r0, [r4, #RAW_RECORDS]
    str r0, [sp, #8]
    ldr r0, [r4, #RAW_BYTES]
    str r0, [sp, #12]
    ldr r0, [r4, #RAW_LOST_RING]
    ldr r1, [r4, #RAW_LOST_WRITE]
    adds r0, r0, r1
    str r0, [sp, #16]
    ldr r0, [r4, #RAW_ERR]
    str r0, [sp, #20]
    ldr r0, [r4, #RAW_ROTATIONS]
    str r0, [sp, #24]
    ldr r0, [r4, #RAW_MASKED]
    str r0, [sp, #28]
    ldr r0, [r4, #RAW_TX]
    str r0, [sp, #32]
    ldr r0, [r4, #RAW_CTRL]
    str r0, [sp, #36]
    ldr r0, [r4, #RAW_TX_LOST]
    str r0, [sp, #40]
    ldr r0, [r4, #RAW_CTRL_LOST]
    str r0, [sp, #44]
    ldr r0, [r4, #RAW_TX_OTHER]
    str r0, [sp, #48]
    ldr r0, [r4, #RAW_EPOCH]
    str r0, [sp, #52]
    movs r0, #0
    movs r1, #4
    adr.w r2, .Laa_tag
    adr.w r3, .Lraw_format
    call_plt danpung_log_plt
.Lpump_quiet:
    movs r0, #0
    str r0, [r4, #RAW_TICK]
.Lpump_return:
    add sp, #172
    pop.w {r4-r11, pc}
.size danpung_raw_pump, .-danpung_raw_pump

.align 2
.type danpung_raw_errno, %function
.thumb_func
danpung_raw_errno:
    push {r3, lr}
    call_plt danpung_errno_plt
    ldr r0, [r0]
    str r0, [r4, #RAW_ERR]
    pop {r3, pc}
.size danpung_raw_errno, .-danpung_raw_errno

.align 2
.type danpung_raw_open, %function
.thumb_func
danpung_raw_open:
    push {r5-r7, lr}
    sub sp, #112
    mov r7, r0
    ldr r0, [r4, #RAW_PICKED]
    cbnz r0, .Lopen_try
    adr.w r0, .Lraw_path0
    mov r1, sp
    call_plt danpung_stat_plt
    movs r5, #0
    cbnz r0, .Lopen_second
    ldr r5, [sp, #RAW_ST_MTIME]
.Lopen_second:
    adr.w r0, .Lraw_path1
    mov r1, sp
    call_plt danpung_stat_plt
    movs r6, #0
    cbnz r0, .Lopen_pick
    ldr r6, [sp, #RAW_ST_MTIME]
.Lopen_pick:
    movs r0, #0
    cmp r6, r5
    it gt
    movgt r0, #1
    str r0, [r4, #RAW_SLOT]
    movs r0, #1
    str r0, [r4, #RAW_PICKED]
.Lopen_try:
    ldr r0, [r4, #RAW_SLOT]
    cbnz r0, .Lopen_path1
    adr.w r0, .Lraw_path0
    b .Lopen_flags
.Lopen_path1:
    adr.w r0, .Lraw_path1
.Lopen_flags:
    movw r1, #:lower16:RAW_O_FLAGS
    movt r1, #:upper16:RAW_O_FLAGS
    orrs r1, r7
    mov.w r2, #0x180           /* 0600 */
    call_plt danpung_open_plt
    cmp r0, #0
    bge .Lopen_ok
    bl danpung_raw_errno
    b .Lopen_failed
.Lopen_ok:
    mov r5, r0
    mov r1, sp
    call_plt danpung_fstat_plt
    cmp r0, #0
    bne .Lopen_bad
    ldr r0, [sp, #RAW_ST_MODE]
    and r0, r0, #0xF000
    cmp.w r0, #0x8000
    bne .Lopen_bad
    ldr r0, [sp, #(RAW_ST_SIZE + 4)]
    cbnz r0, .Lopen_full
    ldr r0, [sp, #RAW_ST_SIZE]
    cmp.w r0, #RAW_FILE_CAP
    bhs .Lopen_full
    str r0, [r4, #RAW_FILE_BYTES]
    mov r0, r5
    b .Lopen_return
.Lopen_full:
    cbnz r7, .Lopen_bad
    mov r0, r5
    call_plt danpung_close_plt
    ldr r0, [r4, #RAW_SLOT]
    eor r0, r0, #1
    str r0, [r4, #RAW_SLOT]
    ldr r0, [r4, #RAW_ROTATIONS]
    adds r0, #1
    str r0, [r4, #RAW_ROTATIONS]
    mov.w r7, #RAW_O_TRUNC
    b .Lopen_try
.Lopen_bad:
    mov r0, r5
    call_plt danpung_close_plt
    movs r0, #22               /* EINVAL: not a usable file */
    str r0, [r4, #RAW_ERR]
.Lopen_failed:
    mov.w r0, #-1
.Lopen_return:
    add sp, #112
    pop {r5-r7, pc}
.size danpung_raw_open, .-danpung_raw_open

.align 2
.type danpung_raw_mask, %function
.thumb_func
danpung_raw_mask:
    push {r4-r7, lr}
    mov r4, r0
    mov r5, r1
    movs r6, #0
    movs r2, #0
.Lmac_at:
    add.w r3, r2, #17
    cmp r3, r5
    bhi .Lrun_begin
    add.w r3, r4, r2
    movs r7, #0
.Lmac_byte:
    ldrb r0, [r3, r7]
    movw r1, #0x4924           /* bits 2, 5, 8, 11, 14: the separators */
    lsrs r1, r7
    lsls r1, r1, #31
    bpl .Lmac_digit
    cmp r0, #58
    beq .Lmac_good
    cmp r0, #45
    beq .Lmac_good
    b .Lmac_miss
.Lmac_digit:
    sub.w r1, r0, #48
    cmp r1, #10
    blo .Lmac_good
    orr r1, r0, #32
    subs r1, #97
    cmp r1, #6
    bhs .Lmac_miss
.Lmac_good:
    adds r7, #1
    cmp r7, #17
    bne .Lmac_byte
    /* A whole address: blank its digits. */
    movs r7, #0
.Lmac_blank:
    movw r1, #0x4924
    lsrs r1, r7
    lsls r1, r1, #31
    bmi .Lmac_skip
    movs r0, #35
    strb r0, [r3, r7]
.Lmac_skip:
    adds r7, #1
    cmp r7, #17
    bne .Lmac_blank
    movs r6, #8
    adds r2, #17
    b .Lmac_at
.Lmac_miss:
    adds r2, #1
    b .Lmac_at
.Lrun_begin:
    movs r2, #0                /* i */
    movs r3, #0                /* digits in the current run */
.Lrun_byte:
    cmp r2, r5
    bhs .Lrun_end
    ldrb r0, [r4, r2]
    subs r0, #48
    cmp r0, #10
    bhs .Lrun_end
    adds r3, #1
    adds r2, #1
    b .Lrun_byte
.Lrun_end:
    cmp r3, #9
    blo .Lrun_next
    subs r1, r2, r3
    movs r0, #35
.Lrun_blank:
    strb r0, [r4, r1]
    adds r1, #1
    cmp r1, r2
    bne .Lrun_blank
    movs r6, #8
.Lrun_next:
    movs r3, #0
    adds r2, #1
    cmp r2, r5
    blo .Lrun_byte
    mov r0, r6
    pop {r4-r7, pc}
.size danpung_raw_mask, .-danpung_raw_mask

.align 2
.type danpung_kind_note, %function
.thumb_func
danpung_kind_note:
    push {r4-r6, lr}
    sub sp, #16
    raw_state r4
    add.w r5, r4, #RAW_KINDS
    movs r3, #0
.Lkind_find:
    cmp r3, #RAW_KIND_ROWS
    beq .Lkind_over
    ldr r2, [r5]
    cmp r2, r0
    beq .Lkind_hit
    cbz r2, .Lkind_new
    adds r5, #12
    adds r3, #1
    b .Lkind_find
.Lkind_new:
    str r0, [r5]
    str r1, [r5, #8]
.Lkind_hit:
    ldr r2, [r5, #4]
    adds r2, #1
    str r2, [r5, #4]
    subs r3, r2, #1
    tst r3, r2
    bne .Lkind_out
    lsrs r3, r0, #16
    str r3, [sp]
    uxth r0, r0
    str r0, [sp, #4]
    str r2, [sp, #8]
    ldr r0, [r5, #8]
    str r0, [sp, #12]
    movs r0, #0
    movs r1, #4
    adr.w r2, .Laa_tag
    adr.w r3, .Lkind_format
    call_plt danpung_log_plt
    b .Lkind_out
.Lkind_over:
    ldr r0, [r4, #RAW_KIND_OVER]
    adds r0, #1
    str r0, [r4, #RAW_KIND_OVER]
.Lkind_out:
    add sp, #16
    pop {r4-r6, pc}
.size danpung_kind_note, .-danpung_kind_note

.align 2
.type danpung_raw_put, %function
.thumb_func
danpung_raw_put:
    push {r4-r10, lr}
    sub sp, #16                /* timespec, then the ms value; 32 + 16 keeps SP 8-aligned */
    mov r4, r0                 /* state */
    mov r5, r1                 /* data */
    mov r6, r2                 /* length */
    mov r7, r3                 /* meta */
.Lput_lock:
    ldrex r0, [r4, #RAW_LOCK]
    cmp r0, #0
    bne .Lput_busy
    movs r1, #1
    strex r0, r1, [r4, #RAW_LOCK]
    cmp r0, #0
    bne .Lput_lock
    dmb ish
    ldr r0, [r4, #RAW_WI]
    ldr r1, [r4, #RAW_RI]
    subs r1, r0, r1
    cmp r1, #RAW_SLOTS
    bhs .Lput_full
    movs r0, #0
    str r0, [sp]
    str r0, [sp, #4]
    movs r0, #1                /* CLOCK_MONOTONIC */
    mov r1, sp
    call_plt danpung_clock_gettime_plt
    ldr r0, [sp]
    movw r1, #1000
    mul r0, r1, r0
    ldr r1, [sp, #4]
    movw r2, #0xDE83
    movt r2, #0x431B
    umull r2, r3, r1, r2       /* nanoseconds / 1000000 */
    add.w r0, r0, r3, lsr #18
    str r0, [sp, #8]
    ldr r1, [r4, #RAW_WI]
    and r0, r1, #(RAW_SLOTS - 1)
    movw r2, #RAW_SLOT_BYTES
    mul r0, r2, r0
    ldr r2, [r4, #RAW_RING]
    add.w r8, r2, r0
    movw r0, #0x414C           /* "LAR2" */
    movt r0, #0x3252
    str.w r0, [r8, #0]
    ldr r0, [sp, #8]
    str.w r0, [r8, #4]
    ldr r0, [r4, #RAW_LOST_RING]
    ldr r2, [r4, #RAW_LOST_WRITE]
    adds r0, r0, r2
    str.w r0, [r8, #8]
    str.w r6, [r8, #12]
    mov r2, r6
    cmp.w r2, #RAW_MAX_PAYLOAD
    bls .Lput_size
    mov.w r2, #RAW_MAX_PAYLOAD
    orr r7, r7, #(RAW_F_TRUNCATED << 24)
.Lput_size:
    strh.w r2, [r8, #16]       /* stored */
    strh.w r7, [r8, #18]       /* low 16 bits of meta = type */
    lsr.w r0, r7, #16
    strb.w r0, [r8, #20]       /* channel */
    lsr.w r0, r7, #24
    strb.w r0, [r8, #21]       /* flags */
    strh.w r1, [r8, #22]       /* low bits of the record number */
    cbz r2, .Lput_publish
    add.w r0, r8, #RAW_HEADER
    mov r1, r5
    call_plt danpung_memcpy_plt
.Lput_publish:
    dmb ish
    ldr r0, [r4, #RAW_WI]
    adds r0, #1
    str r0, [r4, #RAW_WI]
    /* Per-direction stored count, under the lock. TX records carry F_TX; the rest are RX control. */
    lsr.w r0, r7, #24
    tst r0, #RAW_F_TX
    beq .Lput_ctrl_count
    ldr r0, [r4, #RAW_TX]
    adds r0, #1
    str r0, [r4, #RAW_TX]
    b .Lput_unlock
.Lput_ctrl_count:
    ldr r0, [r4, #RAW_CTRL]
    adds r0, #1
    str r0, [r4, #RAW_CTRL]
    b .Lput_unlock
.Lput_full:
    ldr r0, [r4, r9]
    adds r0, #1
    str r0, [r4, r9]
.Lput_unlock:
    dmb ish
    movs r0, #0
    str r0, [r4, #RAW_LOCK]
    b .Lput_out
.Lput_busy:
    clrex
    ldr r0, [r4, r9]
    adds r0, #1
    str r0, [r4, r9]
.Lput_out:
    add sp, #16
    pop {r4-r10, pc}
.size danpung_raw_put, .-danpung_raw_put

.align 2
.type danpung_tx_tap_unenc, %function
.thumb_func
danpung_tx_tap_unenc:
    push.w {r0-r3, r4-r10, lr}
    b.n .Ltx_common
.size danpung_tx_tap_unenc, .-danpung_tx_tap_unenc
.type danpung_tx_tap_enc, %function
.thumb_func
danpung_tx_tap_enc:
     
    b.w danpung_tx_enc_entry
.Ltx_common:
    raw_state r4
    ldr r0, [r4, #RAW_ENABLED]
    cmp r0, #0
    beq .Ltx_done
    ldr r5, [sp, #12]          /* data */
    ldr r6, [sp, #48]          /* length (the wrapper's [sp]) */
    ldr r8, [sp, #4]           /* channel */
    ldrb r9, [sp, #8]           
    ldrb r0, [sp, #52]         /* encrypt byte (the wrapper's [sp+4]) */
    mov.w r10, #(RAW_F_TX | RAW_F_STAGE_TX)
    cmp r0, #0
    it ne
    orrne r10, r10, #RAW_F_ENC
    cmp r5, #0
    beq .Ltx_other
    cmp r6, #2
    blt .Ltx_other
    ldrb r0, [r5, #0]
    ldrb r1, [r5, #1]
    orr.w r7, r1, r0, lsl #8
    cmp.w r9, #0
    beq .Ltx_plain
    cmp r7, #8                 /* control frame: open response or close notification, any channel */
    beq .Ltx_store
    cmp r7, #9
    beq .Ltx_store
    b .Ltx_other
.Ltx_plain:
    cmp.w r8, #0
    bne .Ltx_nav
    cmp r7, #1
    beq .Ltx_store
    cmp r7, #6
    beq .Ltx_store
    cmp r7, #14
    beq .Ltx_store
    b .Ltx_other
.Ltx_nav:
    cmp.w r8, #13
    beq.w .Ltx_cc
    b.w .Ltx_nav_types
    nop
    nop
    nop
.Ltx_nav_check:
    ldr r0, [sp, #0]           /* ChannelManager* */
    ldr.w r0, [r0, #0x800]     /* MessageRouter* */
    ldrb r1, [r0, r8]          /* service id for this channel */
    cmp r1, #255
    beq .Ltx_other
    add.w r1, r1, #64
    ldr.w r0, [r0, r1, lsl #2] /* endpoint */
    cmp r0, #0
    beq .Ltx_other
    ldr r0, [r0, #0]           /* vtable */
    ldr r0, [r0, #20]          /* routeMessage slot */
    ldr.w r1, .Ltx_nav_route_offset
.Ltx_nav_route_pc:
    add r1, pc
    cmp r0, r1
    bne .Ltx_other
.Ltx_store:
    mov r3, r7
    orr.w r3, r3, r8, lsl #16
    orr.w r3, r3, r10, lsl #24
    mov r0, r4
    add.w r1, r5, #2           /* body, after the 2-byte type that is in the header */
    sub.w r2, r6, #2
    movw r9, #RAW_TX_LOST
    bl danpung_raw_put
    b .Ltx_done
.Ltx_other:
.Ltx_other_retry:
    ldrex r0, [r4, #RAW_TX_OTHER]
    adds r0, #1
    strex r1, r0, [r4, #RAW_TX_OTHER]
    cmp r1, #0
    bne .Ltx_other_retry
.Ltx_done:
    pop.w {r0-r3, r4-r10, lr}
    ldr.w r12, .Ltx_queue_offset
.Ltx_queue_pc:
    add r12, pc
    bx r12
.size danpung_tx_tap_enc, .-danpung_tx_tap_enc

.align 2
.type danpung_ctrl_tap, %function
.thumb_func
danpung_ctrl_tap:
    push.w {r0-r3, r4-r10, lr}
    raw_state r4
    ldr r0, [r4, #RAW_ENABLED]
    cmp r0, #0
    beq .Lctrl_done
    ldr r0, [sp, #4]           /* &shared_ptr<Frame> */
    cmp r0, #0
    beq .Lctrl_done
    ldr r0, [r0, #4]           /* Frame object */
    cmp r0, #0
    beq .Lctrl_done
    ldrb r8, [r0, #0]          /* channel */
    ldr r5, [sp, #8]           /* data */
    ldr r6, [sp, #12]          /* length */
    cmp r5, #0
    beq .Lctrl_done
    cmp r6, #2
    blt .Lctrl_done
    ldrb r0, [r5, #0]
    ldrb r1, [r5, #1]
    orr.w r7, r1, r0, lsl #8
    cmp r7, #7
    beq .Lctrl_store
    cmp r7, #9
    beq .Lctrl_store
    b .Lctrl_done
.Lctrl_store:
    mov r3, r7
    orr.w r3, r3, r8, lsl #16
    orr.w r3, r3, #(RAW_F_STAGE_CTRL << 24)
    mov r0, r4
    add.w r1, r5, #2           /* body, after the 2-byte type that is in the header */
    sub.w r2, r6, #2
    movw r9, #RAW_CTRL_LOST
    bl danpung_raw_put
.Lctrl_done:
    pop.w {r0-r3, r4-r10, lr}
    ldr.w r12, .Lctrl_route_offset
.Lctrl_route_pc:
    add r12, pc
    bx r12
.size danpung_ctrl_tap, .-danpung_ctrl_tap
.align 2
.Ltx_queue_offset:
    .word danpung_queue_outgoing - (.Ltx_queue_pc + 4)
.Lctrl_route_offset:
    .word danpung_route_channel_control - (.Lctrl_route_pc + 4)
.Ltx_nav_route_offset:
    .word danpung_nav_status_route - (.Ltx_nav_route_pc + 4)
.align 2
.Lraw_flag:
    .asciz "/data/nemesis/danpung-control/aaraw.on"
.Lraw_path0:
    .asciz "/data/data/com.google.android.projection.sink/files/danpung-aa-raw.0.bin"
.Lraw_path1:
    .asciz "/data/data/com.google.android.projection.sink/files/danpung-aa-raw.1.bin"
.Lraw_format:
    .asciz "aaraw v=2 on=%d slot=%d recs=%d bytes=%d lost=%d err=%d rot=%d masked=%d tx=%d ctrl=%d txlost=%d ctrllost=%d txother=%d epoch=%d"
.Lkind_format:
    .asciz "aakind v=1 src=%d kind=%d n=%d first=%d"

.align 2
.type danpung_tx_enc_entry, %function
.thumb_func
danpung_tx_enc_entry:
    push.w {r0-r3, r4-r10, lr}
    tst r2, #0xFF
    bne.w .Lsdp_skip
    cmp r1, #0
    beq .Lsdp_begin
    /* The normal SensorBatch is a synchronous send opportunity. Use the
     * live router while still outside ChannelManager's outgoing mutex. */
    cmp r1, #255
    bhi.w .Lsdp_skip
    cmp r3, #0
    beq.w .Lsdp_skip
    ldr r4, [sp, #48]
    cmp r4, #2
    blo.w .Lsdp_skip
    ldrb r4, [r3]
    cmp r4, #128
    bne.w .Lsdp_skip
    ldrb r4, [r3, #1]
    cmp r4, #3
    bne.w .Lsdp_skip
    cmp r0, #0
    beq .Lsdp_skip
    ldr.w r6, [r0, #0x800]
    cmp r6, #0
    beq .Lsdp_skip
    ldrb r4, [r6, r1]
    cmp r4, #3
    bne .Lsdp_skip
    ldr.w r5, [r6, #268]
    cmp r5, #0
    beq .Lsdp_skip
    ldrb r4, [r5, #4]
    cmp r4, #1
    bne .Lsdp_skip
    ldrb r4, [r5, #5]
    cmp r4, r1
    bne .Lsdp_skip
    ldr r4, [r5, #8]
    cmp r4, r6
    bne .Lsdp_skip
    load_anchor_ctx r4
    cmp r4, #0
    beq .Lsdp_skip
    dmb ish
    orr.w r0, r1, #0x100
    mov r1, r6
    movs r2, #0
    movs r3, #0
    ldr r12, [r4, #28]
    blx r12
    b .Lsdp_skip
.Lsdp_begin:
    cmp r3, #0
    beq .Lsdp_skip
    ldr r1, [sp, #48]
    cmp r1, #2
    blo .Lsdp_skip
    cmp.w r1, #0x10000
    bhs .Lsdp_skip
    ldrb r0, [r3, #0]
    cmp r0, #0
    bne .Lsdp_skip
    ldrb r0, [r3, #1]
    cmp r0, #6
    bne .Lsdp_skip
    mov r0, r3
    bl danpung_sdp_with_intent
    load_anchor_ctx r4
    cbz r4, .Lsdp_length
    dmb ish
    mov r3, r0
    ldr r2, [sp, #12]
    ldr r1, [sp, #48]       /* original capacity, not the compacted length */
    movs r0, #0
    ldr r12, [r4, #28]
    blx r12
.Lsdp_length:
    str r0, [sp, #48]
.Lsdp_skip:
    b.w .Ltx_common
.size danpung_tx_enc_entry, .-danpung_tx_enc_entry

.align 2
.type danpung_sdp_rewrite, %function
.thumb_func
danpung_sdp_rewrite:
    push.w {r4-r11, lr}
    sub sp, #20                /* four words for the line, then the end of the current field; 36 + 20 keeps SP 8-aligned */
    mov r4, r0                 /* message */
    mov r5, r1                 /* length in */
    add.w r7, r4, r5           /* end */
    add.w r6, r4, #2           /* read position */
    mov r8, r5                  
    mov.w r9, #0               /* marked entries */
    mov.w r10, #0              /* service id of the first */
    mov.w r11, #3              /* result: 3 until the whole top level has been read */
.Lsdp_scan:
    cmp r6, r7
    bhs .Lsdp_scanned
    mov r0, r6
    mov r1, r7
    bl danpung_sdp_field
    cmp r0, #0
    beq .Lsdp_line
    mov r6, r0
    cmp r2, #0x0A              /* field 1, length-delimited: a service entry */
    bne .Lsdp_scan
    mov r0, r3
    add.w r1, r3, r12
    bl danpung_sdp_ours
    cmp r0, #0
    beq .Lsdp_scan
    add.w r9, r9, #1
    cmp.w r9, #1
    it eq
    moveq r10, r2
    b .Lsdp_scan
.Lsdp_scanned:
    mov.w r11, #0
    cmp.w r9, #0
    beq .Lsdp_line             /* nothing marked: not one byte is written */
    add.w r6, r4, #2
    mov r8, r6                 /* write position, never ahead of the read position */
.Lsdp_pass:
    cmp r6, r7
    bhs .Lsdp_passed
    mov r0, r6
    mov r1, r7
    bl danpung_sdp_field       /* read once already: it cannot fail here */
    str r0, [sp, #16]
    cmp r2, #0x0A
    bne .Lsdp_keep
    mov r0, r3
    add.w r1, r3, r12
    bl danpung_sdp_ours         
    cmp r0, #0
    beq .Lsdp_keep
    orr r11, r11, #2           /* dropped, unless everything below holds */
    cmp.w r9, #1
    bne .Lsdp_next
    cmp r3, #0
    beq .Lsdp_next
    subs r2, r1, r0
    beq .Lsdp_next
    lsls r3, r2, #31
    bne .Lsdp_next
    mov r2, r0
.Lsdp_check:
    ldrb r3, [r2], #1
    sub.w r12, r3, #48
    cmp.w r12, #10
    blo .Lsdp_checked
    sub.w r12, r3, #97
    cmp.w r12, #6
    bhs .Lsdp_next
.Lsdp_checked:
    cmp r2, r1
    bne .Lsdp_check
    mov r3, r8                 /* two characters in, one byte out: the store stays behind the loads */
.Lsdp_decode:
    ldrb r2, [r0], #1
    cmp r2, #58
    ite lo
    sublo r2, #48
    subhs r2, #87
    ldrb r12, [r0], #1
    cmp.w r12, #58
    ite lo
    sublo.w r12, r12, #48
    subhs.w r12, r12, #87
    orr.w r2, r12, r2, lsl #4
    strb r2, [r3], #1
    cmp r0, r1
    bne .Lsdp_decode
     
    ldrb r0, [r8]
    cmp r0, #0x0A
    bne .Lsdp_next
    str r3, [sp, #12]
    add.w r0, r8, #1
    mov r1, r3
    bl danpung_sdp_varint
    cmp r0, #0
    beq .Lsdp_next
    ldr r3, [sp, #12]
    subs r1, r3, r0
    cmp r1, r2
    bne .Lsdp_next
    cmp r2, #2
    blo .Lsdp_next
    ldrb r1, [r0, #0]
    cmp r1, #8
    bne .Lsdp_next
    ldrb r1, [r0, #1]
    cmp r1, r10
    bne .Lsdp_next
    mov r8, r3                 /* keep the decoded entry */
    eor r11, r11, #3           /* 2 -> 1 */
    b .Lsdp_next
.Lsdp_keep:
    ldr r1, [sp, #16]
    cmp r8, r6
    beq .Lsdp_same             /* nothing removed so far: the field is where it belongs */
.Lsdp_move:
    ldrb r0, [r6], #1
    strb r0, [r8], #1
    cmp r6, r1
    bne .Lsdp_move
    b .Lsdp_next
.Lsdp_same:
    mov r8, r1
.Lsdp_next:
    ldr r6, [sp, #16]
    b .Lsdp_pass
.Lsdp_passed:
    sub.w r8, r8, r4
.Lsdp_line:
    str r11, [sp, #0]
    subs r0, r5, #2
    str r0, [sp, #4]
    sub.w r0, r8, #2
    str r0, [sp, #8]
    str r10, [sp, #12]
    movs r0, #0                /* LOG_ID_MAIN */
    movs r1, #4                /* ANDROID_LOG_INFO */
    adr.w r2, .Lsdp_tag
    adr.w r3, .Lsdp_format
    call_plt danpung_log_plt
    mov r0, r8
    add sp, #20
    pop.w {r4-r11, pc}
.size danpung_sdp_rewrite, .-danpung_sdp_rewrite

.align 2
.type danpung_sdp_varint, %function
.thumb_func
danpung_sdp_varint:
    push {r4, lr}
    movs r2, #0
    movs r3, #0                /* shift */
.Lsdp_varint_byte:
    cmp r0, r1
    bhs .Lsdp_varint_fail
    ldrb r12, [r0], #1
    cmp r3, #28
    bne .Lsdp_varint_take
    cmp.w r12, #15
    bhi .Lsdp_varint_fail
.Lsdp_varint_take:
    and r4, r12, #0x7F
    lsls r4, r3
    orrs r2, r4
    adds r3, #7
    tst r12, #0x80
    bne .Lsdp_varint_byte
    pop {r4, pc}
.Lsdp_varint_fail:
    movs r0, #0
    pop {r4, pc}
.size danpung_sdp_varint, .-danpung_sdp_varint

.align 2
.type danpung_sdp_field, %function
.thumb_func
danpung_sdp_field:
    push {r4-r6, lr}
    mov r5, r1
    bl danpung_sdp_varint
    cmp r0, #0
    beq .Lsdp_field_out
    mov r6, r2
    and r4, r6, #7
    cmp r4, #0
    beq .Lsdp_field_varint
    cmp r4, #2
    beq .Lsdp_field_bytes
    movs r2, #8
    cmp r4, #1
    beq .Lsdp_field_fixed
    movs r2, #4
    cmp r4, #5
    bne .Lsdp_field_fail
.Lsdp_field_fixed:
    subs r3, r5, r0
    cmp r3, r2
    blo .Lsdp_field_fail
    adds r0, r0, r2
    b .Lsdp_field_done
.Lsdp_field_varint:
    movs r3, #10
.Lsdp_field_skip:
    cmp r0, r5
    bhs .Lsdp_field_fail
    ldrb r2, [r0], #1
    tst r2, #0x80
    beq .Lsdp_field_done
    subs r3, #1
    bne .Lsdp_field_skip
    b .Lsdp_field_fail
.Lsdp_field_bytes:
    mov r1, r5
    bl danpung_sdp_varint
    cmp r0, #0
    beq .Lsdp_field_out
    subs r3, r5, r0            /* bytes left */
    cmp r2, r3
    bhi .Lsdp_field_fail
    mov r3, r0
    mov r12, r2
    adds r0, r0, r2
.Lsdp_field_done:
    mov r2, r6
.Lsdp_field_out:
    pop {r4-r6, pc}
.Lsdp_field_fail:
    movs r0, #0
    pop {r4-r6, pc}
.size danpung_sdp_field, .-danpung_sdp_field

.align 2
.type danpung_sdp_ours, %function
.thumb_func
danpung_sdp_ours:
    push {r4-r7, lr}
    mov r4, r0
    mov r5, r1                 /* entry end */
    subs r0, r5, r4
    cmp r0, #3
    blo .Lsdp_not_ours
    ldrb r0, [r4, #0]
    cmp r0, #8                 /* field 1: the service id */
    bne .Lsdp_not_ours
    ldrb r7, [r4, #1]
    cmp r7, #0x80
    bhs .Lsdp_not_ours
    ldrb r0, [r4, #2]
    cmp r0, #0x62              /* field 12: vendor extension service */
    bne .Lsdp_not_ours
    adds r0, r4, #3
    mov r1, r5
    bl danpung_sdp_varint
    cmp r0, #0
    beq .Lsdp_not_ours
    subs r3, r5, r0
    cmp r2, r3
    bhi .Lsdp_not_ours
    mov r4, r0
    adds r6, r4, r2            /* extension end */
    cmp r4, r6
    bhs .Lsdp_not_ours
    ldrb r0, [r4], #1
    cmp r0, #0x0A              /* field 1: the service name */
    bne .Lsdp_not_ours
    mov r0, r4
    mov r1, r6
    bl danpung_sdp_varint
    cmp r0, #0
    beq .Lsdp_not_ours
    subs r3, r6, r0
    cmp r2, r3
    bhi .Lsdp_not_ours
    cmp r2, #6
    blo .Lsdp_not_ours
    mov r4, r0                 /* name */
    adds r1, r4, r2            /* name end */
    adr.w r3, .Lsdp_marker
    movs r2, #0
.Lsdp_marker_byte:
    ldrb r0, [r4, r2]
    ldrb.w r12, [r3, r2]
    cmp r0, r12
    bne .Lsdp_not_ours
    adds r2, #1
    cmp r2, #6
    bne .Lsdp_marker_byte
    movs r3, #0
    cmp r1, r6
    bne .Lsdp_ours_out
    cmp r6, r5
    it eq
    moveq r3, #1
.Lsdp_ours_out:
    adds r0, r4, #6
    mov r2, r7
    pop {r4-r7, pc}
.Lsdp_not_ours:
    movs r0, #0
    pop {r4-r7, pc}
.size danpung_sdp_ours, .-danpung_sdp_ours
.align 2
.Lsdp_marker:
    .ascii "dpcc1:"
.Lsdp_tag:
    .asciz "DanpungLane"
.Lsdp_format:
    .asciz "aasdp v=1 r=%d in=%d out=%d id=%d"

.align 2
.Ltx_nav_types:
    movw r0, #0x8001
    cmp r7, r0
    beq.w .Ltx_nav_check
    movw r0, #0x8002
    cmp r7, r0
    beq.w .Ltx_nav_check
    b.w .Ltx_other
.Ltx_cc:
    ldr r0, [sp, #0]           /* ChannelManager* */
    cmp r0, #0
    beq.w .Ltx_other
    ldr.w r0, [r0, #0x800]     /* MessageRouter* */
    cmp r0, #0
    beq.w .Ltx_other
    ldrb r1, [r0, #13]         /* service id bound to channel 13 */
    cmp r1, #13
    bne .Ltx_nav_types
    ldr.w r0, [r0, #308]       /* (13 + 64) * 4: endpoint for service 13 */
    cmp r0, #0
    beq.w .Ltx_other
    ldr r1, [r0, #0]           /* vtable must be present */
    cmp r1, #0
    beq.w .Ltx_other
    ldrb r1, [r0, #16]          /* VendorExtensionBase raw flag */
    cmp r1, #0
    beq.w .Ltx_other
    movw r0, #0x8002           /* SET_VEHICLE_PROPERTY_VALUE_RESPONSE */
    cmp r7, r0
    beq .Ltx_cc_store
    movw r0, #0x8004           /* REGISTER_CAR_PROPERTY_LISTENERS_RESPONSE */
    cmp r7, r0
    beq .Ltx_cc_store
    movw r0, #0x8005           /* VEHICLE_PROPERTY_CHANGE_EVENT */
    cmp r7, r0
    beq .Ltx_cc_store
    movw r0, #0x8007           /* CONTROL_GROUP_UPDATE_NOTIFICATION */
    cmp r7, r0
    beq .Ltx_cc_store
    b.w .Ltx_other
.Ltx_cc_store:
    orr.w r10, r10, #RAW_F_RAW
    b.w .Ltx_store
.align 2

/* Reserve 22 for CarIntent. Wireless AAC media and guidance already occupy
 * 20 and 21 in both receiver generations. Keep the numeric service ID in
 * sync with DanpungCarControl.CarIntent. SDP field 18 stays unchanged.
 * EV developer sessions publish capability at initialization. User permission
 * is checked separately on each delivery. Finish the climate pass first. This
 * pass has no variable marker or user-controlled payload. Replace exactly
 * one canonical 14/20-byte private declaration with a 7-byte standard entry.
 * The longer form reserves enough space for two real SensorSource types.
 * No stores until the complete top-level response and all IDs are checked.
 * On ambiguity leave the climate result intact, including its length. */
.align 2
.type danpung_sdp_with_intent, %function
.thumb_func
danpung_sdp_with_intent:
    push {r4, lr}
    mov r4, r0
    bl danpung_sdp_rewrite
    mov r1, r0
    mov r0, r4
    pop.w {r4, lr}
    b.w danpung_sdp_intent
.size danpung_sdp_with_intent, .-danpung_sdp_with_intent

.align 2
.type danpung_sdp_intent, %function
.thumb_func
danpung_sdp_intent:
    push.w {r4-r11, lr}
    sub sp, #4
    mov r5, r1
    cmp r1, #2
    blo .Lci_end
    add.w r6, r0, r1
    adds r7, r0, #2
    mov.w r8, #0
.Lci_scan:
    cmp r7, r6
    bhs .Lci_checked
    mov r0, r7
    mov r1, r6
    bl danpung_sdp_field
    cmp r0, #0
    beq .Lci_end
    mov r4, r7
    mov r7, r0
    cmp r2, #0x0a
    bne .Lci_scan
    mov r9, r3
    mov.w r10, #0
.Lci_service:
    cmp r9, r7
    bhs .Lci_next
    mov r0, r9
    mov r1, r7
    bl danpung_sdp_field
    cmp r0, #0
    beq .Lci_end
    mov r11, r9
    mov r9, r0
    cmp r2, #8
    bne .Lci_service
    cmp.w r10, #0
    bne .Lci_end
    /* Every registered endpoint of this receiver has a one-byte service ID. */
    sub.w r0, r9, r11
    cmp r0, #2
    bne .Lci_end
    ldrb.w r10, [r11, #1]
    cmp.w r10, #0
    beq .Lci_end
    b .Lci_service
.Lci_next:
    cmp.w r10, #0
    beq .Lci_end
    cmp.w r10, #22
    bne .Lci_scan
    cmp.w r8, #0
    bne .Lci_end
    subs r0, r7, r4
    str r0, [sp]
    cmp r0, #20
    beq .Lci_large
    cmp r0, #14
    bne .Lci_end
    adr.w r3, .Lci_carrier
    b .Lci_len
.Lci_large:
    adr.w r3, .Lci_energy
.Lci_len:
    mov r11, r0
    movs r2, #0
.Lci_match:
    ldrb r0, [r4, r2]
    ldrb r1, [r3, r2]
    cmp r0, r1
    bne .Lci_end
    adds r2, #1
    cmp r2, r11
    blo .Lci_match
    mov r8, r4
    b .Lci_scan
.Lci_checked:
    cmp.w r8, #0
    beq .Lci_end
    adr.w r3, .Lci_declaration
    movs r2, #7
    ldr r11, [sp]
    add.w r7, r8, r11
.Lci_copy:
    ldrb r0, [r3], #1
    strb r0, [r8], #1
    subs r2, #1
    bne .Lci_copy
.Lci_tail:
    cmp r7, r6
    bhs .Lci_done
    ldrb r0, [r7], #1
    strb r0, [r8], #1
    b .Lci_tail
.Lci_done:
    sub.w r5, r5, r11
    adds r5, #7
.Lci_end:
    mov r0, r5
    add sp, #4
    pop.w {r4-r11, pc}
.size danpung_sdp_intent, .-danpung_sdp_intent
.Lci_carrier:
    .byte 0x0a, 0x0c, 0x08, 22, 0x62, 8, 0x0a, 6
    .ascii "dpea1:"
.Lci_energy:
    .byte 0x0a, 18, 0x08, 22, 0x62, 14, 0x0a, 12
    .ascii "dpea1:energy"
.Lci_declaration:
    .byte 0x0a, 5, 8, 22, 0x92, 1, 0
.align 2
.endif

.align 2
.global danpung_transport_marker
danpung_transport_marker:
    .asciz "danpung-aa-rich-v1"
/* Immediately before the aligned ABI footer. The port tool finds both entries here: offsets from danpung_nav_transport. */
.align 2
/* The LFE table must end on an 8-byte boundary in both variants. */
.balign 8
.space 4
danpung_entry_table:
.if DANPUNG_RAW_TAP
    .ascii "LFE4"
.else
    .ascii "LFE1"
.endif
    .word danpung_aa_request - danpung_nav_transport
    .word danpung_sink_default - danpung_nav_transport
.if DANPUNG_RAW_TAP
    .word danpung_route_tap - danpung_nav_transport
    .word danpung_raw_pump - danpung_nav_transport
    .word danpung_raw_thread - danpung_nav_transport
    .word danpung_tx_tap_unenc - danpung_nav_transport
    .word danpung_tx_tap_enc - danpung_nav_transport
    .word danpung_ctrl_tap - danpung_nav_transport
    .word danpung_video_input - danpung_nav_transport
    .word danpung_video_output - danpung_nav_transport
    .word danpung_aac_output - danpung_nav_transport
    .word danpung_pcm_output - danpung_nav_transport
.endif
.balign 8
.Lfooter:
    .ascii "DPTRMP02"
    .word 2, 3
    .ascii "DAA105i9"
    .word .Lhost_table - .Lfooter
    .word danpung_anchor - .Lfooter
.section .note.GNU-stack,"",%progbits
