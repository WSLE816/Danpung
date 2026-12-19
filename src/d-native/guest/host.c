/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 순정 KitKat 링커에서 각 DSO의 JavaVM 등록과 호출 경로를 실행한다. */
#include "../include/d_micro_abi_v2.h"
_Static_assert(__SIZEOF_POINTER__ == 4, "ARM32 게스트 ABI");
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern int dlclose(void *);
extern char *dlerror(void);
extern int open(const char *, int, ...);
extern int close(int);
extern int read(int, void *, unsigned);
extern int write(int, const void *, unsigned);
extern int strcmp(const char *, const char *);
extern unsigned strlen(const char *);
extern char *strstr(const char *, const char *);
extern void *mmap(void *, unsigned, int, int, int, long);
extern int munmap(void *, unsigned);
extern int run_lanes(const char *mode);
extern int run_wireless(const char *mode);
extern int run_carplay(const char *mode);
extern int run_aa(const char *mode);
extern int run_cpcore(const char *mode);

struct method {
    const char *name;
    const char *signature;
    int (*call)(void *, void *);
};
static int class_token;
static int jni_steps;
static int push_fails;
static int oom_pending;
static int clears;

/* ExceptionClear: 보류 예외가 있을 때만 정상 호출이다. */
static unsigned char check_exception(void *env) { return env && oom_pending; }
static void clear(void *env) {
    if (!env || !oom_pending) {
        clears = -100;
        return;
    }
    oom_pending = 0;
    ++clears;
}

static int push(void *env, int capacity) {
    if (push_fails) {
        /* Dalvik처럼 OutOfMemoryError를 보류하고 JNI_ERR를 반환한다. */
        oom_pending = 1;
        return -1;
    }
    if (!env || jni_steps != 0 || capacity != 16) return -1;
    jni_steps = 1;
    return 0;
}

static int reg(void *env, void *cls, const struct method *method, int count) {
    if (!env || cls != &class_token || jni_steps != 1 || count != 1 || !method ||
        strcmp(method->name, "probe") || strcmp(method->signature, "()I") ||
        !method->call || method->call(env, cls) != 97) return -1;
    jni_steps = 2;
    return 0;
}

static void *pop(void *env, void *result) {
    jni_steps = env && jni_steps == 2 && !result && !oom_pending ? 3 : -1;
    return result;
}

static int mapped(const char *name) {
    int fd = open("/proc/self/maps", 0);
    if (fd < 0) return -1;
    char buf[1024];
    char line[4352];
    unsigned len = 0;
    int n, found = 0;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        for (int i = 0; i < n; ++i) {
            if (buf[i] == '\n') {
                line[len] = 0;
                if (strstr(line, name)) found = 1;
                len = 0;
            } else if (len + 1 < sizeof(line)) {
                line[len++] = buf[i];
            } else {
                close(fd);
                return -1;
            }
        }
    }
    close(fd);
    return n == 0 && len == 0 ? found : -1;
}

/* 익명 .bss 줄: "lo-hi rw-p 00000000 00:00 0"으로 끝나고 경로가 없다. */
static int anonymous_rw(const char *line) {
    const char *dev = strstr(line, " 00:00 0");
    if (!dev || !strstr(line, " rw-p ") || strstr(line, "/") || strstr(line, "[")) return 0;
    dev += 8;
    while (*dev == ' ') ++dev;
    return *dev == 0;
}

/* name의 rw-p 줄 바로 뒤에 그 끝 주소에서 시작하는 익명 rw-p(.bss) 줄이 있으면 1.
   mock 앵커가 파일 기반 .data 페이지와 익명 .bss 페이지에 실제로 걸쳤는지 실물 링커로 확인한다. */
static int bss_follows(const char *name) {
    int fd = open("/proc/self/maps", 0);
    if (fd < 0) return -1;
    char buf[1024];
    char line[4352];
    char prev_end[20];
    unsigned len = 0;
    int n, found = 0, armed = 0;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        for (int i = 0; i < n; ++i) {
            if (buf[i] != '\n') {
                if (len + 1 >= sizeof(line)) {
                    close(fd);
                    return -1;
                }
                line[len++] = buf[i];
                continue;
            }
            line[len] = 0;
            len = 0;
            char *dash = strstr(line, "-");
            if (!dash) continue;
            if (armed) {
                unsigned k = 0;
                while (prev_end[k] && line[k] == prev_end[k]) ++k;
                if (!prev_end[k] && line[k] == '-' && anonymous_rw(line)) found = 1;
            }
            armed = 0;
            if (strstr(line, name) && strstr(line, " rw-p ")) {
                unsigned k = 0;
                while (dash[k + 1] && dash[k + 1] != ' ' && k + 1 < sizeof(prev_end)) {
                    prev_end[k] = dash[k + 1];
                    ++k;
                }
                prev_end[k] = 0;
                armed = 1;
            }
        }
    }
    close(fd);
    return n == 0 && len == 0 ? found : -1;
}

static int answer(int argument) { return argument + 97; }
static const struct { int (*callback)(int); } ctx = {answer};
static int echo(int argument) { return argument; }
static const struct { int (*callback)(int); } other_ctx = {echo};

static int check_under_pressure(int (*check_alloc)(void)) {
    /* 32비트 주소 공간에서 128 MiB씩 PROT_NONE 예약. 물리 페이지를 커밋하지 않는다.
       18개가 성공하면 남은 총량이 2 GiB 미만, 먼저 실패하면 이미 연속 128 MiB가 없다. */
    void *held[18];
    unsigned count = 0;
    const unsigned block = 128u << 20;
    while (count < 18) {
        void *p = mmap(0, block, 0, 0x22 /* MAP_PRIVATE | MAP_ANONYMOUS */, -1, 0);
        if (p == (void *)-1) break;
        held[count++] = p;
    }
    int rc = check_alloc();
    while (count > 0) {
        if (munmap(held[--count], block) != 0 && !rc) rc = 18;
    }
    return rc;
}

typedef int (*bind_fn)(const char *, const char *, const void *, const char *,
                       const char *const *);

static unsigned rd16(const unsigned char *p) { return p[0] | p[1] << 8; }
static unsigned rd32(const unsigned char *p) {
    return p[0] | p[1] << 8 | p[2] << 16 | (unsigned)p[3] << 24;
}
static void wr32(unsigned char *p, unsigned v) {
    p[0] = v;
    p[1] = v >> 8;
    p[2] = v >> 16;
    p[3] = v >> 24;
}
static int same(const unsigned char *a, const unsigned char *b, unsigned len) {
    for (unsigned i = 0; i < len; ++i)
        if (a[i] != b[i]) return 0;
    return 1;
}
static unsigned long hex(const char *s, const char **end) {
    unsigned long v = 0;
    for (;; ++s) {
        unsigned d;
        if (*s >= '0' && *s <= '9') d = *s - '0';
        else if (*s >= 'a' && *s <= 'f') d = *s - 'a' + 10;
        else break;
        v = v * 16 + d;
    }
    *end = s;
    return v;
}

/* name의 offset 0 읽기 매핑 중 가장 낮은 시작 주소(구 계산의 base). 없거나 실패하면 0. */
static unsigned long lowest_offset0(const char *name) {
    int fd = open("/proc/self/maps", 0);
    if (fd < 0) return 0;
    char buf[1024];
    char line[4352];
    unsigned len = 0;
    unsigned long best = 0;
    int n;
    while ((n = read(fd, buf, sizeof(buf))) > 0) {
        for (int i = 0; i < n; ++i) {
            if (buf[i] != '\n') {
                if (len + 1 >= sizeof(line)) {
                    close(fd);
                    return 0;
                }
                line[len++] = buf[i];
                continue;
            }
            line[len] = 0;
            len = 0;
            if (!strstr(line, name)) continue;
            const char *p;
            unsigned long lo = hex(line, &p);
            if (*p != '-') continue;
            hex(p + 1, &p);
            /* " rwxp 00000000 " */
            if (p[0] != ' ' || p[1] != 'r' || p[5] != ' ') continue;
            const char *q;
            unsigned long off = hex(p + 6, &q);
            if (*q == ' ' && off == 0 && (!best || lo < best)) best = lo;
        }
    }
    close(fd);
    return n == 0 && len == 0 ? best : 0;
}

static unsigned char image[65536];

/* lld는 Phdr[]를 항상 파일 offset 52에 둔다. mock 사본의 Phdr[]를 RX 세그먼트 안 파일 offset
   >= 0x1000(.guest_phdr, p_vaddr = p_offset + 0x11000)으로 옮기고 원래 표를 지운 뒤 PT_PHDR를 둔다.
   실물 링커는 PT_PHDR로 이 표를 찾고, `offset 0 VMA 시작 + e_phoff` 구 계산은 다른 바이트를 가리킨다.
   바인딩은 e_phoff를 파일 오프셋으로 변환해야만 이 모듈을 받아들인다(80..89). */
static int run_phoff(bind_fn bind, const char *sym) {
    const char *name = "libDanpungGuestPh.so";
    int fd = open("/system/lib/libDanpungGuestOem.so", 0);
    if (fd < 0) return 80;
    unsigned size = 0;
    int n;
    while (size < sizeof(image) && (n = read(fd, image + size, sizeof(image) - size)) > 0) size += n;
    close(fd);
    if (size >= sizeof(image) || size < 52) return 80;
    unsigned phnum = rd16(image + 44), table = phnum * 32;
    if (rd32(image + 28) != 52 || rd16(image + 42) != 32 || phnum == 0 || phnum > 8) return 81;
    unsigned spot = 0;
    for (unsigned i = 0; i + 8 + table <= size; i += 8)
        if (same(image + i, (const unsigned char *)"DPPHDR01", 8)) spot = i + 8;
    unsigned delta = 0, min_va = 0xffffffffu;
    for (unsigned i = 0; i < phnum; ++i) {
        const unsigned char *p = image + 52 + i * 32;
        unsigned off = rd32(p + 4), va = rd32(p + 8), filesz = rd32(p + 16);
        if (rd32(p) != 1) continue;
        if (va < min_va) min_va = va;
        if (rd32(p + 24) == 5 && spot && off <= spot && spot + table <= off + filesz)
            delta = va - off;
    }
    if (spot < 0x1000 || !delta) return 82;
    for (unsigned i = 0; i < table; ++i) {
        image[spot + i] = image[52 + i];
        image[52 + i] = 0;
    }
    unsigned char *phdr = 0;
    for (unsigned i = 0; i < phnum; ++i)
        if (rd32(image + spot + i * 32) == 0x6474e551) phdr = image + spot + i * 32;
    if (!phdr) return 82;
    const unsigned fields[8] = {6, spot, spot + delta, spot + delta, table, table, 4, 4};
    for (unsigned i = 0; i < 8; ++i) wr32(phdr + i * 4, fields[i]);
    wr32(image + 28, spot);
    fd = open("./libDanpungGuestPh.so", 0x241 /* O_WRONLY | O_CREAT | O_TRUNC */, 0755);
    if (fd < 0) return 83;
    for (unsigned done = 0; done < size; done += n)
        if ((n = write(fd, image + done, size - done)) <= 0) {
            close(fd);
            return 83;
        }
    close(fd);
    void *module = dlopen("./libDanpungGuestPh.so", 0);
    if (!module) {
        const char *error = dlerror();
        if (error) write(2, error, strlen(error));
        return 84;
    }
    unsigned long base = lowest_offset0(name);
    if (!base) return 85;
    unsigned long bias = base - (min_va & ~0xfffu);
    /* 실물 링커가 놓은 표는 bias + p_vaddr에 있고, 구 계산 주소에는 표가 없다. */
    if (!same((const unsigned char *)(bias + spot + delta), image + spot, table)) return 86;
    if (same((const unsigned char *)(base + spot), image + spot, table)) return 87;
    int (*callback)(int) = dlsym(module, sym);
    if (!callback || callback(55) != 0) return 88;
    if (bind(name, sym, &ctx, 0, 0) != 0 || callback(55) != 152) return 89;
    return 0;
}

static int run_bind(void *guest, int deferred_only) {
    const char *name = "libDanpungGuestOem.so";
    const char *sym = "guest_read_context";
    bind_fn bind = dlsym(guest, "dp_check_bind");
    if (!bind || mapped(name) != 0 || mapped("libCarPlayCore.so") != 0) return 51;
    if (bind(name, sym, &ctx, 0, 0) != 1) return 52;
    if (mapped(name) != 0 || mapped("libCarPlayCore.so") != 0) return 53;
    if (deferred_only) return 0;

    void *mock = dlopen(name, 0);
    if (!mock) return 54;
    if (mapped("libCarPlayCore.so") != 1 || mapped("libmdnssd.so") != 1) return 55;
    if (bss_follows(name) != 1) return 61;
    int (*callback)(int) = dlsym(mock, sym);
    if (!callback || callback(55) != 0) return 56;
    /* mock.ld: 최소 p_vaddr 0x10000, RX·RW p_vaddr != p_offset, 헤더 R·RX·RW의 offset 0 매핑 3개,
       앵커가 .data 파일 페이지와 익명 .bss 페이지에 걸친다. BoundModule은 mock의 DT_NEEDED
       libCarPlayCore.so를 거쳐 libCarPlayCoreUtils.so의 CFLite 심볼을 해석해야 한다. */
    static const char *const cflite[] = {"CFStringGetCString", "CFBinaryPlistV0CreateWithData", 0};
    int rc = bind(name, sym, &ctx, "libCarPlayCoreUtils.so", cflite);
    if (rc == 3) return 60;
    if (rc != 0) return 57;
    if (callback(55) != 152) return 58;
    /* 같은 ctx 재바인딩(Same)도 두 CFLite 심볼을 다시 대조한다. */
    if (bind(name, sym, &ctx, "libCarPlayCoreUtils.so", cflite) != 0 || callback(16) != 113)
        return 59;
    /* 다른 ctx는 거부(2)하고 참조를 남기지 않는다. */
    if (bind(name, sym, &other_ctx, 0, 0) != 2) return 70;
    /* 핸들 규약: 첫 Bound만 모듈 참조 1개를 프로세스 수명 동안 유지한다. 호스트 참조를 놓아도
       모듈은 남고, Same·거부가 참조를 늘리지 않았다면 한 번 더 놓을 때 언매핑된다. */
    dlclose(mock);
    if (mapped(name) != 1 || callback(16) != 113) return 71;
    dlclose(mock);
    if (mapped(name) != 0) return 72;
    /* 의존 라이브러리 탐색(dlopen/dlclose 쌍)도 참조를 남기지 않았다. */
    if (mapped("libCarPlayCore.so") != 0) return 73;
    return run_phoff(bind, sym);
}

int guest_main(int argc, const char **argv) {
    if (argc != 2) return 10;
    if (strstr(argv[1], "DLanesBridge") == argv[1]) return run_lanes(argv[1]);
    if (strstr(argv[1], "WirelessPolicy") == argv[1]) return run_wireless(argv[1]);
    if (strstr(argv[1], "DCarPlayBridge-") == argv[1]) return run_carplay(argv[1] + sizeof("DCarPlayBridge-") - 1);
    if (strstr(argv[1], "DAaBridge-") == argv[1]) return run_aa(argv[1] + sizeof("DAaBridge-") - 1);
    if (strstr(argv[1], "CarPlayCore-") == argv[1]) return run_cpcore(argv[1] + sizeof("CarPlayCore-") - 1);
    if (!strcmp(argv[1], "hash")) {
        void *handle = dlopen("libDHashControl.so", 0);
        if (handle) {
            int (*check)(int) = dlsym(handle, "guest_read_context");
            return check ? check(1) : 17;
        }
        const char *error = dlerror();
        if (error) write(2, error, strlen(error));
        return 11;
    }
    void *guest = dlopen("libDGuest.so", 0);
    if (!guest) {
        const char *error = dlerror();
        if (error) write(2, error, strlen(error));
        return 12;
    }
    if (!strcmp(argv[1], "bind")) return run_bind(guest, 0);
    if (!strcmp(argv[1], "deferred")) return run_bind(guest, 1);
    if (strcmp(argv[1], "minimal")) return 13;

    int (*check_alloc)(void) = dlsym(guest, "dp_check_alloc");
    int (*check_jni)(void *, void *) = dlsym(guest, "dp_check_jni");
    int (*check_oom)(void *) = dlsym(guest, "dp_check_jni_oom");
    int (*check_maps)(void) = dlsym(guest, "dp_check_maps");
    if (!check_alloc || !check_jni || !check_oom || !check_maps) return 15;
    /* EINTR 재시도·4352 B 초과 줄 건너뛰기(61..64). */
    int maps_rc = check_maps();
    if (maps_rc) return maps_rc;
    static const void *slots[229] = {[17] = clear, [19] = push, [20] = pop, [215] = reg, [228] = check_exception};
    const void **env = slots;
    int rc = check_jni(&env, &class_token);
    if (rc) return rc;
    if (jni_steps != 3 || clears != 0) return 16;
    /* PushLocalFrame 실패: ExceptionClear 1회, PopLocalFrame 없음, 보류 예외 0. */
    push_fails = 1;
    rc = check_oom(&env);
    if (rc) return rc;
    if (clears != 1 || oom_pending || jni_steps != 3) return 19;
    push_fails = 0;
    return check_under_pressure(check_alloc);
}
