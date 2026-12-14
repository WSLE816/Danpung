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

static int display_policy(int mode,int caps,int appearance,int night,int compact,int dock) {
    char dir[480];
    if(!getcwd(dir,sizeof dir)) return 0;
    unsigned length=strlen(dir);
    if(length>480) return 0;
    struct bytes p={24+(int)length,{'2','P','C','D',2,2,1,0,0,0,0,0,0,5,7,0}};
    p.data[5]=(unsigned char)mode;p.data[6]=(unsigned char)appearance;p.data[7]=(unsigned char)night;
    unsigned width=compact?1280:1920;
    p.data[12]=(unsigned char)width;p.data[13]=(unsigned char)(width>>8);
    p.data[14]=(unsigned char)((mode?2:0)|(mode==2?4:0)|compact);
    p.data[15]=(unsigned char)(dock<<1);
    unsigned bits=(unsigned)caps;
    for(unsigned i=0;i<4;++i) p.data[8+i]=(unsigned char)(bits>>(8*i));
    p.data[21]=255;p.data[22]=(unsigned char)length;p.data[23]=(unsigned char)(length>>8);
    memcpy(p.data+24,dir,length);
    int (*sync)(void*,void*,struct bytes*)=fn_cp[7];
    return sync(&env,&cp_class,&p)==0;
}

static int policy_input(int mode,int caps,int appearance,int night) {
    return display_policy(mode,caps,appearance,night,1,0);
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
        if(!displays||!panels||cf.count(displays)<1||cf.count(panels)<1)return 136;
        Cf main=cf.at(displays,0),panel=cf.at(panels,0),new_area=value(ctx,&cf,main,"viewArea");
        if(!new_area||!cf.equal(area,new_area)||numeric(ctx,&cf,main,"widthPixels")!=960||
           numeric(ctx,&cf,main,"heightPixels")!=720)return 137;
        if(numeric(ctx,&cf,main,"widthPhysical")!=160||numeric(ctx,&cf,main,"heightPhysical")!=120||
           numeric(ctx,&cf,panel,"widthPhysical")!=160||numeric(ctx,&cf,panel,"heightPhysical")!=120)return 138;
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
    for(int compact=0;compact<2;++compact)for(int mode=0;mode<=2;++mode)for(int dock=0;dock<=2;++dock) {
        const void *session[512];
        for(unsigned i=0;i<512;++i)session[i]=session;
        if(!display_policy(mode,0,0,0,compact,dock))return 193;
        Cf info=load_fixture(ctx,&cf,compact?"guest-stock.bplist":"guest-wide.bplist");
        Cf offer=load_fixture(ctx,&cf,"guest-offer.bplist");
        if(!feature||!info||!offer)return 194;
        Cf reply=cf.copy(0,0,offer);
        if(!reply)return 195;
        ctx->ops.info(ctx,info,session);
        ctx->ops.setup(ctx,offer,(void *)reply,session);
        Cf displays=value(ctx,&cf,info,"displays"),enabled=value(ctx,&cf,reply,"enabledFeatures");
        if(!displays||cf.count(displays)<1||(!enabled&&mode))return 196;
        Cf areas=value(ctx,&cf,cf.at(displays,0),"viewAreas");
        int approved=0;
        for(int i=0;enabled&&i<cf.count(enabled);++i)approved+=!!cf.equal(feature,cf.at(enabled,i));
        int expected=(dock!=0 || (mode!=0 && !compact));
        if(approved!=expected || !!areas!=expected){
            char message[100];
            int (*format)(char *,unsigned,const char *,...)=dlsym(dlopen("libc.so",0),"snprintf");
            if(format){
                int n=format(message,sizeof message,"cp37 compact=%d mode=%d dock=%d setup=%d info=%d expected=%d\n",
                             compact,mode,dock,approved,!!areas,expected);
                if(n>0 && n<(int)sizeof message)write(2,message,(unsigned)n);
            }
            ++mismatches;
        }
        if(areas && (cf.count(areas)!=1 || numeric(ctx,&cf,cf.at(areas,0),"viewAreaStatusBarEdge")!=(dock==2?2:1)))return 198;
        event(ctx,D_CP_LINK_TIMER_END,session,0);
        cf.release(reply);cf.release(offer);cf.release(info);
    }
    cf.release(feature);
    return mismatches?197:0;
}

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
    if(!strcmp(argv[1],"cp37-view-areas"))return view_areas(a->ctx);
    if(!strcmp(argv[1],"arm-queue-stale"))return queue_case(a->ctx,0);
    if(!strcmp(argv[1],"arm-queue-expiry"))return queue_case(a->ctx,1);
    if(!strcmp(argv[1],"arm-f08-numeric"))return numeric_history(core,a->ctx);
    if(!strcmp(argv[1],"arm-layout-latch"))return session_layout(a->ctx);
    if(!strcmp(argv[1],"arm-overlap"))return overlap(core,a->ctx,0);
    if(!strcmp(argv[1],"arm-stale-leaf"))return overlap(core,a->ctx,1);
    if(!strcmp(argv[1],"arm-caps-revoked"))return revoked(a->ctx);
    if(!strcmp(argv[1],"arm-ax1-geometry"))return split_geometry(a->ctx);
    return 109;
}
