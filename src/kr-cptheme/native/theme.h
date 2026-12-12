/* SPDX-License-Identifier: GPL-3.0-or-later
 * Danpung C2, KR iAP2 library address table (Micro-ABI v2). Each word is relative to theme_table.
 * The row order is the r1 order (danpung_contract.toml D_IAP2_REL_WORDS).
 */
#ifndef DANPUNG_THEME_H
#define DANPUNG_THEME_H
#define T_PACKET_CREATE 0
#define T_PACKET_DESTROY 1
#define T_SESSION_MALLOC 2
#define T_SEND_PACKET 3
#define T_GROUP_RESUME 4
#define T_VALUE_RESUME 5
#define T_WIRELESS_ROWS 6
#define T_FEATURES_RESUME 7
#define T_SET_FEATURE 8
#define T_LANE_GUIDANCE_ORIG 9
#define T_COUNT 10
/* Directly after the table: "DIE1" and the three original-entry adapters (relative to the table). */
#define THEME_ENTRY_MAGIC 0x31454944
#define THEME_BUILD_LABEL "DI2097r3"
#endif
