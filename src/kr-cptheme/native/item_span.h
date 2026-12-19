/* SPDX-License-Identifier: GPL-3.0-or-later
 * Freestanding PIC iAP2 TLV span validator for Danpung.
 * Validates top-level [be16 len][be16 id] spans and 0x5204 LaneGuidanceInformation
 * nested id==2 (LaneInformation) sub-TLV spans before any native allocation or notify.
 */
#ifndef DANPUNG_ITEM_SPAN_H
#define DANPUNG_ITEM_SPAN_H

#define DP_SPAN_SUCCESS 0
#ifndef __ASSEMBLER__
#include <stddef.h>
#include <stdint.h>

#define DP_IAP2_MAX_PAYLOAD 65535u
#define DP_LANE_INFO_GROUP_ID 2u

enum dp_span_result {
    DP_SPAN_OK = DP_SPAN_SUCCESS,
    DP_SPAN_ARGUMENT,
    DP_SPAN_LIMIT,
    DP_SPAN_HEADER,
    DP_SPAN_LENGTH
};

/* Validates exact top-level [be16 length][be16 id] TLV span over [bytes, bytes + size).
 * Sets *item_count = 0 on every failure and publishes the exact count only on DP_SPAN_OK. */
enum dp_span_result dp_check_item_span(const uint8_t *bytes, size_t size,
                                       size_t byte_limit, size_t item_limit,
                                       size_t *item_count);

/* Validates an iAP2 0x5204 LaneGuidanceInformation payload received with a signed ABI length:
 * - rejects negative/zero length, >65535 length, and NULL payload;
 * - validates exact top-level TLV consumption (item_len >= 4, no overrun, no trailing 1..3 B);
 * - validates every nested id==2 (LaneInformation) group for non-empty exact sub-TLV consumption.
 * Imposes no arbitrary tight cap on total bytes (<65536), top-level items, or lane groups. */
enum dp_span_result dp_validate_lane_guidance(const uint8_t *payload, int payload_len,
                                              size_t *top_count);

#endif /* !__ASSEMBLER__ */
#endif /* DANPUNG_ITEM_SPAN_H */
