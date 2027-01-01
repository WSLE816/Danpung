/* V039 링커에서 등록된 콜백으로 동시 세션과 SETUP 전 능력 철회를 재생한다. */
#include "../../src/d-native/guest/cpcore.c"

extern int usleep(unsigned);
extern char *getcwd(char *, unsigned);
extern int flock(int,int);
extern int mkdir(const char *,unsigned);
extern int rmdir(const char *);
extern int chdir(const char *);
extern int rename(const char *,const char *);
extern unsigned long strtoul(const char *,char **,int);

static int display_policy(int mode,int caps,int appearance,int night,int geometry,int dock,int scale) {
    char dir[480];
    if(!getcwd(dir,sizeof dir)) return 0;
    unsigned length=strlen(dir);
    if(length>480) return 0;
    struct bytes p={24+(int)length,{'2','P','C','D',2,2,1,0,0,0,0,0,0,5,7,0}};
    p.data[5]=(unsigned char)mode;p.data[6]=(unsigned char)appearance;p.data[7]=(unsigned char)night;
    unsigned width=geometry==1?1280:1920;
    p.data[12]=(unsigned char)width;p.data[13]=(unsigned char)(width>>8);
    p.data[14]=(unsigned char)((mode?2:0)|(mode==2?4:0)|(geometry==1?1:geometry>=2?32:0));
    p.data[14]|=(unsigned char)(scale<<6);
    p.data[15]=(unsigned char)((dock<<1)|(scale>>2));
    unsigned bits=(unsigned)caps;
    for(unsigned i=0;i<4;++i) p.data[8+i]=(unsigned char)(bits>>(8*i));
    p.data[21]=255;p.data[22]=(unsigned char)length;p.data[23]=(unsigned char)(length>>8);
    memcpy(p.data+24,dir,length);
    int (*sync)(void*,void*,struct bytes*)=fn_cp[7];
    return sync(&env,&cp_class,&p)==0;
}

static int policy_input(int mode,int caps,int appearance,int night) {
    return display_policy(mode,caps,appearance,night,0,0,0);
}

static int policy(int mode,int caps) { return policy_input(mode,caps,1,0); }

static void event(const struct DCarPlayCtxV2 *ctx,unsigned kind,void *session,int value) {
    struct DCarPlayLinkEventV2 e={kind,{(unsigned)session,(unsigned)value}};
    ctx->ops.link_event(ctx,&e);
}

static int snapshot(const char *path,const char *gen,const char *cause,const char *code) {
    for(unsigned i=0;i<100;++i) {
        int fd=open(path,0);
        if(fd>=0) {
            char row[768];
            int n=read(fd,row,sizeof(row)-1);
            close(fd);
            if(n>0 && row[n-1]=='\n') {
                row[n]=0;
                if(strstr(row,gen) && strstr(row,cause) && strstr(row,code)) return 1;
            }
        }
        usleep(30000);
    }
    return 0;
}

static int no_current(void) {
    usleep(350000); /* 워커가 최소 세 번 기회를 가진 뒤 확인. 심볼릭 링크를 따라가지 않는다. */
    int fd=open("danpung-cpc.link",04000|0100000);
    if(fd<0)return 1;
    close(fd);return 0;
}

static unsigned long mapped_page(void) {
    const char *name="/danpung-screen.state";
    static char maps[65536];
    int fd=open("/proc/self/maps",0),used=0;
    if(fd<0)return 0;
    while(used+1<(int)sizeof maps) {
        int n=read(fd,maps+used,sizeof maps-used-1);
        if(n<=0)break;
        used+=n;
    }
    close(fd);maps[used]=0;
    char *line=strstr(maps,name);
    if(!line)return 0;
    while(line>maps && line[-1]!='\n')--line;
    return strtoul(line,0,16);
}

static int write_page(const char *path,unsigned cookie) {
    unsigned row[8]={0x44505331,cookie};
    int fd=open(path,1|0100|0200,0600);
    if(fd<0)return 0;
    int ok=write(fd,row,sizeof row)==sizeof row;
    close(fd);return ok;
}

static int page_offers(const struct DCarPlayCtxV2 *ctx,void *session) {
    const char *name="danpung-screen.state";
    if(!write_page(name,1))return 0;
    event(ctx,D_CP_LINK_OFFER,session,0);
    unsigned long first=mapped_page();
    event(ctx,D_CP_LINK_OFFER,session,0);
    if(!first || mapped_page()!=first)return 0;
    if(!write_page("replacement.page",2) || rename("replacement.page",name))return 0;
    event(ctx,D_CP_LINK_OFFER,session,0);
    unsigned long second=mapped_page();
    unsigned row[8]={0};
    int fd=open(name,0);
    if(fd<0)return 0;
    int ok=read(fd,row,sizeof row)==sizeof row && row[1]==2 && row[4]>=3 && row[3]==row[7];
    close(fd);
    return second!=0 && second!=first && ok;
}

static int overlap(void *core,const struct DCarPlayCtxV2 *ctx,int stale) {
    typedef struct {void *server;int transport;void *peer;unsigned reserved[50];} Params;
    int (*server_create)(void **)=dlsym(core,"AirPlayReceiverServerCreate");
    int (*session_create)(void **,Params*)=dlsym(core,"AirPlayReceiverSessionCreate");
    void (*release)(void *)=dlsym(dlopen("libCarPlayCoreUtils.so",0),"CFRelease");
    unsigned char loop[128]={2,0,0,0,127,0,0,1};
    void *server=0,*one=0,*two=0;
    if(!server_create||!session_create||!release||!policy(2,0)) return 110;
    if(server_create(&server)||!server)return 111;
    Params p={server,2,loop,{0}};
    // 별도 열린 디렉터리 FD가 배타 잠금을 계속 쥔 채로 OEM 생성과 BEGIN이 모두 돌아와야 한다.
    int locked=open(".",0);
    if(locked<0||flock(locked,2))return 112;
    if(session_create(&one,&p)||!one)return 112;
    event(ctx,D_CP_LINK_BEGIN,one,0);
    close(locked);
    if(!stale && !page_offers(ctx,one))return 112;
    event(ctx,D_CP_LINK_LP,one,1);
    if(!no_current())return 113;
    if(stale) {
        event(ctx,D_CP_LINK_DISCONNECT,one,-3);
        if(!snapshot("danpung-cpc.link","\ngen=1\n","\nlp_neg=1\n","\nreal_end_err=-3\n"))return 113;
        event(ctx,D_CP_LINK_FINAL,one,0);
        release(one);release(server);return 0;
    }
    if(session_create(&two,&p)||!two||one==two)return 114;
    event(ctx,D_CP_LINK_BEGIN,two,0);
    if(!no_current())return 115;
    event(ctx,D_CP_LINK_DISCONNECT,one,-20);
    if(!snapshot("danpung-cpc.link.prev","\ngen=1\n","\nlp_neg=1\n","\nreal_end_err=-20\n")||!no_current())return 116;
    event(ctx,D_CP_LINK_DISCONNECT,two,-71);
    if(!snapshot("danpung-cpc.link.prev","\ngen=1\n","\nreal_end=1\n","\nreal_end_err=-20\n"))return 117;
    if(!snapshot("danpung-cpc.link","\ngen=2\n","\nreal_end=1\n","\nreal_end_err=-71\n"))return 118;
    event(ctx,D_CP_LINK_FINAL,one,0);
    event(ctx,D_CP_LINK_FINAL,two,0);
    void *idle=0;
    locked=open(".",0);
    if(locked<0||flock(locked,2))return 119;
    int broken=open("danpung-cpc.link.prev",1|01000);
    if(broken<0||write(broken,"invalid",7)!=7)return 119;
    close(broken);
    if(session_create(&idle,&p)||!idle)return 119;
    event(ctx,D_CP_LINK_BEGIN,idle,0);
    close(locked);
    if(!no_current()||!snapshot("danpung-cpc.link.prev","\ngen=2\n","\nreal_end=1\n","\nreal_end_err=-71\n"))return 119;
    event(ctx,D_CP_LINK_LP,idle,1);
    event(ctx,D_CP_LINK_FINAL,idle,0);
    if(!no_current())return 119;
    event(ctx,D_CP_LINK_BEGIN,idle,0);event(ctx,D_CP_LINK_FINAL,idle,0);
    if(!no_current()||!snapshot("danpung-cpc.link.prev","\ngen=2\n","\nreal_end=1\n","\nreal_end_err=-71\n"))return 119;
    // 기존 겹침 시험의 최종 .prev(gen=2)를 보존하고 저장 장애는 별도 디렉터리에서 확인한다.
    if(mkdir("storage-check",0700)||chdir("storage-check")||!policy(2,0))return 119;
    event(ctx,D_CP_LINK_BEGIN,idle,0);
    event(ctx,D_CP_LINK_DISCONNECT,idle,-76);
    if(!snapshot("danpung-cpc.link","\ngen=5\n","\nreal_end=1\n","\nreal_end_err=-76\n"))return 119;
    event(ctx,D_CP_LINK_FINAL,idle,0);
    locked=open(".",0);
    if(locked<0||flock(locked,2)||mkdir("danpung-cpc.link.prev",0700))return 119;
    event(ctx,D_CP_LINK_BEGIN,idle,0);
    event(ctx,D_CP_LINK_DISCONNECT,idle,-77);
    close(locked);
    if(!snapshot("danpung-cpc.link","\ngen=6\n","\nreal_end=1\n","\nreal_end_err=-77\n"))return 119;
    event(ctx,D_CP_LINK_FINAL,idle,0);
    locked=open(".",0);
    if(locked<0||flock(locked,2)||rmdir("danpung-cpc.link.prev"))return 119;
    event(ctx,D_CP_LINK_BEGIN,idle,0);
    // 실제 파일 잠금을 유지하며 급속 재연결 전에 유휴 진입과 제어 요청을 같은 세대에 남긴다.
    // ARM 파서의 네트워크 요청 객체에서 읽는 두 필드만 넣고 URL·본문은 만들지 않는다.
    unsigned request[286]={0};
    request[284]=(unsigned)"RTSP/1.0";
    request[285]=8;
    event(ctx,D_CP_LINK_KA_IDLE,idle,0);
    event(ctx,D_CP_LINK_RTSP,idle,(int)request);
    event(ctx,D_CP_LINK_DISCONNECT,idle,-78);
    event(ctx,D_CP_LINK_FINAL,idle,0);
    event(ctx,D_CP_LINK_BEGIN,idle,0);event(ctx,D_CP_LINK_FINAL,idle,0);
    event(ctx,D_CP_LINK_BEGIN,idle,0);
    close(locked);
    if(!no_current()||!snapshot("danpung-cpc.link.prev","\ngen=7\n","\nreal_end=1\n","\nreal_end_err=-78\n"))return 119;
    event(ctx,D_CP_LINK_FINAL,idle,0);
    release(idle);release(one);release(two);release(server);
    return 0;
}

/* The real Bionic semaphore and the candidate's registered JNI entry point. */
static int panel(int op,int generation) {
    int (*signal)(void*,void*,int,int)=fn_cp[16];
    return signal(&env,&cp_class,op,generation);
}
static void *panel_wait(void *unused) {
    (void)unused;
    return (void *)(unsigned)panel(1,0);
}

static int nav_level(int gen,int flags,int write,long long value,long long iid) {
    int (*vehicle)(void*,void*,int,int,int,int,void*,long long,long long)=fn_cp[21];
    return vehicle(&env,&cp_class,138,gen,flags,write,0,value,iid);
}

static void gain_get(void *e,struct bytes *a,int start,int n,int *out) {
    (void)e;
    if(start!=0 || n!=3 || a->length!=3){exception=1;return;}
    memcpy(out,a->data,12);
}
static void gain_set(void *e,struct bytes *a,int start,int n,const int *in) {
    (void)e;
    if(start!=0 || n!=3 || a->length!=3){exception=1;return;}
    memcpy(a->data,in,12);
}
static int gain_event(int gen,int write,int level) {
    struct bytes state={3,{0}};
    slots[203]=gain_get;slots[211]=gain_set;
    int (*vehicle)(void*,void*,int,int,int,int,void*,long long,long long)=fn_cp[21];
    return vehicle(&env,&cp_class,141,write,level,gen,&state,8000,0);
}

static unsigned old_stream[80], old_pool[(1504+72)/4];
static int nav_pcm(const struct DCarPlayCtxV2 *ctx,int type,int pos,int neg) {
    unsigned local[80]={0},pool[(1504+72)/4]={0};
    /* Negative ids exercise a queue retained across a rapid reconnect. */
    unsigned *stream=type<0 ? old_stream : local,*q=stream+10;
    if(type!=-2) {
        stream[1]=type<0 ? 101 : type;
        q[2]=(unsigned)(q+1);q[4]=(unsigned)(q+3);q[6]=(unsigned)(q+5);
        q[8]=(unsigned)(type<0 ? old_pool : pool);q[15]=1;q[17]=48000;q[18]=0x6f707573;
        q[23]=1;q[31]=2;q[41]=120;
        ctx->ops.nav_initialized(ctx,stream);
    }
    short in[2]={10000,-10000},out[2]={0};
    void *dst=ctx->ops.nav_copy(ctx,out,in,sizeof in,q);
    return dst==out && in[0]==10000 && in[1]==-10000 && out[0]==pos && out[1]==neg;
}

/* Use the registered ARM entry and the actual DNAV memcpy hook. No vehicle
   command or shared volume group may be needed for this local control. */
static int nav_level_test(const struct DCarPlayCtxV2 *ctx,int run,int gen,int restored) {
    /* A saved preference applies to the next negotiated S2 session only.
       The previous stream and the music channel keep their own gains. */
    if(run==1 || (restored && run==0)) {
        if(!nav_pcm(ctx,101,2511,-2512) || !nav_pcm(ctx,100,10000,-10000))return 241;
    } else if(!nav_pcm(ctx,101,10000,-10000))return 231;
    if(run>=2)return nav_level(gen,127,1,50,2311)<0 ? 0 : 232;
    if(nav_level(gen,15,0,0,2311)!=((run==1 || restored)?25:100))return 233;
    if(gain_event(gen,0,(run==1 || restored)?25:100)!=((run==1 || restored)?5:1))return 243;
    if(gain_event(gen-1,0,100)!=1)return 244;
    /* A non-file at the temporary location refuses a write. The mixer
       still works, and a repeated gesture must retry persistence. */
    if(mkdir(".danpung-nav.level.tmp",0700)!=0)return 245;
    if(nav_level(gen,127,1,50,2311)!=50 || gain_event(gen,1,50)!=15)return 246;
    if(!nav_pcm(ctx,101,5000,-5000) || rmdir(".danpung-nav.level.tmp")!=0)return 247;
    if(nav_level(gen,127,1,50,2311)!=50 || nav_level(gen,127,0,0,2311)!=50)return 234;
    if(gain_event(gen,1,50)!=11)return 248;
    if(nav_level(gen-1,127,1,90,2311)>=0 || nav_level(gen+1,127,1,90,2311)>=0 ||
       nav_level(gen,15,1,90,2311)>=0 || nav_level(gen,127,1,90,2317)>=0 ||
       nav_level(gen,127,1,101,2311)>=0 || nav_level(gen,127,1,-1,2311)>=0)return 235;
    if(!nav_pcm(ctx,101,5000,-5000) || !nav_pcm(ctx,100,10000,-10000))return 236;
    if(run==0 && !nav_pcm(ctx,-1,5000,-5000))return 239;
    if(run==1 && !nav_pcm(ctx,-2,10000,-10000))return 240;
    if(nav_level(gen,127,1,0,2311)!=25 || !nav_pcm(ctx,101,2511,-2512))return 237;
    int fd=open("danpung-nav.level",0);
    unsigned char stored[5];
    if(fd<0 || read(fd,stored,sizeof stored)!=4 || stored[0]!='N' || stored[1]!=1 ||
       stored[2]!=25 || stored[3]!=(25^255))return 242;
    close(fd);
    return 0;
}

static int panel_events(const struct DCarPlayCtxV2 *ctx,int restored) {
    void *util=dlopen("libCarPlayCoreUtils.so",0), *libc=dlopen("libc.so",0);
    if(!util||!libc||!write_page("danpung-screen.state",7)) return 201;
    int (*spawn)(unsigned*,const void*,void*(*)(void*),void*)=dlsym(libc,"pthread_create");
    int (*join)(unsigned,void**)=dlsym(libc,"pthread_join");
    struct guest_cf cf={0};
    cf.get=dlsym(util,"CFDictionaryGetValue");cf.copy=dlsym(util,"CFDictionaryCreateMutableCopy");
    cf.release=dlsym(util,"CFRelease");
    if(!spawn||!join||!cf.get||!cf.copy||!cf.release)return 202;
    unsigned thread;
    void *woke=0;
    if(panel(0,0)!=0||spawn(&thread,0,panel_wait,0))return 203;
    /* QUIET becomes false when the reader arms, before a permit exists. */
    for(int i=0;i<500 && panel(4,0);++i)usleep(1000);
    if(panel(4,0)||panel(2,0)||join(thread,&woke)||(unsigned)woke!=1)return 204;
    for(int i=0;i<300;++i) if(panel(2,0))return 205;
    if(panel(5,0)!=1||panel(1,0)!=1||panel(0,0)!=0||panel(4,0)!=1||panel(5,0))return 206;
    /* Both completion orders, then revoked, split, S1 and wired. No actual
       phone or private frame contents are required for this transport fixture. */
    for(int run=0;run<6;++run) {
        int gen=run+1;
        unsigned session[512]={0},screen[20]={0};
        session[128/4]=2;
        session[0x3e4/4]=run==5 ? 0 : 1;
        screen[56/4]=4;
        if(!policy(run==4 ? 1 : 2,0)) return 207;
        event(ctx,D_CP_LINK_BEGIN,session,0);
        event(ctx,D_CP_LINK_OFFER,session,0);
        event(ctx,D_CP_LINK_BIND,session,(int)screen);
        Cf info=load_fixture(ctx,&cf,run==3 ? "guest-compact.bplist" : "guest-stock.bplist");
        Cf offer=load_fixture(ctx,&cf,"guest-offer.bplist");
        if(!info||!offer)return 208;
        Cf reply=cf.copy(0,0,offer);
        if(!reply)return 209;
        panel(0,0);
        if(run==0)ctx->ops.info(ctx,info,session);
        else ctx->ops.setup(ctx,offer,(void*)reply,session);
        if(panel(3,gen)!=0 || panel(0,0)!=2) return 210;
        /* No grant exists after SETUP alone. A policy downgrade then has
           nothing to restore and must not schedule an owner query. */
        if(run==2 && (!policy(2,-1)||panel(0,0)!=0))return 211;
        if(run==0)ctx->ops.setup(ctx,offer,(void*)reply,session);
        else ctx->ops.info(ctx,info,session);
        if(panel(3,gen)!=0 || panel(0,0)!=(run<2 ? 3 : 2)) return 212;
        event(ctx,D_CP_LINK_FRAME,screen,-1);
        if(nav_level(gen,127,1,50,2311)>=0)return 230;
        /* Decoder setup, empty and unrelated frames are not a first picture. */
        screen[60/4]=1;
        event(ctx,D_CP_LINK_FRAME,screen,0);
        screen[60/4]=0;
        screen[56/4]=0;
        event(ctx,D_CP_LINK_FRAME,screen,0);
        screen[56/4]=4;
        unsigned other_display[20]={0};
        other_display[56/4]=4;
        event(ctx,D_CP_LINK_FRAME,other_display,0);
        if(panel(0,0)!=0 || panel(3,gen))return 213;
        for(int i=0;i<128;++i)event(ctx,D_CP_LINK_FRAME,screen,0);
        if(panel(0,0)!=1 || panel(3,gen)!=(run<2) || panel(3,gen-1) || panel(3,gen+1))return 214+run;
        for(int i=0;i<256;++i)event(ctx,D_CP_LINK_FRAME,screen,0);
        if(panel(0,0)!=0)return 220;
        int nav_result=nav_level_test(ctx,run,gen,restored);
        if(nav_result)return nav_result;
        if(run==0 && (!policy(2,-1)||!panel(0,0)||panel(3,gen)))return 221;
        if(run==1) {
            ctx->ops.setup(ctx,offer,(void*)reply,session);
            if(panel(0,0)!=2 || !panel(3,gen))return 224;
            if(rename("danpung-screen.state","retired.page"))return 225;
            event(ctx,D_CP_LINK_OFFER,session,0);
            if(!write_page("danpung-screen.state",8))return 226;
        } else event(ctx,D_CP_LINK_RESULT,session,-6722);
        if(panel(0,0)!=1||panel(3,gen))return 222;
        event(ctx,D_CP_LINK_FINAL,session,0);
        if(panel(3,gen))return 223;
        if(nav_level(gen,127,1,50,2311)>=0 || !nav_pcm(ctx,101,10000,-10000))return 238;
        cf.release(reply);cf.release(info);cf.release(offer);
    }
    return 0;
}

static int revoked(const struct DCarPlayCtxV2 *ctx) {
    void *util=dlopen("libCarPlayCoreUtils.so",0);
    if(!util) return 120;
    struct guest_cf cf={0};
    cf.get=dlsym(util,"CFDictionaryGetValue");cf.copy=dlsym(util,"CFDictionaryCreateMutableCopy");
    cf.release=dlsym(util,"CFRelease");
    if(!cf.get||!cf.copy||!cf.release)return 121;
    Cf info=load_fixture(ctx,&cf,"guest-stock.bplist");
    Cf offer=load_fixture(ctx,&cf,"guest-offer.bplist");
    if(!info||!offer)return 122;
    Cf reply=cf.copy(0,0,offer);
    const void *session[512];
    for(unsigned i=0;i<512;++i) session[i]=session;
    if(!reply||!policy(2,0))return 123;
    ctx->ops.info(ctx,info,session);
    if(!value(ctx,&cf,info,"vehicleStateProtocolInfo"))return 124;
    if(!policy(2,-1))return 125;
    ctx->ops.setup(ctx,offer,(void*)reply,session);
    if(value(ctx,&cf,reply,"enabledFeatures"))return 126;
    Cf fresh=load_fixture(ctx,&cf,"guest-stock.bplist");
    if(!fresh||!policy(2,0))return 127;
    ctx->ops.info(ctx,fresh,session);
    ctx->ops.setup(ctx,offer,(void*)reply,session);
    if(value(ctx,&cf,fresh,"vehicleStateProtocolInfo")||value(ctx,&cf,reply,"enabledFeatures"))return 128;
    event(ctx,D_CP_LINK_TIMER_END,session,0);
    cf.release(fresh);cf.release(reply);cf.release(offer);cf.release(info);
    return 0;
}

static int split_geometry(const struct DCarPlayCtxV2 *ctx) {
    void *util=dlopen("libCarPlayCoreUtils.so",0);
    if(!util)return 130;
    struct guest_cf cf={dlsym(util,"CFDictionaryGetValue"),dlsym(util,"CFArrayGetValueAtIndex"),
        dlsym(util,"CFArrayGetCount"),dlsym(util,"CFDictionaryCreateMutableCopy"),dlsym(util,"CFRelease"),
        dlsym(util,"CFGetRetainCount"),dlsym(util,"CFEqual"),dlsym(util,"CFDictionaryGetInt64")};
    if(!cf.get||!cf.at||!cf.count||!cf.copy||!cf.release||!cf.equal||!cf.integer)return 131;
    for(int mode=1;mode<=2;++mode) {
        Cf info=load_fixture(ctx,&cf,"guest-split.bplist");
        if(!info||!policy(mode,0))return 132;
        Cf old=value(ctx,&cf,info,"displays");
        if(!old||cf.count(old)!=1)return 133;
        Cf area=value(ctx,&cf,cf.at(old,0),"viewArea");
        if(!area)return 134;
        Cf (*retain)(Cf)=dlsym(util,"CFRetain");
        if(!retain)return 135;
        retain(area);
        const void *session[512];
        for(unsigned i=0;i<512;++i)session[i]=session;
        ctx->ops.info(ctx,info,session);
        Cf displays=value(ctx,&cf,info,"displays"),panels=value(ctx,&cf,info,"displayPanels");
        /* A stale wide policy must not synthesize panels for a narrow /info. */
        if(!displays||panels||cf.count(displays)!=1||value(ctx,&cf,info,"vehicleStateProtocolInfo"))return 136;
        Cf main=cf.at(displays,0),new_area=value(ctx,&cf,main,"viewArea");
        if(!new_area||!cf.equal(area,new_area)||numeric(ctx,&cf,main,"widthPixels")!=960||
           numeric(ctx,&cf,main,"heightPixels")!=720)return 137;
        if(numeric(ctx,&cf,main,"widthPhysical")!=213||numeric(ctx,&cf,main,"heightPhysical")!=119)return 138;
        Cf offer=load_fixture(ctx,&cf,"guest-offer.bplist");
        if(!offer||!policy(mode,0))return 139;
        Cf reply=cf.copy(0,0,offer);
        if(!reply)return 140;
        ctx->ops.setup(ctx,offer,(void *)reply,session);
        if(value(ctx,&cf,reply,"enabledFeatures"))return 141;
        cf.release(offer);cf.release(reply);
        event(ctx,D_CP_LINK_TIMER_END,session,0);
        cf.release(area);cf.release(info);
    }
    return 0;
}

static int session_layout(const struct DCarPlayCtxV2 *ctx) {
    void *util=dlopen("libCarPlayCoreUtils.so",0);
    if(!util)return 180;
    struct guest_cf cf={0};
    cf.get=dlsym(util,"CFDictionaryGetValue");cf.copy=dlsym(util,"CFDictionaryCreateMutableCopy");
    cf.release=dlsym(util,"CFRelease");cf.equal=dlsym(util,"CFEqual");
    if(!cf.get||!cf.copy||!cf.release||!cf.equal)return 181;
    const void *owner[2][512];
    for(unsigned i=0;i<512;++i) { owner[0][i]=owner[0];owner[1][i]=owner[1]; }
    Cf info[3]={0},cat[3]={0};
    Cf offer=load_fixture(ctx,&cf,"guest-offer.bplist");if(!offer)return 182;
    for(unsigned run=0;run<3;++run) {
        const void **session=owner[run==2?1:0];
        if(!policy(2,run==0?0x1fffffff:0))return 183;
        info[run]=load_fixture(ctx,&cf,"guest-stock.bplist");
        Cf reply=cf.copy(0,0,offer);
        if(!info[run]||!reply)return 184;
        ctx->ops.info(ctx,info[run],session);
        ctx->ops.setup(ctx,offer,(void*)reply,session);
        cat[run]=value(ctx,&cf,info[run],"vehicleStateProtocolInfo");
        if(!cat[run]||!value(ctx,&cf,reply,"enabledFeatures"))return 185;
        cf.release(reply);
    }
    if(!cf.equal(cat[0],cat[1])||cf.equal(cat[1],cat[2]))return 186;
    for(unsigned i=0;i<3;++i) cf.release(info[i]);
    for(unsigned i=0;i<2;++i) event(ctx,D_CP_LINK_TIMER_END,owner[i],0);
    cf.release(offer);
    int (*take)(void*,void*,int,struct bytes*)=fn_cp[8];
    struct bytes out={64,{0}},wrong={63,{0}};
    if(take(&env,&cp_class,4,&out)!=0||take(&env,&cp_class,5,&out)!=0||
       take(&env,&cp_class,4,&wrong)!=-1||take(&env,&cp_class,6,&out)!=-1)return 187;
    return 0;
}

#include "carplay_queue_guest.inc"

/* 수신기가 승인한 SETUP 목록과 동일한 세션에서 생성한 /info 오버레이를 직접 대조한다. */
static int view_areas(const struct DCarPlayCtxV2 *ctx) {
    void *lib=dlopen("libCarPlayCoreUtils.so",0);
    if(!lib)return 191;
    struct guest_cf cf={dlsym(lib,"CFDictionaryGetValue"),dlsym(lib,"CFArrayGetValueAtIndex"),
        dlsym(lib,"CFArrayGetCount"),dlsym(lib,"CFDictionaryCreateMutableCopy"),dlsym(lib,"CFRelease"),
        0,dlsym(lib,"CFEqual"),dlsym(lib,"CFDictionaryGetInt64")};
    if(!cf.get||!cf.at||!cf.count||!cf.copy||!cf.release||!cf.equal||!cf.integer)return 192;
    Cf feature=key(ctx,"viewAreas");
    int mismatches=0;
    const char *fixture[] = {"guest-wide.bplist", "guest-compact.bplist", "guest-crop.bplist", "guest-narrow.bplist"};
    /* Both orders, four geometries, three modes, three docks, five scales. */
    for(int scale=0;scale<=4;++scale)
    for(int setup_first=0;setup_first<=1;++setup_first)
    for(int geometry=0;geometry<4;++geometry)for(int mode=0;mode<=2;++mode)for(int dock=0;dock<=2;++dock) {
        int compact=geometry==1, effective=geometry?0:mode;
        const void *session[512];
        for(unsigned i=0;i<512;++i)session[i]=session;
        if(!display_policy(mode,0,0,0,geometry,dock,scale))return 193;
        Cf info=load_fixture(ctx,&cf,fixture[geometry]);
        Cf offer=load_fixture(ctx,&cf,"guest-offer.bplist");
        if(!feature||!info||!offer)return 194;
        Cf reply=cf.copy(0,0,offer);
        if(!reply)return 195;
        if(setup_first)ctx->ops.setup(ctx,offer,(void *)reply,session);
        ctx->ops.info(ctx,info,session);
        if(!setup_first)ctx->ops.setup(ctx,offer,(void *)reply,session);
        Cf displays=value(ctx,&cf,info,"displays"),enabled=value(ctx,&cf,reply,"enabledFeatures");
        if(!displays||cf.count(displays)<1||(!enabled&&effective))return 196;
        Cf areas=value(ctx,&cf,cf.at(displays,0),"viewAreas");
        int approved=0;
        for(int i=0;enabled&&i<cf.count(enabled);++i)approved+=!!cf.equal(feature,cf.at(enabled,i));
        int expected=(scale!=0 || dock!=0 || effective!=0);
        if(!!value(ctx,&cf,info,"vehicleStateProtocolInfo")!=!!effective ||
           (enabled?cf.count(enabled):0)!=(effective==2?4:effective==1?2:expected))return 208;
        if(approved!=expected || !!areas!=expected){
            char message[100];
            int (*format)(char *,unsigned,const char *,...)=dlsym(dlopen("libc.so",0),"snprintf");
            if(format){
                int n=format(message,sizeof message,"cp37 geom=%d mode=%d dock=%d scale=%d setup=%d info=%d expected=%d\n",
                             geometry,mode,dock,scale,approved,!!areas,expected);
                if(n>0 && n<(int)sizeof message)write(2,message,(unsigned)n);
            }
            ++mismatches;
        }
        int edge=(effective==2 || dock==2 || (!effective && !dock && scale))?2:1;
        if(areas && (cf.count(areas)!=1 || numeric(ctx,&cf,cf.at(areas,0),"viewAreaStatusBarEdge")!=edge))return 198;
        Cf main=cf.at(displays,0);
        if(numeric(ctx,&cf,main,"widthPixels")!=((compact||geometry==3)?1280:1920))return 201;
        if(effective==2) {
            Cf panels=value(ctx,&cf,info,"displayPanels");
            if(!panels || cf.count(panels)!=2 || cf.count(displays)!=2)return 203;
            Cf cluster=cf.at(displays,1),panel=cf.at(panels,1);
            int width=1920,physical=292;
            if(numeric(ctx,&cf,cluster,"widthPixels")!=width ||
               numeric(ctx,&cf,panel,"widthPixels")!=width ||
               numeric(ctx,&cf,cluster,"widthPhysical")!=physical ||
               numeric(ctx,&cf,panel,"widthPhysical")!=physical ||
               numeric(ctx,&cf,cluster,"heightPixels")!=720 ||
               numeric(ctx,&cf,panel,"heightPixels")!=720)return 204;
        } else if(cf.count(displays)!=1)return 207;
        if(!effective) {
            if(value(ctx,&cf,info,"displayPanels"))return 209;
            if(geometry==3) {
                Cf hid=value(ctx,&cf,info,"hidDevices"),id=value(ctx,&cf,main,"uuid");
                if(!hid || !id || cf.count(hid)!=2 || !cf.equal(id,key(ctx,"Exam_Main")))return 205;
                Cf touch=value(ctx,&cf,cf.at(hid,0),"displayUUID");
                Cf other=value(ctx,&cf,cf.at(hid,1),"displayUUID");
                if(!touch || !other || !cf.equal(touch,id) ||
                   !cf.equal(other,key(ctx,"OtherScreen")))return 206;
            }
        }
        if(areas && geometry>=2) {
            Cf active=cf.at(areas,0),safe=value(ctx,&cf,active,"safeArea");
            if(!safe || numeric(ctx,&cf,active,"widthPixels")!=1280 ||
               numeric(ctx,&cf,active,"heightPixels")!=720 ||
               numeric(ctx,&cf,active,"originXPixels")!=(geometry==2?640:0) ||
               numeric(ctx,&cf,safe,"widthPixels")!=(geometry==2?1260:1280) ||
               numeric(ctx,&cf,safe,"originXPixels")!=(geometry==2?10:0))return 202;
        }
        event(ctx,D_CP_LINK_TIMER_END,session,0);
        cf.release(reply);cf.release(offer);cf.release(info);
    }
    cf.release(feature);
    return mismatches?197:0;
}

#ifdef ZOOM_TEST
static int zoom_on;
static int developer;
int __system_property_get(const char *key,char *value) {
    const char *s="";
    if (!strcmp(key,"sys.danpung.diag"))s=developer?"1":"0";
    if (!strcmp(key,"sys.danpung.lab"))s=zoom_on?"10":"0";
    int n=strlen(s);
    memcpy(value,s,n+1);
    return n;
}

static int map_step(int step) {
    int (*vehicle)(void*,void*,int,int,int,int,void*,long long,long long)=fn_cp[21];
    return vehicle(&env,&cp_class,139,step,0,0,0,0,0);
}
/* Local CF test session. There is no phone and no network peer. Check the
   actual registered entry, session queue and time gates before submission. */
static int zoom_queue(void *core,const struct DCarPlayCtxV2 *ctx) {
    void *u=dlopen("libCarPlayCoreUtils.so",0);
    int (*controls)(const char*)=dlsym(u,"LogControl");
    int (*init)(void*,int)=dlsym(u,"_LogCategory_Initialize");
    void *category=dlsym(core,"gLogCategory_AirPlayReceiverCore");
    struct queue_api a={0};struct queue_owner o={0};
    if(!controls||!init||!category||!write_page("danpung-screen.state",93)||!queue_api(&a))return 170;
    if(!new_owner_mode(&a,ctx,&o,2))return 171;
    controls(".*:level=all,.*:output=file;path=map.log");init(category,50);
    unsigned screen[20]={0};
    screen[56/4]=4;
    event(ctx,D_CP_LINK_OFFER,o.session,0);
    event(ctx,D_CP_LINK_BIND,o.session,(int)screen);
    zoom_on=developer=1;
    if(map_step(1)>0)return 172;
    event(ctx,D_CP_LINK_FRAME,screen,0);
    developer=0;
    if(map_step(1)>0)return 173;
    developer=1;zoom_on=0;
    if(map_step(-1)>0)return 174;
    zoom_on=1;
    if(map_step(0)>0||map_step(2)>0)return 175;
    int barrier=0;
    for(int i=0;i<4;i++){
        if(map_step(i&1?-1:1)!=1)return 176+i;
        if(map_step(1)!=2)return 180;
        ctx->ops.appearance_tick(ctx,o.session);
        if(a.refs(o.session)!=o.base+1)return 181;
        if(i==0)zoom_on=0;
        if(i==1)usleep(540000);
        a.resume(o.queue);a.drain(o.queue,&barrier,drained);a.suspend(o.queue);
        if(barrier!=i+1||a.refs(o.session)!=o.base)return 182;
        zoom_on=1;
    }
    if(map_step(1)!=1)return 183;
    ctx->ops.appearance_tick(ctx,o.session);
    if(!finish_owner(ctx,&a,&o)||map_step(1)>0 || !drain_owner(&a,&o))return 184;
    return 0;
}
#endif

int guest_main(int argc,const char **argv) {
    if(argc!=2)return 109;
    want_cp=1;
    void *core=dlopen("libCarPlayCore.so",0);
    if(!core||!load())return 40;
    int (*bind)(void*,void*)=fn_cp[5];
    const void *table=0;
    if(bind(&env,&cp_class)!=0)return 44;
    struct anchor *a=anchor_of(core,"AirPlayCopyServerInfo",1,&table);
    if(!bound(a,table,sizeof(struct DCarPlayOpsV2)))return 45;
#ifdef ZOOM_TEST
    if(!strcmp(argv[1],"arm-zoom"))return zoom_queue(core,a->ctx);
#endif
    if(!strcmp(argv[1],"cp37-view-areas"))return view_areas(a->ctx);
    if(!strcmp(argv[1],"arm-queue-stale"))return queue_case(a->ctx,0);
    if(!strcmp(argv[1],"arm-queue-expiry"))return queue_case(a->ctx,1);
    if(!strcmp(argv[1],"arm-f08-numeric"))return numeric_history(core,a->ctx);
    if(!strcmp(argv[1],"arm-layout-latch"))return session_layout(a->ctx);
    if(!strcmp(argv[1],"arm-panel-events"))return panel_events(a->ctx,0);
    if(!strcmp(argv[1],"arm-panel-restore"))return panel_events(a->ctx,1);
    if(!strcmp(argv[1],"arm-overlap"))return overlap(core,a->ctx,0);
    if(!strcmp(argv[1],"arm-stale-leaf"))return overlap(core,a->ctx,1);
    if(!strcmp(argv[1],"arm-caps-revoked"))return revoked(a->ctx);
    if(!strcmp(argv[1],"arm-ax1-geometry"))return split_geometry(a->ctx);
    return 109;
}
