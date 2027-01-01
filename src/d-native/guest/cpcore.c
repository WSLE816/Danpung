/* SPDX-License-Identifier: GPL-3.0-or-later */
/* V039 실물 링커에서 포터가 만든 libCarPlayCore.so·libiap2session.so와 libDCarPlay.so의
 * 역등록 왕복을 검사한다. 푸터(DPTRMP02)를 RX 말미 -32 B에서 찾아 앵커(DPANCH02) 게시·
 * 퓨즈·보류(DEFERRED)와 Iap2 프로세스의 libCarPlayCore.so 미적재를 확인한다. */
#include "../include/d_micro_abi_v2.h"
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern int dladdr(const void *, void *);
extern int strcmp(const char *, const char *);
extern int memcmp(const void *, const void *, unsigned);
extern void *memcpy(void *, const void *, unsigned);
extern unsigned strlen(const char *);
extern char *strstr(const char *, const char *);
extern int open(const char *, int, ...);
extern int read(int, void *, unsigned);
extern int close(int);

#define JNI_VERSION 0x10006
struct method { const char *name, *proto; void *fn; };
struct bytes { int length; unsigned char data[600]; };
struct dl_info { const char *fname; void *fbase; const char *sname; void *saddr; };
struct anchor { unsigned long long magic; unsigned abi, flags; const void *ctx; unsigned epoch, drops, reserved; };

static const void *slots[229], **env = slots;
static const void *vm_slots[7], **vm = vm_slots;
static int frames, exception, failed, want_cp, want_iap2, cp_class, iap2_class;
static void *fn_cp[25], *fn_iap2[3];

static int get_env(void *machine, void **e, int version) {
    if (machine != &vm || version != JNI_VERSION) return -1;
    *e = &env;
    return 0;
}
static int push(void *e, int n) { if (e != &env || n != 16 || frames) failed = 1; ++frames; return 0; }
static void *pop(void *e, void *r) { if (e != &env || frames != 1) failed = 1; --frames; return r; }
static void clear(void *e) { if (e != &env || !exception) failed = 1; exception = 0; }
static unsigned char check(void *e) { (void)e; return (unsigned char)exception; }
static void *find(void *e, const char *name) {
    if (e != &env || !frames || exception) failed = 1;
    if (want_cp && !strcmp(name, "kr/danpung/dnative/DCarPlayBridge")) return &cp_class;
    if (want_iap2 && !strcmp(name, "kr/danpung/dnative/DIap2Bridge")) return &iap2_class;
    exception = 1;
    return 0;
}
static int register_methods(void *e, void *cls, const struct method *m, int n) {
    if (e != &env || !frames || exception) return -1;
    if (cls == &cp_class && n == 25) {
        for (int i = 0; i < 25; ++i) fn_cp[i] = m[i].fn;
        return strcmp(m[5].name, "nativeBindCarPlayCore") || strcmp(m[8].proto, "(I[B)I")
            || strcmp(m[12].name, "nativeUiSyncStep") || strcmp(m[12].proto, "(I[BII[B)I")
            || strcmp(m[13].name, "nativePrimaryTbt") || strcmp(m[13].proto, "(IIIIIIIII)I")
            || strcmp(m[14].name, "nativeDisplayFlags") || strcmp(m[14].proto, "()I")
            || strcmp(m[15].name, "nativeProjectionWidth") || strcmp(m[15].proto, "(IIII)I")
            || strcmp(m[16].name, "nativePanelEvent") || strcmp(m[16].proto, "(II)I")
            || strcmp(m[17].name, "nativeDemoArchive") || strcmp(m[17].proto, "(I[B)I")
            || strcmp(m[18].name, "nativeClimateLayout") || strcmp(m[18].proto, "([BII)I")
            || strcmp(m[19].name, "nativeOpackDecode") || strcmp(m[19].proto, "([B[I)[I")
            || strcmp(m[20].name, "nativeOpackEncode") || strcmp(m[20].proto, "([I[B)[B")
            || strcmp(m[21].name, "nativeVehicle") || strcmp(m[21].proto, "(IIII[IJJ)I")
            || strcmp(m[22].name, "nativeClimateFrame") || strcmp(m[22].proto, "(I[I[BJ)I")
            || strcmp(m[23].name, "nativeVehicleFrame") || strcmp(m[23].proto, "(I[BII[IJ)I")
            || strcmp(m[24].name, "nativeOpackView") || strcmp(m[24].proto, "(I[I[B)[B");
    }
    if (cls == &iap2_class && n == 3) {
        for (int i = 0; i < 3; ++i) fn_iap2[i] = m[i].fn;
        return strcmp(m[1].name, "nativeBindIap2Session");
    }
    return -1;
}
static int length(void *e, struct bytes *a) { (void)e; return a->length; }
static void get(void *e, struct bytes *a, int start, int n, void *dst) {
    (void)e;
    if (start || n < 0 || n > a->length) { exception = 1; return; }
    memcpy(dst, a->data, (unsigned)n);
}
static void set(void *e, struct bytes *a, int start, int n, const void *src) {
    (void)e;
    if (start || n < 0 || n > a->length) { exception = 1; return; }
    memcpy(a->data, src, (unsigned)n);
}

static int load(void) {
    vm_slots[6] = get_env;
    slots[6] = find; slots[17] = clear; slots[19] = push; slots[20] = pop;
    slots[171] = length; slots[200] = get; slots[208] = set;
    slots[215] = register_methods; slots[228] = check;
    void *lib = dlopen("libDCarPlay.so", 0);
    if (!lib) return 0;
    int (*onload)(void *, void *) = dlsym(lib, "JNI_OnLoad");
    return onload && onload(&vm, 0) == JNI_VERSION && !failed && !frames && !exception;
}

static int mapped(const char *name) {
    static char buf[65536];
    int fd = open("/proc/self/maps", 0), n = 0, r;
    if (fd < 0) return -1;
    while (n < (int)sizeof(buf) - 1 && (r = read(fd, buf + n, sizeof(buf) - 1 - n)) > 0) n += r;
    close(fd);
    buf[n] = 0;
    return strstr(buf, name) != 0;
}

/* 심볼이 속한 적재 인스턴스의 마지막 PT_LOAD(R|X) 말미 32 B 푸터와 그 앵커. */
static struct anchor *anchor_of(void *handle, const char *symbol, unsigned target, const void **table) {
    struct dl_info info = {0, 0, 0, 0};
    void *sym = dlsym(handle, symbol);
    if (!sym || !dladdr(sym, &info) || !info.fbase) return 0;
    const unsigned char *base = info.fbase;
    if (memcmp(base, "\177ELF", 4)) return 0;
    unsigned phoff = *(const unsigned *)(base + 28);
    unsigned phnum = *(const unsigned short *)(base + 44);
    const unsigned *last = 0, *first = 0;
    for (unsigned i = 0; i < phnum; ++i) {
        const unsigned *p = (const unsigned *)(base + phoff + 32 * i);
        if (p[0] == 1 && p[6] == 5) { if (!first) first = p; last = p; }
    }
    if (!last || last == first) return 0;
    /* 첫 RX PT_LOAD의 p_vaddr가 0이므로 fbase가 적재 편향이다. */
    const unsigned char *footer = base + last[2] + last[4] - 32;
    if (memcmp(footer, "DPTRMP02", 8) || *(const unsigned *)(footer + 8) != 2 ||
        *(const unsigned *)(footer + 12) != target) return 0;
    *table = footer + *(const int *)(footer + 24);
    return (struct anchor *)(footer + *(const int *)(footer + 28));
}

static int bound(struct anchor *a, const void *table, unsigned host_offset) {
    if (!a || a->magic != 0x323048434e415044ULL || a->abi != 2 || a->flags != 1 || !a->ctx || a->epoch != 1) return 0;
    const void *const *ops = a->ctx;
    for (unsigned i = 0; i < host_offset / 4; ++i) if (!ops[i]) return 0;
    return *(const void *const *)((const unsigned char *)a->ctx + host_offset) == table;
}

/* 순정 공개 지터 버퍼 API로 노드 풀을 구성한 뒤, 실제 Bionic 할당 용량과
 * 마지막 노드 뒤의 72바이트가 초기화됐는지 확인한다. 내부 복귀 주소를 호출하지 않는다. */
static int jitter_round_trip(void *core,const struct DCarPlayCtxV2 *ctx) {
    struct audio_format {
        unsigned rate, codec, flags, packet_bytes, packet_frames, frame_bytes, channels, bits, reserved;
    } pcm = {48000,0x6c70636d,0,2,1,2,1,16,0};
    unsigned long long stream[69] = {0}, *queue=stream+5;
    ((unsigned *)stream)[1]=101;

    int (*init)(void *, const struct audio_format *, const struct audio_format *, unsigned) =
        dlsym(core, "RTPJitterBufferInit");
    int (*get)(void *, void **) = dlsym(core, "RTPJitterBufferGetFreeNode");
    void (*put)(void *, void *) = dlsym(core, "RTPJitterBufferPutFreeNode");
    void (*reset)(void *, double) = dlsym(core, "RTPJitterBufferReset");
    void (*release)(void *) = dlsym(core, "RTPJitterBufferFree");
    unsigned (*capacity)(const void *) = dlsym(dlopen("libc.so",0),"malloc_usable_size");
    if (!init || !get || !put || !reset || !release || !capacity) return 71;
    if (init(queue,&pcm,0,0)) return 72;
    void *nodes[64];
    unsigned count=0, lowest=~0u, highest=0;
    while (count<64 && !get(queue,&nodes[count])) {
        unsigned addr=(unsigned)nodes[count++];
        if(addr<lowest) lowest=addr;
        if(addr>highest) highest=addr;
    }
    if(count<2 || count>=64 || (highest-lowest)%(count-1)) return 73;
    unsigned stride=(highest-lowest)/(count-1);
    if (stride!=1504) return 74;
    const unsigned char *base=(const unsigned char *)lowest;
    const unsigned data=count*stride;
    if(capacity(base)<data+72) return 75;
    for(unsigned i=0;i<72;++i) if(base[data+i]) return 76;
    for(unsigned i=0;i<count;++i) put(queue,nodes[i]);
    int output[8]={1};
    void (*read_pcm)(void*,void*,unsigned)=dlsym(core,"RTPJitterBufferRead");
    if(!read_pcm)return 118;
    read_pcm(queue,output,sizeof output);
    for(unsigned i=0;i<8;++i) if(output[i])return 119;
    if (ctx) {
        /* Exercise the installed RTPJitterBufferRead, not a replica of its
           silence path. Use a decoded mono node with a recognizable first
           and last sample. No phone, source audio, or real device required. */
        void *utils=dlopen("libCarPlayCoreUtils.so",0);
        unsigned long long (*ticks)(void)=dlsym(utils,"UpTicks");
        unsigned *q=(unsigned *)queue;
        if(!ticks || q[31]!=2 || q[17]!=48000) return 214;
        ctx->ops.nav_initialized(ctx,stream);
        unsigned *tail=(unsigned *)(base+data);
        if(tail[0]!=D_CP_DNAV_MAGIC) return 215;
        for(unsigned round=0;round<2;round++){
            unsigned *node=0;
            if(get(queue,(void **)&node) || !node || q[11])return 216;
            short samples[256],sink[128];
            for(unsigned i=0;i<256;i++)samples[i]=(short)(i+1);
            /* Anchor a single already decoded node in the consumer list.
               This fixture has no network producer. */
            node[0]=0;node[1]=(unsigned)&q[11];node[3]=9000+round*9600;
            node[370]=sizeof samples;node[372]=(unsigned)samples;
            q[11]=(unsigned)node;q[12]=(unsigned)node;q[16]=1;
            ((unsigned char *)q)[185]=1;
            unsigned long long start=ticks();
            queue[22]=start+500000000ULL;
            read_pcm(queue,sink,sizeof sink);
            if(queue[22]!=start+600000000ULL || q[11]!=(unsigned)node ||
               node[370]!=sizeof samples) return 217;
            for(unsigned i=0;i<128;i++)if(sink[i])return 218;
            /* V039/V040 reset advances the RTP sample cursor (+168) by the
               double in r2/r3. It neither drains a node nor starts a new cue. */
            unsigned cursor = q[42];
            unsigned long long primed = queue[22];
            reset(queue, 17.0);
            if (q[42] != cursor+17 || queue[22]!=primed || q[11]!=(unsigned)node) return 223;
            read_pcm(queue,sink,sizeof sink);
            if(queue[22]!=start+600000000ULL || node[370]!=sizeof samples)return 219;
            /* Move beyond the pending deadline without sleeping the host. */
            queue[22]=1;
            read_pcm(queue,sink,sizeof sink);
            if(memcmp(sink,samples,sizeof sink))return 220;
            read_pcm(queue,sink,sizeof sink);
            if(memcmp(sink,samples+128,sizeof sink) || q[11])return 221;
            /* A true drain arms another lead-in. */
            read_pcm(queue,sink,sizeof sink);
            if(queue[22] || !((unsigned char *)q)[185])return 222;
        }
    }
    reset(queue, 0.0);
    release(queue);
    return 0;
}

typedef const void *Cf;
struct guest_cf {
    Cf (*get)(Cf,Cf);
    Cf (*at)(Cf,int);
    int (*count)(Cf);
    Cf (*copy)(Cf,int,Cf);
    void (*release)(Cf);
    int (*refs)(Cf);
    unsigned char (*equal)(Cf,Cf);
    long long (*integer)(Cf,Cf,int *);
};

static Cf key(const struct DCarPlayCtxV2 *ctx,const char *name) {
    return ctx->host.cf_string_create_with_bytes(0,(const unsigned char *)name,strlen(name),0x08000100,0);
}
static Cf value(const struct DCarPlayCtxV2 *ctx,const struct guest_cf *cf,Cf dict,const char *name) {
    Cf k=key(ctx,name);
    if (!k) return 0;
    Cf v=cf->get(dict,k);
    cf->release(k);
    return v;
}
static int numeric(const struct DCarPlayCtxV2 *ctx,const struct guest_cf *cf,Cf dict,const char *name) {
    Cf k=key(ctx,name);
    if(!k) return -1;
    int status=0;
    long long result=cf->integer(dict,k,&status);
    cf->release(k);
    return status ? -1 : (int)result;
}
static Cf load_fixture(const struct DCarPlayCtxV2 *ctx,const struct guest_cf *cf,const char *path) {
    unsigned char buf[1024];
    int fd=open(path,0);
    if(fd<0) return 0;
    int n=read(fd,buf,sizeof buf);close(fd);
    if(n<=0 || n==(int)sizeof buf) return 0;
    int status=0;
    Cf input=ctx->host.cf_binary_plist_v0_create_with_data(buf,(unsigned)n,&status);
    if(!input || status) return 0;
    Cf result=cf->copy(0,0,input);
    cf->release(input);
    return result;
}
static int mode_round_trip(const struct DCarPlayCtxV2 *ctx,int want,int wireless,int cap_ready) {
    void *lib=dlopen("libCarPlayCoreUtils.so",0);
    if(!lib) return 80;
    struct guest_cf cf={
        dlsym(lib,"CFDictionaryGetValue"),dlsym(lib,"CFArrayGetValueAtIndex"),
        dlsym(lib,"CFArrayGetCount"),dlsym(lib,"CFDictionaryCreateMutableCopy"),dlsym(lib,"CFRelease"),
        dlsym(lib,"CFGetRetainCount"),dlsym(lib,"CFEqual"),dlsym(lib,"CFDictionaryGetInt64")};
    if(!cf.get || !cf.at || !cf.count || !cf.copy || !cf.release || !cf.refs || !cf.equal || !cf.integer) return 81;
    Cf info=load_fixture(ctx,&cf,"guest-stock.bplist"), offer=load_fixture(ctx,&cf,"guest-offer.bplist");
    if(!info || !offer) return 82;
    Cf reply=cf.copy(0,0,offer);
    Cf displays=value(ctx,&cf,info,"displays");
    if(!reply || !displays || cf.count(displays)!=1) return 83;
    Cf first=cf.at(displays,0), uuid=value(ctx,&cf,first,"uuid"), area=value(ctx,&cf,first,"viewArea");
    Cf stock_uuid=key(ctx,"Exam_Main");
    if(!uuid || !area || !stock_uuid || !cf.equal(uuid,stock_uuid)) return 84;
    /* 합성 세션은 제품 Micro-ABI가 관측하는 무선 운송 포인터의 NULL 유무만 모델링한다. */
    const void *session[512];
    for(unsigned i=0;i<512;++i) session[i]=wireless ? session : 0;
    char dir[480];
    char *(*cwd)(char *,unsigned)=dlsym(dlopen("libc.so",0),"getcwd");
    if(!cwd || !cwd(dir,sizeof dir)) return 85;
    unsigned n=strlen(dir);
    struct bytes policy={24+(int)n,{'2','P','C','D',2,0,1,0,0,0,0,0,128,7,0,0,0,0,135,0,0,255,0,0}};
    policy.data[5]=(unsigned char)want;
    policy.data[14]=(unsigned char)((want?2:0)|(want==2?4:0));
    if(!cap_ready) for(unsigned i=8;i<12;++i) policy.data[i]=255;
    policy.data[22]=(unsigned char)n;policy.data[23]=(unsigned char)(n>>8);
    memcpy(policy.data+24,dir,n);
    int (*sync)(void *,void *,struct bytes *)=fn_cp[7];
    if(sync(&env,&cp_class,&policy)) return 86;
    ctx->ops.info(ctx,info,session);
    ctx->ops.setup(ctx,offer,(void *)reply,session);
    int mode=(wireless && cap_ready)?want:0;
    Cf vspi=value(ctx,&cf,info,"vehicleStateProtocolInfo"), enabled=value(ctx,&cf,reply,"enabledFeatures");
    if(!!vspi!=(mode!=0) || !!enabled!=(mode!=0)) return 87;
    displays=value(ctx,&cf,info,"displays");
    if(cf.count(displays)!=(mode==2?2:1)) return 88;
    first=cf.at(displays,0);
    if(numeric(ctx,&cf,first,"widthPixels")!=1920 || numeric(ctx,&cf,first,"heightPixels")!=720 ||
        !cf.equal(area,value(ctx,&cf,first,"viewArea"))) return 89;
    if(mode) {
        Cf panels=value(ctx,&cf,info,"displayPanels");
        if(!panels || cf.count(panels)<1) return 90;
        Cf panel=cf.at(panels,0);
        for(unsigned i=0;i<2;++i) {
            const char *dim=i?"heightPhysical":"widthPhysical";
            int mm=numeric(ctx,&cf,first,dim);
            if(mm<100 || mm>400 || numeric(ctx,&cf,panel,dim)!=mm) return 91;
        }
        if(cf.count(enabled)!=(mode==2?4:2)) return 92;
    }
    if(mode==1 && !cf.equal(uuid,value(ctx,&cf,first,"uuid"))) return 93;
    char latch[40]={0};
    int fd=open("danpung-theme.latch",0);
    if(fd<0) return 94;
    n=read(fd,latch,sizeof latch-1);close(fd);
    if(n>=sizeof latch || strcmp(latch,mode==2?"4 2 15 13\n":mode==1?"4 1 5 1\n":"4 0 0 0\n")) return 95;
    int retained=cf.refs(uuid);
    struct DCarPlayLinkEventV2 end={D_CP_LINK_TIMER_END,{(unsigned)session}};
    ctx->ops.link_event(ctx,&end);
    if(mode==1 && cf.refs(uuid)!=retained-1) return 96;
    cf.release(stock_uuid);cf.release(reply);cf.release(info);cf.release(offer);
    return 0;
}

extern int write(int,const void*,unsigned);
/* 격리 네트워크의 순정 RTSP 서버에 공개 메시지 세 개를 보낸다. */
static int rtsp_exchange(void *core,void *server,const struct DCarPlayCtxV2 *ctx) {
    typedef int (*Control)(void *,unsigned,Cf,Cf,Cf,Cf *);
    Control control=dlsym(core,"AirPlayReceiverServerControl");
    void (*release)(Cf)=dlsym(dlopen("libCarPlayCoreUtils.so",0),"CFRelease");
    void *libc=dlopen("libc.so",0);
    int (*socket_fn)(int,int,int)=dlsym(libc,"socket");
    int (*connect_fn)(int,const void *,unsigned)=dlsym(libc,"connect");
    int (*setsockopt_fn)(int,int,int,const void*,unsigned)=dlsym(libc,"setsockopt");
    int (*snprint)(char*,unsigned,const char*,...)=dlsym(libc,"snprintf");
    int (*sleep_us)(unsigned)=dlsym(libc,"usleep");
    if(!control||!release||!socket_fn||!connect_fn||!setsockopt_fn||!snprint||!sleep_us)return 121;
    Cf start=key(ctx,"startServer");
    if(!start || control(server,0,start,0,0,0))return 122;
    release(start);
    unsigned char local[16]={2,0,7000>>8,7000&255,127,0,0,1};
    int client=socket_fn(2,1,0), timeout[2]={2,0};
    if(client<0 || setsockopt_fn(client,1,20,timeout,sizeof timeout))return 123;
    int connected=0;
    for(int i=0;i<20 && !connected;++i) {
        connected=connect_fn(client,local,sizeof local)==0;
        if(!connected)sleep_us(25000);
    }
    if(!connected)return 124;
    unsigned char payload[2048];int fd=open("guest-rtsp.bplist",0);
    if(fd<0)return 125;
    int size=read(fd,payload,sizeof payload);close(fd);
    if(size<=0 || size==(int)sizeof payload)return 126;
    const char *methods[]={"SETUP","GET","TEARDOWN"};
    const char *urls[]={"rtsp://127.0.0.1/1","/info","rtsp://127.0.0.1/1"};
    for(unsigned i=0;i<3;++i) {
        char request[384], header[768]={0};
        int length=snprint(request,sizeof request,"%s %s RTSP/1.0\r\nCSeq: %u\r\n"
                           "Content-Type: application/x-apple-binary-plist\r\nContent-Length: %d\r\n\r\n",
                           methods[i],urls[i],i+1,i?0:size);
        if(length<=0 || length>=(int)sizeof request || write(client,request,length)!=length ||
           (!i && write(client,payload,size)!=size))return 127;
        unsigned used=0;
        while(used+1<sizeof header) {
            if(read(client,header+used,1)!=1)return 128;
            if(++used>=4 && !memcmp(header+used-4,"\r\n\r\n",4))break;
        }
        if(memcmp(header,"RTSP/1.0 200 OK\r\n",17) || !strstr(header,"\r\n\r\n"))return 129;
        const char *field=strstr(header,"Content-Length: ");
        unsigned body=0;
        if(field) {
            field+=16;
            while(*field>='0' && *field<='9') {
                body=10*body+(unsigned)(*field++-'0');
                if(body>65536)return 130;
            }
        }
        while(body) {
            unsigned n=body>sizeof payload?sizeof payload:body;
            int count=read(client,payload,n);
            if(count<1)return 131;
            body-=(unsigned)count;
        }
    }
    close(client);
    Cf stop=key(ctx,"stopServer");
    int rc=control(server,0,stop,0,0,0);release(stop);
    return rc?132:0;
}

static int screen_round_trip(void *core,const struct DCarPlayCtxV2 *ctx) {
    typedef struct {
        void *server; unsigned transport; const void *peer;
        unsigned session_fields[12]; unsigned char flags, use_events;
        unsigned char reserved[128];
    } Params;
    int (*make_server)(void **) = dlsym(core,"AirPlayReceiverServerCreate");
    int (*make_session)(void **,Params*) = dlsym(core,"AirPlayReceiverSessionCreate");
    void (*release)(Cf) = dlsym(dlopen("libCarPlayCoreUtils.so",0),"CFRelease");
    struct {unsigned char addr[128];} loop={{2,0,0,0,127,0,0,1}};
    void *server=0, *session=0;
    if(!make_server||!make_session||!release)return 100;
    if(make_server(&server)||!server)return 101;
    int rtsp=rtsp_exchange(core,server,ctx);
    if(rtsp)return rtsp;
    Params params={.server=server,.transport=2,.peer=&loop,.use_events=1};
    if(make_session(&session,&params)||!session)return 102;
    struct guest_cf cf={0};
    void *core_utils=dlopen("libCarPlayCoreUtils.so",0);
    cf.copy=dlsym(core_utils,"CFDictionaryCreateMutableCopy");cf.release=release;
    int (*setup)(void*,Cf,Cf*)=dlsym(core,"AirPlayReceiverSessionSetup");
    int (*set_night)(void*,int,void*,void*)=dlsym(core,"AirPlayReceiverSessionSetNightMode");
    void (*teardown)(void*,Cf,int,unsigned char*)=dlsym(core,"AirPlayReceiverSessionTearDown");
    if(!cf.copy || !setup || !set_night || !teardown)return 111;
    const char *fixtures[]={"guest-offer.bplist","guest-stream.bplist","guest-audio.bplist"};
    for(unsigned i=0;i<3;++i) {
        Cf request=load_fixture(ctx,&cf,fixtures[i]), reply=0;
        if(!request) return 112;
        int status=setup(session,request,&reply);
        cf.release(request);
        if(reply) cf.release(reply);
        // 합성 폰은 제어 포트를 열지 않는다. 오디오 노드를 생성한 뒤 연결 거부로 회수한다.
        if(i<2 ? status!=0 : status!=111) return 113;
    }
    // 전달할 이벤트 피어가 없으면 완성되지 않은 명령을 실패로 되돌린다.
    if(!set_night(session,1,0,0)) return 114;
    unsigned char done=0;teardown(session,0,0,&done);
    if(!done) return 115;
    int (*create_screen)(void **)=dlsym(core,"AirPlayReceiverSessionScreen_Create");
    int (*start_screen)(void *,void *)=dlsym(core,"AirPlayReceiverSessionScreen_StartSession");
    int (*process)(void *,void *,int)=dlsym(core,"AirPlayReceiverSessionScreen_ProcessFrames");
    void (*stop_screen)(void *)=dlsym(core,"AirPlayReceiverSessionScreen_StopSession");
    void (*del_screen)(void *)=dlsym(core,"AirPlayReceiverSessionScreen_Delete");
    void *utils=dlopen("libCarPlayCoreUtils.so",0);
    int (*create_socket)(void **,int)=dlsym(utils,"NetSocket_CreateWithNative");
    void (*delete_socket)(void *)=dlsym(utils,"NetSocket_Delete");
    void *libc=dlopen("libc.so",0);
    int (*pair)(int,int,int,int *)=dlsym(libc,"socketpair");
    int (*shutdown)(int,int)=dlsym(libc,"shutdown");
    void *screen=0,*socket=0;int fds[2];
    if(!create_screen||!start_screen||!process||!stop_screen||!del_screen||!create_socket||!delete_socket||!pair||!shutdown)return 103;
    if(create_screen(&screen)||!screen)return 104;
    if(start_screen(screen,session))return 105;
    if(pair(1,1,0,fds)||create_socket(&socket,fds[0])||!socket)return 106;
    /* 바인딩이 헤더와 본문 사이에 끝나도 순정 판독기를 한 번만 호출하고 sp는 읽기 전용이다. */
    unsigned stack[80], mock_screen[188]={0}, payload=0;
    int no_reader[6]={0};
    for(unsigned i=0;i<80;i++)stack[i]=~0u;
    mock_screen[56/4]=4;
    if(ctx->ops.screen_body(ctx,mock_screen,stack,no_reader,(void *)&payload)!=-22)return 132;
    if(write(fds[1],"test",4)!=4 || ctx->ops.screen_body(ctx,mock_screen,stack,socket,(void *)&payload)
       || memcmp(&payload,"test",4))return 133;
    for(unsigned i=0;i<80;i++)if(stack[i]!=~0u)return 134;
    unsigned char frame[132]={4,0,0,0,2,0};
    if(write(fds[1],frame,sizeof frame)!=(int)sizeof frame || shutdown(fds[1],1))return 107;
    volatile unsigned canary[2]={0x13579bdu,0x2468aceu};
    int pr=process(screen,socket,1);
    if(canary[0]!=0x13579bdu || canary[1]!=0x2468aceu) return 110;
    if(pr!=0) return 109;
    unsigned char spare;
    if(read(fds[0],&spare,1)!=0)return 108;
    close(fds[1]);delete_socket(socket);
    if(pair(1,1,0,fds)||create_socket(&socket,fds[0])||!socket)return 116;
    if(process(screen,socket,1)!=-6722)return 117;
    close(fds[1]);delete_socket(socket);
    stop_screen(screen); del_screen(screen);
    release(session);release(server);
    return 0;
}

static int core_round_trip(int deferred, int jitter, int modes) {
    want_cp = 1;
    void *core = 0;
    if (!deferred && !(core = dlopen("libCarPlayCore.so", 0))) return 40;
    if (!load()) return 41;
    int (*bind)(void *, void *) = fn_cp[5];
    void (*unbind)(void *, void *) = fn_cp[6];
    int (*sync)(void *, void *, struct bytes *) = fn_cp[7];
    int (*take)(void *, void *, int, struct bytes *) = fn_cp[8];
    int (*iap2_abi)(void *, void *) = fn_iap2[0];
    if (iap2_abi) return 42;
    if (deferred) {
        if (bind(&env, &cp_class) != 1 || mapped("libCarPlayCore.so") != 0) return 43;
        return 0;
    }
    if (bind(&env, &cp_class) != 0) return 44;
    const void *table = 0;
    struct anchor *a = anchor_of(core, "AirPlayCopyServerInfo", 1, &table);
    if (!bound(a, table, 68)) return 45;
    const void *ctx = a->ctx;
    if (bind(&env, &cp_class) != 0 || a->ctx != ctx) return 46;
    /* DCP2: 24 B 헤더 + files_dir */
    static const char dir[] = "/data/data/com.daudio.app.dipo/files";
    struct bytes policy = {24 + (int)sizeof(dir) - 1, {'2','P','C','D', 2, 2, 0, 0xff, 0xff,0xff,0xff,0xff,
                                                        0x80,0x07, 0x06,0x00, 0,0, 0,0, 1, 0xff,
                                                        (unsigned char)(sizeof(dir) - 1), 0}};
    memcpy(policy.data + 24, dir, sizeof(dir) - 1);
    if (sync(&env, &cp_class, &policy) != 0) return 47;
    policy.data[4] = 3;
    if (sync(&env, &cp_class, &policy) != -1 || exception) return 48;
    struct bytes key = {64, {0}}, wrong = {63, {0}};
    if (take(&env, &cp_class, 0, &key) != 0 || take(&env, &cp_class, 2, &key) != -1 ||
        take(&env, &cp_class, 0, &wrong) != -1) return 49;
    if (modes==2) return screen_round_trip(core,a->ctx);
    if (modes) {
        for (int mode=0;mode<=2;++mode) for (int wireless=0;wireless<=1;++wireless)
            for (int ready=0;ready<=1;++ready) {
                int rc=mode_round_trip(a->ctx,mode,wireless,ready);
                if (rc) return rc;
            }
    }
    if (jitter) {
        int rc = jitter_round_trip(core,a->ctx);
        if (rc) return rc;
    }
    unbind(&env, &cp_class);
    if (a->ctx || a->flags != 3) return 50;
    if (bind(&env, &cp_class) >= 0) return 51;
    if (jitter) {
        int rc = jitter_round_trip(core,0);
        if (rc) return rc;
    }
    return failed || frames || exception;
}

static const void *stock_wireless_group(unsigned short id, unsigned short kind, unsigned *count, void *key, int *more) {
    (void)id; (void)kind; (void)count; (void)key; (void)more;
    return 0;
}

static int iap2_group(const struct DIap2CtxV2 *bound_ctx, int expected_rows) {
    struct DIap2CtxV2 ctx = *bound_ctx;
    ctx.host.original_group = stock_wireless_group;
    unsigned count = 0;
    int more = 1;
    const unsigned short *rows = ctx.ops.group(&ctx, 24, 0, &count, 0, &more);
    if (expected_rows == 0) return (rows || count || more != 1) ? 72 : 0;
    if (!rows || count != (unsigned)expected_rows || more != 0) return 73;
    static const unsigned short ids[] = {0, 1, 2, 4, 5, 6};
    static const unsigned short kinds[] = {5, 10, 12, 12, 12, 10};
    for (unsigned i=0; i<count; ++i, rows+=12) {
        if (rows[0] != 1 || rows[1] != ids[i] || rows[2] != kinds[i]) return 74;
    }
    return 0;
}

/* 실제 notify 경로가 OEM 송신 경계에 넘긴 페이로드만 수집한다. */
static unsigned wire_packet[3], payload_size, send_count, create_count;
static unsigned char wire_payload[512];
static unsigned *create_packet(unsigned link, unsigned session) {
    ++create_count;
    return link == 3 && session == 7 ? wire_packet : 0;
}
static void destroy_packet(unsigned *packet) { (void)packet; failed = 1; }
static unsigned char *allocate_payload(unsigned size, const char *label, unsigned count) {
    (void)label;
    payload_size = size;
    return count == 1 && size > 0 && size <= sizeof wire_payload ? wire_payload : 0;
}
static int send_packet(unsigned *packet) {
    ++send_count;
    return packet == wire_packet && packet[1] == (unsigned)wire_payload && packet[2] == payload_size;
}
static int iap2_reply(const struct DIap2CtxV2 *bound_ctx, int expected_rows) {
    struct DIap2CtxV2 ctx = *bound_ctx;
    const void *callbacks[] = {create_packet, destroy_packet, allocate_payload, send_packet};
    int table[4];
    for (unsigned i = 0; i < 4; ++i) table[i] = (int)((unsigned)callbacks[i] - (unsigned)table);
    ctx.host.relative_table = table;
    ctx.ops.theme_notify(&ctx, 3, 7, 0, 0);
    if (expected_rows == 0) return (failed || create_count || send_count) ? 75 : 0;
    if (failed || create_count != 1 || send_count != 1) return 76;
    unsigned char expected[513];
    int fd = open("/data/data/com.daudio.app.dipo/files/danpung-theme.reply", 0);
    if (fd < 0) return 77;
    int size = read(fd, expected, sizeof expected);
    close(fd);
    return (size <= 0 || (unsigned)size != payload_size || memcmp(wire_payload, expected, payload_size)) ? 78 : 0;
}

static int iap2_round_trip(int deferred, int expected_rows) {
    want_iap2 = 1;
    void *session = 0;
    if (!deferred && !(session = dlopen("libiap2session.so", 0))) return 60;
    if (!load()) return 61;
    if (fn_cp[0]) return 62;
    int (*abi)(void *, void *) = fn_iap2[0];
    int (*bind)(void *, void *) = fn_iap2[1];
    void (*unbind)(void *, void *) = fn_iap2[2];
    if (abi(&env, &iap2_class) != 2) return 63;
    if (deferred) return bind(&env, &iap2_class) == 1 && mapped("libiap2session.so") == 0 ? 0 : 64;
    if (bind(&env, &iap2_class) != 0) return 65;
    const void *table = 0;
    struct anchor *a = anchor_of(session, "iAP2SessionPacketCreate", 2, &table);
    if (!bound(a, table, 20)) return 66;
    /* Iap2ServerApp는 CarPlay Core를 적재·참조하지 않는다. */
    if (mapped("libCarPlayCore.so") != 0) return 67;
    if (expected_rows >= 0) {
        int result = iap2_group(a->ctx, expected_rows);
        return result ? result : iap2_reply(a->ctx, expected_rows);
    }
    /* Group 24 id 5는 값 없는 존재 표식, id 6은 Ultra 자산 문자열이다. */
    void *(*wireless)(unsigned, unsigned, unsigned *, void *, int *) =
        dlsym(session, "iAP2ControlIden_WirelessGetPointer");
    unsigned count = 7;
    int more = 1;
    const char *present = wireless ? wireless(5, 12, &count, 0, &more) : 0;
    if (!present || *present || more != 0 || count != 7) return 69;
    more = 1;
    const char *asset = wireless(6, 10, &count, 0, &more);
    if (!asset || strcmp(asset, "44C9FA31EC:985:19.0") || more != 0 || count != 7) return 69;
    unbind(&env, &iap2_class);
    if (a->ctx || a->flags != 3 || bind(&env, &iap2_class) >= 0) return 68;
    return failed || frames || exception;
}

int run_cpcore(const char *mode) {
    if (!strcmp(mode, "bind")) return core_round_trip(0,0,0);
    if (!strcmp(mode, "deferred")) return core_round_trip(1,0,0);
    if (!strcmp(mode, "cp34-modes") || !strcmp(mode, "f09-latch")) return core_round_trip(0,0,1);
    if (!strcmp(mode, "screen-replay")) return core_round_trip(0,0,2);
    if (!strcmp(mode, "cp35-fallback")) return core_round_trip(0,1,0);
    if (!strcmp(mode, "iap2-bind")) return iap2_round_trip(0,-1);
    if (!strcmp(mode, "iap2-deferred")) return iap2_round_trip(1,-1);
    if (!strcmp(mode, "iap2-stock")) return iap2_round_trip(0,0);
    if (!strcmp(mode, "iap2-standard")) return iap2_round_trip(0,5);
    if (!strcmp(mode, "iap2-ultra")) return iap2_round_trip(0,6);
    return 39;
}
