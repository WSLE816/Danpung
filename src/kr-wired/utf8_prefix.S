/* SPDX-License-Identifier: GPL-3.0-or-later
 * A complete UTF-8 prefix of at most 96 bytes.
 * r0 = readable input, r1 = byte length; r0 = selected byte count.
 * Only inspect input[96] when the original length is greater than 96.
 * Valid input at or below the limit is returned intact. When truncated,
 * walk the first excluded byte backwards to the beginning of its code point.
 * The original caller permits r0-r3 to be clobbered. r4-r11, SP and LR stay.
 */
.syntax unified
.arch armv7-a
.thumb
.text
.balign 2
.global danpung_utf8_prefix
.type danpung_utf8_prefix, %function
.thumb_func
danpung_utf8_prefix:
    cmp     r1, #96
    bhi     .Ltruncate
    mov     r0, r1
    bx      lr
.Ltruncate:
    mov     r2, r0
    movs    r0, #96
.Lboundary:
    ldrb    r3, [r2, r0]
    movs    r1, #0xc0
    ands    r3, r1
    cmp     r3, #0x80
    bne     .Lreturn
    subs    r0, #1
    bne     .Lboundary
.Lreturn:
    bx      lr
.size danpung_utf8_prefix, .-danpung_utf8_prefix
    /* Keep the original 32-byte code slot exactly the same size. */
    .fill 2, 2, 0xbf00
