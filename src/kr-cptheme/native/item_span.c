/* SPDX-License-Identifier: GPL-3.0-or-later
 * Freestanding PIC iAP2 TLV span validator for Danpung.
 */
#include "item_span.h"

static size_t dp_be16(const uint8_t *p)
{
    return ((size_t)p[0] << 8) | (size_t)p[1];
}

enum dp_span_result dp_check_item_span(const uint8_t *bytes, size_t size,
                                       size_t byte_limit, size_t item_limit,
                                       size_t *item_count)
{
    const size_t header_size = 4;
    size_t remaining = size;
    size_t count = 0;

    if (item_count == NULL)
        return DP_SPAN_ARGUMENT;
    *item_count = 0;
    if (bytes == NULL && size != 0)
        return DP_SPAN_ARGUMENT;
    if (size > byte_limit)
        return DP_SPAN_LIMIT;
    while (remaining != 0) {
        if (remaining < header_size)
            return DP_SPAN_HEADER;
        size_t item_size = dp_be16(bytes);
        if (item_size < header_size || item_size > remaining)
            return DP_SPAN_LENGTH;
        if (count == item_limit)
            return DP_SPAN_LIMIT;
        ++count;
        remaining -= item_size;
        bytes += item_size;
    }
    *item_count = count;
    return DP_SPAN_OK;
}

enum dp_span_result dp_validate_lane_guidance(const uint8_t *payload, int payload_len,
                                              size_t *top_count)
{
    if (top_count == NULL)
        return DP_SPAN_ARGUMENT;
    *top_count = 0;
    if (payload_len <= 0)
        return DP_SPAN_LENGTH;
    if (payload == NULL)
        return DP_SPAN_ARGUMENT;
    if ((unsigned int)payload_len > DP_IAP2_MAX_PAYLOAD)
        return DP_SPAN_LIMIT;

    size_t size = (size_t)(unsigned int)payload_len;
    size_t count = 0;
    enum dp_span_result rc = dp_check_item_span(payload, size, DP_IAP2_MAX_PAYLOAD,
                                                size >> 2, &count);
    if (rc != DP_SPAN_OK)
        return rc;
    if (count == 0)
        return DP_SPAN_LENGTH;

    size_t offset = 0;
    while (offset < size) {
        size_t item_size = dp_be16(payload + offset);
        size_t item_id = dp_be16(payload + offset + 2);
        if (item_id == DP_LANE_INFO_GROUP_ID) {
            size_t body_len = item_size - 4;
            size_t sub_count = 0;
            if (body_len < 4)
                return DP_SPAN_LENGTH;
            rc = dp_check_item_span(payload + offset + 4, body_len, body_len,
                                    body_len >> 2, &sub_count);
            if (rc != DP_SPAN_OK)
                return rc;
            if (sub_count == 0)
                return DP_SPAN_LENGTH;
        }
        offset += item_size;
    }

    *top_count = count;
    return DP_SPAN_OK;
}
