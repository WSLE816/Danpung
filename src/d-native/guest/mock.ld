/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 실물 libCarPlayAudio.so(RW p_offset 0x8d84 -> p_vaddr 0x9d84)처럼 p_vaddr != p_offset인 배치.
   - 최소 p_vaddr 0x10000: 적재 편향 != offset 0 VMA 시작
   - 헤더 R·RX·RW 세 PT_LOAD가 모두 파일 offset 0 페이지를 매핑(offset 0 읽기 VMA 복수)
   - RX p_vaddr = p_offset + 0x11000, RW p_vaddr = p_offset + 0x12000(페이지 비정렬 시작)
   - RX 안 파일 offset >= 0x1000의 .guest_phdr: host.c가 e_phoff를 이곳으로 옮긴 사본을 적재한다
   - NOBITS 앵커 32 B가 파일 기반 마지막 .data 페이지와 익명 .bss 페이지에 걸친다. */
PHDRS {
  hdr PT_LOAD FILEHDR PHDRS FLAGS(4);
  rx PT_LOAD FLAGS(5);
  rw PT_LOAD FLAGS(6);
  dynamic PT_DYNAMIC FLAGS(6);
  stack PT_GNU_STACK FLAGS(6);
}
SECTIONS {
  . = 0x10000 + SIZEOF_HEADERS;
  .hash : { *(.hash) } :hdr
  .gnu.hash : { *(.gnu.hash) } :hdr
  .dynsym : { *(.dynsym) } :hdr
  .dynstr : { *(.dynstr) } :hdr
  . = . + 0x1000;
  .text : { *(.text*) } :rx
  /* RX 안에서 파일 offset 0x1000 이상(va = off + 0x11000)에 Phdr[] 사본 구역을 둔다. */
  . = ALIGN(0x1000) + 0x40;
  .guest_phdr : { KEEP(*(.guest_phdr)) } :rx
  .guest_footer : { KEEP(*(.guest_footer)) } :rx
  . = ALIGN(0x1000) + (. & 0xfff);
  .dynamic : { *(.dynamic) } :rw :dynamic
  /* 빈 .data가 고아로 NOBITS 뒤에 놓이면 p_filesz가 앵커까지 늘어난다. PROGBITS는 앵커 앞에 둔다. */
  .data : { *(.data*) } :rw
  . = ALIGN(. + 16, 0x1000) - 16;
  .guest_anchor (NOLOAD) : { KEEP(*(.guest_anchor)) } :rw
  .bss (NOLOAD) : { *(.bss*) *(COMMON) } :rw
  ASSERT(ADDR(.guest_anchor) + 16 == ALIGN(ADDR(.guest_anchor), 0x1000),
         "guest_anchor must straddle a page boundary")
  ASSERT(ADDR(.data) + SIZEOF(.data) <= ADDR(.guest_anchor),
         "PROGBITS must end before guest_anchor (file-backed .data / anonymous .bss)")
  ASSERT(ADDR(.guest_phdr) >= 0x12000, "guest_phdr must sit at RX file offset >= 0x1000")
  /DISCARD/ : { *(.ARM.exidx* .ARM.extab* .eh_frame* .comment .note*) }
}
