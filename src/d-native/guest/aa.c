/* SPDX-License-Identifier: GPL-3.0-or-later */
/* host.c에서 호출하는 AA 게스트. 같은 파일을 -DDAA_FIXTURE -mthumb로
   컴파일하고 mock.ld로 공유 링크하면 합성 수신기를 얻는다. */
#include "../include/d_micro_abi_v2.h"

struct packet;
struct callbacks {
    int (*original)(struct packet *);
    void (*event)(struct packet *, int, int, unsigned, const char *, unsigned);
};
struct packet {
    struct callbacks *owner;
    int kind;
    const unsigned char *bytes;
    int length;
    const void *turn, *distance, *assign, *destroy;
    const int *high;
    int reserved[2];
    const void *receiver;
};
_Static_assert(sizeof(struct packet) == 48, "ARM32 packet");

struct aa_guest_probe {
    int ret_value;
    int calls;
    int arg_mismatch;
    int req_high;
    int log_calls;
    const void *exp0;
    int exp1;
    const void *exp2;
    int exp3;
    const void *exp4, *exp5, *exp6, *exp7;
};

#ifdef DAA_FIXTURE
/* 테스트 모듈은 원문과 이벤트를 게스트 자체 콜백으로 되돌려 주고,
   실제 src/kr-aanav/transport.S의 ctx==NULL 폴백 경로도 함께 링크해 검증한다. */
/* 이름으로 확인하는 공개 시험 심볼. 실제 OEM 코드는 포함하지 않는다. */
void aa_receiver_symbol(void)
    __asm__("_ZN24NavigationStatusEndpoint12routeMessageEhtRK10shared_ptrI8IoBufferE");
void aa_receiver_symbol(void) {}

extern const unsigned char *aa_guest_marker_ptr(void) __attribute__((visibility("hidden")));
extern __UINTPTR_TYPE__ aa_guest_nav_addr(void) __attribute__((visibility("hidden")));

int danpung_session_high;
unsigned int danpung_raw_state[128];
static struct aa_guest_probe guest_probe;
static int guest_errno_val;

struct aa_guest_probe *aa_guest_probe_ptr(void) { return &guest_probe; }

static const unsigned int *guest_entry_table(void) {
    __UINTPTR_TYPE__ p = (__UINTPTR_TYPE__)(aa_guest_marker_ptr() + 19);
    const unsigned int *tbl = (const unsigned int *)(((p + 7u) & ~7u) + 4u);
    return (tbl[0] == 0x3345464cu || tbl[0] == 0x3145464cu) ? tbl : 0;
}
int aa_guest_raw_tap(void) {
    const unsigned int *tbl = guest_entry_table();
    if (!tbl) return -1;
    return tbl[0] == 0x3345464cu ? 1 : 0;
}
__attribute__((visibility("hidden"))) __UINTPTR_TYPE__ aa_guest_sink_entry(void) {
    const unsigned int *tbl = guest_entry_table();
    if (!tbl) return 0;
    __UINTPTR_TYPE__ base = aa_guest_nav_addr() & ~1u;
    return (base + (tbl[2] & ~1u)) | 1u;
}
int aa_guest_run_request(unsigned char *out6) {
    const unsigned int *tbl = guest_entry_table();
    if (!tbl) return -1;
    __UINTPTR_TYPE__ base = aa_guest_nav_addr() & ~1u;
    int (*fn)(unsigned char *) = (int (*)(unsigned char *))((base + (tbl[1] & ~1u)) | 1u);
    return fn(out6);
}
__attribute__((visibility("hidden")))
int aa_guest_orig_navbridge_c(const void *a0, int a1, const void *a2, int a3,
                              const void *a4, const void *a5, const void *a6, const void *a7) {
    ++guest_probe.calls;
    if (a0 != guest_probe.exp0 || a1 != guest_probe.exp1 ||
        a2 != guest_probe.exp2 || a3 != guest_probe.exp3 ||
        a4 != guest_probe.exp4 || a5 != guest_probe.exp5 ||
        a6 != guest_probe.exp6 || a7 != guest_probe.exp7) {
        guest_probe.arg_mismatch = 1;
    }
    return guest_probe.ret_value;
}

int danpung_open_plt(const char *path, int flags) {
    (void)path; (void)flags;
    return guest_probe.req_high ? 7 : -1;
}
int danpung_read_plt(int fd, unsigned char *buf, unsigned len) {
    if (fd != 7 || len < 4) return -1;
    buf[0] = '5'; buf[1] = '.'; buf[2] = '1'; buf[3] = '\n';
    return 4;
}
int danpung_close_plt(int fd) { (void)fd; return 0; }
int danpung_log_plt(int id, int prio, const char *tag, const char *fmt) {
    (void)id; (void)prio; (void)tag; (void)fmt;
    ++guest_probe.log_calls;
    return 0;
}
int danpung_clock_gettime_plt(int id, void *ts) { (void)id; (void)ts; return 0; }
int *danpung_errno_plt(void) { return &guest_errno_val; }
int danpung_fstat_plt(int fd, void *st) { (void)fd; (void)st; return -1; }
void *danpung_malloc_plt(unsigned n) { (void)n; return 0; }
void *danpung_memcpy_plt(void *d, const void *s, unsigned n) { (void)s; (void)n; return d; }
int danpung_pthread_create_plt(void *t, void *a, void *f, void *arg) {
    (void)t; (void)a; (void)f; (void)arg; return -1;
}
int danpung_stat_plt(const char *p, void *st) { (void)p; (void)st; return -1; }
int danpung_usleep_plt(unsigned us) { (void)us; return 0; }
int danpung_write_plt(int fd, const void *b, unsigned n) { (void)fd; (void)b; (void)n; return -1; }
void danpung_original_string_init(void *s) { (void)s; }
void danpung_nav_status_route(void) {}
void danpung_phone_status_route(void) {}
void danpung_queue_outgoing(void) {}
void danpung_route_channel_control(void) {}
void danpung_route_original(void) {}

__asm__(
    ".syntax unified\n.thumb\n"
    ".text\n.balign 4\n"
    ".hidden aa_guest_marker_ptr\n"
    ".global aa_guest_marker_ptr\n"
    ".type aa_guest_marker_ptr, %function\n"
    ".thumb_func\n"
    "aa_guest_marker_ptr:\n"
    "    ldr.w r0, 1f\n"
    "2:  add r0, pc\n"
    "    bx lr\n"
    "    .balign 4\n"
    "1:  .word danpung_transport_marker - (2b + 4)\n"
    ".balign 4\n"
    ".hidden aa_guest_nav_addr\n"
    ".global aa_guest_nav_addr\n"
    ".type aa_guest_nav_addr, %function\n"
    ".thumb_func\n"
    "aa_guest_nav_addr:\n"
    "    ldr.w r0, 1f\n"
    "2:  add r0, pc\n"
    "    bx lr\n"
    "    .balign 4\n"
    "1:  .word danpung_nav_transport - (2b + 4)\n"
    ".balign 4\n"
    ".global danpung_original_navbridge\n"
    ".type danpung_original_navbridge, %function\n"
    ".thumb_func\n"
    "danpung_original_navbridge:\n"
    "    mov r12, sp\n"
    "    tst r12, #7\n"
    "    bne 1f\n"
    "    b aa_guest_orig_navbridge_c\n"
    "1:  movs r0, #99\n"
    "    rsbs r0, r0, #0\n"
    "    bx lr\n"
    ".balign 4\n"
    ".global aa_guest_call_sink\n"
    ".type aa_guest_call_sink, %function\n"
    ".thumb_func\n"
    "aa_guest_call_sink:\n"
    "    push {r4, r5, r7, lr}\n"
    "    mov r7, r0\n"
    "    bl aa_guest_sink_entry\n"
    "    cbz r0, 2f\n"
    "    bx r0\n"
    "2:  movs r0, #98\n"
    "    rsbs r0, r0, #0\n"
    "    pop {r4, r5, r7, pc}\n"
    ".balign 4\n"
    ".global danpung_sink_continue\n"
    ".type danpung_sink_continue, %function\n"
    ".thumb_func\n"
    "danpung_sink_continue:\n"
    "    mov r0, r7\n"
    "    pop {r4, r5, r7, pc}\n"
    ".pushsection .guest_phdr,\"a\",%progbits\n.word 0\n.popsection\n"
    ".pushsection .guest_footer,\"ax\",%progbits\n.balign 4\n"
    ".Laa_table: b.n 1f\n b.n 2f\n"
    "1: ldr.w r12,[r0]\n ldr.w r12,[r12]\n bx r12\n"
    "2: ldr.w r12,[r0]\n ldr.w r12,[r12,#4]\n bx r12\n.balign 8\n"
    ".Laa_footer: .ascii \"DPTRMP02\"\n.word 2,3\n.ascii \"DAA097r3\"\n"
    ".word .Laa_table - .Laa_footer, .Laa_anchor - .Laa_footer\n.popsection\n"
    ".pushsection .guest_anchor,\"aw\",%nobits\n.balign 8\n"
    ".global aa_guest_anchor\n.global danpung_anchor\n"
    "aa_guest_anchor:\ndanpung_anchor:\n.Laa_anchor: .space 32\n.popsection\n");

#else
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern const char *dlerror(void);
extern unsigned strlen(const char *);
extern int write(int, const void *, unsigned);
extern int open(const char *, int, ...), close(int), read(int, void *, unsigned);
extern long lseek(int, long, int);
struct dl_info { const char *name; void *base; const char *symbol; void *address; };
extern int dladdr(const void *, struct dl_info *);
extern int strcmp(const char *, const char *);

#define OEM "libautoreceiver_infobank.so"
#include "tbt.h"
#define BRIDGE "kr/danpung/dnative/DAaBridge"
#define JNI_1_6 0x10006
static struct {
    const char *name, *signature;
    void *fn;
} methods[] = {
    {"nativeAbiVersion", "()I", 0}, {"nativeBindAutoReceiver", "()I", 0},
    {"nativeClimateExchange", "(III[I)Z", 0}, {"nativePrimaryTbt", "(IIIIIIIII)I", 0},
    {"nativeTurnCorrection", "(III)I", 0},
    {"nativeReadControl", "(I[BII[II)I", 0},
    {"nativeControlDescription", "(I[IIII)[B", 0},
    {"nativeControlReply", "(I[B[I[II)[B", 0},
    {"nativeControlEvent", "([BIIIII)[B", 0},
    {"nativeControlMatch", "([IIIIIZ)I", 0},
    {"nativeControlListen", "([B[I[I)[B", 0},
    {"nativeControlSnapshot", "(I[IIII[I)I", 0},
    {"nativeControlLevel", "(I[IIIIZ)I", 0},
    {"nativeControlPlan", "(II[III[I)I", 0},
    {"nativeControlTarget", "(IIIII)I", 0},
    {"nativeControlLimit", "(III)I", 0},
    {"nativeControlCatalog", "([I)Z", 0},
    {"nativeControlSet", "([B[III[I)Z", 0},
    {"nativeControlLayout", "([BI)[I", 0},
    {"nativeControlInfo", "([I)[I", 0},
    {"nativeNavShape", "(I[B)[I", 0},
    {"nativeControlSession", "([I[II)[I", 0},
    {"nativeSinkCounts", "()J", 0},
    {"nativeRouteDelta", "(IIIIIIII)I", 0},
    {"nativeNearTurn", "(IIIIII)I", 0},
    {"nativeControlChanges", "([I[IIIII[I)I", 0},
    {"nativeControlRaw", "(II)I", 0},
    {"nativeRouteFilter", "([I)I", 0},
    {"nativeControlWork", "(IIIIIJJ[II[I)I", 0},
    {"nativeControlRefresh", "(IIIIJ[I)I", 0},
    {"nativeRouteLane", "([I)I", 0},
    {"nativeNavigation", "(I[B)[I", 0},
    {"nativeProjection", "(I[I[BJJ)I", 0}
};
struct native_method { const char *name, *signature; void *fn; };
static int token, variant, attempts, failures, frames, pushes, pops, total_refs, peak_refs;
static int pending, error, marks[4], rejects;
static int detached, attaches, detaches;
static int decoded[128], decoded_len;
static const void *slots[229], **env = slots;
static const void *vm_slots[7], **vm = vm_slots;

static int get_env(void *v, void **out, int abi) {
    if (v != &vm || abi != JNI_1_6 || !out) return -1;
    if (detached) { *out = 0; return -2; }
    *out = &env;
    return 0;
}
static int attach(void *v, void **out, void *args) {
    if (v != &vm || !detached || !out || args) return -1;
    ++attaches;
    detached = 0;
    *out = &env;
    return 0;
}
static int detach(void *v) {
    if (v != &vm || detached || frames || total_refs || pending) return -1;
    ++detaches;
    detached = 1;
    return 0;
}
static int push(void *e, int cap) {
    if (e != &env || cap != 16 || pending || frames >= 4) {
        error = 1;
        return -1;
    }
    marks[frames++] = total_refs;
    ++pushes;
    return 0;
}
static void *pop(void *e, void *result) {
    if (e != &env || !frames || (result && result != decoded)) { error = 1; return 0; }
    total_refs = marks[--frames];
    ++pops;
    return result;
}
static void local_ref(void) {
    if (!frames || pending) error = 1;
    if (++total_refs > peak_refs) peak_refs = total_refs;
}
static void *find_class(void *e, const char *name) {
    char renamed[] = BRIDGE "$nms0";
    const int i = attempts++;
    renamed[sizeof(renamed) - 2] = '0' + i;
    if (e != &env || frames != 1 || i > 8 || strcmp(name, i == 0 ? BRIDGE : renamed)) error = 1;
    if (i == variant) { local_ref(); return &token; }
    ++failures;
    pending = 1;
    return 0;
}
static unsigned char check(void *e) { if (e != &env) error = 1; return pending != 0; }
static void clear(void *e) { if (e != &env || !pending) error = 1; pending = 0; }
static int reg(void *e, void *c, const struct native_method *list, int n) {
    if (e != &env || c != &token || n != (int)(sizeof(methods)/sizeof(methods[0])) || pending || frames != 1) return -1;
    if (rejects) { pending = 1; return -1; }
    for (int i = 0; i < n; ++i) {
        int j = 0;
        while (j < n && strcmp(list[i].name, methods[j].name)) ++j;
        if (j == n || strcmp(list[i].signature, methods[j].signature) ||
            !list[i].fn || methods[j].fn) { error = 1; return -1; }
        methods[j].fn = list[i].fn;
    }
    return 0;
}

static int step, received, calls, session_high;
static int original(struct packet *p) {
    local_ref();
    if (p && p->kind == 0x8008) {
        if (frames != 1) error = 1;
        session_high = 1;
        return -253;
    }
    if (!p || frames != 1 || step != 4) error = 1;
    ++calls;
    ++step;
    return 17;
}
static void event(struct packet *p, int id, int at, unsigned num, const char *s, unsigned n) {
    /* 257 개 0 바이트의 CRC32. 전체 길이와 마지막 1 B 조각을 독립 검증한다. */
    static const int ids[] = {0x70, 0x71, 0x71, 0x72, 0, 0x73};
    static const int offsets[] = {257, 0, 256, 257, 0, 257};
    static const unsigned lengths[] = {0, 512, 2, 0, 0, 0};
    local_ref();
    if (!p || frames != 2 || step >= 6 || id != ids[step] ||
        at != offsets[step] || n != lengths[step] || num != 0xb7bfa0ceu) {
        error = 1;
        return;
    }
    for (unsigned j = 0; j < n; ++j) if (s[j] != '0') error = 1;
    ++received;
    ++step;
}

struct engine {
    int (*nav)(const struct engine *, struct packet *);
    int (*sink)(int, int);
    void *vm;
    const void *emit, *original;
};
/* 실제 host.emit은 두 STLport 문자열을 OEM 생성자로 초기화한다. 게스트는
   packet이 공급하는 assign/turn/destroy만 대신 구현하여 인수와 순서를 관측한다. */
static const void *guest_text, *guest_empty;
static const char *guest_hex;
static unsigned guest_size;
static int assigned, destroyed;
static struct packet *active;
static void assign(void *str, const char *begin, const char *end) {
    unsigned size = (__UINTPTR_TYPE__)end - (__UINTPTR_TYPE__)begin;
    if (assigned == 0) {
        guest_text = str; guest_hex = begin; guest_size = size;
    } else if (assigned == 1) {
        guest_empty = str;
        if (str == guest_text || size) error = 1;
    } else error = 1;
    ++assigned;
}
static void turn(void *receiver, void *text, int kind, int id, void *empty, int at, unsigned num) {
    if (!active || receiver != active->receiver || kind != active->kind ||
        assigned != 2 || text != guest_text || empty != guest_empty) error = 1;
    event(active, id, at, num, guest_hex, guest_size);
}
static void destroy(void *str) {
    if (str != (destroyed == 0 ? guest_empty : guest_text) || assigned != 2) error = 1;
    if (++destroyed == 2) { assigned = 0; destroyed = 0; }
}

/* 성공한 바인딩을 독립 확인한다. 순정 3그룹은 첫 LOAD vaddr=0이며 e_phoff가
   마지막 세그먼트 파일 오프셋을 가리키므로 Phdr는 파일에서 직접 읽는다. */
static const struct DAnchorV2 *real_anchor(void *handle) {
    struct dl_info info;
    const void *sym = dlsym(handle,
        "_ZN24NavigationStatusEndpoint12routeMessageEhtRK10shared_ptrI8IoBufferE");
    if (!sym || !dladdr(sym, &info) || !info.base) return 0;
    int fd = open("/system/lib/" OEM, 0);
    if (fd < 0) return 0;
    unsigned char header[52];
    struct phdr { unsigned type, off, va, pa, filesz, memsz, flags, align; } ph;
    const unsigned char *base = info.base;
    const struct DTrampolineFooter *footer = 0;
    if (read(fd, header, sizeof(header)) == sizeof(header) && header[4] == 1 &&
        header[42] == sizeof(ph) && header[43] == 0 && header[45] == 0 && header[44] < 64) {
        unsigned off = header[28] | ((unsigned)header[29] << 8) |
                       ((unsigned)header[30] << 16) | ((unsigned)header[31] << 24);
        if (lseek(fd, off, 0) == (long)off) for (unsigned i = 0; i < header[44]; ++i) {
            if (read(fd, &ph, sizeof(ph)) != sizeof(ph)) { footer = 0; break; }
            if (ph.type == 1 && ph.flags == 5 && ph.filesz >= sizeof(*footer))
                footer = (const void *)(base + ph.va + ph.filesz - sizeof(*footer));
        }
    }
    close(fd);
    if (!footer || footer->magic != D_TRAMPOLINE_FOOTER_MAGIC || footer->target_id != 3 ||
        footer->abi_ver != D_MICRO_ABI_VERSION) return 0;
    return (const void *)((const unsigned char *)footer + footer->anchor_rel_off);
}

static int exercise(const struct DAnchorV2 *a, int real_host) {
    static const unsigned char body[257] = {0};
    struct callbacks cb = {original, event};
    struct packet p = {&cb, 0x8007, body, 257, &token, &token, &token,
                       &token, &session_high, {0, 0}, &token};
    if (!a || a->bound_magic != D_ANCHOR_V2_MAGIC || a->abi_ver != 2 || !a->ctx) return 31;
    const struct engine *ctx = a->ctx;
    if (!ctx->nav || !ctx->sink || ctx->vm != &vm || !ctx->emit || !ctx->original) return 32;
    struct engine local_ctx;
    if (real_host) {
        /* OEM 원래 경로에는 실제 Gal 세션 객체가 필요하다. 호출자 소유 시험
           컨텍스트의 original만 대체하고 게시된 원본 표와 host.emit은 보존한다. */
        local_ctx = *ctx;
        local_ctx.original = original;
        ctx = &local_ctx;
        p.turn = turn; p.assign = assign; p.destroy = destroy;
        active = &p;
    }
    for (int i = 0; i < 10000; ++i) {
        step = 0;
        p.kind = (i & 1) ? 0x8007 : 0x8006;
        if (i == 9999) detached = 1;
        if (ctx->nav(ctx, &p) != 17 || step != 6 || error ||
            total_refs || frames || pushes != pops) return 33;
    }
    long long (*sink_counts)(void *, void *) = methods[22].fn;
    if (!sink_counts || sink_counts(&env, &token) != 0) return 63;
    if (calls != 10000 || received != 50000 || peak_refs != 2 ||
        !detached || attaches != 1 || detaches != 1 ||
        ctx->sink(0x8015, 0) != 0 || ctx->sink(0x8014, 0) != -253 ||
        ctx->sink(0x8014, 1) != 0 || ctx->sink(0x8008, 1) != -253) return 34;
    /* Unbound fallback and other message types never count as Rust decisions. */
    if (sink_counts(&env, &token) != (1LL << 32)) return 64;
    detached = 0;
    p.kind = 0x8008;
    if (session_high || ctx->nav(ctx, &p) != 0 || !session_high || error ||
        total_refs || frames || pushes != pops || assigned || destroyed) return 35;
    return 0;
}

/* bind() 호출 전(anchor.ctx == NULL) 실제 transport.S의 .Lstock_nav/.Lsink_stock 검증. */
static int find_kind_row(const unsigned int *raw_state, unsigned int key,
                         unsigned int *count_out, unsigned int *size_out) {
    /* RAW_KINDS = 80 (word index 20), 16 rows of (key, count, first_size). */
    for (int i = 0; i < 16; ++i) {
        int base = 20 + i * 3;
        if (raw_state[base] == key) {
            *count_out = raw_state[base + 1];
            *size_out = raw_state[base + 2];
            return 1;
        }
    }
    return 0;
}

static int verify_unbound_transport(void *oem) {
    const struct DAnchorV2 *anchor = dlsym(oem, "aa_guest_anchor");
    int (*nav)(const void *, int, const unsigned char *, int,
               const void *, const void *, const void *, const void *) =
        dlsym(oem, "danpung_nav_transport");
    int (*call_sink)(int) = dlsym(oem, "aa_guest_call_sink");
    int (*run_req)(unsigned char *) = dlsym(oem, "aa_guest_run_request");
    int (*raw_tap_fn)(void) = dlsym(oem, "aa_guest_raw_tap");
    struct aa_guest_probe *(*probe_ptr)(void) = dlsym(oem, "aa_guest_probe_ptr");
    int *high_ptr = dlsym(oem, "danpung_session_high");
    const unsigned int *raw_state = dlsym(oem, "danpung_raw_state");
    if (!anchor || anchor->ctx || !nav || !call_sink || !run_req ||
        !raw_tap_fn || !probe_ptr || !high_ptr || !raw_state) return 40;
    int raw_tap = raw_tap_fn();
    if (raw_tap != 0 && raw_tap != 1) return 41;
    struct aa_guest_probe *probe = probe_ptr();
    static const unsigned char payload[4] = {1, 2, 3, 4};
    static int s0, s4, s5, s6, s7;
    unsigned char ver[6] = {0};

    /* 1) session_high == 0 (danpung_aa_request 기본 1.6) + anchor.ctx == NULL. */
    probe->req_high = 0;
    run_req(ver);
    if (ver[1] != 1 || ver[3] != 1 || ver[5] != 6 || *high_ptr != 0 || anchor->ctx) return 42;
    probe->exp0 = &s0; probe->exp1 = 0x8008; probe->exp2 = payload; probe->exp3 = 44;
    probe->exp4 = &s4; probe->exp5 = &s5; probe->exp6 = &s6; probe->exp7 = &s7;
    probe->ret_value = -253;
    if (nav(&s0, 0x8008, payload, 44, &s4, &s5, &s6, &s7) != -253 ||
        probe->calls != 1 || probe->arg_mismatch) return 43;
    if (call_sink(0x8015) != 0 || call_sink(0x8014) != -253 || call_sink(0x8008) != -253)
        return 44;
    if (raw_tap) {
        unsigned int cnt = 0, sz = 0;
        if (!find_kind_row(raw_state, 0x18008u, &cnt, &sz) || cnt != 1 || sz != 44) return 45;
    }

    /* 2) danpung_aa_request(5.1) -> session_high == 1, 여전히 anchor.ctx == NULL. */
    probe->req_high = 1;
    run_req(ver);
    if (ver[1] != 1 || ver[3] != 5 || ver[5] != 1 || *high_ptr != 1 || anchor->ctx) return 46;
    probe->exp1 = 0x8008; probe->exp3 = 77; probe->ret_value = -253;
    if (nav(&s0, 0x8008, payload, 77, &s4, &s5, &s6, &s7) != 0 ||
        probe->calls != 2 || probe->arg_mismatch) return 47;
    /* 비-(-253) 반환값은 0x8008에서도 그대로 통과하며 거부 카운트를 올리지 않는다. */
    probe->exp1 = 0x8008; probe->exp3 = 33; probe->ret_value = 17;
    if (nav(&s0, 0x8008, payload, 33, &s4, &s5, &s6, &s7) != 17 ||
        probe->calls != 3 || probe->arg_mismatch) return 48;
    /* 비-0x8008 거절 패킷은 session_high == 1이어도 -253을 유지한다. */
    probe->exp1 = 0x8007; probe->exp3 = 55; probe->ret_value = -253;
    if (nav(&s0, 0x8007, payload, 55, &s4, &s5, &s6, &s7) != -253 ||
        probe->calls != 4 || probe->arg_mismatch) return 49;
    if (call_sink(0x8015) != 0 || call_sink(0x8014) != 0 || call_sink(0x8008) != -253)
        return 50;
    if (raw_tap) {
        unsigned int cnt = 0, sz = 0;
        if (!find_kind_row(raw_state, 0x18008u, &cnt, &sz) || cnt != 2 || sz != 44) return 51;
        if (!find_kind_row(raw_state, 0x18007u, &cnt, &sz) || cnt != 1 || sz != 55) return 52;
    } else {
        for (int i = 0; i < 128; ++i)
            if (raw_state[i] != 0) return 53;
    }

    *high_ptr = 0;
    return 0;
}

/* Actual libDAA.so, the same per-receiver frame as DanpungRouteFilter.
 * Confirm the turn, then hold an intervening camera for 12 seconds. */
/* Feed actual wire messages through the ARM semantic reader and verify
 * both the decimal-free position and the primary (not lane) index. */
static unsigned char packet_bytes[] = {10, 4, 10, 2, 8, 9};
static int packet_length(void *e, void *array) {
    if (e != &env || array != packet_bytes || frames != 1 || pending) error = 1;
    return sizeof(packet_bytes);
}
static void packet_read(void *e, void *array, int start, int count, unsigned char *dst) {
    if (start || count != packet_length(e, array) || !dst) { error = 1; return; }
    for (int i = 0; i < count; ++i) dst[i] = packet_bytes[i];
}
static void packet_write(void *e, void *a, int offset, int count, const unsigned char *src) {
    (void)e; (void)a; (void)offset; (void)count; (void)src; error = 1;
}
static void *packet_new(void *e, int count) {
    if (e != &env || count < 1 || count > 128 || pending) { error = 1; return 0; }
    local_ref();
    decoded_len = count;
    return decoded;
}
static void decoded_write(void *e, void *array, int start, int count, const int *values) {
    if (e != &env || array != decoded || count != decoded_len || start || pending || !values) {
        error = 1;
        return;
    }
    for (int i = 0; i < count; ++i) decoded[i] = values[i];
}
static int run_nav_decode(void) {
    void *(*read_packet)(void *, void *, int, void *) = methods[31].fn;
    slots[171] = packet_length;
    slots[179] = packet_new;
    slots[200] = packet_read;
    slots[208] = packet_write;
    slots[211] = decoded_write;
    if (!read_packet || read_packet(&env, &token, 0x8006, packet_bytes) != decoded ||
        decoded_len != 89 || decoded[74] != 36 || decoded[86] != 0 || decoded[88] != 10 ||
        decoded[0] || decoded[1] != -1 || decoded[2] != 1 ||
        decoded[3] != 3 || decoded[4] != 9 || decoded[6] != -1) return 62;
    packet_bytes[5] = 75;
    if (read_packet(&env, &token, 0x8007, packet_bytes) != decoded ||
        decoded_len != 8 || decoded[0] != 3 || decoded[1] != 75 || decoded[4] != 75) return 63;
    packet_bytes[1] = 5;
    if (read_packet(&env, &token, 0x8007, packet_bytes) || error || frames ||
        pending || total_refs || pushes != pops) return 64;
    return 0;
}

static int route_frame[160];
static int wire_length, route_words = 160;
static unsigned char wire_bytes[] = "313233343536373839";
static void wire_read(void *e, void *array, int start, int n, unsigned char *dst) {
    if (e != &env || array != wire_bytes || frames != 1 || pending || start || n != wire_length ||
        n > 18 || !dst) { error = 1; return; }
    for (int i = 0; i < n; ++i) dst[i] = wire_bytes[i];
}
static void wire_write(void *e, void *array, int start, int n, const unsigned char *src) {
    if (e != &env || array != wire_bytes || frames != 1 || pending || start || n != 9 ||
        !src) { error = 1; return; }
    for (int i = 0; i < n; ++i) wire_bytes[i] = src[i];
}
static int route_length(void *e, void *array) {
    if (e == &env && array == wire_bytes && frames == 1 && !pending) return wire_length;
    if (e != &env || array != route_frame || frames != 1 || pending) error = 1;
    return route_words;
}
static void route_read(void *e, void *array, int from, int count, int *to) {
    if (from || count != route_length(e, array) || !to) { error = 1; return; }
    for (int i = 0; i < count; ++i) to[i] = route_frame[i];
}
static void route_write(void *e, void *array, int from, int count, const int *source) {
    if (from || count != route_length(e, array) || !source) { error = 1; return; }
    for (int i = 0; i < count; ++i) route_frame[i] = source[i];
}
static int run_route_filter(void) {
    int (*filter)(void *, void *, void *) = methods[27].fn;
    static const int turn[28] = {2,1010,0,0,1,0,1,0,99,0,1,8,682,1,1,0,0,1,1,8,40,1000,100,1500,12000,1,30,1};
    static const int camera[28] = {1,2010,0,0,1,0,2,0,99,0,2,2,341,2,1,1,0,1,1,8,40,1000,100,1500,12000,1,30,1};
    slots[171] = route_length;
    slots[203] = route_read;
    slots[211] = route_write;
    for (int i = 0; i < 28; ++i) route_frame[i] = turn[i];
    if (!filter || filter(&env, &token, route_frame) != 0 || route_frame[6] != 682) return 60;
    for (int i = 0; i < 28; ++i) route_frame[i] = camera[i];
    if (filter(&env, &token, route_frame) != 3 || route_frame[0] != 3 ||
            route_frame[1] != 14010 || route_frame[6] != 682 || route_frame[7] != 8 ||
            frames || pending || error || pushes != pops) return 61;
    int (*project)(void *, void *, int, void *, void *, long long, long long) = methods[32].fn;
    for (int i = 0; i < 160; ++i) route_frame[i] = 0;
    route_frame[0] = 5; route_frame[1] = 1;
    if (!project || project(&env, &token, 60, route_frame, 0, 1000, 0) != 1 ||
        route_frame[0] != 1 || route_frame[2] != 1) return 65;
    route_frame[0] = 5; route_frame[1] = 1;
    if (project(&env, &token, 65, route_frame, 0, 1000, 1) != 1) return 66;
    route_frame[0] = 75; route_frame[1] = route_frame[2] = 0;
    if (project(&env, &token, 61, route_frame, 0, 1200, 0) != 1 || route_frame[21] != 1 ||
        project(&env, &token, 62, route_frame, 0, 1201, 0) != 1 ||
        route_frame[0] != 1 || route_frame[1] != 6 || route_frame[2] != 75 ||
        frames || pending || error || pushes != pops) return 67;
    /* Compact-screen UP, one rail hit, one five-second idle flush. */
    for (int i = 0; i < 160; ++i) route_frame[i] = 0;
    route_words = 48;
    route_frame[0] = 1; route_frame[1] = 2; route_frame[2] = 1;
    route_frame[7] = route_frame[8] = 1899;
    route_frame[9] = route_frame[10] = 1079;
    if (project(&env, &token, 84, route_frame, 0, 0x100000001LL, 0) != 22 ||
        route_frame[7] != 1 || route_frame[8] != 1 || route_frame[9] != 1899 ||
        route_frame[11] != 1079 || route_frame[13] != 1 || route_frame[14] != 2 ||
        project(&env, &token, 83, route_frame, 0, 0x100001388LL, 0) != 2 ||
        route_frame[26] != 1 ||
        project(&env, &token, 83, route_frame, 0, 0x100001389LL, 0) != 1 ||
        route_frame[0] != 3 || route_frame[1] != 1 ||
        project(&env, &token, 83, route_frame, 0, 0x10000138aLL, 1) != 0 ||
        frames || pending || error || pushes != pops) return 81;
    /* A CRC-valid envelope is still ineligible until semantic acceptance. */
    slots[200] = wire_read;
    slots[208] = wire_write;
    for (int i = 0; i < 160; ++i) route_frame[i] = 0;
    route_words = 31;
    route_frame[0] = 0x8006;
    route_frame[1] = 9;
    route_frame[2] = (int)0xcbf43926U;
    if (project(&env, &token, 0x70, route_frame, 0, 1000, 0) != 1) return 68;
    route_frame[1] = 0;
    wire_length = route_frame[3] = 18;
    if (project(&env, &token, 0x71, route_frame, wire_bytes, 1200, 0) != 1 ||
        route_frame[0] != 0 || route_frame[1] != 9) return 69;
    for (int i = 0; i < 9; ++i) if (wire_bytes[i] != 49 + i) return 70;
    wire_length = 9;
    route_frame[0] = 0x8006;
    route_frame[3] = 0;
    if (project(&env, &token, 0x72, route_frame, wire_bytes, 3000, 0) != 1 ||
        project(&env, &token, 0x75, route_frame, 0, 3000, 0) != 0 ||
        project(&env, &token, 0x79, route_frame, 0, 3000, 17) != 1 ||
        route_frame[15] != 17 || route_frame[19] != 1 || route_frame[21] != 3000) return 71;
    route_frame[4] = 1;
    if (project(&env, &token, 0x75, route_frame, 0, 3000, 0) != 1 ||
        project(&env, &token, 0x76, route_frame, 0, 5000, 0) != 1 ||
        project(&env, &token, 0x76, route_frame, 0, 5001, 0) != 0 ||
        project(&env, &token, 0x73, route_frame, 0, 5001, 0) != 1) return 72;
    route_words = 64;
    if (project(&env, &token, 0x7a, route_frame, wire_bytes, 0, 0) != 1 ||
        route_frame[0] != '1' || route_frame[1] != '5' || route_frame[2] != 'e' ||
        route_frame[3] != '2' || frames || pending || error || pushes != pops) return 73;
    /* A compact primary, its one-shot fallback and the selected video must
       keep their own densities. Exercise the actual ARM float operations. */
    for (int i = 0; i < 160; ++i) route_frame[i] = 0;
    route_words = 48;
    route_frame[1] = route_frame[7] = 1;
    route_frame[3] = 240;
    if (project(&env, &token, 30, route_frame, 0, 0, 0) != 1) return 74;
    route_frame[0] = 800; route_frame[1] = 465; route_frame[2] = 160;
    route_frame[3] = 129; route_frame[4] = 30; route_frame[5] = 3;
    if (project(&env, &token, 33, route_frame, 0, 0, 0) != 1 ||
        route_frame[0] != 1920 || route_frame[1] != 1080 ||
        route_frame[2] != 338 || route_frame[3] != 276 ||
        project(&env, &token, 37, route_frame, 0, 0, 0) != 1 || route_frame[0] != 129) return 75;
    route_frame[0] = 1920; route_frame[1] = 1080;
    route_frame[2] = route_frame[3] = route_frame[4] = 0;
    if (project(&env, &token, 41, route_frame, 0, 0, 0) != 1 ||
        route_frame[6] != 338 || route_frame[7] != 276) return 76;
    route_words = 18;
    route_frame[2] = 1280; route_frame[3] = 720;
    route_frame[16] = 0x44200000; route_frame[17] = 0x43b40000; /* 640,360 */
    if (project(&env, &token, 45, route_frame, 0, 0, 0) != 0 ||
        route_frame[6] != 960 || route_frame[7] != 540 ||
        frames || pending || error || pushes != pops) return 77;
    return 0;
}

int run_aa(const char *mode) {
    if (!strcmp(mode, "nms1")) variant = 1;
    else if (!strcmp(mode, "nms8")) variant = 8;
    else if (!strcmp(mode, "absent")) variant = -1;
    else if (!strcmp(mode, "register-error")) rejects = 1;
    else if (strcmp(mode, "bound") && strcmp(mode, "fixture") && strcmp(mode, "deferred")
             && strcmp(mode, "tbt") && strcmp(mode, "tbt-off")) return 3;
    vm_slots[4] = attach;
    vm_slots[5] = detach;
    vm_slots[6] = get_env;
    slots[6] = find_class;
    slots[17] = clear;
    slots[19] = push;
    slots[20] = pop;
    slots[215] = reg;
    slots[228] = check;
    void *h = dlopen("libDAA.so", 0);
    if (!h) return 10;
    int (*load)(void *, void *) = dlsym(h, "JNI_OnLoad");
    if (!load) return 11;
    int result = load(&vm, 0);
    if (pending || frames || total_refs || pushes != 1 || pops != 1 || error) return 12;
    if (variant < 0 || rejects)
        return result == -1 && attempts == 9 && failures == (rejects ? 8 : 9) ? 0 : 13;
    if (result != JNI_1_6 || attempts != 1 + variant || failures != variant) return 14;
    if (!strcmp(mode, "bound") || !strcmp(mode, "deferred")) {
        int rc = run_nav_decode();
        if (rc) return rc;
        rc = run_route_filter();
        if (rc) return rc;
    }
    int (*abi)(void *, void *) = methods[0].fn;
    int (*bind)(void *, void *) = methods[1].fn;
    if (!abi || !bind || !methods[2].fn || !methods[3].fn || abi(&env, &token) != 2) return 15;
    int (*turn)(void *, void *, int, int, int) = methods[4].fn;
    if (!turn || turn(&env, &token, 0xa1, 0, 0) != ((31 << 16) | 0xad)
        || turn(&env, &token, 0xa5, 32, 0) != ((331 << 16) | 0x52)
        || turn(&env, &token, 0x42, 45, 0) != ((31 << 16) | 0x42)
        || turn(&env, &token, 0x47, 315, 0) != ((331 << 16) | 0x47)
        || turn(&env, &token, 0xca, 315, 0) != 0x6a
        || turn(&env, &token, 0x6a, 315, 0) != 0
        || turn(&env, &token, 0x63, 90, (32 << 3) | (91 << 9)) != ((271 << 16) | 0xc9)
        || turn(&env, &token, 0xc9, 270, (32 << 3) | (91 << 9)) != 0
        || turn(&env, &token, 0xc3, 90, (34 << 3) | (91 << 9) | 4) != ((91 << 16) | 0x63)
        || turn(&env, &token, 0xad, 0, 0) != 0) return 58;
    int (*delta)(void *, void *, int, int, int, int, int, int, int, int) = methods[23].fn;
    int (*near_turn)(void *, void *, int, int, int, int, int, int) = methods[24].fn;
    if (!delta || !near_turn || delta(&env, &token, 390, 675, 1000, 60, 40, 1000, 100, 8) != 1
        || delta(&env, &token, 390, 348, 1000, 60, 40, 1000, 100, 8) != 0
        || near_turn(&env, &token, 2, 1, 2000, 8, 0, 30000) != -1
        || near_turn(&env, &token, 2, 2, 2000, 8, 0, 30000) != 0
        || near_turn(&env, &token, 24, 8, 2000, 16, 0, 30000) != 16
        || near_turn(&env, &token, 24, 8, 2000, 16, 1, 30000) != -2) return 59;
    if (!strcmp(mode, "tbt") || !strcmp(mode, "tbt-off")) {
        int rc = run_tbt(slots, &env, &token, methods[3].fn, &pending, !strcmp(mode, "tbt-off"));
        return rc ? rc : pending || frames || total_refs || error || pushes != pops;
    }
    /* 파일이 검색 경로에 있어도 maps에 없으면 dlopen하지 않아야 한다. */
    if (bind(&env, &token) != 0 || bind(&env, &token) != 0) return 16;
    if (strcmp(mode, "bound") && strcmp(mode, "fixture")) return 0;
    void *oem = dlopen(OEM, 0);
    if (!oem) {
        const char *message = dlerror();
        if (message) { write(2, message, strlen(message)); write(2, "\n", 1); }
        return 17;
    }
    if (!strcmp(mode, "fixture")) {
        int rc = verify_unbound_transport(oem);
        if (rc) return rc;
    }
    if (bind(&env, &token) != 1) return 18;
    if (bind(&env, &token) != 1) return 19;
    if (!strcmp(mode, "fixture")) return exercise(dlsym(oem, "aa_guest_anchor"), 0);
    return exercise(real_anchor(oem), 1);
}
#endif
