/* SPDX-License-Identifier: GPL-3.0-or-later */
/* V039 Bionic에서 실제 JNI 등록 함수와 두 추상 UDS의 왕복을 검사한다. */
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern int strcmp(const char *, const char *);
extern int memcmp(const void *, const void *, unsigned);
extern void *memcpy(void *, const void *, unsigned);
extern unsigned strlen(const char *);
extern int socket(int, int, int);
extern int bind(int, const void *, unsigned);
extern int listen(int, int);
extern int accept(int, void *, void *);
extern int fcntl(int, int, ...);
extern int close(int);
extern int open(const char *, int, ...);
extern int read(int, void *, unsigned);
extern int write(int, const void *, unsigned);
extern unsigned getgid(void);
extern unsigned getuid(void);
extern int setuid(unsigned);
extern int setgid(unsigned);

#include "tbt.h"
#define BRIDGE "kr/danpung/dnative/DCarPlayBridge"
#define JNI_VERSION 0x10006
struct method { const char *name, *proto; void *fn; };
struct bytes { int length; unsigned char data[2056]; };
static const void *slots[229], **env = slots;
static const void *vm_slots[7], **vm = vm_slots;
static int frames, pushes, pops, failed, exception, lookup, available, reject_first, iap2_lookups;
static int fail_get, fail_set, clears, get_count, set_count;
static struct bytes in, out;
static int (*abi)(void *, void *);
static int (*dial)(void *, void *, int);
static send_tbt primary;
static int (*send_frame)(void *, void *, int, int, struct bytes *, int);
static int (*recv_frame)(void *, void *, int, int, struct bytes *, int);
static void (*release)(void *, void *, int);

static int get_env(void *machine, void **e, int version) {
    if (machine != &vm || version != JNI_VERSION) return -1;
    *e = &env;
    return 0;
}
static int push(void *e, int n) {
    if (e != &env || n != 16 || frames || exception) failed = 1;
    ++frames;
    ++pushes;
    return 0;
}
static void *pop(void *e, void *result) {
    if (e != &env || result || frames != 1 || exception) failed = 1;
    --frames;
    ++pops;
    return result;
}
static void *find(void *e, const char *name) {
    /* DiPO 프로세스에는 DIap2Bridge가 없다. 9개 이름 조회가 모두 예외로 끝나야 한다. */
    if (!memcmp(name, "kr/danpung/dnative/DIap2Bridge", 30)) {
        char iap2[] = "kr/danpung/dnative/DIap2Bridge$nms0";
        iap2[sizeof(iap2) - 2] += iap2_lookups;
        if (e != &env || !frames || exception || iap2_lookups > 8 ||
            strcmp(name, iap2_lookups ? iap2 : "kr/danpung/dnative/DIap2Bridge")) failed = 1;
        ++iap2_lookups;
        exception = 1;
        return 0;
    }
    char suffixed[] = BRIDGE "$nms0";
    suffixed[sizeof(suffixed) - 2] += lookup;
    if (e != &env || !frames || exception || lookup > 8 ||
        strcmp(name, lookup ? suffixed : BRIDGE)) failed = 1;
    int index = lookup++;
    if (index == available || (!index && reject_first)) return &available;
    exception = 1;
    return 0;
}
static void clear(void *e) {
    if (e != &env || !exception) failed = 1;
    exception = 0;
    ++clears;
}
static unsigned char check(void *e) {
    if (e != &env || (unsigned)frames > 1) failed = 1;
    return (unsigned char)exception;
}
static int register_methods(void *e, void *cls, const struct method *m, int n) {
    const char *names[] = {"nativeAbiVersion", "nativeOpen", "nativeSend", "nativeRecv", "nativeClose",
                           "nativeBindCarPlayCore", "nativeUnbindCarPlayCore", "nativeSyncCarPlayPolicy",
                           "nativeTakeStreamKey", "nativeStreamCipherInit", "nativeStreamSeal",
                           "nativeStreamOpen", "nativeUiSyncStep", "nativePrimaryTbt", "nativeDisplayFlags", "nativeProjectionWidth", "nativePanelEvent", "nativeDemoArchive", "nativeClimateLayout"};
    const char *types[] = {"()I", "(I)I", "(II[BI)I", "(II[BI)I", "(I)V", "()I", "()V", "([B)I", "(I[B)I",
                           "(I[B)I", "(I[BII[BI)I", "(I[BII[BI)I", "(I[BII[B)I", "(IIIIIIIII)I", "()I", "(IIII)I", "(II)I", "(I[B)I", "([BII)I"};
    if (e != &env || cls != &available || !frames || exception || n != 19 || !m) return -1;
    if (reject_first && lookup == 1) { exception = 1; return -1; }
    for (int i = 0; i < n; ++i)
        if (strcmp(m[i].name, names[i]) || strcmp(m[i].proto, types[i]) || !m[i].fn) return -1;
    abi = m[0].fn;
    dial = m[1].fn;
    send_frame = m[2].fn;
    recv_frame = m[3].fn;
    release = m[4].fn;
    primary = m[13].fn;
    int (*flags)(void *, void *) = m[14].fn;
    int (*width)(void *, void *, int, int, int, int) = m[15].fn;
    if ((flags(e, cls) & ~0x7fc1) || width(e, cls, 1920, 195, 292, 195) != 1280 ||
        width(e, cls, 1920, 292, 292, 195) != 1920 ||
        width(e, cls, 1920, 0, 0, 0) != 1920 || width(e, cls, 1280, 176, 176, 176) != 1280)
        return -1;
    return 0;
}
static int length(void *e, struct bytes *a) {
    if (e != &env || frames != 1 || exception || (a != &in && a != &out)) failed = 1;
    return a->length;
}
static int valid(void *e, struct bytes *a, int start, int n) {
    if (e == &env && frames == 1 && !exception && a && start == 0 && n >= 0 &&
        n <= a->length && (unsigned)n <= sizeof(a->data)) return 1;
    failed = 1;
    return 0;
}
static void get(void *e, struct bytes *a, int start, int n, void *dst) {
    ++get_count;
    if (!valid(e, a, start, n)) return;
    if (fail_get) { exception = 1; return; }
    memcpy(dst, a->data, (unsigned)n);
}
static void set(void *e, struct bytes *a, int start, int n, const void *src) {
    ++set_count;
    if (!valid(e, a, start, n)) return;
    if (fail_set) { exception = 1; return; }
    memcpy(a->data, src, (unsigned)n);
}

static int round_trip(int channel, int fallback, int expect_rejected) {
    struct { unsigned short family; char path[108]; } addr = {1, {0}};
    const char *name = channel == 1 ? "kr.danpung.d.climate.v2" : "kr.danpung.d.climate.bridge.v2";
    unsigned n = strlen(name) + 1;
    memcpy(addr.path + 1, name, n - 1);
    int primary = -1;
    if (fallback == 2) {
        /* 표식이 존재하면 접속 가능한 기본 주소보다 boot_id 주소를 먼저 선택한다. */
        primary = socket(1, 1 | 04000, 0);
        if (primary < 0 || bind(primary, &addr, 2 + n) || listen(primary, 1)) return 19;
    }
    if (fallback) {
        int f = open("/proc/sys/kernel/random/boot_id", 0);
        if (f < 0) return 20;
        addr.path[n++] = '.';
        int count = read(f, addr.path + n, 37);
        close(f);
        if (count != 37 || addr.path[n + 36] != '\n') return 21;
        n += 36;
    }
    int server = socket(1, 1 | 04000, 0);
    if (server < 0 || bind(server, &addr, 2 + n) || listen(server, 1)) return 22;
    int fd = dial(&env, &available, channel);
    int peer = accept(server, 0, 0);
    if (expect_rejected) {
        int result = (fd == -1 && peer >= 0 && read(peer, out.data, 1) == 0) ? 0 : 23;
        close(peer);
        close(server);
        return result;
    }
    if (fd < 0 || peer < 0 || (fcntl(fd, 1) & 1) == 0 || (fcntl(fd, 3) & 04000) == 0) return 24;
    out.length = sizeof(out.data);
    if (recv_frame(&env, &available, channel, fd, &out, 10) != 0) return 25;
    if (channel == 1) {
        /* DCL1 HELLO CP, ABI 2 / DCL1 PONG */
        unsigned char hello[21] = {'D','C','L','1',2,1,13,0,2,2};
        unsigned char pong[12] = {'D','C','L','1',2,0x31,4,0,1,2,3,4};
        in.length = sizeof(hello);
        memcpy(in.data, hello, sizeof(hello));
        if (send_frame(&env, &available, channel, fd, &in, 350) != in.length ||
            read(peer, out.data, sizeof(hello)) != in.length || memcmp(out.data, hello, sizeof(hello))) return 26;
        if (write(peer, pong, sizeof(pong)) != sizeof(pong) ||
            recv_frame(&env, &available, channel, fd, &out, 350) != sizeof(pong) ||
            memcmp(out.data, pong, sizeof(pong))) return 27;
        fail_set = 1;
        if (write(peer, pong, sizeof(pong)) != sizeof(pong) ||
            recv_frame(&env, &available, channel, fd, &out, 350) != -1 || exception) return 28;
        fail_set = 0;
    } else {
        /* DCB1 CALL GetTemperatureUnit, Aa, DATC, argc 0 */
        unsigned char call[50] = {'D','C','B','1',2,0x40,42,0,1,0,0,0,1,1,1,1};
        if (write(peer, call, sizeof(call)) != sizeof(call) ||
            recv_frame(&env, &available, channel, fd, &out, 350) != sizeof(call) ||
            memcmp(out.data, call, sizeof(call))) return 29;
    }
    release(&env, &available, fd);
    if (fcntl(fd, 1) != -1) return 30;
    if (primary >= 0) {
        if (accept(primary, 0, 0) != -1) return 35;
        close(primary);
    }
    close(peer);
    close(server);
    return 0;
}

int run_carplay(const char *mode) {
    available = !strcmp(mode, "nms8") ? 8 : !strcmp(mode, "absent") ? -1 : 0;
    if (!strcmp(mode, "renamed")) { reject_first = 1; available = 1; }
    vm_slots[6] = get_env;
    slots[6] = find;
    slots[17] = clear;
    slots[19] = push;
    slots[20] = pop;
    slots[171] = length;
    slots[200] = get;
    slots[208] = set;
    slots[215] = register_methods;
    slots[228] = check;
    void *lib = dlopen("libDCarPlay.so", 0);
    if (!lib) return 2;
    int (*load)(void *, void *) = dlsym(lib, "JNI_OnLoad");
    if (!load) return 3;
    int result = load(&vm, 0);
    if (failed || pushes != 1 || pops != 1 || exception) return 4;
    if (iap2_lookups != 9) return 36;
    if (available < 0) return result == -1 && lookup == 9 && clears == 18 ? 0 : 5;
    if (result != JNI_VERSION || abi(&env, &available) != 2 || lookup != available + 1 ||
        clears != available + 9 || dial(&env, &available, 3) != -1) return 6;
    if (!strcmp(mode, "tbt") || !strcmp(mode, "tbt-off")) {
        int rc = run_tbt(slots, &env, &available, primary, &exception, !strcmp(mode, "tbt-off"));
        return rc ? rc : failed || frames || exception || pushes != pops;
    }
    in.length = 8;
    fail_get = 1;
    for (int i = 0; i < 10000; ++i)
        if (send_frame(&env, &available, 1, -1, &in, 5) != -1) return 7;
    fail_get = 0;
    if (pushes != 10001 || pops != pushes || clears != 10009 + available || get_count != 10000) return 8;
    int bad_uid = !strcmp(mode, "untrusted-uid"), bad_gid = !strcmp(mode, "untrusted-gid");
    int fallback = !strcmp(mode, "marker") ? 2 : !strcmp(mode, "fallback");
    if (!strcmp(mode, "uds") || fallback || bad_uid || bad_gid) {
        int reject = bad_uid || bad_gid;
        /* Bionic 초기화에는 root:root 속성 파일이 필요하다. 초기화 후 게스트 프로세스의
           uid/gid 한쪽만 내리고 실제 SO_PEERCRED 거부 조건을 각각 시험한다. */
        if (reject) {
            if (bad_gid && setgid(65534)) return 31;
            if (bad_uid && setuid(65534)) return 32;
            if ((getuid() != 0) != bad_uid || (getgid() != 0) != bad_gid) return 34;
        }
        for (int channel = 1; channel <= 2; ++channel) {
            result = round_trip(channel, fallback, reject);
            if (result) return result;
        }
        if (!reject && set_count != 3) return 9;
    }
    return failed || frames || exception || pushes != pops;
}
