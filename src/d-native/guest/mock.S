/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 시험용 협력 모듈. 첫 호출은 0, 바인딩 후에는 불변 ctx의 첫 콜백으로 전달한다. */
.syntax unified
.arch armv7-a
.arm
.text
.global guest_read_context
.type guest_read_context, %function
guest_read_context:
    ldr r1, .Lanchor_offset
.Lpc:
    add r1, pc, r1
    ldr r1, [r1, #16]
    cmp r1, #0
    moveq r0, #0
    bxeq lr
    dmb ish
    ldr r1, [r1]
    bx r1
.balign 4
.Lanchor_offset:
    .word guest_anchor - (.Lpc + 8)
.size guest_read_context, .-guest_read_context
.section .guest_footer,"a",%progbits
.balign 8
.Ltable:
    .word 2, 1
.Lfooter:
    .ascii "DPTRMP02"
    .word 2, 1
    .quad 0x1234
    .word .Ltable - .Lfooter
    .word guest_anchor - .Lfooter
/* host.c가 Phdr[] 사본을 옮겨 둘 RX 안의 예약 구역(파일 offset >= 0x1000, p_vaddr != p_offset). */
.section .guest_phdr,"a",%progbits
.balign 8
    .ascii "DPPHDR01"
    .space 8 * 32
/* NOBITS: mock.ld가 32 B 앵커를 파일 기반 .data 마지막 페이지와 익명 .bss 페이지 경계에 둔다. */
.section .guest_anchor,"aw",%nobits
.balign 8
.hidden guest_anchor
guest_anchor:
    .space 32
.section .note.GNU-stack,"",%progbits
