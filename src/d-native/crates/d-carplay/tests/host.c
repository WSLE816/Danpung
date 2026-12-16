/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 서로 다른 세션과 실제 UNIX 소켓을 통해 공개 C 헤더와 정적 라이브러리를 대조한다. */
#include "d_carplay_host.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

void queue_frame_test(void);

static void modes_and_appearance(void) {
    uint8_t frame[24] = {0x32, 0x50, 0x43, 0x44, 2, 2, 2, 0,
                         0, 0, 0, 0, 0, 5, 7, 0, 199, 0, 0, 0, 0, 255, 0, 0};
    DcpHostSession *s = dcp_host_new();
    DcpPolicyMailbox *mailbox = dcp_policy_new();
    assert(s && mailbox && dcp_host_info_from(s, mailbox, 1, 1) == 0);
    assert(dcp_policy_sync(mailbox, frame, sizeof frame) == 0);
    assert(dcp_policy_sync(mailbox, frame, sizeof frame - 1) == -1);
    assert(dcp_host_info_from(s, mailbox, 1, 1) == 0);
    dcp_host_free(s);
    s = dcp_host_new();
    assert(s && dcp_host_info_from(s, mailbox, 1, 1) == 2);
    dcp_policy_free(mailbox);
    /* 0.9.7-r4: compact (Casper) Dock::Auto omits /info viewAreas, so SETUP drops VIEW_AREAS (bit 2). */
    assert(dcp_host_setup(s, 15) == 11);
    uint8_t vspi[14480];
    assert(dcp_host_catalog(s, NULL, 0) == (int)sizeof vspi);
    assert(dcp_host_catalog(s, vspi, sizeof vspi - 1) < 0);
    assert(dcp_host_catalog(s, vspi, sizeof vspi) == (int)sizeof vspi);
    assert(!memcmp(vspi, "bplist00", 8));
    uint32_t t[4];
    assert(dcp_host_appearance_tick(s, 1, t) == 3 && t[1] == 0);
    dcp_host_appearance_complete(s, t[0], 0, 200);
    dcp_host_appearance_complete(s, t[2], 0, 403);
    dcp_host_appearance_complete(s, t[3], 0, 204);
    assert(dcp_host_stream_opened(s, 7135) == 1);
    for (int i = 0; i < 240; ++i) assert(dcp_host_appearance_tick(s, 0, t) == 0);
    assert(dcp_host_appearance_tick(s, 1, t) == 0);
    assert(dcp_host_appearance_tick(s, 1, t) == 2 && t[2] == 0);
    DcpDimensions px = {1280, 720}, defaults = {240, 135}, display, panel;
    assert(dcp_host_ax1_physical(s, px, px, defaults, &display, &panel) == 1);
    assert(display.width == 200 && display.height == 113);
    assert(panel.width == display.width && panel.height == display.height);
    FILE *f = fopen("stock.bplist", "rb");
    uint8_t stock[1024], overlay[4096];
    assert(f);
    size_t length = fread(stock, 1, sizeof stock, f);
    assert(feof(f) && !ferror(f) && !fclose(f));
    int need = dcp_host_display_overlay(s, stock, length, px, NULL, 0);
    assert(need > 0 && need <= (int)sizeof overlay);
    assert(dcp_host_display_overlay(s, stock, length, px, overlay, sizeof overlay) == need);
    f = fopen("overlay.bplist", "wb");
    assert(f && fwrite(overlay, 1, (size_t)need, f) == (size_t)need && !fclose(f));
    assert(dcp_host_setup(s, 5) == 1 && dcp_host_setup(s, 15) == 1);
    assert(dcp_host_accepts_port(s, 7131) == 1 && dcp_host_stream_opened(s, 7135) == 0);
    assert(dcp_host_info(s, frame, sizeof frame, 1, 0) == 0);
    assert(dcp_host_info(s, frame, sizeof frame, 1, 1) == 0);
    dcp_host_free(s);
    s = dcp_host_new();
    assert(s && dcp_host_info(s, frame, sizeof frame, 0, 1) == 0);
    assert(dcp_host_info(s, frame, sizeof frame - 1, 1, 1) < 0);
    assert(dcp_host_ax1_physical(s, px, px, defaults, &display, &panel) == 0);
    dcp_host_free(s);

    /* DiPlay flags: FLAG_SYNC_MAIN_MAP (0x8000) issues target 1 (MainMap) + Casper 85% <= 245 mm clamp. */
    uint8_t sync_frame[24] = {0x32, 0x50, 0x43, 0x44, 2, 2, 2, 0,
                              0, 0, 0, 0, 0xb0, 4, 0x47, 0x80, 0, 0, 0, 0, 0, 255, 0, 0};
    s = dcp_host_new();
    assert(s && dcp_host_info(s, sync_frame, sizeof sync_frame, 1, 1) == 2);
    assert(dcp_host_setup(s, 15) == 11);
    assert(dcp_host_appearance_tick(s, 1, t) == 4 && t[0] != 0 && t[1] != 0 && t[2] != 0 && t[3] != 0);
    DcpDimensions full1200 = {1200, 720}, split800 = {800, 720}, disp_split, panel_split;
    assert(dcp_host_ax1_physical(s, full1200, full1200, defaults, &display, &panel) == 1);
    assert(dcp_host_ax1_physical(s, split800, full1200, defaults, &disp_split, &panel_split) == 1);
    assert(display.width == 245 && display.height == 147);
    assert(disp_split.width == 163 && disp_split.height == 147);
    dcp_host_free(s);
}

static void screen_reads(void) {
    static const uint32_t caps[] = {600, 1200, 1500, 10000};
    int data[2], cancel[2], command[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, data));
    assert(!pipe(cancel));
    assert(!pipe(command));
    for (size_t i = 0; i < sizeof caps / sizeof caps[0]; ++i) {
        DcpFrameGrace frame = {0};
        uint8_t hdr[128] = {0}, body[3] = {1, 0, 0};
        assert(!dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_HEADER,
                                    hdr, sizeof hdr, 128, 0, caps[i], caps[i]));
        assert(write(data[1], "xy", 2) == 2);
        assert(!dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_BODY,
                                    body, sizeof body, 1, -6722, caps[i], caps[i]));
        assert(frame.got == 131 && frame.cap_ms == caps[i] && memcmp(body, "\001xy", 3) == 0);
    }
    DcpFrameGrace frame = {0};
    uint8_t hdr[128] = {0};
    assert(write(cancel[1], "c", 1) == 1);
    assert(dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_HEADER,
                               hdr, sizeof hdr, 1, -6722, 2000, 1500) == -6723);
    close(data[0]); close(data[1]); close(cancel[0]); close(cancel[1]);
    close(command[0]); close(command[1]);
}

static void link_record(const char *dir) {
    DcpLinkWorker *w = dcp_link_start((const uint8_t *)dir, strlen(dir), 17);
    assert(w);
    DcpLinkEvent events[] = {
        {DCP_KEEPALIVE, 10, 3, 0, 0, 0},
        {DCP_END, 20, 4, 0, 0, 0},
        {DCP_SCREEN, 30, 3, 128, 42, -6722},
        {DCP_SCREEN, 32, 1, 128, 0, -6753},
        {DCP_END, 45, 1, -5, 0, 0},
    };
    assert(dcp_link_request(w, (const uint8_t *)"HTTP/1.1", 8, 9) == 1);
    for (size_t i = 0; i < sizeof events / sizeof events[0]; ++i)
        assert(dcp_link_event(w, &events[i]) == 1);
    uint32_t drops = 100;
    assert(dcp_link_finish(w, &drops) == 0 && drops == 0);
    char path[4096], row[1024];
    int n = snprintf(path, sizeof path, "%s/danpung-cpc.link", dir);
    assert(n > 0 && (size_t)n < sizeof path);
    FILE *f = fopen(path, "rb");
    assert(f);
    size_t bytes = fread(row, 1, sizeof row - 1, f);
    assert(bytes && feof(f) && !ferror(f));
    row[bytes] = '\0';
    assert(fclose(f) == 0);
    assert(strstr(row, "\nfirst_end=4\n") && strstr(row, "\nreal_end=1\n"));
    assert(strstr(row, "\nlast_scr_err=-6722\n") && strstr(row, "\ndt_http_ms=36\n"));
    assert(strstr(row, "dt_ka3_ms=35\n"));

    DcpThemeFiles *theme = dcp_theme_open((const uint8_t *)dir, strlen(dir),
                                         (const uint8_t *)dir, strlen(dir));
    assert(theme && dcp_theme_validate(theme, NULL, 0, 0) < 0);
    f = fopen("cptheme.on", "wb");
    assert(f && !fclose(f));
    assert(dcp_theme_note(theme, 3) < 0);
    f = fopen("cpclimate.on", "wb");
    assert(f && !fclose(f));
    assert(dcp_theme_note(theme, 3) == 0);
    dcp_theme_close(theme);
    f = fopen("danpung-theme.req", "rb");
    assert(f && fgets(row, sizeof row, f) && !strcmp(row, "1 1 0 3\n") && !fclose(f));
}

int main(int argc, char **argv) {
    assert(argc == 2 && sizeof(void *) == 8 && sizeof(DcpFrameGrace) == 24);
    modes_and_appearance();
    screen_reads();
    queue_frame_test();
    link_record(argv[1]);
    puts("CarPlay host C ABI OK");
    return 0;
}
