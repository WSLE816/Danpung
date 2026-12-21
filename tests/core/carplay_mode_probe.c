/* SPDX-License-Identifier: GPL-3.0-or-later */
#include "d_carplay_host.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void write_blob(const char *prefix, int mode, void *data, unsigned len) {
    char name[64];
    int n = snprintf(name, sizeof(name), "%s-%d.bplist", prefix, mode);
    assert(n > 0 && (size_t)n < sizeof(name));
    FILE *out = fopen(name, "wb");
    assert(out && fwrite(data, 1, len, out) == len && !fclose(out));
}

static void check_session(int wireless, int climate, int theme, int caps, int height, int expected, int limited) {
    uint8_t policy[24] = {0x32, 0x50, 0x43, 0x44, 2, 2, 2, 0};
    for (int i = 0; i < 4; i++) policy[8 + i] = (uint32_t)caps >> (8 * i);
    policy[12] = limited == 1 ? 0 : 128;
    policy[13] = limited == 1 ? 5 : 7;
    policy[14] = (climate << 1) | (theme << 2) | (limited == 1 ? 1 : limited == 2 ? 32 : 0);
    policy[18] = (uint8_t)height;
    policy[19] = (uint8_t)(height >> 8);
    policy[21] = 255;
    DcpHostSession *s = dcp_host_new();
    assert(s && dcp_host_info(s, policy, sizeof(policy), wireless, 1) == expected);
    int approved = dcp_host_setup(s, 15);
    /* Only wide full-screen sessions admit VSP. */
    assert(approved == (expected == 0 ? -1 : expected == 1 ? 5 : 15));
    assert(dcp_host_accepts_port(s, 7130) == (expected != 0));
    assert(dcp_host_accepts_port(s, 7132) == (expected == 2));
    assert(dcp_host_accepts_port(s, 7135) == (expected == 2));
    uint32_t tickets[4] = {0};
    assert(dcp_host_appearance_tick(s, 1, tickets) == (expected == 2 ? 3 : expected));
    int active = 0;
    for (int i = 0; i < 4; ++i) if (tickets[i]) active |= 1 << i;
    assert(active == (expected == 2 ? 13 : expected));
    DcpDimensions maximum = {limited == 1 ? 1280 : 1920, 720};
    DcpDimensions defaults = {292, 110}, display = {0}, panel = {0};
    assert(dcp_host_ax1_physical(s, maximum, maximum, defaults, &display, &panel) == 0);
    if (height == 203 || !expected) {
        unsigned char stock[1024], overlay[8192], catalog[20000];
        FILE *in = fopen("stock.bplist", "rb");
        assert(in);
        size_t len = fread(stock, 1, sizeof(stock), in);
        assert(feof(in) && !ferror(in) && !fclose(in));
        int n = dcp_host_catalog(s, catalog, sizeof(catalog));
        int m = dcp_host_display_overlay(s, stock, len, maximum, overlay, sizeof(overlay));
        if (expected) {
            assert(n > 0 && m > 0);
            write_blob("catalog", expected, catalog, (unsigned)n);
            write_blob("overlay", expected, overlay, (unsigned)m);
        } else assert(n == 0 && m == 0);
    }
    dcp_host_free(s);
}

static void check_link(const char *dir) {
    DcpLinkWorker *w = dcp_link_start((const uint8_t *)dir, strlen(dir), 17);
    assert(w && dcp_link_request(w, (const uint8_t *)"HTTP/1.1", 8, 10) == 1);
    DcpLinkEvent trace[] = {
        {DCP_END, 11, 4, 0, 0, 0},
        {DCP_SCREEN, 12, 2, 512, 4, -6722},
        {DCP_SCREEN, 15, 1, 128, 0, -6753},
        {DCP_END, 51, 2, -5, 0, 0},
    };
    for (size_t i = 0; i < sizeof(trace)/sizeof(trace[0]); ++i)
        assert(dcp_link_event(w, &trace[i]) == 1);
    uint32_t drops = 99;
    assert(dcp_link_finish(w, &drops) == 0 && drops == 0);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    check_session(0, 1, 1, 0x1fffffff, 203, 0, 0);
    check_session(1, 0, 1, 0x1fffffff, 203, 0, 0);
    check_session(1, 1, 1, -1, 203, 0, 0);
    for (int h = 97; h <= 403; ++h) {
        check_session(1, 1, 0, 0x1fffffff, h, 1, 0);
        check_session(1, 1, 1, 0x1fffffff, h, 2, 0);
        for (int limit = 1; limit <= 2; ++limit) {
            check_session(1, 1, 0, 0x1fffffff, h, 0, limit);
            check_session(1, 1, 1, 0x1fffffff, h, 0, limit);
        }
    }
    check_link(argv[1]);
    return 0;
}
