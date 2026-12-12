/* SPDX-License-Identifier: GPL-3.0-or-later
 * V039 ARMv7 playback diagnostics. The porter binds only verified calls inside
 * the playback worker. The worker keeps its original stack frame and arguments.
 */
.syntax unified
.arch armv7-a
.arch_extension idiv
.thumb
.text
.p2align 2
/* The outer call owns a separate 64-byte record for each worker, including
 * simultaneous streams and reused PCM handles. Only the generation allocator
 * and nonblocking publication gate reside in zero-filled RW memory. */
.equ gen,0
.equ seq,4
.equ first,8
.equ state,12
.equ second,16
.equ gap,20
.equ retry,24
.equ failures,28
.equ omitted,32
.equ last_ok,36
.equ first_tick,44
.equ event_seq,52
.equ deferred,56
.equ gap_valid,60
.equ open_tried,64
.equ deep_ready,68

worker_entry:
    push {r4,lr}
    sub sp,#72
    mov r4,r0
    movs r1,#0
    movs r2,#72
clear_local:
    subs r2,#4
    str r1,[sp,r2]
    bne clear_local
    ldr r1,[r4,#76]
    cmp r1,#101
    bne run_original
    bl get_shared
    mov r1,r0
alloc_gen:
    ldrex r2,[r1]
    adds r2,#1
    bic r2,r2,#0x80000000
    cmp r2,#0
    it eq
    moveq r2,#1
    strex r3,r2,[r1]
    cmp r3,#0
    bne alloc_gen
    str r2,[sp,#gen]
run_original:
    mov r0,r4
    bl saved_entry
    mov r4,r0
    ldr r1,[sp,#deferred]
    cbz r1,worker_done
    mov r0,sp
    bl publish
worker_done:
    mov r0,r4
    add sp,#72
    pop {r4,pc}
saved_entry:
    push.w {r4-r11,lr}
resume_worker:
    nop.w

/* The OEM worker reserves 168 bytes (36 GPR + 8 VFP + 124 locals).
 * reg r11 is the zero-based retry index, checked by the structural matcher. */
write_entry:
    ldr ip,[r4,#76]
    cmp ip,#101
    beq observe_write
    push {r4,lr}
stock_write_tail:
    nop.w
    pop {r4,pc}
observe_write:
    push {r4-r8,lr}
    add.w r4,sp,#192
write_call:
    nop.w
    mov r5,r0
    ldr r0,[r4,#gen]
    cmp r0,#0
    beq finish_write
    /* Existing input-callback UpTicks is BEFORE the device write. Sample its
     * same monotonic nanosecond clock here to measure completion-to-completion.
     * No normal writes allocate, publish, log, or acquire a shared lock. */
tick_call:
    nop.w
    mov r6,r0
    mov r7,r1
    cmp r11,#0
    bne after_retry
    cmp r5,#0
    beq success
    str r5,[r4,#first]
    movs r0,#0
    str r0,[r4,#state]
    str r0,[r4,#second]
    mvn r0,#0
    str r0,[r4,#retry]
    str r0,[r4,#gap]
    ldr r0,[r4,#gap_valid]
    cbz r0,first_time
    add r0,r4,#last_ok
    bl delta_us
    str r0,[r4,#gap]
first_time:
    strd r6,r7,[r4,#first_tick]
    ldr r0,[r4,#seq]
    str r0,[r4,#event_seq]
    ldr r0,[r4,#failures]
    bl inc_count
    str r0,[r4,#failures]
    cmp r0,#16
    bls remember_failure
    ldr r0,[r4,#omitted]
    bl inc_count
    str r0,[r4,#omitted]
remember_failure:
    /* Do not call the property service between the original attempts. */
    movs r0,#1
    str r0,[r4,#deferred]
    b finish_write
after_retry:
    str r5,[r4,#second]
    movs r0,#1
    cmp r5,#0
    it ne
    movne r0,#2
    str r0,[r4,#state]
    add r0,r4,#first_tick
    bl delta_us
    str r0,[r4,#retry]
    ldr r0,[r4,#failures]
    cmp r0,#16
    bhi retry_done
    mov r0,r4
    bl publish
retry_done:
    cmp r5,#0
    bne complete
success:
    strd r6,r7,[r4,#last_ok]
    movs r0,#1
    str r0,[r4,#gap_valid]
complete:
    ldr r0,[r4,#seq]
    adds r0,#1
    it pl
    strpl r0,[r4,#seq]
finish_write:
    mov r0,r5
    pop {r4-r8,pc}

inc_count:
    movw r1,#0x423f
    movt r1,#0xf
    cmp r0,r1
    it lo
    addlo r0,#1
    bx lr
delta_us:
    ldrd r1,r2,[r0]
    subs r0,r6,r1
    sbcs r2,r7,r2
    bne unavailable
    ldr r1,one_second
    cmp r0,r1
    bhs unavailable
    movw r1,#1000
    udiv r0,r0,r1
    bx lr
unavailable:
    mvn r0,#0
    bx lr
.p2align 2
one_second: .word 1000000000
get_shared:
    ldr r0,shared_delta
shared_pc:
    add r0,pc
    bx lr
.p2align 2
shared_delta: .word 0

/* Maximum 77 characters. KitKat PROP_VALUE_MAX includes the terminating NUL.
 * After 16 failure pairs we maintain counts and the last full pair in memory
 * and publish at worker exit. Never spin on another worker's property write. */
publish:
    push {r4-r8,lr}
    sub sp,#96
    mov r4,r0
    bl get_shared
    mov r8,r0
    add r1,r0,#4
    ldrex r2,[r1]
    cmp r2,#0
    bne lock_busy
    movs r2,#1
    strex r3,r2,[r1]
    cmp r3,#0
    bne publish_busy
    dmb ish
    ldr r1,[r4,#gen]
    ldr r2,[r8]
    cmp r1,r2
    bne unlock
    ldr r2,[r8,#8]
    cmp r2,#0
    beq write_row
    subs r3,r1,r2
    lsls r3,r3,#1
    bmi unlock
write_row:
    str r1,[r8,#8]
    mov r5,sp
    movs r0,#49
    strb r0,[r5],#1
    adr r6,field_order
    movs r7,#9
print_field:
    movs r1,#32
    strb r1,[r5],#1
    ldrb r2,[r6],#1
    ldr r0,[r4,r2]
    cmp r0,#0
    bpl digits
    movs r1,#45
    strb r1,[r5],#1
    rsbs r0,r0,#0
digits:
    movs r1,#10
    movs r2,#0
    add r3,sp,#80
digit_loop:
    udiv ip,r0,r1
    mls r0,ip,r1,r0
    adds r0,#48
    strb r0,[r3,r2]
    mov r0,ip
    adds r2,#1
    cmp r0,#0
    bne digit_loop
digit_copy:
    subs r2,#1
    ldrb r0,[r3,r2]
    strb r0,[r5],#1
    bne digit_copy
    subs r7,#1
    bne print_field
    movs r0,#0
    strb r0,[r5]
    adr r0,property
    mov r1,sp
property_call:
    nop.w
    cmp r0,#0
    ite eq
    moveq r1,#0
    movne r1,#1
    str r1,[r4,#deferred]
unlock:
    dmb ish
    movs r1,#0
    str r1,[r8,#4]
    b pub_done
lock_busy:
    clrex
publish_busy:
    movs r1,#1
    str r1,[r4,#deferred]
pub_done:
    add sp,#96
    pop {r4-r8,pc}
.p2align 2
field_order: .byte gen,event_seq,first,state,second,gap,retry,failures,omitted
.p2align 2
property: .asciz "sys.danpung.navpcm"
.p2align 2

/* Worker's verified open arguments are card 0, captured device, flags 4
 * and &stream->config. TinyALSA writes negotiated sizes back to its caller.
 * Leave the OEM config intact until its own fallback needs it. */
open_entry:
    push {r4-r8,lr}
    sub sp,#40
    mov r5,r1
    mov r6,r3
    add.w r7,sp,#232        /* 168-byte worker frame + 64 here */
    ldr r0,[r4,#76]
    cmp r0,#101
    bne stock_open
    ldr r0,[r4,#60]
    cmp r0,#1
    bne stock_open
    ldr r0,[r7,#open_tried]
    cmp r0,#0
    bne stock_open
    ldr r0,[r6]
    cmp r0,#2
    bne stock_open
    ldr r0,[r6,#4]
    movw r1,#48000
    cmp r0,r1
    bne stock_open
    ldr r0,[r6,#8]
    cmp r0,#256
    bne stock_open
    ldr r0,[r6,#12]
    cmp r0,#2
    bne stock_open
    ldr r0,[r6,#16]
    ldr r1,[r6,#20]
    orrs r0,r1
    bne stock_open
    movs r0,#1
    str r0,[r7,#open_tried]
    movs r0,#36
copy_config:
    subs r0,#4
    ldr r1,[r6,r0]
    str r1,[sp,r0]
    bne copy_config
    movs r0,#4
    str r0,[sp,#12]
    movw r0,#640
    str r0,[sp,#20]
    movs r0,#0
    mov r1,r5
    movs r2,#4
    mov r3,sp
deep_open_call:
    nop.w
    mov r8,r0
    cbz r0,failed_open
ready_call:
    nop.w
    cbz r0,failed_open
    ldr r0,[sp,#8]
    cmp r0,#256
    bne failed_open
    ldr r0,[sp,#12]
    cmp r0,#4
    bne failed_open
    mov r0,r8
negotiated_size_call:
    nop.w
    cmp r0,#1024
    bne failed_open
    movs r0,#1
    str r0,[r7,#deep_ready]
    mov r0,r8
    b open_done
failed_open:
    mov r0,r8
    cbz r0,try_stock
close_rejected_call:
    nop.w
try_stock:
    ldrb.w r0,[r4,#136]
    cmp r0,#1
    bne stock_open
    movs r0,#0
    b open_done
stock_open:
    movs r0,#0
    mov r1,r5
    movs r2,#4
    mov r3,r6
stock_open_call:
    nop.w
open_done:
    add sp,#40
    pop {r4-r8,pc}

/* Ring capacity and transfer bytes have different units. The 101 source
 * still supplies 256 mono bytes for each original 512-byte stereo write. */
size_entry:
    ldr.w ip,[sp,#236]     /* 168 + deep_ready */
    cmp ip,#1
    bne original_size
    movw r0,#512
    bx lr
original_size:
    push {r4,lr}
stock_size_call:
    nop.w
    pop {r4,pc}
.p2align 2

