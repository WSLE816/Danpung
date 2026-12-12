/* SPDX-License-Identifier: GPL-3.0-or-later */
.syntax unified
.arch armv7-a
.arm
.text
.global _start
.type _start, %function
_start:
    ldr r0, [sp]
    add r1, sp, #4
    bl guest_main
    @ exit_group: libDCarPlay.so의 분리된 진단 워커 스레드까지 함께 끝낸다.
    mov r7, #248
    svc #0
.size _start, .-_start
.section .note.GNU-stack,"",%progbits
