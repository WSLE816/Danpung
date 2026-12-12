/* SPDX-License-Identifier: GPL-3.0-or-later */
SECTIONS {
  /DISCARD/ : { *(.comment .ARM.exidx* .ARM.extab* .eh_frame* .note.gnu.build-id) }
}
INSERT AFTER .text;
