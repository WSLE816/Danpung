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
/* The callback only exposes this larger backing store during a catalog transfer. */
static unsigned char catalog_page[32768];
static int catalog_mode, catalog_at;
static struct word_array { int length, data[186]; } words;
static void *(*decode)(void *, void *, struct bytes *, struct word_array *);
static void *(*view)(void *, void *, int, struct word_array *, struct bytes *);
static void *(*encode)(void *, void *, struct word_array *, struct bytes *);
static int (*abi)(void *, void *);
static int (*vehicle_frame)(void *, void *, int, struct bytes *, int, int, struct word_array *, long long);
static int (*climate_frame)(void *, void *, int, struct word_array *, struct bytes *, long long);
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
    if (e != &env || (result && result != &words && result != &out) || frames != 1 || exception) failed = 1;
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
                           "nativeStreamOpen", "nativeUiSyncStep", "nativePrimaryTbt", "nativeDisplayFlags", "nativeProjectionWidth", "nativePanelEvent", "nativeDemoArchive", "nativeClimateLayout",
                           "nativeOpackDecode", "nativeOpackEncode", "nativeVehicle", "nativeClimateFrame", "nativeVehicleFrame", "nativeOpackView"};
    const char *types[] = {"()I", "(I)I", "(II[BI)I", "(II[BI)I", "(I)V", "()I", "()V", "([B)I", "(I[B)I",
                           "(I[B)I", "(I[BII[BI)I", "(I[BII[BI)I", "(I[BII[B)I", "(IIIIIIIII)I", "()I", "(IIII)I", "(II)I", "(I[B)I", "([BII)I",
                           "([B[I)[I", "([I[B)[B", "(IIII[IJJ)I", "(I[I[BJ)I", "(I[BII[IJ)I", "(I[I[B)[B"};
    if (e != &env || cls != &available || !frames || exception || n != 25 || !m) return -1;
    if (reject_first && lookup == 1) { exception = 1; return -1; }
    for (int i = 0; i < n; ++i)
        if (strcmp(m[i].name, names[i]) || strcmp(m[i].proto, types[i]) || !m[i].fn) return -1;
    abi = m[0].fn;
    climate_frame = m[22].fn;
    vehicle_frame = m[23].fn;
    dial = m[1].fn;
    send_frame = m[2].fn;
    recv_frame = m[3].fn;
    release = m[4].fn;
    primary = m[13].fn;
    decode = m[19].fn;
    encode = m[20].fn;
    view = m[24].fn;
    int (*vehicle)(void*,void*,int,int,int,int,void*,long long,long long) = m[21].fn;
    if (vehicle(e,cls,8,512,0x1fffffff,0,0,0,0) != (2<<16 | 63250)
        || vehicle(e,cls,8,1024,0x1fffffff,0,0,0,0) != (1<<16 | 21592)
        || vehicle(e,cls,7,22,4,2,0,0,0) != 0x204) return -1;
    words.length = 7;
    for (int i=0; i<words.length; ++i) words.data[i]=0;
    words.data[0]=63;
    if (vehicle(e,cls,129,0,0,199,&words,0,0)!=3 || words.data[0]!=64 ||
        vehicle(e,cls,129,0,0,200,&words,0,0)!=0 || words.data[0]!=65 ||
        vehicle(e,cls,129,2,2<<24,3,&words,0x100000000LL,0)!=-1 || words.data[2]!=0 ||
        vehicle(e,cls,129,2,2<<24,3,&words,0,0)!=258 || words.data[2]!=1) return -1;
    words.length = 186;
    for (int i=0;i<words.length;i++) words.data[i] = 0;
    /* Same-packet MAX A/C, driver OFF and passenger ON. One OFF only. */
    words.data[26] = 516; words.data[27] = 1; words.data[29] = 1;
    words.data[30] = 564; words.data[31] = 1;
    words.data[34] = 533; words.data[35] = 1; words.data[37] = 1;
    if (vehicle(e,cls,2,0,0,3,&words,0,0) != 1 ||
        words.data[0] != 22 || words.data[1] || words.data[2] || words.data[3]) return -1;
    words.length = 26;
    words.data[0]=0; words.data[7]=1; words.data[17]=(1<<28)|(1<<17)|(1<<19);
    if (vehicle(e,cls,5,16,22,1,&words,533,1) != 1) return -1;
    words.data[17] |= 1<<29;
    if (vehicle(e,cls,5,16,22,1,&words,533,1) != 0) return -1;
    int (*flags)(void *, void *) = m[14].fn;
    int (*width)(void *, void *, int, int, int, int) = m[15].fn;
    if ((flags(e, cls) & ~0x7fc1) || width(e, cls, 1920, 195, 292, 195) != 1280 ||
        width(e, cls, 1920, 292, 292, 195) != 1920 ||
        width(e, cls, 1920, 0, 0, 0) != 1920 || width(e, cls, 1280, 176, 176, 176) != 1280)
        return -1;
    return 0;
}
/* A small sorted map, signed values and an extended back-reference.
   These are actual JNI primitive-array calls on the KitKat linker. */
static void *new_output(void *e, int n) {
    if (e != &env || frames != 1 || exception || n < 0 || n > (int)sizeof(out.data)) { failed = 1; return 0; }
    out.length = n;
    return &out;
}
static void *new_words(void *e, int n) {
    if (e != &env || frames != 1 || exception || n < 0 || n > 24) { failed = 1; return 0; }
    words.length = n;
    return &words;
}
static int counted;
static void read_words(void *e, struct word_array *a, int off, int n, int *data) {
    if (counted) {
        /* The counted OPACK probe must read its two-word header once,
           then exactly one triple. Reject any read of unused capacity. */
        if (e != &env || frames != 1 || exception || a != &words || !data || a->length != 8 ||
            !((counted == 1 && off == 0 && n == 2) || (counted == 2 && off == 2 && n == 3))) {
            failed = 1; return;
        }
        ++counted;
        memcpy(data, a->data + off, (unsigned)n * sizeof(int));
        return;
    }
    if (e != &env || frames != 1 || exception || a != &words || off || n != a->length || !data) {
        failed = 1; return;
    }
    memcpy(data, a->data, (unsigned)n * sizeof(int));
}
static void write_words(void *e, struct word_array *a, int off, int n, const int *data) {
    if (e != &env || frames != 1 || exception || a != &words || off || n != a->length || !data) {
        failed = 1; return;
    }
    memcpy(a->data, data, (unsigned)n * sizeof(int));
}
static int test_opack(void) {
    static const unsigned char packet[] = {0xe1,0x41,0x61,0xd2,0x30,0xf0,4};
    static const int doc[] = {9,1,0,6,2,1,8,2,0,3,-16,-1,0,0,0};
    static const unsigned char ref[] = {0xd2,0x71,0x45,0xc1,0};
    in.length=sizeof(packet);
    memcpy(in.data,packet,sizeof(packet));
    if (decode(&env,&available,&in,0) != &words || words.length != 15 || memcmp(words.data,doc,sizeof(doc))) return 37;
    words.data[4]=0;
    in.length=1; in.data[0]=0x61;
    if (encode(&env,&available,&words,&in) != &out || out.length != sizeof(packet) ||
            memcmp(out.data,packet,sizeof(packet))) return 38;
    static const int prefix[] = {0x44500003,1,6,0,1,-1,-1,-1};
    words.length=8; memcpy(words.data,prefix,sizeof(prefix));
    in.length=4; in.data[1]=in.data[2]=in.data[3]=255;
    counted=1;
    if (encode(&env,&available,&words,&in)!=&out || counted!=4 ||
            out.length!=2 || out.data[0]!=0x41 || out.data[1]!=0x61) return 72;
    counted=1;
    if (view(&env,&available,0,&words,&in)!=&out || counted!=4 ||
            out.length!=3 || memcmp(out.data,"\"a\"",3)) return 73;
    counted=1; words.data[1]=5;
    if (encode(&env,&available,&words,&in) || counted!=2) return 74;
    counted=1; words.data[1]=1; words.data[0]=0x44500009;
    if (encode(&env,&available,&words,&in) || counted!=2) return 75;
    counted=1; words.data[0]=0x44500003; fail_get=1;
    if (encode(&env,&available,&words,&in) || counted!=4 || exception) return 76;
    counted=fail_get=0;
    in.length=sizeof(ref);
    memcpy(in.data,ref,sizeof(ref));
    if (decode(&env,&available,&in,0) != &words || words.length != 9 || words.data[6]!=10 || words.data[7]!=1) return 39;
    words.length=6;
    words.data[0]=7; words.data[1]=0; words.data[2]=1;
    words.data[3]=7; words.data[4]=1; words.data[5]=1;
    in.length=2; in.data[0]=1; in.data[1]=1;
    if (view(&env,&available,3,&words,&in) != &out || out.length != 1 || out.data[0]!=1) return 49;
    in.data[1]=2;
    if (view(&env,&available,3,&words,&in) != &out || out.length != 1 || out.data[0]!=0) return 50;
    words.length=3;
    if (view(&env,&available,0,&words,&in) != &out || out.length != 9 || memcmp(out.data,"opacktrue",9)) return 51;
    in.length=sizeof(ref); memcpy(in.data,ref,sizeof(ref));
    in.data[4]=1;
    if (decode(&env,&available,&in,0) != &words || words.length != 1 || words.data[0] != -1) return 40;
    static const unsigned char envelope[] = "\xe2\x48pluginID\x08\x4apluginData\x71\xe0";
    in.length = sizeof(envelope)-1;
    memcpy(in.data,envelope,in.length);
    words.length=2; words.data[0]=0; words.data[1]=in.length;
    if (decode(&env,&available,&in,&words)!=&words || words.length!=3 ||
        words.data[0]!=9 || words.data[1]!=0 || words.data[2]!=0) return 52;
    return 0;
}
static int length(void *e, struct bytes *a) {
    if (e == &env && frames == 1 && !exception && (void *)a == &words) return words.length;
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
    if (counted) {
        if (counted != 3 || a != &in || start || n != 1) { failed = 1; return; }
        ++counted;
    }
    if (!valid(e, a, start, n)) return;
    if (fail_get) { exception = 1; return; }
    memcpy(dst, a->data, (unsigned)n);
}
static void set(void *e, struct bytes *a, int start, int n, const void *src) {
    ++set_count;
    if (catalog_mode) {
        if (e!=&env || frames!=1 || exception || a!=&out || start!=catalog_at || n<1 || n>4096 ||
            start<0 || a->length>(int)sizeof(catalog_page) || start>a->length-n) {
            failed=1;return;
        }
        memcpy(catalog_page+start,src,(unsigned)n);
        catalog_at+=n;
        return;
    }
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
    slots[176] = new_output;
    slots[179] = new_words;
    slots[203] = read_words;
    slots[211] = write_words;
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
    /* DCL1 client and server share one codec. Keep sign bits and clip trailing
       receive capacity before decoding the message. */
    const unsigned char req[] = {'D','C','L','1',2,16,11,0, 255,255,255,255,0,255,255,255,255,88,2};
    words.length = 4;
    words.data[0] = -1; words.data[1] = 0; words.data[2] = -1; words.data[3] = 600;
    out.length = sizeof(req);
    if (climate_frame(&env, &available, 16, &words, &out, 0) != sizeof(req)
        || memcmp(out.data, req, sizeof(req))) return 41;
    words.data[3]++;
    if (climate_frame(&env, &available, 16, &words, &out, 0) != -1) return 42;
    const unsigned char reply[] = {'D','C','L','1',2,17,112,0, 1,0,0,128, 254,255,255,255};
    words.length = 28;
    in.length = 124;
    for (int i = 0; i < 124; ++i) in.data[i] = 0;
    memcpy(in.data, reply, sizeof(reply));
    in.data[119] = 1;
    if (climate_frame(&env, &available, 0, &words, &in, 120) != 17
        || (unsigned)words.data[0] != 0x80000001 || words.data[1] != -2
        || words.data[27] != 0x1000000) return 43;
    if (climate_frame(&env, &available, 0, &words, &in, 124) != -1
        || words.data[27] != 0x1000000) return 44;
    /* Round trip a big-endian VS header across the ARM JNI boundary. */
    words.length = 2;
    words.data[0] = 0x73796e63;
    words.data[1] = 0x636d6e64;
    out.length = 32;
    if (vehicle_frame(&env,&available,2,&out,0,32,&words,0x70000000fLL) != 32) return 45;
    in.length = 32;
    memcpy(in.data,out.data,32);
    words.length = 5;
    if (vehicle_frame(&env,&available,1,&in,0,32,&words,0) != 32 || words.data[0]!=0x73796e63 ||
            words.data[2]!=7 || words.data[3]!=15 || words.data[4]!=3) return 46;
    if (vehicle_frame(&env,&available,1,&in,1,32,&words,0) != -1) return 47;
    /* Four original catalogues and two read-only style projections. */
    static const int sizes[] = {25682,869,4450,8680,184,388};
    static const unsigned checks[] = {0xf700601eU,0x57baa480U,0x9b8e717dU,0x09b22238U,0x3c35b5a2U,0x02db1759U};
    catalog_mode=1;
    words.length=0;
    for (int id=0;id<6;id++) {
        catalog_at=0;
        out.length=0;
        int n=vehicle_frame(&env,&available,4,&out,0,0,&words,id);
        if (n!=sizes[id]) return 48;
        out.length=n-1;
        if (vehicle_frame(&env,&available,4,&out,0,n-1,&words,id)!=-1 || catalog_at) return 49;
        out.length=n;
        if (vehicle_frame(&env,&available,4,&out,0,n,&words,id)!=n || catalog_at!=n) return 50;
        unsigned crc=~0U;
        for (int i=0;i<n;i++) {
            crc^=catalog_page[i];
            for (int j=0;j<8;j++) crc=(crc>>1)^(0xedb88320U & (0U-(crc&1U)));
        }
        if (~crc!=checks[id]) return 51;
    }
    catalog_mode=0;
    result = test_opack();
    if (result) return result;
    return failed || frames || exception || pushes != pops;
}
