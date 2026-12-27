/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 순정 V039 링커에서 등록한 정책 함수에 실제 ARM JNI 호출 규약으로 사건을 전달한다. */
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern int strcmp(const char *, const char *);

#define BRIDGE "kr/danpung/usbexisting/WirelessPolicy"
#define JNI_1_6 0x00010006

typedef int (*decision)(void *, void *, int, int, int, int, int, long long, long long);
typedef long long (*evaluation)(void *, void *, int, int, int, int, int *, long long, long long);
struct method {
    const char *name, *signature;
    decision call;
};

static const void *slots[229], **env = slots;
static const void *vm_slots[7], **vm = vm_slots;
static decision registered;
static evaluation evaluate;
static int words[256], length;
static int wanted, reject, shadow, token, pending, error;
static int lookups, registrations, clears, frames;

static int get_env(void *machine, void **dest, int version) {
    if (machine != &vm || !dest || version != JNI_1_6) return -1;
    *dest = &env;
    return 0;
}

static int push(void *e, int n) {
    if (e != &env || n < 1 || frames || pending) return -1;
    frames = 1;
    return 0;
}

static void *pop(void *e, void *result) {
    if (e != &env || frames != 1 || pending || result) error = 1;
    frames = 2;
    return result;
}

static void *find(void *e, const char *name) {
    int index = lookups++;
    char renamed[] = BRIDGE "$nms0";
    renamed[sizeof(renamed) - 2] = '0' + index;
    if (e != &env || frames != 1 || pending || index > 8 || !name ||
        strcmp(name, index ? renamed : BRIDGE)) error = 1;
    if (shadow && index == 0) return &shadow;
    if (index == wanted) return &token;
    pending = 1;
    return 0;
}

static void clear(void *e) {
    if (e != &env || !pending) error = 1;
    ++clears;
    pending = 0;
}

static unsigned char check(void *e) {
    if (e != &env) error = 1;
    return pending != 0;
}

static int array_length(void *e, int *a) {
    if (e != &env || a != words || pending) error = 1;
    return length;
}

static void get_ints(void *e, int *a, int first, int n, int *out) {
    if (e != &env || a != words || pending || first || n != length || n > 256 || !out) {
        error = 1;
        return;
    }
    for (int i = 0; i < n; ++i) out[i] = words[i];
}

static void set_ints(void *e, int *a, int first, int n, int *in) {
    if (e != &env || a != words || pending || first || n != length || n > 256 || !in) {
        error = 1;
        return;
    }
    for (int i = 0; i < n; ++i) words[i] = in[i];
}

static int reg(void *e, void *cls, const struct method *m, int count) {
    ++registrations;
    if (e != &env || frames != 1 || pending || registered || !m || count != 2 ||
        (cls != &token && cls != &shadow) || !m->call || !m->name || !m->signature ||
        strcmp(m->name, "nativeDecide") || strcmp(m->signature, "(IIIIIJJ)I") ||
        !m[1].call || !m[1].name || !m[1].signature ||
        strcmp(m[1].name, "nativeEvaluate") || strcmp(m[1].signature, "(IIII[IJJ)J")) error = 1;
    if (error || reject || cls == &shadow) {
        pending = 1;
        return -1;
    }
    registered = m->call;
    evaluate = (evaluation)m[1].call;
    return 0;
}

int run_wireless(const char *mode) {
    if (!strcmp(mode, "WirelessPolicy$nms1")) wanted = 1;
    else if (!strcmp(mode, "WirelessPolicy$nms8")) wanted = 8;
    else if (!strcmp(mode, "WirelessPolicy-absent")) wanted = -1;
    else if (!strcmp(mode, "WirelessPolicy-register-error")) reject = 1;
    else if (!strcmp(mode, "WirelessPolicy-nonnative-then-nms1")) shadow = wanted = 1;
    else if (strcmp(mode, "WirelessPolicy")) return 90;

    void *handle = dlopen("libDWireless.so", 0);
    if (!handle) return 91;
    int (*load)(void *, void *) = dlsym(handle, "JNI_OnLoad");
    if (!load) return 92;
    vm_slots[6] = get_env;
    slots[6] = find;
    slots[17] = clear;
    slots[19] = push;
    slots[20] = pop;
    slots[171] = array_length;
    slots[203] = get_ints;
    slots[211] = set_ints;
    slots[215] = reg;
    slots[228] = check;
    int version = load(&vm, 0);
    int failed = wanted < 0 || reject;
    if (error || pending || frames != 2 || lookups != (failed ? 9 : wanted + 1) ||
        clears != (failed ? 9 : wanted) || registrations != (wanted < 0 ? 0 : 1 + shadow)) return 93;
    if (failed) return version == -1 && !registered ? 0 : 94;
    if (version != JNI_1_6 || !registered) return 95;
    if (registered(&env, &token, 0, 0, 0, 0, 0, 0, 0) != 0x445702) return 96;
    if (registered(&env, &token, 4, 4, 1, 0, 0, 0, 0) != 4) return 97; /* 무관한 종료 */
    /* ARM32의 64비트 정렬 및 두 단조 시각의 상위 워드까지 확인한다. */
    if (registered(&env, &token, 11, 1, 1, 1, 0, 0xffffffffLL, 0x100000320LL) != 800 ||
        registered(&env, &token, 11, 1, 1, 1, 0, 0xffffffffLL, 0x10000031fLL) != 0) return 98;
    if (registered(&env, &token, 21, 1, 1, 1, 1, 7, 7) != 1 ||
        registered(&env, &token, 21, 1, 1, 1, 1, 7, 0x100000007LL) != 0) return 99;
    if (registered(&env, &token, 30, 0, 1, 1, 1, 0, 0) != 1 ||
        registered(&env, &token, 30, 0, 1, 0, 1, 0, 0) != 2) return 100;
    if (registered(&env, &token, -1, 0, 0, 0, 0, 0, 0) != -1) return 101;
    /* Explicit exit angle + authorized current distance. No inferred direction on stale data. */
    if (registered(&env, &token, 73, 0, 0, 0, -120, 1, 3) != ((13 << 16) | 225) ||
        registered(&env, &token, 73, 0, 0, 0, 120, 1, 3) != ((13 << 16) | 135) ||
        registered(&env, &token, 73, 0, 0, 0, -112, 1, 3) != ((13 << 16) | 270) ||
        registered(&env, &token, 73, 0, 0, 0, -121, 1, 3) != -1 ||
        registered(&env, &token, 73, 1, 0, 0, -120, 1, 1) != ((13 << 16) | 240) ||
        registered(&env, &token, 74, 0, 0, 0, -120, 1, 3) != 70 ||
        registered(&env, &token, 74, 0, 0, 0, -120, 1, 1) != 0) return 102;
    if (registered(&env, &token, 75, 3241, 3200, 0, 0, 0, 0) != 1 ||
        registered(&env, &token, 76, 3241, 7, 3200, 0, 0, 0) != 0 ||
        registered(&env, &token, 83, 3, 6, 29, 29, 200, 1500) != 2) return 103;
    /* An expired power boundary cannot authorize a delayed wireless action. */
    if (registered(&env, &token, 61, 1, -2, 1, 0, 0, 0) != 0 ||
        registered(&env, &token, 61, 2, 0, 2, 0, 0, 0) != -1) return 104;
    /* 0.25 mi and 0.250 mi differ in precision. Keep the high digits on ARM32. */
    if (registered(&env, &token, 94, 402, 1, 2, 0, 25, 0) != 7 ||
        registered(&env, &token, 94, 402, 1, 3, 0, 250, 0) != 1 ||
        registered(&env, &token, 94, 20, 2, 10, 0, 350000000001LL, 0) != 8 ||
        registered(&env, &token, 94, 0, 0, 1, 0, 1, 0) != 10 ||
        registered(&env, &token, 94, 0, 0, 1, 0, 1, 1) != -1) return 105;
    length = 4;
    words[0] = '0'; words[1] = '.'; words[2] = '2'; words[3] = '5';
    long long packed = evaluate(&env, &token, 1, 0, 0, 0, words, 0, 0);
    if (packed != (2LL << 54) + 25 ||
        evaluate(&env, &token, 5, 402, 1, 0, 0, packed, 0) != 7) return 106;
    length = 1; words[0] = 42;
    long long state = evaluate(&env, &token, 10, 0, 5, 42, words, 0, 1);
    words[0] = 1;
    state = evaluate(&env, &token, 10, 1, 8, 42, words, state, 1);
    if (evaluate(&env, &token, 13, 10, 0, 0, 0, state, 0) != 2) return 107;
    length = 257;
    if (evaluate(&env, &token, 1, 0, 0, 0, words, 0, 0) != -1 || error || pending) return 108;
    length = 56;
    for (int i = 0; i < length; ++i) words[i] = 0;
    words[0] = words[1] = -1;
    if (evaluate(&env, &token, 21, 0, 0, 0, words, 0x100000004LL, 0) != 0 ||
        evaluate(&env, &token, 26, 128, 0, 0, words, 0x10000138cLL, 0) != 257 ||
        words[9] != 1 || words[3] != 5000 || pending || error) return 109;
    const char lease[] = "1;0;4294967297;7;4294970296";
    length = (int)sizeof(lease) - 1 + 7;
    for (int i = 0; lease[i]; ++i) words[7+i] = lease[i];
    if (evaluate(&env, &token, 30, 0, 0, 0, words, 4294967296LL, 0) != 1 ||
        words[0]!=1 || words[1]!=1 || words[3]!=7 || words[4]!=1 || words[5]!=3000) return 110;
    const char ap[] = "tether02:00:00:00:00:01192.168.43.1";
    length = (int)sizeof(ap) - 1;
    for (int i = 0; ap[i]; ++i) words[i] = ap[i];
    if (evaluate(&env, &token, 31, 6, 17, 24, words, 5180, 36) != 1) return 111;
    words[0] = 'T';
    if (evaluate(&env, &token, 31, 6, 17, 24, words, 5180, 36) != 0 || pending || error) return 112;
    return 0;
}
