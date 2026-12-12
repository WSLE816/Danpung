/* SPDX-License-Identifier: GPL-3.0-only
 * Wireless audio format selection, based on HMG Leafia Plus
 * recipes/carplay-audio-formats.recipe by VysseCodes and contributors.
 * The named 4-byte calls and literals are bound by the CarPlay audio
 * recipe after it checks the receiver's functions and imports.
 */
.syntax unified
.arch armv7-a
.thumb
.text
.p2align 2
output_flags:
    cbz     r0, no_output
    movw    r2, #0x8800
    movt    r2, #0x00c0
    b.n     output_ready
no_output:
    movs    r2, #0
output_ready:
    movs    r1, #0
continue_output:
    nop.w

wireless_main_high:
    push    {r4, lr}
    sub     sp, #8
    cmp     r4, #1
    bne.n   main_done
    cbz     r5, main_done
    movs    r0, #0
    str     r0, [sp]
    movs    r0, #102
    ldr     r1, media_key_offset
    add     r1, pc
    mov     r2, r4
    mov     r3, sp
create_format_dictionary:
    nop.w
    cbz     r0, main_done
    str     r0, [sp, #4]
    ldr     r1, [sp]
    cbnz    r1, main_release
    mov     r1, r0
    mov     r0, r5
append_dictionary:
    nop.w
main_release:
    ldr     r0, [sp, #4]
release_dictionary:
    nop.w
main_done:
    add     sp, #8
    ldmia.w sp!, {r4, lr}
    ldr     r1, original_format_literal
    mov     r2, r4
    bx      lr

wireless_output_formats:
    push    {r4, r5, r6, lr}
    mov     r4, r0
    mov     r6, r2
stock_output:
    nop.w
    cmp     r6, #1
    bne.n   output_done
    cmp     r0, #0
    beq.n   output_done
    cmp     r4, #100
    bne.n   alt_audio
    cmp.w   r0, #0x800
    bne.n   main_formats
    orr.w   r0, r0, #0x800000
    orr.w   r0, r0, #0x8000
    b.n     output_done
main_formats:
    orr.w   r0, r0, #0x70000000
    b.n     output_done
alt_audio:
    cmp     r4, #101
    bne.n   output_done
    orr.w   r0, r0, #0x40000000
output_done:
    movs    r1, #0
    pop     {r4, r5, r6, pc}

wireless_input_formats:
    push    {r4, r5, r6, lr}
    mov     r4, r0
    mov     r6, r2
stock_input:
    nop.w
    cmp     r6, #1
    bne.n   input_done
    cmp     r0, #0
    beq.n   input_done
    cmp     r4, #100
    bne.n   input_done
    orr.w   r0, r0, #0x70000000
input_done:
    movs    r1, #0
    pop     {r4, r5, r6, pc}
media_key_offset:
    .word 0
original_format_literal:
    .word 0
