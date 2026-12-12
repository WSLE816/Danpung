/* 합성 본문 두 건을 각각 새 경계에서 읽고, 취소·영구 유실을 같은 시계에서 비교한다. */
#define main ordinary_screen_test
#include "screen_grace_test.c"
#undef main

static void replay(unsigned sender_ms, unsigned delay, int signal, unsigned received) {
    enum { total = 197769, header_size = CPC_SCREEN_HEADER_BYTES };
    const unsigned cap = CPC_SCREEN_GRACE_MS;
    unsigned expected_wait = sender_ms < cap ? sender_ms : cap;
    struct cpc_screen_io io = fixture();
    struct cpc_screen_frame f;
    unsigned char h[header_size], *body = malloc(total - header_size);
    CHECK(body && received >= header_size && received < total);
    io.sender_left = sender_ms;
    buffered_header(&f, &io, h);
    fill(body, header_size, received - header_size);
    io.cursor = received;
    add(&io, delay, total - received, signal, 0);
    unsigned start = io.now;
    int rc = cpc_screen_read_part(&f, &io, CPC_SCREEN_BODY, body, total - header_size,
                                  received - header_size, CPC_SCREEN_TIMEOUT);
    int wanted = delay >= expected_wait ? CPC_SCREEN_TIMEOUT : signal;
    CHECK(rc == wanted && f.got == (wanted ? received : total));
    CHECK(io.now-start == (delay < expected_wait ? delay : expected_wait));
    CHECK(io.reads == (wanted ? 0 : 1));
    if (!wanted) expect_bytes(body, header_size, total - header_size);
    printf("cap=%u sender=%u tail=%u signal=%d wait=%u bytes=%u rc=%d\n",
           cap, sender_ms, delay, signal, io.now-start, f.got, rc);
    free(body);
}

/* Fair apples-to-apples 4-model x 7-scenario comparison (Decision 1.3: #38 vs shipped frame reader). */
struct net_ev {
    unsigned wait_ms;
    unsigned bytes;
    int cancel;
};

struct bench_result {
    int rc;
    int frame_ok;
    int teardowns;
    unsigned elapsed_ms;
    int recover_ms;          /* -1 when no auto-recovery or N/A */
    int recover_owner_ms;    /* elapsed + Owner(350ms WAIT_STOP + 100ms RequestUI) on timeout */
    unsigned received;
};

enum {
    BENCH_TOTAL = 197769u,
    BENCH_HEADER = CPC_SCREEN_HEADER_BYTES,
    BENCH_PARTIAL = 20272u,
    OWNER_WAIT_STOP_MS = 350u,
    OWNER_REQUEST_UI_MS = 100u,
    OWNER_RECOVERY_MS = OWNER_WAIT_STOP_MS + OWNER_REQUEST_UI_MS
};

static struct bench_result run_per_eagain_model(unsigned per_eagain_ms, int has_owner,
                                                unsigned initial_got,
                                                const struct net_ev *evs, unsigned n) {
    struct bench_result r = {0, 0, 0, 0, -1, -1, initial_got};
    for (unsigned i = 0; i < n && r.received < BENCH_TOTAL; ++i) {
        if (evs[i].cancel) {
            if (evs[i].wait_ms < per_eagain_ms) {
                r.elapsed_ms += evs[i].wait_ms;
                r.rc = CPC_SCREEN_CANCEL;
            } else {
                r.elapsed_ms += per_eagain_ms;
                r.rc = CPC_SCREEN_TIMEOUT;
                r.teardowns = 1;
            }
            break;
        }
        if (evs[i].wait_ms >= per_eagain_ms) {
            r.elapsed_ms += per_eagain_ms;
            r.rc = CPC_SCREEN_TIMEOUT;
            r.teardowns = 1;
            break;
        }
        r.elapsed_ms += evs[i].wait_ms;
        r.received += evs[i].bytes;
    }
    if (r.rc == 0 && r.received == BENCH_TOTAL) {
        r.frame_ok = 1;
    } else if (r.rc == CPC_SCREEN_TIMEOUT) {
        r.recover_owner_ms = (int)(r.elapsed_ms + OWNER_RECOVERY_MS);
        r.recover_ms = has_owner ? r.recover_owner_ms : -1;
    }
    return r;
}

static struct bench_result run_grace_model(unsigned initial_got,
                                           const struct net_ev *evs, unsigned n) {
    struct bench_result r = {0, 0, 0, 0, -1, -1, initial_got};
    struct net_ev rem[16];
    CHECK(n <= 16u);
    for (unsigned i = 0; i < n; ++i) rem[i] = evs[i];

    /* Phase 1: OEM read_fn(..., 0xffff0000u) with 200 ms per-EAGAIN wait. */
    unsigned idx = 0;
    int initial_rc = 0;
    while (idx < n && r.received < BENCH_TOTAL) {
        if (rem[idx].cancel) {
            if (rem[idx].wait_ms < 200u) {
                r.elapsed_ms += rem[idx].wait_ms;
                initial_rc = CPC_SCREEN_CANCEL;
                break;
            }
            r.elapsed_ms += 200u;
            rem[idx].wait_ms -= 200u;
            initial_rc = CPC_SCREEN_TIMEOUT;
            break;
        }
        if (rem[idx].wait_ms < 200u) {
            r.elapsed_ms += rem[idx].wait_ms;
            r.received += rem[idx].bytes;
            idx++;
            continue;
        }
        r.elapsed_ms += 200u;
        rem[idx].wait_ms -= 200u;
        initial_rc = CPC_SCREEN_TIMEOUT;
        break;
    }

    if (initial_rc == CPC_SCREEN_CANCEL) {
        r.rc = CPC_SCREEN_CANCEL;
        return r;
    }

    /* Phase 2: Production frame reader via the host static library. */
    struct cpc_screen_io io = fixture();
    struct cpc_screen_frame f;
    unsigned char h[BENCH_HEADER];
    unsigned char *body = malloc(BENCH_TOTAL - BENCH_HEADER);
    CHECK(body != NULL);
    io.now = 1000u + r.elapsed_ms;
    io.sender_left = 60000u;
    if (r.received >= BENCH_HEADER) {
        buffered_header(&f, &io, h);
        fill(body, BENCH_HEADER, r.received - BENCH_HEADER);
        io.cursor = r.received;
        for (unsigned j = idx; j < n && io.count < 8u; ++j) {
            add(&io, rem[j].wait_ms, rem[j].bytes, rem[j].cancel ? CPC_SCREEN_CANCEL : 0, 0);
        }
        unsigned start = io.now;
        r.rc = cpc_screen_read_part(&f, &io, CPC_SCREEN_BODY, body,
                                    BENCH_TOTAL - BENCH_HEADER,
                                    r.received - BENCH_HEADER, initial_rc);
        r.elapsed_ms += io.now - start;
        r.received = f.got;
        if (r.rc == 0) {
            CHECK(f.got == BENCH_TOTAL);
            expect_bytes(body, BENCH_HEADER, BENCH_TOTAL - BENCH_HEADER);
            r.frame_ok = 1;
        } else if (r.rc == CPC_SCREEN_TIMEOUT) {
            r.teardowns = 1;
            r.recover_owner_ms = (int)(r.elapsed_ms + OWNER_RECOVERY_MS);
            r.recover_ms = r.recover_owner_ms;
        }
    } else {
        /* Header not yet started (got == 0): idle check must never arm grace. */
        cpc_screen_frame_begin(&f);
        r.rc = cpc_screen_read_part(&f, &io, CPC_SCREEN_HEADER, h, BENCH_HEADER, 0u, initial_rc);
        CHECK(!f.used && io.polls == 0);
    }
    free(body);
    return r;
}

static void check_cancel_inside_grace(void) {
    struct cpc_screen_io io = fixture();
    struct cpc_screen_frame f;
    unsigned char h[BENCH_HEADER];
    unsigned char *body = malloc(BENCH_TOTAL - BENCH_HEADER);
    CHECK(body != NULL);
    buffered_header(&f, &io, h);
    fill(body, BENCH_HEADER, BENCH_PARTIAL - BENCH_HEADER);
    io.cursor = BENCH_PARTIAL;
    add(&io, 4u, 0u, CPC_SCREEN_CANCEL, 0);
    unsigned start = io.now;
    int rc = cpc_screen_read_part(&f, &io, CPC_SCREEN_BODY, body,
                                  BENCH_TOTAL - BENCH_HEADER,
                                  BENCH_PARTIAL - BENCH_HEADER, CPC_SCREEN_TIMEOUT);
    CHECK(rc == CPC_SCREEN_CANCEL && (io.now - start) == 4u && io.reads == 0);
    free(body);
}

static void run_comparison(const char *model) {
    const unsigned tail = BENCH_TOTAL - BENCH_PARTIAL;
    struct {
        const char *name;
        unsigned initial_got;
        unsigned count;
        struct net_ev evs[12];
    } scenarios[7] = {
        { "clean_idle", 0u, 1u, { { 5u, BENCH_TOTAL, 0 } } },
        { "stall_450ms", BENCH_PARTIAL, 1u, { { 450u, tail, 0 } } },
        { "stall_800ms", BENCH_PARTIAL, 1u, { { 800u, tail, 0 } } },
        { "stall_3000ms", BENCH_PARTIAL, 1u, { { 3000u, tail, 0 } } },
        { "trickle_10x1500ms", BENCH_PARTIAL, 11u, {
            { 1500u, 1u, 0 }, { 1500u, 1u, 0 }, { 1500u, 1u, 0 }, { 1500u, 1u, 0 },
            { 1500u, 1u, 0 }, { 1500u, 1u, 0 }, { 1500u, 1u, 0 }, { 1500u, 1u, 0 },
            { 1500u, 1u, 0 }, { 1500u, 1u, 0 }, { 60000u, tail - 10u, 0 }
        } },
        { "dead_midframe_to_recovered", BENCH_PARTIAL, 1u, { { 60000u, tail, 0 } } },
        { "cancel_during_stall", BENCH_PARTIAL, 1u, { { 4u, 0u, 1 } } },
    };

    int is_grace = strcmp(model, "danpung_r1_600ms") == 0 || strcmp(model, "hybrid_1500ms") == 0;
    if (is_grace) check_cancel_inside_grace();

    for (unsigned i = 0; i < 7u; ++i) {
        struct bench_result r;
        if (strcmp(model, "stock_200ms") == 0) {
            r = run_per_eagain_model(200u, 0, scenarios[i].initial_got,
                                     scenarios[i].evs, scenarios[i].count);
        } else if (strcmp(model, "upstream_38_10s") == 0) {
            r = run_per_eagain_model(10000u, 0, scenarios[i].initial_got,
                                     scenarios[i].evs, scenarios[i].count);
        } else if (is_grace) {
            r = run_grace_model(scenarios[i].initial_got,
                                scenarios[i].evs, scenarios[i].count);
        } else {
            fprintf(stderr, "unknown model: %s\n", model);
            exit(2);
        }
        printf("model=%s scenario=%s cap=%u elapsed_ms=%u teardowns=%d frame_ok=%d "
               "recover_ms=%d recover_owner_ms=%d bytes=%u rc=%d\n",
               model, scenarios[i].name, CPC_SCREEN_GRACE_MS,
               r.elapsed_ms, r.teardowns, r.frame_ok,
               r.recover_ms, r.recover_owner_ms, r.received, r.rc);
    }
}

int main(int argc, char **argv) {
    if (argc >= 3 && strcmp(argv[1], "compare") == 0) {
        run_comparison(argv[2]);
        return 0;
    }
    static const unsigned budgets[] = {5, 599, 600, 700, 1200, 10000, 30000};
    for (unsigned i=0; i<sizeof(budgets)/sizeof(budgets[0]); ++i) {
        unsigned n=budgets[i];
        replay(n, 450, 0, 20272);
        replay(n, 800, 0, 20272);
        replay(n, 15000, 0, 20272);
        replay(n, 4, CPC_SCREEN_CANCEL, 20272);
    }
    return 0;
}
