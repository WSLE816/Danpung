/* 단풍의 opaque session 소비부를 위한 독립 CFLite 시험 클래스. 실제 AirPlay 세션에 쓰지 않는다. */
#ifdef OBSERVE_TIMER_OPEN
/* 후보 ELF가 호출하는 Bionic open을 관찰하고 같은 인자로 openat에 전달한다.
   100 ms 워커의 접근은 RECORD 틱을 재생하는 스레드에서 집계되지 않는다. */
extern int openat(int, const char *, int, ...);
extern int gettid(void);
static int timer_tid;
static unsigned appearance_opens, info_opens;
int open(const char *path, int flags, ...) {
    unsigned mode = 0;
    if (flags & 0100) {
        __builtin_va_list args;
        __builtin_va_start(args, flags);
        mode = __builtin_va_arg(args, unsigned);
        __builtin_va_end(args);
    }
    if (gettid() == __atomic_load_n(&timer_tid, __ATOMIC_RELAXED)) {
        if (strstr(path, "/danpung-theme.appearance")) ++appearance_opens;
        if (strstr(path, "/.danpung-cpc.info.tmp")) ++info_opens;
    }
    return openat(-100, path, flags, mode);
}
static int quiet_ticks(const struct DCarPlayCtxV2 *ctx, void *session) {
    unsigned before = appearance_opens;
    for (unsigned i = 0; i < 16; ++i) ctx->ops.appearance_tick(ctx, session);
    return appearance_opens == before;
}
#endif

struct queue_api {
    int (*refs)(Cf);
    void (*release)(Cf);
    void *(*create)(const char *,void *);
    void (*suspend)(void *);
    void (*resume)(void *);
    void (*drain)(void *,void *,void (*)(void *));
    void (*queue_release)(void *);
    Cf (*instance)(void *,unsigned,int,const unsigned char *);
    unsigned type, fields[7];
};
static void drained(void *count) { ++*(int *)count; }

static int queue_api(struct queue_api *api) {
    void *u=dlopen("libCarPlayCoreUtils.so",0);
    if(!u)return 0;
    api->refs=dlsym(u,"CFGetRetainCount");api->release=dlsym(u,"CFRelease");
    api->create=dlsym(u,"dispatch_queue_create");api->suspend=dlsym(u,"dispatch_suspend");
    api->resume=dlsym(u,"dispatch_resume");api->drain=dlsym(u,"dispatch_sync_f");
    api->queue_release=dlsym(u,"dispatch_release");api->instance=dlsym(u,"_CFRuntimeCreateInstance");
    unsigned (*register_type)(const void *)=dlsym(u,"_CFRuntimeRegisterClass");
    static const struct { unsigned version; const char *name; const void *callbacks[12]; }
        fixture_class={0,"DanpungQueueTestSession",{0}};
    if(!api->refs||!api->release||!api->create||!api->suspend||!api->resume||!api->drain||
       !api->queue_release||!api->instance||!register_type)return 0;
    api->type=register_type(&fixture_class);
    int fd=open("guest-queue-schema",0);
    if(fd<0||!api->type)return 0;
    int n=read(fd,api->fields,sizeof api->fields);close(fd);
    return n==sizeof api->fields;
}

struct queue_owner { void *session,*queue; unsigned context[8]; int base; };
static int new_owner_mode(struct queue_api *api,const struct DCarPlayCtxV2 *ctx,struct queue_owner *o,int mode) {
    const unsigned size=2048;
    o->session=(void *)api->instance(0,api->type,size,0);
    o->queue=api->create("danpung.queue.fixture",0);
    if(!o->session||!o->queue)return 0;
    /* 입력은 프로젝트 소비자가 사용하는 데이터 필드의 위치만 담는다. 마지막 필드는 별도
       시험 컨텍스트 안의 HTTP 식별자다. 모든 쓰기는 새로 할당한 시험 저장소 안에 있다. */
    unsigned values[6]={(unsigned)o,1,(unsigned)o->queue,2,(unsigned)o,(unsigned)o->context};
    unsigned char *p=o->session;
    for(unsigned i=0;i<6;++i) {
        unsigned n=api->fields[i];
        if(n<2*sizeof(void *) || n>size-sizeof(unsigned))return 0;
        if(i==1)p[n]=(unsigned char)values[i];
        else {
            if(n%sizeof(unsigned))return 0;
            memcpy(p+n,&values[i],sizeof(unsigned));
        }
    }
    if(api->fields[6]>sizeof(o->context)-sizeof(unsigned))return 0;
    unsigned http=(unsigned)o;
    memcpy((unsigned char *)o->context+api->fields[6],&http,sizeof http);
    api->suspend(o->queue);
    event(ctx,D_CP_LINK_BEGIN,o->session,0);
#ifdef OBSERVE_TIMER_OPEN
    __atomic_store_n(&timer_tid, gettid(), __ATOMIC_RELAXED);
    if (!quiet_ticks(ctx, o->session)) {
        static const char error[] = "S0 timer opened appearance\n";
        write(2, error, sizeof error - 1);
        return 0;
    }
    unsigned before_info = info_opens;
#endif
    void *u=dlopen("libCarPlayCoreUtils.so",0);struct guest_cf cf={0};
    cf.get=dlsym(u,"CFDictionaryGetValue");cf.copy=dlsym(u,"CFDictionaryCreateMutableCopy");cf.release=api->release;
    Cf info=load_fixture(ctx,&cf,"guest-stock.bplist"),offer=load_fixture(ctx,&cf,"guest-offer.bplist");
    if(!info||!offer)return 0;
    Cf reply=cf.copy(0,0,offer);
    if(!reply||!policy(mode,0))return 0;
    ctx->ops.info(ctx,info,o->session);ctx->ops.setup(ctx,offer,(void *)reply,o->session);
#ifdef OBSERVE_TIMER_OPEN
    if (before_info == info_opens) {
        static const char error[] = "missing /info open control\n";
        write(2, error, sizeof error - 1);
        return 0;
    }
    p[api->fields[1]] = 0;
    if (!quiet_ticks(ctx, o->session)) {
        static const char error[] = "background timer opened appearance\n";
        write(2, error, sizeof error - 1);
        return 0;
    }
    p[api->fields[1]] = 1;
    static const char ok[] = "s0_ticks=16 background_ticks=16 timer_appearance_opens=0 info_control=1\n";
    write(1, ok, sizeof ok - 1);
#endif
    if(!value(ctx,&cf,info,"vehicleStateProtocolInfo")||!value(ctx,&cf,reply,"enabledFeatures"))return 0;
    api->release(reply);api->release(offer);api->release(info);
    o->base=api->refs(o->session);
    return o->base==1;
}

static int new_owner(struct queue_api *api,const struct DCarPlayCtxV2 *ctx,struct queue_owner *o) {
    return new_owner_mode(api,ctx,o,1);
}
static int finish_owner(const struct DCarPlayCtxV2 *ctx,struct queue_api *api,struct queue_owner *o) {
    event(ctx,D_CP_LINK_TEARDOWN_IN,o->session,0);
    event(ctx,D_CP_LINK_TEARDOWN_OUT,o->context,1);
    return api->refs(o->session)==o->base;
}
static int drain_owner(struct queue_api *api,struct queue_owner *o) {
    int observed=0;
    api->resume(o->queue);
    api->drain(o->queue,&observed,drained);
    int ok=observed==1&&api->refs(o->session)==o->base;
    api->queue_release(o->queue);api->release(o->session);
    return ok;
}

static int queue_case(const struct DCarPlayCtxV2 *ctx,int expire) {
    struct queue_api a={0};struct queue_owner old={0},next={0};
    if(!queue_api(&a)||!new_owner(&a,ctx,&old))return 160;
    if(expire) {
        int prior=old.base,acquired=0,reclaimed=0;
        for(unsigned i=0;i<800;++i) {
            ctx->ops.appearance_tick(ctx,old.session);
            int refs=a.refs(old.session);
            if(refs<old.base || refs>old.base+1)return 161;
            acquired+=refs>prior;reclaimed+=refs<prior;prior=refs;
        }
        if(acquired!=3 || reclaimed!=3 || prior!=old.base)return 162;
        write(1,"expired=3 acquired=3 reclaimed=3\n",33);
    } else {
        ctx->ops.appearance_tick(ctx,old.session);
        if(a.refs(old.session)!=old.base+1)return 163;
    }
    if(!finish_owner(ctx,&a,&old))return 164;
    if(!new_owner(&a,ctx,&next))return 165;
    ctx->ops.appearance_tick(ctx,next.session);
    if(a.refs(next.session)!=next.base+1)return 166;
    if(!drain_owner(&a,&old) || a.refs(next.session)!=next.base+1)return 167;
    if(!finish_owner(ctx,&a,&next)||!drain_owner(&a,&next))return 168;
    write(1,"retired_queue_drained=1 new_hold=1 new_reclaimed=1\n",51);
    return 0;
}

static int numeric_history(void *core,const struct DCarPlayCtxV2 *ctx) {
    void *util=dlopen("libCarPlayCoreUtils.so",0);
    int (*controls)(const char *)=dlsym(util,"LogControl");
    int (*initialize)(void *,int)=dlsym(util,"_LogCategory_Initialize");
    void *category=dlsym(core,"gLogCategory_AirPlayReceiverCore");
    if(!category || !controls || !initialize)return 170;
    controls(".*:level=all,.*:output=file;path=guest-cp.log");initialize(category,50);
    struct queue_api a={0};struct queue_owner old={0},next={0};
    if(!queue_api(&a)||!new_owner(&a,ctx,&old))return 171;
    struct guest_cf cf={0};
    cf.get=dlsym(util,"CFDictionaryGetValue");cf.copy=dlsym(util,"CFDictionaryCreateMutableCopy");cf.release=a.release;
    if(!policy_input(1,0,0,-1))return 172;
    const char *files[]={"guest-stock.bplist","guest-number.bplist","guest-bool.bplist","guest-truezero.bplist",
                         "guest-falsecap.bplist","guest-negother.bplist","guest-capseven.bplist"};
    const int night[]={-1,-1,-1,0,1,0,1};
    for(unsigned i=0;i<sizeof files/sizeof files[0];++i) {
        Cf info=load_fixture(ctx,&cf,files[i]);
        if(!info)return 172;
        Cf original_default=value(ctx,&cf,info,"appearanceDefault");
        if(night[i]>=0)ctx->ops.appearance_changed(ctx,old.session,night[i]);
        ctx->ops.info(ctx,info,old.session);
        if(value(ctx,&cf,info,"appearanceDefault")!=original_default)return 172;
        cf.release(info);
    }
    ctx->ops.appearance_changed(ctx,old.session,0);
    ctx->ops.appearance_tick(ctx,old.session);
    if(a.refs(old.session)!=old.base+1)return 173;
    /* 첫 세션과 다음 슬롯의 첫 tick이 발급한 동일한 논리 티켓에 대해 독립 응답을 주입한다.
       정지한 시험 큐에는 OEM peer가 없다. 콜백 처리와 소유자 격리만 관찰한다. */
    unsigned ticket=(1u<<5)|(1u<<3);
    unsigned old_context=ticket<<1,new_context=old_context|1;
    ctx->ops.display_complete(ctx,0,0,(void*)old_context,200);
    if(!finish_owner(ctx,&a,&old)||!new_owner(&a,ctx,&next))return 174;
    /* new_owner의 기본 고정 밝기 대신 이전 세션과 동일한 자동 외관 티켓을 발급한다. */
    Cf next_info=load_fixture(ctx,&cf,"guest-stock.bplist");
    if(!next_info||!policy_input(1,0,0,0))return 174;
    ctx->ops.info(ctx,next_info,next.session);
    cf.release(next_info);
    ctx->ops.appearance_tick(ctx,next.session);
    if(a.refs(next.session)!=next.base+1)return 175;
    ctx->ops.display_complete(ctx,-6735,0,(void*)old_context,501);
    ctx->ops.display_complete(ctx,0,0,(void*)new_context,503);
    if(!drain_owner(&a,&old)||!finish_owner(ctx,&a,&next)||!drain_owner(&a,&next))return 176;
    char logs[4096];
    int fd=open("guest-cp.log",0);
    if(fd<0)return 177;
    int n=read(fd,logs,sizeof(logs)-1);close(fd);
    if(n<=0 || n==(int)sizeof(logs)-1)return 178;
    logs[n]=0;
    if(!strstr(logs,"night=-1 set=1 stock_nm=-1 stock_ad=-1")||
       !strstr(logs,"night=-1 set=1 stock_nm=11 stock_ad=52")||
       !strstr(logs,"night=-1 set=1 stock_nm=1 stock_ad=99")||
       !strstr(logs,"night=0 set=1 stock_nm=1 stock_ad=10")||
       !strstr(logs,"night=1 set=1 stock_nm=0 stock_ad=89")||
       !strstr(logs,"night=0 set=1 stock_nm=-10 stock_ad=99")||
       !strstr(logs,"night=1 set=1 stock_nm=89 stock_ad=17")||
       !strstr(logs,"target=0 mode=0 setting=1 serial=1 status=0")||
       !strstr(logs,"target=0 mode=0 setting=1 serial=1 status=-6709")||strstr(logs,"status=-6735"))return 179;
    write(1,logs,(unsigned)n);
    return 0;
}
