/* SPDX-License-Identifier: GPL-3.0-or-later */
/* 순정 V039 링커에서 등록한 정책 함수에 실제 ARM JNI 호출 규약으로 사건을 전달한다. */
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern int strcmp(const char *, const char *);

#define BRIDGE "kr/danpung/usbexisting/WirelessPolicy"
#define DELETE "com/android/settings2/bluetooth/DanpungProjectionDelete"
#define BINDER "kr/danpung/dclimate/DClimateProtocol"
typedef long long (*binder_call)(void *,void *,int,int,int *,void *,long long,long long);
#define JNI_1_6 0x00010006

typedef int (*decision)(void *, void *, int, int, int, int, int, long long, long long);
typedef long long (*evaluation)(void *, void *, int, int, int, int, int *, long long, long long);
struct method {
    const char *name, *signature;
    decision call;
};

static const void *slots[229], **env = slots;
static const void *vm_slots[7], **vm = vm_slots;
typedef void *(*packet_call)(void *,void *,int,int,int,int,void *);
static packet_call packet, fields;
static unsigned short wide[513]={6,'t','e','t','h','e','r'};
static int wide_length=7, wide_fail;
static int input_len = 8;
static unsigned char input[96] = {0, 6, 't','e','t','h','e','r'}, output[4];
static decision registered;
static evaluation evaluate;
static int words[256], length;
static int wanted, reject, shadow, token, pending, error;
static int lookups, registrations, clears, frames, owner;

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
    if (e != &env || frames != 1 || pending || (result && result != output)) error = 1;
    frames = 2;
    return result;
}

static void *find(void *e, const char *name) {
    /* Each process has exactly one class. The other two must be probed
       through $nms8, clearing every missing-class exception. */
    int index = lookups++, group = 0;
    while (group < 3) {
        int tries = group == owner && wanted >= 0 && !reject ? wanted + 1 : 9;
        if (index < tries) break;
        index -= tries;
        ++group;
    }
    char normal[] = BRIDGE "$nms0", remove[] = DELETE "$nms0", binder[] = BINDER "$nms0";
    normal[sizeof(normal)-2] = remove[sizeof(remove)-2] = binder[sizeof(binder)-2] = '0' + index;
    const char *expected = group == 0 ? (index ? normal : BRIDGE) :
                           group == 1 ? (index ? remove : DELETE) : (index ? binder : BINDER);
    if (e != &env || frames != 1 || pending || group > 2 || !name || strcmp(name, expected)) error = 1;
    if (group == owner) {
        if (shadow && index == 0) return &shadow;
        if (index == wanted) return &token;
    }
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

static void *new_bytes(void *e, int n) {
    if (e != &env || n != 4 || pending || frames != 1) { error = 1; return 0; }
    return output;
}
static void read_bytes(void *e, void *a, int i, int n, unsigned char *dst) {
    if (e != &env || a != input || i || n != input_len || !dst || pending || frames != (owner==2 ? 2 : 1)) { error = 1; return; }
    for (int j=0; j<n; ++j) dst[j] = input[j];
}
static void write_bytes(void *e, void *a, int i, int n, unsigned char *src) {
    if (owner==2) {
        if (e != &env || a != input || i || n != input_len || !src || pending || frames != 2) { error=1; return; }
        for (int j=0; j<n; ++j) input[j]=src[j];
        return;
    }
    if (e != &env || a != output || i || n != 4 || !src || pending || frames != 1) { error = 1; return; }
    for (int j=0; j<n; ++j) output[j] = src[j];
}

static void read_chars(void *e, void *a, int i, int n, unsigned short *dst) {
    if (e!=&env || a!=wide || i<0 || n<1 || n>256 || i>wide_length-n ||
        i>513-n || !dst || pending || frames!=1) { error=1; return; }
    if (wide_fail) { pending=1; return; }
    for (int j=0;j<n;j++) dst[j]=wide[i+j];
}
static void unexpected_char_write(void *e, void *a, int i, int n, unsigned short *src) {
    error=1;
}

static int array_length(void *e, int *a) {
    if (e == &env && (void *)a == wide && !pending) return wide_length;
    if (e == &env && (void *)a == input && !pending) return input_len;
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
    if (owner) {
        if (e != &env || frames != 1 || pending || registered || !m || count != 1 ||
            cls != &token || !m->call || !m->name || !m->signature ||
            strcmp(m->name, owner==2 ? "nativeExchange" : "nativeDelete") ||
            strcmp(m->signature, owner==2 ? "(II[I[BJJ)J" : "(IIIIIJJ)I")) error = 1;
        if (error || reject) { pending = 1; return -1; }
        registered = m->call;
        return 0;
    }
    if (e != &env || frames != 1 || pending || registered || !m || count != 4 ||
        (cls != &token && cls != &shadow) || !m->call || !m->name || !m->signature ||
        strcmp(m->name, "nativeDecide") || strcmp(m->signature, "(IIIIIJJ)I") ||
        !m[1].call || !m[1].name || !m[1].signature ||
        strcmp(m[1].name, "nativeEvaluate") || strcmp(m[1].signature, "(IIII[IJJ)J") ||
        !m[2].call || !m[2].name || !m[2].signature ||
        strcmp(m[2].name, "nativeFields") || strcmp(m[2].signature, "(IIII[C)[B") ||
        !m[3].call || !m[3].name || !m[3].signature ||
        strcmp(m[3].name, "nativePacket") || strcmp(m[3].signature, "(IIII[B)[B")) error = 1;
    if (error || reject || cls == &shadow) {
        pending = 1;
        return -1;
    }
    registered = m->call;
    evaluate = (evaluation)m[1].call;
    fields = (packet_call)m[2].call;
    packet = (packet_call)m[3].call;
    return 0;
}

int run_wireless(const char *mode) {
    if (!strcmp(mode, "WirelessPolicy-binder")) owner=2;
    else if (!strcmp(mode, "WirelessPolicy-binder$nms8")) { owner=2; wanted=8; }
    else if (!strcmp(mode, "WirelessPolicy-binder-error")) { owner=2; reject=1; }
    else if (!strcmp(mode, "WirelessPolicy-delete")) owner = 1;
    else if (!strcmp(mode, "WirelessPolicy-delete$nms8")) { owner = 1; wanted = 8; }
    else if (!strcmp(mode, "WirelessPolicy-delete-error")) { owner = 1; reject = 1; }
    else if (!strcmp(mode, "WirelessPolicy$nms1")) wanted = 1;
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
    slots[176] = new_bytes;
    slots[201] = read_chars;
    slots[209] = unexpected_char_write;
    slots[200] = read_bytes;
    slots[208] = write_bytes;
    slots[203] = get_ints;
    slots[211] = set_ints;
    slots[215] = reg;
    slots[228] = check;
    int version = load(&vm, 0);
    int failed = wanted < 0 || reject;
    if (error || pending || frames != 2 || lookups != (failed ? 27 : wanted + 19) ||
        clears != (failed ? 27 : wanted + 18) || registrations != (wanted < 0 ? 0 : 1 + shadow)) return 93;
    if (failed) return version == -1 && !registered ? 0 : 94;
    if (version != JNI_1_6 || !registered) return 95;
    if (owner==2) {
        binder_call bind=(binder_call)registered;
        if (!bind(&env,&token,0,0,0,0,0,0)) return 180;
        input_len=24;
        if (bind(&env,&token,3,0,0,input,0x1234567800000001LL,255)!=24 ||
            input[0]!='D'||input[2]!='B'||input[5]!=1||input[8]!=1||input[15]!=0x12||input[16]!=255) return 181;
        input[5]=0x40; input[6]=42; input_len=8;
        if (bind(&env,&token,1,0,0,input,0,0)!=1) return 182;
        input_len=50;
        for(int i=8;i<50;++i) input[i]=0;
        input[8]=123; input[12]=2; input[13]=8; input[14]=2; input[15]=8;
        input[16]=1; input[17]=1; input[18]=1;
        length=12;
        if(bind(&env,&token,2,50,words,input,0,0)!=0x0802 || words[0]!=123 ||
           words[1]!=2 || words[2]!=41 || words[3]!=1 || words[4]!=1) return 183;
        input[16]=0;
        if(bind(&env,&token,2,50,words,input,0,0)!=-1) return 184;
        length=1; words[0]=1;
        if(bind(&env,&token,6,0x0802,words,0,0,0)!=(1LL<<32)) return 185;
        length=12;
        for(int i=0;i<12;++i) words[i]=0;
        words[4]=words[5]=words[6]=1;
        for(int role=1;role<=2;role++){
            if(bind(&env,&token,7,role,words,0,1LL<<32,0)!=1+role ||
               bind(&env,&token,8,role,words,0,1LL<<32,0)!=1) return 186;
            words[10]=1;
            if(bind(&env,&token,8,role,words,0,1LL<<32,0)!=0) return 187;
            words[10]=0;
        }
        length=2; words[0]=1; words[1]=255;
        if(bind(&env,&token,9,0,words,0,1999,0)!=0 ||
           bind(&env,&token,9,0,words,0,12000,0)!=3 ||
           bind(&env,&token,10,0,words,0,2,1)!=1 || words[0]!=1 || words[1]!=1 ||
           bind(&env,&token,9,3,words,0,120000,0)!=-1) return 189;
        return pending || error ? 188 : 0;
    }
    if (owner) {
        if (registered(&env, &token, 0, 0x6361, 0x1f05, 0x1f0d, 0x7f7d, 0xe7e5, 0) != 1 ||
            registered(&env, &token, 0, 0x6360, 0x1f05, 0x1f0d, 0x7f7d, 0xe7e5, 0) != 0) return 170;
        const int masks[] = {0x63, 0x1f, 0x1f, 0x7f, 0xe7};
        const int allow[] = {0x61, 0x05, 0x0d, 0x7d, 0xe5};
        for (int action=0; action<5; ++action) for (int bits=0; bits<256; ++bits)
            if (registered(&env, &token, 1, action, bits, 0, 0, 0, 0) !=
                ((bits & masks[action]) == allow[action])) return 171;
        if (registered(&env, &token, 5, 1, 1, 1, 0, 0x100000001LL, 1) != -1) return 172;
        for (int source=1; source<=2; ++source) {
            int armed=registered(&env,&token,16,0,0,3,source,0,0);
            int early=registered(&env,&token,16,armed,7,4,source,0,0);
            if (armed<=0 || early<=0 || registered(&env,&token,16,early,2,0,source,0,0)>=0) return 173;
            int returned=registered(&env,&token,16,early,5,0,source,0,0);
            int queued=registered(&env,&token,16,returned,2,0,source,0,0);
            if (queued<=0 || registered(&env,&token,16,queued,2,0,source,0,0)>=0 ||
                    registered(&env,&token,16,queued,3,3,source,0,0)!=0 ||
                    registered(&env,&token,16,queued,3,1,source,0,0)>=0 ||
                    registered(&env,&token,16,armed,7,3,source,0,0)!=0) return 174;
        }
        return 0;
    }
    if (registered(&env, &token, 0, 0, 0, 0, 0, 0, 0) != 0x445704) return 96;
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
    /* CarPlay cursor access. Check tag masks, presence-only fields and
       invalid-tag actions through the production ARM array bridge. */
    length = 242;
    for (int i = 0; i < length; ++i) words[i] = 0x55aa;
    if (evaluate(&env, &token, 591, 0, 0, 0, words, 0, 0) != 1 ||
        words[10] != 0x44 || words[22+7] != 0x44 || words[22+11] != 0 ||
        words[44+7] != -1 || words[44+11] != 0xc00 || words[44+12] != 0x100 ||
        words[132+1] != 0x122 || words[154] != 0x377 ||
        (words[176] >> 16) != -1 || words[198+3] != 0x51100 ||
        words[220+16] != 0x54377 || error || pending) return 120;
    length = 241;
    if (evaluate(&env, &token, 591, 0, 0, 0, words, 0, 0) != -1 ||
        words[44+7] != -1 || error || pending) return 121;
    for (int i = 0; i < 242; ++i) words[i] = 0;
    length = 1; words[0] = 42;
    long long state = evaluate(&env, &token, 10, 0, 5, 42, words, 0, 1);
    words[0] = 1;
    state = evaluate(&env, &token, 10, 1, 8, 42, words, state, 1);
    if (evaluate(&env, &token, 13, 10, 0, 0, 0, state, 0) != 2) return 107;
    length = 257;
    if (evaluate(&env, &token, 1, 0, 0, 0, words, 0, 0) != -1 || error || pending) return 108;
    length = 56;
    if (evaluate(&env, &token, 21, 0, 0, 0, words, 0, 0) != -1 || pending || error) return 109;
    length = 64;
    for (int i = 0; i < length; ++i) words[i] = 0;
    words[0] = words[1] = -1;
    if (evaluate(&env, &token, 21, 0, 0, 0, words, 0x100000004LL, 0) != 0 ||
        evaluate(&env, &token, 26, 8, 1, 0, words, 0x10000138cLL, 0) != 257 ||
        words[56] != 1 || words[57] != 1 || words[58] || words[59] != 1 ||
        words[60] || words[61] != 1 || words[62] != 1 || words[63] ||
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
    frames = 0;
    if (!packet || packet(&env, &token, 400, 0, 0, 0, input) != output ||
        output[0] || output[1] || output[2] || output[3] != 1 || pending || error || frames != 2) return 113;
    frames=0;
    if (!fields || fields(&env,&token,400,0,0,0,wide)!=output ||
        output[0] || output[1] || output[2] || output[3]!=1 || pending || error || frames!=2) return 211;
    int previous=clears;
    wide_fail=1;
    frames=0;
    if (fields(&env,&token,400,0,0,0,wide) || pending || error || frames!=2 ||
        clears!=previous+1) return 212;
    wide_fail=0;
    wide[0]=7;
    frames=0;
    if (fields(&env,&token,400,0,0,0,wide) || pending || error || frames!=2) return 213;
    wide_length=8193;
    frames=0;
    if (fields(&env,&token,400,0,0,0,wide) || pending || error || frames!=2) return 214;
    input[1] = 7; /* one byte short */
    frames = 0;
    if (packet(&env, &token, 400, 0, 0, 0, input) || pending || error || frames != 2) return 114;
    /* A comp4 protection period is half-open even across 32-bit rollover. */
    if (registered(&env,&token,751,4,0,0,0,0,0)!=2 ||
        registered(&env,&token,752,3,0,0,0,0x100000001LL+4999999999LL,0x100000001LL)!=1 ||
        registered(&env,&token,752,3,0,0,0,0x100000001LL+5000000000LL,0x100000001LL)!=0 ||
        registered(&env,&token,754,3,0,0,0,6,0)!=3 ||
        registered(&env,&token,755,-1,0,0,0,0,0)!=-1 ||
        registered(&env,&token,756,1,1,2,0,0,0)!=1 ||
        registered(&env,&token,757,3,0,0,0,0,0)!=1) return 117;
    for (int facts=0; facts<64; ++facts)
        if (registered(&env,&token,753,facts,0,0,0,0,0)!=(facts==31)) return 118;
    if (registered(&env,&token,658,9,0,0,0,5000000010LL,10)!=3 ||
        registered(&env,&token,658,9,0,0,0,5000000011LL,10)!=0 ||
        registered(&env,&token,658,14,0,0,0,11,10)!=0 ||
        registered(&env,&token,658,7,0,0,0,11,10)!=1) return 119;
    /* DTB1 primary may only deliver a complete, unchanged stock call. */
    if (registered(&env,&token,710,1,36,0,0,0,0)!=1 ||
        registered(&env,&token,710,7,96,0,0,0,0)!=63 ||
        registered(&env,&token,710,1,35,0,0,0,0)!=0) return 115;
    input_len=36;
    for (int i=0; i<input_len; ++i) input[i]=0;
    for (int i=0; i<4; ++i) {
        frames=0;
        /* safe zero, bar 101, same observation on passive tap, stale length */
        if (i==1) input[28]=101;
        if (i==3) input_len=35;
        void *reply=packet(&env,&token,710,1,i==2 ? 0 : 1,0,input);
        if (reply != ((i&1) ? 0 : output) || pending || error || frames!=2 ||
            (reply && (output[0] || output[1] || output[2] || output[3]!=1))) return 116;
    }
    return 0;
}
