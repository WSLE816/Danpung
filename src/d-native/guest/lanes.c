/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 순정 V039 링커로 적재한 라이브러리가 실제 등록한 메서드를 JNI 원형으로 호출한다. */
#include "../include/d_micro_abi_v2.h"

extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern int strcmp(const char *, const char *);
extern int memcmp(const void *, const void *, unsigned);
extern void *memcpy(void *, const void *, unsigned);

#define BRIDGE "kr/danpung/dnative/DLanesBridge"
#define JNI_1_6 0x00010006

struct method {
    const char *name, *signature;
    void *function;
};
struct byte_array {
    int length;
    unsigned char bytes[600];
};

static struct byte_array source, output;
static int cp_rows[] = {2, 7, 0x10000, 1, 0, 0, 0x10300, 0x103, 0, 0};
static int available, nonnative_available = -1, refuse_registration;
static int class_token, nonnative_token, pending, error;
static int fail_get_region, fail_set_region;
static int frames, pushes, pops, lookups, clears, registrations, writes;
enum { METHOD_COUNT = 7 };
static int capture_log[137];
static int cp_work[18];
static int cp_item[8] = {0x7010100, 0, 0, 0, 0, 0, 0, 0x10300};
static int cp_marks[8] = {0, 0, 0, 0, 0, 0, 0, 0x100};
static int cp_lane[4];
static int panel[128], panel_length;
/* One two-word span at offset 3. Prefix, suffix and padding are not lanes. */
static int aa_words[7] = {-1,-2,-3,0x01241102,0x77777711,-4,-5};
static int aa_reads;
/* The real property scratch has 182 words. Each op declares the two
   exact regions; any JNI access to a stale tail is a test failure. */
static int scratch[182], scratch_read, scratch_write;
static int route_field[6 + 256];
static void panel_reset(int length) {
    for (int i = 0; i < 128; ++i) panel[i] = 0;
    panel_length = length;
}
static int standard[23] = {5, 1, 71, 225, 75, 9, 350, 0, 1};
static int cp_request[23] = {1, 23, 0, -1, 0, 1, 9, -1, -1, 7, 150, 500};
static int tunnel[24];
static int estimate[26] = {30, 0, 7, 7, 1, 0, 4, 0, 8, 0, 2, 2, 39, 0, 1000,
                           -120, 80, 3, 0, 0, 0, 1, 0, 4, 0, 1000};
static void *registered[METHOD_COUNT];
static const void *slots[229], **env = slots;
static const void *vm_slots[7], **vm = vm_slots;

static int get_env(void *machine, void **dest, int version) {
    if (machine != &vm || !dest || version != JNI_1_6) return -1;
    *dest = &env;
    return 0;
}

static int push_frame(void *e, int capacity) {
    if (e != &env || frames || pending || capacity < 1) return -1;
    frames = 1;
    ++pushes;
    return 0;
}

static void *pop_frame(void *e, void *result) {
    if (e != &env || frames != 1 || pending || result) error = 1;
    frames = 0;
    ++pops;
    return result;
}

static void *find_class(void *e, const char *name) {
    char renamed[] = BRIDGE "$nms0";
    int ordinal = lookups++;
    renamed[sizeof(renamed) - 2] = '0' + ordinal;
    if (e != &env || !frames || pending || ordinal > 8 ||
        !name || strcmp(name, ordinal == 0 ? BRIDGE : renamed)) error = 1;
    if (ordinal == nonnative_available && !error) return &nonnative_token;
    if (ordinal == available && !error) return &class_token;
    pending = 1;
    return 0;
}

static void clear_exception(void *e) {
    if (e != &env) error = 1;
    if (pending) ++clears;
    pending = 0;
}

static unsigned char check_exception(void *e) {
    if (e != &env) error = 1;
    return pending ? 1 : 0;
}

static int register_methods(void *e, void *cls, const struct method *methods, int count) {
    static const char *const names[] = {
        "nativeAbiVersion",
        "nativeFrames",
        "nativeTiming",
        "nativeEncodeCpFrame",
        "nativeCpJunction",
        "nativeCpAngles",
        "nativeGuidance",
    };
    static const char *const signatures[] = {
        "()I",
        "(I[B[B[IIIII)I",
        "(II[B[IIJJ)I",
        "([B[I[I[I[I)I",
        "([I[I)I",
        "(II[I[I[I)Z",
        "(I[IJJ)I",
    };
    void *candidate[METHOD_COUNT];
    for (int j = 0; j < METHOD_COUNT; ++j) candidate[j] = 0;
    ++registrations;
    if (e != &env || (cls != &class_token && cls != &nonnative_token) ||
        !frames || pending || count != METHOD_COUNT || !methods)
        return -1;
    for (int i = 0; i < count; ++i) {
        const struct method *m = methods + i;
        int j = 0;
        while (j < count && m->name && strcmp(m->name, names[j])) ++j;
        if (j == count || !m->name || !m->signature || strcmp(m->signature, signatures[j]) ||
            candidate[j] || registered[j] || !m->function) return -1;
        candidate[j] = m->function;
    }
    if (refuse_registration || cls == &nonnative_token) {
        pending = 1;
        return -1;
    }
    for (int j = 0; j < count; ++j) registered[j] = candidate[j];
    return 0;
}

static int array_length(void *e, const struct byte_array *a) {
    if (e == &env && !pending && (const void *)a == capture_log) return 137;
    if (e == &env && !pending && (const void *)a == route_field) return 262;
    if (e == &env && !pending && (const void *)a == aa_words) return 7;
    if (e == &env && !pending && (const void *)a == panel) return panel_length;
    if (e == &env && !pending && (const void *)a == scratch) return 182;
    if (e == &env && !pending && (const void *)a == standard) return 23;
    if (e == &env && !pending && ((const void *)a == cp_item || (const void *)a == cp_marks)) return 8;
    if (e == &env && !pending && (const void *)a == cp_lane) return 4;
    if (e == &env && !pending && (const void *)a == cp_request) return 23;
    if (e == &env && !pending && (const void *)a == tunnel) return 24;
    if (e == &env && !pending && (const void *)a == estimate) return 26;
    if (e == &env && !pending && (const void *)a == cp_work)
        return (int)(sizeof(cp_work) / sizeof(*cp_work));
    if (e == &env && !pending && (const void *)a == cp_rows)
        return (int)(sizeof(cp_rows) / sizeof(*cp_rows));
    if (e != &env || pending || (a != &source && a != &output)) {
        error = 1;
        return -1;
    }
    return a->length;
}

static int valid_region(void *e, const struct byte_array *a, int start, int size) {
    int length = array_length(e, a);
    if (length < 0 || length > (int)sizeof(a->bytes) || start < 0 || size < 0 ||
        start > length || size > length - start) {
        error = 1;
        pending = 1;
        return 0;
    }
    return 1;
}

static void get_words(void *e, const int *a, int start, int count, int *dest) {
    if (a == aa_words) {
        if (e != &env || pending || start != 3 || count != 2) { error = 1; return; }
        memcpy(dest, a + start, count * sizeof(*dest));
        ++aa_reads;
        return;
    }
    int valid = (a == panel && count == panel_length && count <= 128)
            || (a == scratch && count == scratch_read && count > 0 && count <= 182)
            || (a == capture_log && count == 137)
            || (a == route_field && count == 262)
            || (a == cp_rows && count == 10) || (a == cp_request && count == 23)
            || (a == standard && count == 23) || (a == cp_lane && count == 4)
            || ((a == cp_item || a == cp_marks) && count == 8)
            || (a == tunnel && count == 24) || (a == estimate && count == 26);
    if (!valid || e != &env || pending || start) { error = 1; return; }
    memcpy(dest, a, count * sizeof(*dest));
}

static void put_words(void *e, int *a, int start, int count, const int *src) {
    int valid = (a == panel && count == panel_length && count <= 128)
            || (a == scratch && count == scratch_write && count > 0 && count <= 182)
            || (a == capture_log && (count == 137 || count == 5))
            || (a == route_field && count == 6)
            || (a == cp_work && count == 18)
            || (a == cp_request && ((a[0] == 0 && count == 10) || (a[0] == 1 && count == 23)))
            || (a == standard && count == 23)
            || (a == cp_lane && count == 4)
            || (a == tunnel && count == 24);
    if (!valid || e != &env || pending || start) { error = 1; return; }
    if (fail_set_region) { fail_set_region = 0; pending = 1; return; }
    memcpy(a, src, count * sizeof(*src));
    ++writes;
}

static void wrong_boolean_region_trap(void *e, void *a, int start, int size, void *buf) {
    (void)e;
    (void)a;
    (void)start;
    (void)size;
    (void)buf;
    error = 1;
}

static void get_region(void *e, const struct byte_array *a, int start, int size, void *dest) {
    if (fail_get_region) {
        fail_get_region = 0;
        if (e != &env || pending) error = 1;
        else pending = 1;
        return;
    }
    if (valid_region(e, a, start, size)) memcpy(dest, a->bytes + start, size);
}

static void set_region(void *e, struct byte_array *a, int start, int size, const void *src) {
    if (fail_set_region) {
        fail_set_region = 0;
        if (e != &env || pending) error = 1;
        else pending = 1;
        return;
    }
    if (valid_region(e, a, start, size)) {
        memcpy(a->bytes + start, src, size);
        ++writes;
    }
}

/* Preserve every C fixture and drive the exact registered ARM signatures.
 * These adapters do not implement any codec or policy. */
typedef int (*frame_fn)(void *,void *,int,void *,void *,int *,int,int,int,int);
typedef int (*timing_fn)(void *,void *,int,int,void *,int *,int,long long,long long);
#define FRAME ((frame_fn)registered[1])
#define TIMING ((timing_fn)registered[2])

static unsigned char probe_encode(void *e,void *k,struct byte_array *src,int a,int b,int c,int d) {
    return FRAME(e,k,1,src,0,0,a,b,c,d)==1;
}
static int probe_recolour(void *e,void *k,struct byte_array *src,int family,int dim,unsigned char on,struct byte_array *out) {
    return FRAME(e,k,2,src,out,0,family,dim,on,0);
}
static int probe_hint(void *e,void *k,int type,int side,int angle) {
    return FRAME(e,k,3,0,0,0,type,side,angle,0);
}
static unsigned char probe_aa(int base, int end, int ref) {
    return FRAME(&env,&class_token,4,0,&output,aa_words,5,base,end,ref)==1;
}
static int probe_directions(void *e,void *k,struct byte_array *src) {
    return FRAME(e,k,5,src,0,0,0,0,0,0);
}
static unsigned char probe_render(void *e,void *k,struct byte_array *src,int choice) {
    return FRAME(e,k,6,src,0,0,choice,0,0,0)==1;
}
static int probe_exits(void *e,void *k,int *set) {
    return FRAME(e,k,7,0,0,set,0,0,0,0);
}
static int probe_parse(void *e,void *k,struct byte_array *src,int *out) {
    return FRAME(e,k,8,src,0,out,0,0,0,0);
}
static int probe_inspect(void *e,void *k,struct byte_array *src,struct byte_array *dst,int *row) {
    return FRAME(e,k,9,src,dst,row,0,0,0,0);
}
static int probe_data(void *e,void *k,int op,int value,struct byte_array *src,struct byte_array *out) {
    return FRAME(e,k,10,src,out,0,op,value,0,0);
}
static int probe_capture(void *e,void *k,void *a,void *b,int *log) {
    return FRAME(e,k,11,a,b,log,0,0,0,0);
}
static int probe_cache(void *e,void *k,int op,struct byte_array *src,int m,long long at) {
    return TIMING(e,k,1,op,src,0,m,at,0);
}
static int probe_choose(void *e,void *k,int op,struct byte_array *src,int *out,long long now,long long at) {
    return TIMING(e,k,2,op,src,out,0,now,at);
}
static int probe_motion(void *e,void *k,int *row,int op,int v,long long at,long long now) {
    return TIMING(e,k,3,op,0,row,v,at,now);
}
static int call_phone_frames(void) {
    int (*cp)(void *, void *, struct byte_array *, int *, int *, int *, int *) = registered[3];
    if (!FRAME || !cp) return 125;
    const int ref = (2 << 9) | 5;
    aa_reads = 0;
    output.length = 81;
    for (int i = 0; i < 81; i++) output.bytes[i] = 0xcc;
    int before = writes;
    if (!probe_aa(1,5,ref) || writes != before + 1 ||
        output.bytes[0] != 0xf1 || output.bytes[1] != 2 || output.bytes[2] != 0 ||
        output.bytes[3] != 9 || output.bytes[4] != 3 || output.bytes[19] != 0x09 ||
        output.bytes[20] != 0x0c || output.bytes[22] != 1 || output.bytes[66] != 0 ||
        output.bytes[67] != 0xcc || aa_reads != 1 || aa_words[3] != 0x01241102 ||
        aa_words[4] != 0x77777711) return 126;
    before = writes;
    if (probe_aa(-1,5,ref) || probe_aa(1,4,ref) || probe_aa(1,8,ref) ||
        probe_aa(1,5,-1) || probe_aa(1,5,0) || probe_aa(1,5,273) ||
        probe_aa(2147483647,5,ref) || aa_reads!=1 || writes!=before || error) return 248;
    aa_words[4] = 0x7777772f;
    if (probe_aa(1,5,ref) || aa_reads!=2 || writes != before) return 127;
    aa_words[4] = 0x77777711;
    output.length = 80;
    if (probe_aa(1,5,ref) || writes != before) return 128;
    output.length = 81;
    fail_set_region = 1;
    if (probe_aa(1,5,ref) || writes != before ||
        fail_set_region || pending || error) return 129;

    /* 순정 상태와 세 강조 배열을 따로 넘겨 마지막 차선의 3번 슬롯까지 검사한다. */
    for (int i = 0; i < 81; i++) source.bytes[i] = 0;
    source.length = 81;
    source.bytes[0] = 0xf1;
    source.bytes[1] = 8;
    source.bytes[2] = source.bytes[43] = 0x5a;
    for (int i = 0; i < 8; i++) source.bytes[19 + 3 * i] = 1;
    source.bytes[42] = 9;
    if (cp(&env, &class_token, &source, cp_item, 0, 0, cp_marks) != 9 || writes != before ||
        source.bytes[2] != 0x5a || source.bytes[3] != 0) return 130;
    source.bytes[42] = 7;
    pending = 1;
    if (cp(&env, &class_token, &source, cp_item, 0, 0, cp_marks) != -1 || !pending || writes != before || error) return 131;
    pending = 0;
    fail_get_region = 1;
    if (cp(&env, &class_token, &source, cp_item, 0, 0, cp_marks) != -1 || writes != before ||
        fail_get_region || pending || error) return 132;
    if (cp(&env, &class_token, &source, cp_item, 0, 0, cp_marks) != 0 || writes != before + 1 ||
        source.bytes[2] != 0 || source.bytes[3] != 3 || source.bytes[4] != 1 ||
        source.bytes[10] != 9 || source.bytes[40] != 0x09 || source.bytes[41] != 0x0c ||
        source.bytes[42] != 0 || source.bytes[43] != 0x5a || error || pending) return 133;
    return 0;
}

static int probe_compare(void *e, void *k, int stock, int phone, int stock_age, int phone_age,
                         int speed, int min, int max, int flags) {
    int (*guide)(void *, void *, int, int *, long long, long long) = registered[6];
    const int fields[] = { stock, phone, stock_age, phone_age, speed, min, max, flags };
    panel_reset(8);
    memcpy(panel, fields, sizeof(fields));
    return guide(e, k, 216, panel, 0, 0);
}

/* KitKat ARM ABI and failure paths for the two-lane 39 m / 30 m regression. */
static int call_junction(void) {
    int (*directions)(void *, void *, struct byte_array *) = probe_directions;
    unsigned char (*render)(void *, void *, struct byte_array *, int) = probe_render;
    int (*decision)(void *, void *, int, int, int, int, int, int, int, int) = probe_compare;
    source.length = 81;
    for (int i = 0; i < source.length; ++i) source.bytes[i] = 0;
    source.bytes[0] = 0xf1;
    source.bytes[1] = 2;
    source.bytes[3] = source.bytes[4] = 5;
    source.bytes[19] = 9;
    source.bytes[20] = 12;
    source.bytes[22] = 16;
    source.bytes[23] = 18;
    source.bytes[80] = 0xa5;
    int (*exits)(void *, void *, int *) = probe_exits;
    int before = writes;
    if (!exits || (unsigned)exits(&env, &class_token, cp_rows) != 0xf101f2f2u ||
        writes != before || error || pending) return 139;
    if (!directions || !render || !decision ||
        directions(&env, &class_token, &source) != 7 ||
        decision(&env, &class_token, 30, 39, 10, 3500, 0, -120, 80, 13) != 2 ||
        decision(&env, &class_token, 30, 500, 10, 10, 0, -120, 80, 13) != 1 ||
        decision(&env, &class_token, 30, 39, 10, 3000, 60, -120, 80, 13) != -1 ||
        writes != before || error || pending) return 134;
    output.length = source.length;
    memcpy(output.bytes, source.bytes, source.length);
    if (!render(&env, &class_token, &output, 5) || writes != before + 1 ||
        output.bytes[3] != 14 || output.bytes[4] != 14 || output.bytes[80] != 0xa5 ||
        error || pending) return 140;
    before = writes;
    source.length = 66;
    if (directions(&env, &class_token, &source) || render(&env, &class_token, &source, 2) ||
        writes != before || error || pending) return 135;
    source.length = 81;
    pending = 1;
    if (exits(&env, &class_token, cp_rows) || directions(&env, &class_token, &source) ||
        render(&env, &class_token, &source, 2) || !pending || writes != before || error) return 136;
    pending = 0;
    if (!render(&env, &class_token, &source, 2) || writes != before + 1 ||
        source.bytes[3] != 15 || source.bytes[4] != 2 || source.bytes[22] != 3 ||
        source.bytes[23] || source.bytes[80] != 0xa5 || error || pending) return 137;
    if (directions(&env, &class_token, &source) || render(&env, &class_token, &source, 2) ||
        writes != before + 1 || error || pending) return 138;
    return 0;
}

static int call_registered(void) {
    int (*version)(void *, void *) = registered[0];
    unsigned char (*encode)(void *, void *, struct byte_array *, int, int, int, int) = probe_encode;
    int (*recolour)(void *, void *, struct byte_array *, int, int, unsigned char,
                    struct byte_array *) = probe_recolour;
    int (*hint)(void *, void *, int, int, int) = probe_hint;
    if (!version || !encode || !recolour || !hint || version(&env, &class_token) != D_MICRO_ABI_VERSION)
        return 101;
    if (!FRAME || !TIMING ||
        FRAME(&env,&class_token,0,0,0,0,0,0,0,0) != -1 ||
        FRAME(&env,&class_token,2,0,0,0,0,0,2,0) != -1 ||
        TIMING(&env,&class_token,4,0,0,0,0,0,0) != -1)
        return 241;
    /* 좌측 완만 회전은 8, 목적지 및 미정 기동은 무힌트다. */
    if (hint(&env, &class_token, 3, 1, 0) != 8 || hint(&env, &class_token, 36, 3, 0) != 0 ||
        hint(&env, &class_token, 0, 3, 0) != 0)
        return 102;

    unsigned char expected[81];
    source.length = output.length = sizeof(expected);
    for (int i = 0; i < source.length; ++i) source.bytes[i] = 0x80 + i;
    source.bytes[0] = 0xf1;
    source.bytes[1] = 1;
    memcpy(expected, source.bytes, sizeof(expected));
    /* 입력 1·3·7 모두 백색. 나머지 바이트에는 위치마다 서로 다른 표식을 둔다. */
    int triple = 3 | (1 << 4) | (1 << 8) | (3 << 12) | (1 << 16) | (7 << 20) | (1 << 24);
    expected[3] = 0x15;
    expected[19] = 0x2f;
    expected[20] = 0x31;
    expected[21] = 0x35;
    if (encode(&env, &class_token, &source, 0, 1, triple, 0) != 1 ||
        memcmp(expected, source.bytes, sizeof(expected))) return 103;

    int prior_writes = writes;
    int legacy = (1 << 26) | 2 | (7 << 4) | (1 << 8) | (3 << 12) | (1 << 16);
    if (encode(&env, &class_token, &source, 0, 1, legacy, 0) ||
        encode(&env, &class_token, 0, 0, 1, triple, 0) ||
        encode(&env, &class_token, &source, 1, 1, triple, 0) || writes != prior_writes ||
        memcmp(expected, source.bytes, sizeof(expected))) return 104;

    /* 셋째 슬롯만 FAM_L과 일치. 둘째 슬롯은 꺼져 있다. 첫 회색은 비가림 백색으로 승격한다. */
    source.bytes[3] = 0xd3;
    expected[3] = 0xe1;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != 1 ||
        memcmp(expected, output.bytes, sizeof(expected))) return 105;
    expected[3] = 0xd3;
    if (memcmp(expected, source.bytes, sizeof(expected))) return 106;
    output.length = 66;
    prior_writes = writes;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != -1 ||
        writes != prior_writes || error || pending) return 107;

    /* 최대 차로의 세 번째 코드가 최소 67바이트 배열의 마지막 원소다. */
    source.length = 67;
    source.bytes[1] = 16;
    if (encode(&env, &class_token, &source, 15, 16, triple, 0) != 1 ||
        source.bytes[18] != 0x15 || memcmp(source.bytes + 64, expected + 19, 3)) return 108;
    /* 256바이트 복사와 입력·출력 동일 배열에서도 꼬리 및 셋째 슬롯을 보존한다. */
    source.length = output.length = 256;
    source.bytes[1] = 1;
    source.bytes[255] = 0x6d;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != 1 ||
        output.bytes[3] != 0xe1 || memcmp(source.bytes + 4, output.bytes + 4, 252)) return 109;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &source) != 1 ||
        memcmp(source.bytes, output.bytes, 256) || error || pending) return 110;

    /* 동적 최소 길이(19 + count * 3): 43B CP 프레임(count=8)과 경계 미달을 검증한다. */
    source.length = 42;
    source.bytes[0] = 0xf1;
    source.bytes[1] = 8;
    prior_writes = writes;
    if (encode(&env, &class_token, &source, 7, 8, triple, 0) || writes != prior_writes)
        return 111;
    source.length = 43;
    if (encode(&env, &class_token, &source, 7, 8, triple, 0) != 1 ||
        source.bytes[10] != 0x15 || memcmp(source.bytes + 40, expected + 19, 3)) return 112;
    source.length = 21;
    source.bytes[1] = 1;
    prior_writes = writes;
    if (encode(&env, &class_token, &source, 0, 1, triple, 0) || writes != prior_writes)
        return 113;
    source.length = 22;
    if (encode(&env, &class_token, &source, 0, 1, triple, 0) != 1 ||
        source.bytes[3] != 0x15 || memcmp(source.bytes + 19, expected + 19, 3)) return 114;

    /* 257/258/512/580B 확장 프레임과 동일 배열 에일리어싱에서 256B 청크 복사를 검증한다. */
    static const int wide_lens[] = {257, 258, 512, 580};
    for (int w = 0; w < 4; ++w) {
        int len = wide_lens[w];
        source.length = output.length = len;
        for (int i = 0; i < len; ++i) {
            source.bytes[i] = (unsigned char)(((i * 37) ^ 0x5a) & 0xff);
            output.bytes[i] = 0xaa;
        }
        source.bytes[0] = 0xf1;
        source.bytes[1] = 1;
        source.bytes[3] = 0xd3;
        memcpy(source.bytes + 19, expected + 19, 3);
        if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != 1 ||
            output.bytes[3] != 0xe1 || source.bytes[3] != 0xd3 ||
            memcmp(source.bytes, output.bytes, 3) ||
            memcmp(source.bytes + 4, output.bytes + 4, (unsigned)(len - 4)))
            return 115;
        if (recolour(&env, &class_token, &source, 3, 2, 1, &source) != 1 ||
            memcmp(source.bytes, output.bytes, (unsigned)len) || error || pending)
            return 116;
    }

    /* recolour 실패(matches < 0) 시 확장 프레임에서도 output을 수정하지 않는다. */
    source.length = output.length = 512;
    source.bytes[0] = 0x00;
    for (int i = 0; i < 512; ++i) output.bytes[i] = 0xcc;
    prior_writes = writes;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != -1 ||
        writes != prior_writes || error || pending) return 117;
    for (int i = 0; i < 512; ++i)
        if (output.bytes[i] != 0xcc) return 118;

    /* 기존 보류 예외 상태 진입 시 JNI 호출이나 예외 삭제 없이 안전 실패한다. */
    source.length = output.length = 81;
    source.bytes[0] = 0xf1;
    source.bytes[1] = 1;
    source.bytes[3] = 0xd3;
    memcpy(source.bytes + 19, expected + 19, 3);
    int prior_clears = clears;
    prior_writes = writes;
    pending = 1;
    if (encode(&env, &class_token, &source, 0, 1, triple, 0) != 0 ||
        recolour(&env, &class_token, &source, 3, 2, 1, &output) != -1 ||
        !pending || clears != prior_clears || writes != prior_writes || error) return 119;
    pending = 0;

    /* GetByteArrayRegion / SetByteArrayRegion 중 발생한 보류 예외를 즉시 정리하고 실패한다. */
    prior_clears = clears;
    prior_writes = writes;
    fail_get_region = 1;
    if (encode(&env, &class_token, &source, 0, 1, triple, 0) != 0 ||
        pending || clears != prior_clears + 1 || writes != prior_writes || error) return 120;
    prior_clears = clears;
    fail_get_region = 1;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != -1 ||
        pending || clears != prior_clears + 1 || writes != prior_writes || error) return 121;
    prior_clears = clears;
    fail_set_region = 1;
    if (encode(&env, &class_token, &source, 0, 1, triple, 0) != 0 ||
        pending || clears != prior_clears + 1 || writes != prior_writes || error) return 122;
    prior_clears = clears;
    fail_set_region = 1;
    if (recolour(&env, &class_token, &source, 3, 2, 1, &output) != -1 ||
        pending || clears != prior_clears + 1 || writes != prior_writes || error) return 123;
    int rc = call_phone_frames();
    if (rc) return rc;
    rc = call_junction();
    if (rc) return rc;
    int (*parse)(void *, void *, struct byte_array *, int *) = probe_parse;
    const unsigned char blob[] = {0, 6, 0, 3, 255, 211, 0, 5, 0, 1, 2, 0, 5, 0, 2, 0};
    const int parsed[] = {0x10301, 1, 0x108, 0, 2, -1, 1, 1, 0, 0, 0, -45, 0, 0, 0, 0, 0, 3};
    memcpy(source.bytes, blob, sizeof(blob));
    source.length = sizeof(blob);
    prior_writes = writes;
    prior_clears = clears;
    if (!parse || parse(&env, &class_token, &source, cp_work) ||
        memcmp(cp_work, parsed, sizeof(parsed)) || writes != prior_writes + 1) return 170;
    if (parse(&env, &class_token, &source, cp_rows) != -1 || writes != prior_writes + 1) return 171;
    fail_get_region = 1;
    if (parse(&env, &class_token, &source, cp_work) != -1 || clears != prior_clears + 1 ||
        writes != prior_writes + 1 || pending || error) return 172;
    fail_set_region = 1;
    if (parse(&env, &class_token, &source, cp_work) != -1 || clears != prior_clears + 2 ||
        writes != prior_writes + 1 || pending || error) return 173;
    source.length--;
    if (parse(&env, &class_token, &source, cp_work) != 6 || cp_work[0] || cp_work[1] ||
        cp_work[2] || cp_work[3] || writes != prior_writes + 2 || error) return 174;
    int (*cache)(void *, void *, int, struct byte_array *, int, long long) = probe_cache;
    source.length = output.length = 81;
    source.bytes[0] = 0xf1;
    source.bytes[1] = 3;
    source.bytes[3] = 1;
    source.bytes[80] = 19;
    if (!cache || cache(&env, &class_token, 0, 0, -1, 0) != 1 ||
        cache(&env, &class_token, 1, &source, -1, 101) != 1 ||
        cache(&env, &class_token, 2, 0, 70, 102) != 1 ||
        cache(&env, &class_token, 5, &source, -1, 103) != 1 ||
        cache(&env, &class_token, 4, &source, -1, 2103) != 0 ||
        cache(&env, &class_token, 6, 0, -1, 2200) != 1 ||
        cache(&env, &class_token, 3, &output, 70, 2201) != 1 ||
        memcmp(source.bytes, output.bytes, 81) ||
        cache(&env, &class_token, 4, &source, -1, 2202) != 1 ||
        cache(&env, &class_token, 0, 0, -1, 2203) != 1 ||
        cache(&env, &class_token, 3, &output, 70, 2204) != 0) return 175;
    /* Exercise the ARM ABI for the new batch operations, including both 64-bit clocks. */
    int (*choose)(void *, void *, int, struct byte_array *, int *, long long, long long) = probe_choose;
    int (*junction)(void *, void *, int *, int *) = registered[4];
    int (*motion)(void *, void *, int *, int, int, long long, long long) = probe_motion;
    prior_writes = writes;
    output.length = 81;
    for (int i = 0; i < 81; ++i) output.bytes[i] = 0;
    output.bytes[0] = 0xf1; output.bytes[1] = 2;
    output.bytes[3] = output.bytes[4] = output.bytes[19] = 1;
    output.bytes[22] = 3; output.bytes[80] = 0xa5;
    if (!choose || choose(&env, &class_token, 261, &output, estimate, 1000, 1000) != 0 ||
        output.bytes[3] != 3 || output.bytes[4] != 2 || output.bytes[80] != 0xa5 ||
        writes != prior_writes + 1 || error || pending) return 176;
    if (!junction || junction(&env, &class_token, cp_request, cp_rows) != 1 ||
        cp_request[0] != 10046 || cp_request[1] != 10047 || cp_request[7] != 1 ||
        cp_request[10] != 2 || cp_request[11] != 7 ||
        cp_request[13] != 10046 || cp_request[14] != 10047 || cp_request[15] != 9 ||
        cp_request[16] != 23 || cp_request[20] != 7 || cp_request[21] != 0 ||
        writes != prior_writes + 2 || error || pending) return 177;
    if (!motion || motion(&env, &class_token, tunnel, 0, 100, 1000, 1000) != 0 ||
        motion(&env, &class_token, tunnel, 1, 36, 1000, 1000) != 0 ||
        motion(&env, &class_token, tunnel, 1, 36, 2000, 2000) != 0 ||
        motion(&env, &class_token, tunnel, 3, 0, 2000, 2000) != 0 ||
        tunnel[0] != 90 || tunnel[1] != 36 || tunnel[2] != 100 || tunnel[3] != 10 ||
        motion(&env, &class_token, tunnel, 1, 36, 2500, 2500) != 0 ||
        motion(&env, &class_token, tunnel, 3, 0, 2500, 2500) != 1 ||
        tunnel[0] != 85 || tunnel[1] != 36 || tunnel[2] != 100 || tunnel[3] != 15 ||
        writes != prior_writes + 8 || error || pending) return 178;
    /* The recorded route replay reuses the cache's F1 frame. The JNI stub only
       accepts source and output, so preserve the frame across the codec probes. */
    unsigned char cache_frame[81];
    if (source.length != (int)sizeof(cache_frame) || source.bytes[0] != 0xf1) return 192;
    memcpy(cache_frame, source.bytes, sizeof(cache_frame));
    int (*inspect)(void *, void *, struct byte_array *, struct byte_array *, int *) = probe_inspect;
    output.bytes[2] = 16; output.bytes[3] = output.bytes[4] = 5;
    output.bytes[19] = 14; output.bytes[20] = 11; output.bytes[22] = 21; output.bytes[23] = 18;
    memcpy(&source, &output, sizeof(output));
    estimate[0] = 60; estimate[11] = 9; estimate[12] = 75;
    if (!inspect || choose(&env, &class_token, 261, &output, estimate, 1000, 1000) != 0 ||
        output.bytes[3] != 9 || output.bytes[4] != 15 || memcmp(source.bytes + 5, output.bytes + 5, 76) ||
        inspect(&env, &class_token, &source, &output, 0) != 3 || error || pending) return 179;
    output.bytes[3] = output.bytes[4] = 1;
    output.bytes[19] = 7; output.bytes[20] = 0; output.bytes[22] = 1; output.bytes[23] = 0;
    estimate[0] = 290; estimate[11] = 5; estimate[12] = 1700; estimate[17] = 0;
    if (choose(&env, &class_token, 261, &output, estimate, 1000, 1000) != 0 ||
        output.bytes[3] != 3 || output.bytes[4] != 1 || output.bytes[80] != 0xa5 ||
        writes != prior_writes + 10 || error || pending) return 180;
    /* Query-only previews retain the ten-word write and never publish a latch. */
    cp_request[0] = 0; cp_request[1] = 23; cp_request[2] = 0; cp_request[3] = -1; cp_request[4] = 0;
    cp_request[10] = 54321; cp_request[22] = 12345;
    if (junction(&env, &class_token, cp_request, cp_rows) != 1 ||
        cp_request[0] != 10046 || cp_request[1] != 10047 || cp_request[7] != 0 ||
        cp_request[10] != 54321 || cp_request[22] != 12345 ||
        writes != prior_writes + 11 || error || pending) return 177;
    int (*data)(void *, void *, int, int, struct byte_array *, struct byte_array *) = probe_data;
    unsigned char (*angles)(void *, void *, int, int, int *, int *, int *) = registered[5];
    source.length = 10;
    memcpy(source.bytes, "0102010700", 10);
    if (!data || data(&env, &class_token, 4, 0, &source, &output) != 258 ||
        output.bytes[1] != 1 || output.bytes[3] != 5 || output.bytes[19] != 9 || output.bytes[20] != 12 ||
        data(&env, &class_token, 3, 0, &output, 0) != 512 || error || pending) return 181;
    int saved_length = output.length;
    output.length = 5;
    if (data(&env, &class_token, 12, 114, 0, &output) != 5 ||
        output.bytes[0]!=242 || output.bytes[1]!=1 || output.bytes[2]!=114 ||
        output.bytes[3] || output.bytes[4] || error || pending) return 234;
    if (data(&env, &class_token, 12, 370, 0, &output) != -9 || output.bytes[2]!=114 ||
        data(&env, &class_token, 12, 0, 0, &output) != 2 || output.bytes[0]!=242 ||
        output.bytes[1] || output.bytes[2] || pending || error) return 235;
    output.length = 4;
    if (data(&env, &class_token, 12, 3, 0, &output) != -9 || output.bytes[1] ||
        pending || error) return 242;
    output.length = saved_length;
    if (!angles || !angles(&env, &class_token, 1, 2, 0, cp_marks, cp_lane) ||
        cp_lane[0] != 0x10301 || cp_lane[1] != 0x101 || cp_lane[2] != 0x107 ||
        cp_lane[3] || error || pending) return 193;
    memcpy(source.bytes, cache_frame, sizeof(cache_frame));
    source.length = sizeof(cache_frame);
    int (*guide)(void *, void *, int, int *, long long, long long) = registered[6];
    if (!guide || guide(&env, &class_token, 1, standard, 0x100000007LL, 0) != 1 ||
        standard[0] != 13 || standard[1] != 225 || standard[2] != 20 || standard[3] != 0 ||
        standard[9] != 1 || standard[16] != 7 || standard[17] != 1) return 194;
    cp_lane[0] = 0x44b40000; /* 1440.0 m */
    cp_lane[1] = 0;
    cp_lane[2] = 1;
    if (guide(&env, &class_token, 6, cp_lane, 0, 0) != 1 ||
        cp_lane[1] != 1 || cp_lane[2] != 14 || cp_lane[3] != 14 || error || pending) return 195;
    /* One oversized or malformed array must not leak a partial maneuver.
       Only the six-word result is writable, even at full input capacity. */
    route_field[6] = 19;
    route_field[261] = 65535;
    if (guide(&env, &class_token, 120, route_field, 13, 256) != 1 ||
        route_field[4] != 19 || route_field[261] != 65535 || error || pending) return 236;
    route_field[5] = 0; route_field[261] = 65536;
    if (guide(&env, &class_token, 120, route_field, 13, 256) != 1 ||
        route_field[4] != (-2147483647 - 1) || route_field[261] != 65536 ||
        guide(&env, &class_token, 120, standard, 13, 1) != -1 ||
        guide(&env, &class_token, 123, route_field, 1, 0) != -1 ||
        guide(&env, &class_token, 186, cp_lane, 31, 0) != 5 ||
        guide(&env, &class_token, 186, cp_lane, 13, -90) != 7 ||
        error || pending) return 237;
    /* An unindexed 0x5204 binds on the next 0x5201, even after a
       32-bit clock wrap. Replacing the step waits one full second. */
    panel_reset(128);
    static const char strip_main[] = "1;1;123;10;1600;1";
    static const char lane_offer[] = "3;6;123;10;1;7;9;75;1570;-120;80;3;";
    panel[0]=2; panel[1]=6; panel[2]=9; panel[3]=3; panel[4]=75; panel[6]=1570;
    panel[7]=-120; panel[8]=80; panel[9]=sizeof(strip_main)-1;
    for (int i=0; i<panel[9]; ++i) panel[11+i]=strip_main[i];
    if (guide(&env,&class_token,188,panel,1,7)!=(int)sizeof(lane_offer)-1 ||
        memcmp(panel+30,lane_offer,sizeof(lane_offer)-1) || error || pending) return 238;
    panel[13]='2';
    if (guide(&env,&class_token,188,panel,1,7)!=-1 || error || pending) return 239;
    /* One passive sample across 32-bit uptime wrap, then real guidance. */
    panel_reset(23);
    panel[0] = 7; panel[11] = 1; panel[12] = 350; panel[13] = 30;
    panel[14] = 300; panel[15] = 80; panel[16] = 1000;
    panel[20] = 56; panel[21] = -1;
    if (guide(&env,&class_token,175,panel,4294967296LL,-1)!=2 || panel[2] ||
        guide(&env,&class_token,175,panel,4294967296LL,4294965297LL) ||
        panel[2] || panel[20]!=1 || panel[21]!=650 || panel[22]!=55) return 246;
    panel[0] = 0; panel[20] = 56; panel[21] = -1; panel[22] = 0;
    if (guide(&env,&class_token,175,panel,4294967296LL,4294967296LL)!=1 ||
        panel[2]!=1 || panel[21]!=650 || pending || error) return 247;
    /* The newer peer receives a release before the current turn may run. */
    panel_reset(37);
    panel[28] = 2;
    if (guide(&env, &class_token, 99, panel, 4294967295LL, -1) < 0 ||
        panel[1] != 2 || panel[36] != 1) return 243;
    panel[27] = 512; panel[28] = 65; panel[29] = 81;
    if (guide(&env, &class_token, 94, panel, 4294967296LL, 4294967296LL) != (128|16|5) ||
        panel[1] || panel[14] || panel[36] != 2 ||
        guide(&env, &class_token, 94, panel, 4294967296LL, 4294967296LL) != (128|5) ||
        panel[36] != 2 || pending || error) return 244;
    if (!(guide(&env, &class_token, 94, panel, 4294967297LL, -1) & 512) ||
        panel[6] || panel[14] != 65 || panel[3] != 81 || panel[36] != 4 ||
        pending || error) return 245;
    panel_reset(128);
    static const char tbt_offer[] = "1;4294967300;1;2;4294967297;17;180;-1;3;225;1;1";
    panel[5]=1; panel[6]=2; panel[7]=1; panel[8]=180; panel[9]=225;
    panel[10]=panel[11]=1; panel[12]=17; panel[13]=-1; panel[14]=3;
    if(guide(&env,&class_token,189,panel,4294967300LL,0)!=(int)sizeof(tbt_offer)-1 ||
       panel[25]!=2 || memcmp(panel+30,tbt_offer,sizeof(tbt_offer)-1) ||
       guide(&env,&class_token,106,panel,4294967300LL,1)!=1 ||
       guide(&env,&class_token,189,panel,4294967600LL,0)!=0 || panel[25]!=0 || error || pending) return 240;
    panel_reset(96);
    panel[0] = -1; panel[1] = 3;
    if (guide(&env, &class_token, 73, panel, 0x100000001LL, 0) != 0 ||
        panel[7] != 1 || panel[10] != 1) return 220;
    panel[0] = 1; panel[1] = 2; panel[2] = 4; panel[3] = 1; panel[4] = 7;
    panel[5] = 2; panel[6] = 4; panel[7] = 0;
    if (guide(&env, &class_token, 74, panel, 0x100000002LL, 0) != 2 ||
        panel[0] != 0 || panel[1] != 2 || panel[2] != 3 || panel[3] != 1 || panel[4] != 4) return 221;
    for (int i = 0; i < 2; ++i) {
        panel[0] = 1; panel[1] = 2; panel[2] = 4; panel[3] = 1; panel[4] = 8;
        panel[5] = panel[6] = panel[7] = 0;
        if (guide(&env, &class_token, 74, panel, 0x1000007d2LL + i * 1000, 0) != (i ? 3 : 0))
            return 222;
    }
    if (guide(&env, &class_token, 75, panel, 0, 0) != 0 || pending || error) return 223;
    /* The passive table is strictly separate from a compact AA surface.
       Check the registered entry points, including time beyond 32 bits. */
    const char fw[] = "AX1.KOR.0000.V040.001.261103";
    panel_reset(2 + (int)sizeof(fw) - 1);
    panel[0] = (int)sizeof(fw) - 1;
    for (int i = 0; fw[i]; ++i) panel[i + 2] = fw[i];
    if (guide(&env, &class_token, 80, panel, 0, 0) != 2) return 224;
    panel[2] = 'X';
    if (guide(&env, &class_token, 80, panel, 0, 0) != 0) return 225;
    panel_reset(8);
    panel[0] = panel[5] = panel[6] = 1;
    panel[3] = 16; panel[4] = 2; panel[7] = 295;
    if (guide(&env, &class_token, 82, panel, 0, 0) != 0) return 226;
    panel[7]++;
    if (guide(&env, &class_token, 82, panel, 0, 0) != 1) return 227;
    /* Same-session CP sensor snapshot: refresh at 500ms or any live change.
       Include signed -1 for both an unknown dimmer and an unknown input. */
    panel_reset(9);
    panel[0] = 2; panel[1] = panel[8] = -1; panel[3] = 16;
    int live_sample = (int)0xff1000ffu;
    if (guide(&env, &class_token, 184, panel, 499, live_sample) != 0 ||
        guide(&env, &class_token, 184, panel, 500, live_sample) != 1 ||
        guide(&env, &class_token, 184, panel, 1, live_sample ^ 0x100) != 1 ||
        pending || error) return 233;
    const char map_row[] = "v1;7;1;1;1;10;0;0;16";
    panel_reset((int)sizeof(map_row) - 1);
    for (int i = 0; map_row[i]; ++i) panel[i] = map_row[i];
    if (guide(&env, &class_token, 219, panel, 10, 7) != 1 ||
        guide(&env, &class_token, 219, panel, 9, 7) != 0 ||
        guide(&env, &class_token, 219, panel, 10, 8) != 0) return 229;
    panel_length = 9; /* v1;7;1;1; */
    if (guide(&env, &class_token, 219, panel, 10, 7) != 0 || pending || error) return 230;
    panel_reset(10 + (int)sizeof(map_row) - 1);
    panel[0] = 7; panel[3] = 16; panel[4] = panel[5] = 1; panel[9] = -1;
    for (int i = 0; map_row[i]; ++i) panel[i + 10] = map_row[i];
    if (guide(&env, &class_token, 84, panel, 0x100000020LL, 7) != 8 ||
        panel[6] != 1 || panel[7] != 22 || panel[8] != 1 || panel[9] != -1 || pending || error) return 228;
    /* Exercise writer validation, exact clocks, the late lease and the
       real arrival and warning records through the registered ARM JNI. */
    const char receipt[] = "1;1;21;4294967297;1000;1";
    panel_reset(4);
    panel[0] = 0x3000; panel[1] = '2'; panel[2] = 0xd638; panel[3] = ' ';
    if (guide(&env, &class_token, 64, panel, 0, 0x16) != 0x103 ||
        guide(&env, &class_token, 64, panel, 0, 5) != 0) return 218;
    for (int i = 0; i < 182; ++i) scratch[i] = i < 8 ? 0 : 0x2a2a;
    scratch_read = 8 + (int)sizeof(receipt) - 1;
    scratch_write = 8;
    scratch[1] = 1;
    for (int i = 0; receipt[i]; ++i) scratch[8 + i] = receipt[i];
    if (guide(&env, &class_token, 51, scratch, 1000, 0) != -1 ||
        guide(&env, &class_token, 51, scratch, 1000, scratch_read) != 1 ||
        scratch[0] != 21 || scratch[1] != 2 || scratch[2] != 1 || scratch[3] != 1 ||
        scratch[5] != 1000 || scratch[8] != '1' || scratch[scratch_read] != 0x2a2a ||
        pending || error) return 185;

    const char before[] = "1;2;001234;4294967298;860;1";
    const char after[] = "1;2;001234;4294967299;861;1";
    int split = (int)sizeof(before) - 1;
    scratch_read = split + (int)sizeof(after) - 1;
    scratch_write = 0;
    for (int i = 0; before[i]; ++i) scratch[i] = before[i];
    for (int i = 0; after[i]; ++i) scratch[split + i] = after[i];
    if (guide(&env, &class_token, 52, scratch, 1000, (scratch_read << 8) | split) != 1 ||
        guide(&env, &class_token, 52, scratch, 1000, (scratch_read << 8) | (split-1)) != -1 ||
        pending || error) return 206;

    scratch_read = scratch_write = 53;
    scratch[0] = 1; scratch[1] = 21; scratch[2] = 1; scratch[3] = 0;
    int tail = scratch[53];
    if (guide(&env, &class_token, 187, scratch, 1000, 1LL << 32) != (int)sizeof(receipt)-1 ||
        scratch[0] != 1 || scratch[1] != 1 || scratch[53] != tail ||
        memcmp(&scratch[30], receipt, sizeof(receipt)-1) || pending || error) return 207;

    const char aa_hint[] = "1;4294967450;1;3;4294967401;0;0;0;0;0;2;0";
    scratch_read = (int)sizeof(aa_hint)-1;
    scratch_write = 11;
    for (int i = 0; aa_hint[i]; ++i) scratch[i] = aa_hint[i];
    tail = scratch[11];
    if (guide(&env, &class_token, 218, scratch, 4294967460LL,
              (scratch_read << 8) | scratch_read) != 1 ||
        scratch[0] || scratch[1] != 1 || scratch[2] != 3 || scratch[3] != 2 ||
        scratch[4] != 105 || scratch[5] != 1 || scratch[6] != 154 || scratch[7] != 1 ||
        scratch[8] != 3 || scratch[9] != 1 || scratch[10] != 3 || scratch[11] != tail ||
        pending || error) return 208;
    /* The exact production record includes both display receipts. A short
       r6 record cannot be acknowledged as a valid r7 arrival. */
    /* Six retained readings, a low-word rollover and a future row.
       Normal guidance accepts the gear change. Approach stops before it. */
    const long long wheel_at = (1LL << 32) - 750;
    panel_reset(56);
    if (motion(&env, &class_token, tunnel, 0, 100, wheel_at, wheel_at) != 0 ||
        guide(&env, &class_token, 14, panel, wheel_at, 0) != -1) return 219;
    for (int i = 0; i < 9; i++) {
        panel[0] = 24;
        panel[1] = i == 7;
        if (guide(&env, &class_token, 10, panel, wheel_at + i * 150, 0) != 1) return 220;
    }
    memcpy(panel + 32, tunnel, sizeof(tunnel));
    if (guide(&env, &class_token, 14, panel, wheel_at + 1050, 0) != 1 ||
        panel[0] != 5 || panel[1] != 1 || panel[32] != 96 || panel[35] != 4 ||
        panel[46] != 300 || panel[47] != 1 || pending || error) return 221;
    memcpy(panel + 32, tunnel, sizeof(tunnel));
    if (guide(&env, &class_token, 15, panel, wheel_at + 1200, wheel_at + 450) != 1 ||
        panel[0] != 3 || panel[1] != -1 || panel[32] != 98 || panel[35] != 2 ||
        panel[46] != 150 || panel[47] != 1 || pending || error) return 222;
    panel_reset(34);
    if (guide(&env, &class_token, 40, panel, 1000, 0) >= 0) return 231;
    panel_reset(40);
    panel[12] = panel[13] = 10;
    panel[14] = 36;
    if (guide(&env, &class_token, 40, panel, 1000, 0) != 1 || panel[1] != 10) return 186;
    /* The stock publisher samples motion before acknowledging each write. */
    panel[0] = 37; panel[1] = 1000; panel[3] = panel[4] = -1;
    if (guide(&env, &class_token, 41, panel, 1000, 0) != 0 ||
        guide(&env, &class_token, 43, panel, 1000, 114) != 7 || panel[0] != 10 ||
        guide(&env, &class_token, 47, panel, 0, 0) != 1) return 232;
    panel[0] = 37; panel[1] = 1500;
    if (guide(&env, &class_token, 41, panel, 1500, 0) != 0 || panel[6] != 5 ||
        guide(&env, &class_token, 43, panel, 1500, -1) != 3 ||
        panel[0] != 5 || panel[1] != 5 ||
        guide(&env, &class_token, 47, panel, 0, 0) != 1) return 187;
    panel[0] = 37;
    panel[1] = 2000;
    if (guide(&env, &class_token, 41, panel, 2000, 0) != 1 || panel[6] != 10 ||
        guide(&env, &class_token, 43, panel, 2000, 3) != 7 || panel[0] || panel[1] ||
        guide(&env, &class_token, 47, panel, 2000, 1) != 1 ||
        guide(&env, &class_token, 42, panel, 4999, 0) != 1 ||
        guide(&env, &class_token, 42, panel, 5000, 0) != 0 || pending || error) return 188;
    panel_reset(20);
    panel[0] = 1; panel[1] = 60; panel[2] = 6;
    if (guide(&env, &class_token, 31, panel, 5000, 5000) != 1 ||
        panel[4] != 1 || panel[5] != 60 || panel[8] != 1 ||
        guide(&env, &class_token, 32, panel, 8499, 0) != 1 || panel[4] ||
        guide(&env, &class_token, 32, panel, 8500, 0) != 1 || panel[4] != 6 ||
        panel[8] || !(panel[9] & 2)) return 189;
    panel_reset(86);
    panel[0] = 1; panel[1] = 22; panel[2] = 7; panel[3] = 30; panel[5] = 22;
    panel[32 + 15] = panel[32 + 21] = 1;
    if (guide(&env, &class_token, 20, panel, 10000, 0) != 1) return 190;
    const int range_sample[10] = {290, 0, 0, 15, 15, 15, 0, 65535, 15, 15};
    memcpy(panel + 10, panel + 32, 22 * sizeof(int));
    memcpy(panel + 32, range_sample, sizeof(range_sample));
    panel[2] |= 16;
    panel[5] = 10;
    if (guide(&env, &class_token, 21, panel, 10000, 0) != 1 || !(panel[8] & 1) ||
        guide(&env, &class_token, 22, panel, 24999, 0) != 1 || panel[9] != 100 ||
        guide(&env, &class_token, 22, panel, 25000, 0) != 1 || panel[9] ||
        pending || error) return 191;
    if (source.length != (int)sizeof(cache_frame) ||
        memcmp(source.bytes, cache_frame, sizeof(cache_frame))) return 196;
    /* The production Navi event with two separate physical writes.
     * The countdown predates the F1 by 20 ms, after the u32 rollover. */
    panel_reset(13);
    panel[1] = 7; panel[2] = panel[3] = panel[5] = 1; panel[9] = 280;
    if (choose(&env, &class_token, 256 | 17, 0, panel, 4294967353LL, 0) != 3 ||
        panel[1] != 280 || panel[2] != 57 || panel[3] != 1) return 197;
    panel_reset(13);
    panel[0] = panel[2] = panel[3] = panel[5] = 1; panel[1] = 7;
    output.length = 81;
    output.bytes[0] = 0xf1; output.bytes[1] = 2;
    int action = choose(&env, &class_token, 16, &output, panel, 4294967373LL, 0);
    /* No distance before F1 returns. Merely checking for a changed
     * picture twice cannot consume either receipt. */
    if (action < 0 || (action & (64 | 256)) != 64 || panel[4] != 280 ||
        cache(&env, &class_token, 4, &output, 0, 0) != 1 ||
        cache(&env, &class_token, 4, &output, 0, 0) != 1) return 198;
    panel_reset(6);
    panel[0] = 7; panel[1] = panel[2] = 1;
    if (guide(&env, &class_token, 203, panel, 0, 4294967373LL) != 1 ||
        guide(&env, &class_token, 203, panel, 1, 4294967373LL) != 0) return 200;
    panel[0] = 8;
    if (guide(&env, &class_token, 203, panel, 0, 4294967373LL) != 0 ||
        cache(&env, &class_token, 5, &output, 0, 0) != 2 ||
        cache(&env, &class_token, 7, 0, 0, 0) != 1) return 201;
    panel_reset(13);
    panel[0] = panel[2] = panel[3] = panel[5] = 1; panel[1] = 7; panel[9] = 65535;
    action = choose(&env, &class_token, 17, 0, panel, 4294967383LL, 0);
    if (action < 0 || (action & (16 | 32 | 1)) != (16 | 32) || pending || error) return 199;
    panel_reset(3);
    if (guide(&env, &class_token, 204, panel, 2, 0) != 0 ||
        guide(&env, &class_token, 204, panel, 2, 1) != 1 ||
        guide(&env, &class_token, 191, panel, 2, (1LL << 32)) != -1 ||
        guide(&env, &class_token, 191, panel, 2, (2LL << 32) | 2) != 2 ||
        guide(&env, &class_token, 191, panel, 2, 2LL << 32) != 0) return 202;
    int (*record)(void *, void *, void *, void *, int *) = probe_capture;
    output.length = 81;
    capture_log[5] = 6;
    if (!record || record(&env,&class_token,&output,0,capture_log)!=1 || capture_log[7]!=81 ||
        capture_log[72]!=-1) return 203;
    capture_log[6]=1;
    if (record(&env,&class_token,&output,0,capture_log)!=0 || capture_log[0]!=1) return 204;
    output.bytes[80]^=1;
    if (record(&env,&class_token,&output,0,capture_log)!=1 || capture_log[2]!=1 ||
        record(&env,&class_token,&output,&output,capture_log)!=1 || capture_log[72]!=81) return 205;
    if (frames || pushes != pops || pushes <= 1) return 124;
    return 0;
}

int run_lanes(const char *mode) {
    if (!strcmp(mode, "DLanesBridge$nms1")) available = 1;
    else if (!strcmp(mode, "DLanesBridge$nms8")) available = 8;
    else if (!strcmp(mode, "DLanesBridge-absent")) available = -1;
    else if (!strcmp(mode, "DLanesBridge-register-error")) refuse_registration = 1;
    else if (!strcmp(mode, "DLanesBridge-nonnative-then-nms1")) {
        nonnative_available = 0;
        available = 1;
    } else if (strcmp(mode, "DLanesBridge")) return 90;

    void *handle = dlopen("libDLanes.so", 0);
    if (!handle) return 91;
    int (*load)(void *, void *) = dlsym(handle, "JNI_OnLoad");
    if (!load) return 92;
    vm_slots[6] = get_env;
    slots[6] = find_class;
    slots[17] = clear_exception;
    slots[19] = push_frame;
    slots[20] = pop_frame;
    slots[171] = array_length;
    slots[199] = wrong_boolean_region_trap;
    slots[200] = get_region;
    slots[203] = get_words;
    slots[211] = put_words;
    slots[207] = wrong_boolean_region_trap;
    slots[208] = set_region;
    slots[215] = register_methods;
    slots[228] = check_exception;
    int result = load(&vm, 0);
    int failed = available < 0 || refuse_registration;
    int expected_lookups = failed ? 9 : available + 1;
    int expected_clears = failed ? 9 : available;
    int expected_regs = available < 0 ? 0 : (nonnative_available >= 0 ? 2 : 1);
    if (error || pending || pushes != 1 || pops != 1 || frames ||
        lookups != expected_lookups || clears != expected_clears ||
        registrations != expected_regs) return 93;
    if (failed) return result == -1 ? 0 : 94;
    return result == JNI_1_6 ? call_registered() : 95;
}
