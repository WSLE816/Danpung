/* SPDX-License-Identifier: GPL-3.0-or-later
 * Danpung CarPlay Core trampoline (Micro-ABI v2). From CarPlay Ultra-Lite 1.0.0 cp-climate M1/M2
 * (GPL-3.0-or-later), modified 2026-12-08 for Danpung r2: the C hooks moved to libDCarPlay.so.
 * The table holds 32-bit offsets relative to the table itself, to places in the KR stock
 * libCarPlayCore.so. The native porter fills it from the library's own dynamic symbol and
 * relocation tables. Every row keeps its r1 index (danpung_contract.toml D_CP_REL_WORDS).
 * Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI). */
#ifndef CPC_H
#define CPC_H

#define T_ORIG_INFO   0   /* AirPlayCopyServerInfo (Thumb)                            */
#define T_RET_INFO    1   /* after its call in _requestProcessInfo (Thumb)            */
#define T_RET_SETUP   2   /* after the eventPort reply in AirPlayReceiverSessionSetup */
#define T_LOGCAT      3   /* gLogCategory_AirPlayReceiverCore                         */
#define T_GOT_DKEY    4   /* GOT slot: kCFLDictionaryKeyCallBacksCFLTypes             */
#define T_GOT_DVAL    5   /* GOT slot: kCFLDictionaryValueCallBacksCFLTypes           */
#define T_GOT_ARR     6   /* GOT slot: kCFLArrayCallBacksCFLTypes                     */
#define T_CFDictionaryGetValue          7
#define T_CFDictionarySetValue          8
#define T_CFRelease                     9
#define T_CFBinaryPlistV0CreateWithData 10
#define T_CFArrayGetCount               11
#define T_CFArrayGetValueAtIndex        12
#define T_CFEqual                       13
#define T_CFArrayCreateMutable          14
#define T_CFArrayAppendValue            15
#define T_CFDictionaryCreateMutable     16
#define T_CFDictionarySetInt64          17
#define T_CFStringGetCStringPtr         18
#define T_CFStringCreateWithCString     19
#define T_LogPrintF                     20
#define T_CFGetTypeID                   21
#define T_CFArrayGetTypeID              22
#define T_CFStringGetTypeID             23
#define T_CFDictionaryGetTypeID         24
#define T_CFDictionaryApplyFunction     25
#define T_RET_STREAM_STOCK              26   /* DiPO's own unsupported-stream path (Thumb) */
#define T_RET_STREAM_DONE               27   /* next stream in the SETUP (Thumb)          */
#define T_DERIVE_STREAM_KEYS            28   /* DataStream-Salt<seed> keys (Thumb)        */
#define T_ADD_STREAM_REPLY              29   /* append to the reply's "streams" (Thumb)   */
#define T_CFDictionaryGetInt64          30
#define T_RW_LATCH                      31   /* r1 RW latch row: unused in v2, always 0   */
#define T_CALLOC                        32
#define T_FREE                          33
#define T_MEMCPY                        34
#define T_COND_SIGNAL                   35
#define T_COND_WAIT                     36
#define T_UPTICKS                       37
#define T_LINK_KEEPALIVE                38
#define T_SEND_COMMAND                  39
#define T_ASYNC                         40
#define T_CF_RETAIN                     41
#define T_COMMAND_ON_QUEUE              42
#define T_COUNT                         43

/* Directly after the table: "DCE1" and the display completion adapter (relative to the table). */
#define CPC_ENTRY_MAGIC                 0x31454344
#define CPC_BUILD_LABEL                 "DCP097r3"

#endif
