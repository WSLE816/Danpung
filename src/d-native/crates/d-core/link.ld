/* SPDX-License-Identifier: GPL-3.0-or-later */
/* LLD 빌드 호스트 식별 문자열을 제거한다. musl의 ARM 예외 테이블은 보존한다. */
SECTIONS { /DISCARD/ : { *(.comment) } } INSERT AFTER .bss;
