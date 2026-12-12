/* 실제 생성한 V039 세션·프로젝션 이벤트와 페이지 게시를 Java 회귀에 넘긴다. */
#define guest_main overlap_main
#include "carplay_guest_overlap.c"
#undef guest_main
#include "../../src/kr-cpclimate/native/cpc.h"

/* 합성 폰의 RTP 타이밍 서비스. 요청 송신 시각을 origin으로 돌려주는 로컬 동료다. */
static int timing_socket;
static void *timing_service(void *unused) {
    (void)unused;
    void *libc=dlopen("libc.so",0);
    int (*recvfrom_fn)(int,void*,unsigned,int,void*,unsigned*)=dlsym(libc,"recvfrom");
    int (*sendto_fn)(int,const void*,unsigned,int,const void*,unsigned)=dlsym(libc,"sendto");
    if(!recvfrom_fn || !sendto_fn)return 0;
    for(;;) {
        unsigned char packet[64],peer[128];unsigned length=sizeof peer;
        int n=recvfrom_fn(timing_socket,packet,sizeof packet,0,peer,&length);
        if(n<0)break;
        if(n==32 && (packet[1]&127)==82) {
            packet[1]=(packet[1]&128)|83;
            memcpy(packet+8,packet+24,8);memcpy(packet+16,packet+24,8);
            sendto_fn(timing_socket,packet,32,0,peer,length);
        }
    }
    return 0;
}
static int start_timing(void) {
    void *libc=dlopen("libc.so",0);
    int (*udp)(int,int,int)=dlsym(libc,"socket");
    int (*bind_udp)(int,const void*,unsigned)=dlsym(libc,"bind");
    int (*get_name)(int,void*,unsigned*)=dlsym(libc,"getsockname");
    int (*spawn)(unsigned*,const void*,void*(*)(void*),void*)=dlsym(libc,"pthread_create");
    unsigned char local[16]={2,0,0,0,127,0,0,1};unsigned length=sizeof local,tid;
    if(!udp||!bind_udp||!get_name||!spawn)return 0;
    timing_socket=udp(2,2,0);
    if(timing_socket<0 || bind_udp(timing_socket,local,length) || get_name(timing_socket,local,&length) ||
       spawn(&tid,0,timing_service,0))return 0;
    return 256*local[2]+local[3];
}

struct wake_call { int fd, status, completed; };
static void *send_wake(void *arg) {
    struct wake_call *w=arg;
    void *u=dlopen("libCarPlayCoreUtils.so",0);
    /* 공개 HTTPMessageCreate가 가진 객체의 요청 헤더를 제품 HTTP 초기화기로 채운다. */
    typedef struct {unsigned object_prefix[4];unsigned char header[];} HttpMessage;
    int (*create)(void**,int)=dlsym(u,"HTTPClientCreateWithSocket");
    int (*message)(HttpMessage**)=dlsym(u,"HTTPMessageCreate");
    int (*request)(void*,const char*,const char*,const char*)=dlsym(u,"HTTPHeader_InitRequest");
    int (*send_sync)(void*,void*)=dlsym(u,"HTTPClientSendMessageSync");
    void *(*create_queue)(const char*,void*)=dlsym(u,"dispatch_queue_create");
    void (*set_queue)(void*,void*)=dlsym(u,"HTTPClientSetDispatchQueue");
    void (*release_queue)(void*)=dlsym(u,"dispatch_release");
    void (*release)(Cf)=dlsym(u,"CFRelease");
    void *client=0,*queue=0;HttpMessage *msg=0;
    if(!create||!message||!request||!send_sync||!release||!set_queue||!create_queue||!release_queue ||
       !(queue=create_queue("fixture.control",0)) || create(&client,w->fd) || message(&msg))
        w->status=-1;
    else {
        set_queue(client,queue);
        int rc=request(msg->header,"GET","/ctrl-int/1/connect","HTTP/1.1");
        w->status=rc?rc:send_sync(client,msg);
    }
    if(msg)release(msg);if(client)release(client);if(queue)release_queue(queue);
    __atomic_store_n(&w->completed,1,__ATOMIC_RELEASE);
    return 0;
}

static int read_header(int fd,char *out,unsigned cap) {
    unsigned n=0;
    while(n+1<cap) {
        if(read(fd,out+n,1)!=1)return 0;
        if(++n>=4 && !memcmp(out+n-4,"\r\n\r\n",4)){out[n]=0;return 1;}
    }
    return 0;
}

struct event_peer { int fd, count, failure, shared, released, incoming; };
static void *phone_events(void *arg) {
    struct event_peer *peer=arg;
    for(unsigned i=0;i<4;++i) {
        char header[1024]={0};
        unsigned n=0;
        while(n+1<sizeof header) {
            if(read(peer->fd,header+n,1)!=1){peer->failure=1;return 0;}
            if(++n>=4 && !memcmp(header+n-4,"\r\n\r\n",4))break;
        }
        const char *key=strstr(header,"Content-Length: ");
        if(!key){peer->failure=2;break;}
        key+=16;
        unsigned len=0;
        while(*key>='0' && *key<='9') {
            len=len*10+(*key++-'0');
            if(len>2048){peer->failure=3;return 0;}
        }
        unsigned char bytes[2048];
        if(!len){peer->failure=4;break;}
        for(unsigned got=0;got<len;) {
            int count=read(peer->fd,bytes+got,len-got);
            if(count<=0){peer->failure=5;return 0;}
            got+=(unsigned)count;
        }
        if(i==0) {
            __atomic_store_n(&peer->incoming,1,__ATOMIC_RELEASE);
            while(peer->shared && !__atomic_load_n(&peer->released,__ATOMIC_ACQUIRE)) usleep(200);
        }
        const char *files[]={"hid.bplist","ui1.bplist","ui2.bplist","ui3.bplist"};
        int fd=open(files[i],0x241,0600);
        if(fd<0 || write(fd,bytes,len)!=(int)len || close(fd)){peer->failure=6;return 0;}
        const char response[]="HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
        if(write(peer->fd,response,sizeof response-1)!=sizeof response-1){peer->failure=7;return 0;}
        __atomic_add_fetch(&peer->count,1,__ATOMIC_RELEASE);
    }
    return 0;
}
static int snapshot_page(const char *name,int stream,int flags) {
    unsigned page[8];
    int fd=open("danpung-screen.state",0);
    if(fd<0 || read(fd,page,sizeof page)!=sizeof page || close(fd))return 0;
    if(page[0]!=0x44505331 || page[1]!=12345 || !page[3] || (page[3]&1) ||
       page[3]!=page[7] || page[5]!=(unsigned)stream || page[6]!=(unsigned)flags)return 0;
    fd=open(name,0x241,0600);
    return fd>=0 && write(fd,page,sizeof page)==sizeof page && !close(fd);
}

static int delayed_appearance(void *core,const struct DCarPlayCtxV2 *ctx,unsigned ticks,int shared) {
    void *u=dlopen("libCarPlayCoreUtils.so",0);
    int (*controls)(const char*)=dlsym(u,"LogControl");
    int (*init)(void*,int)=dlsym(u,"_LogCategory_Initialize");
    void *category=dlsym(core,"gLogCategory_AirPlayReceiverCore");
    struct queue_api api={0};struct queue_owner owner={0};
    if(!controls||!init||!category||!queue_api(&api)||!new_owner_mode(&api,ctx,&owner,2))return 180;
    controls(".*:level=all,.*:output=file;path=queue-appearance.log");init(category,50);
    if(!policy_input(2,0,0,1))return 181;
    ctx->ops.appearance_changed(ctx,owner.session,1);
    ctx->ops.appearance_tick(ctx,owner.session);
    if(api.refs(owner.session)!=owner.base+1)return 182;
    int barrier=0;
    if(!shared) {
        api.resume(owner.queue);api.drain(owner.queue,&barrier,drained);api.suspend(owner.queue);
        if(barrier!=1 || api.refs(owner.session)!=owner.base)return 183;
    }
    if(!policy_input(2,0,0,0))return 184;
    ctx->ops.appearance_changed(ctx,owner.session,0);
    for(unsigned i=0;i<=ticks;++i) {
        ctx->ops.appearance_tick(ctx,owner.session);
        // 이 합성 CFLite 소유자에게 동료 이벤트 채널은 없다. 한 번 거부된 타깃은
        // 재시도하지 않고, 공용 큐에서 대기 중인 작업은 참조 하나만 유지한다.
        if(api.refs(owner.session)!=owner.base+(shared?1:0))return 185;
    }
    api.resume(owner.queue);api.drain(owner.queue,&barrier,drained);api.suspend(owner.queue);
    if(api.refs(owner.session)!=owner.base || !finish_owner(ctx,&api,&owner) || !drain_owner(&api,&owner))return 186;
    return 0;
}

static int frame_history(void *core,const struct DCarPlayCtxV2 *ctx) {
    unsigned seed[8]={0x44505331,12345,0,0,0,0,0,0};
    int file=open("danpung-screen.state",0x241,0600);
    if(file<0 || write(file,seed,sizeof seed)!=sizeof seed || close(file) || !policy(2,0))return 141;
    typedef struct {
        void *server;unsigned transport;const void *peer;
        unsigned fields[12];unsigned char flags,use_events;unsigned short reserved;
        const void *context;
    } Params;
    int (*make_server)(void **)=dlsym(core,"AirPlayReceiverServerCreate");
    int (*make_session)(void **,Params*)=dlsym(core,"AirPlayReceiverSessionCreate");
    int (*configure)(void *,Cf,Cf*)=dlsym(core,"AirPlayReceiverSessionSetup");
    void (*teardown)(void *,Cf,int,unsigned char*)=dlsym(core,"AirPlayReceiverSessionTearDown");
    int (*new_screen)(void **)=dlsym(core,"AirPlayReceiverSessionScreen_Create");
    void (*del_screen)(void *)=dlsym(core,"AirPlayReceiverSessionScreen_Delete");
    void *library=dlopen("libCarPlayCoreUtils.so",0);
    struct guest_cf cf={0};cf.release=dlsym(library,"CFRelease");cf.copy=dlsym(library,"CFDictionaryCreateMutableCopy");
    if(!make_server||!make_session||!configure||!teardown||!new_screen||!del_screen||!cf.release||!cf.copy)return 142;
    unsigned char loop[128]={2,0,0,0,127,0,0,1};
    unsigned context[128]={0};
    void *server=0,*session=0;
    if(make_server(&server)||!server)return 143;
    Params params={.server=server,.transport=2,.peer=loop,.use_events=1,.context=context};
    if(make_session(&session,&params)||!session)return 144;
    if(!snapshot_page("start.page",0,0))return 145;
    Cf request=load_fixture(ctx,&cf,"guest-screen.bplist");
    Cf offer=load_fixture(ctx,&cf,"guest-rtsp.bplist"),reply=0;
    int port=start_timing();
    int (*set_number)(Cf,Cf,long long)=dlsym(library,"CFDictionarySetInt64");
    Cf timing_key=key(ctx,"timingPort");
    if(!offer||!timing_key||!port||!set_number||set_number(offer,timing_key,port))return 161;
    cf.release(timing_key);
    if(configure(session,offer,&reply)||!request)return 146;
    cf.integer=dlsym(library,"CFDictionaryGetInt64");
    int event_port=numeric(ctx,&cf,reply,"eventPort");
    if(!cf.integer || event_port<=0)return 162;
    void *libc_ops=dlopen("libc.so",0);
    int (*tcp)(int,int,int)=dlsym(libc_ops,"socket");
    int (*connect_tcp)(int,const void*,unsigned)=dlsym(libc_ops,"connect");
    int (*start_events)(void*,void*)=dlsym(core,"AirPlayReceiverSessionStart");
    int (*request_ui)(void*,Cf,void*,void*)=dlsym(core,"AirPlayReceiverSessionRequestUI");
    int (*send_hid)(void*,Cf,const void*,unsigned)=dlsym(core,"AirPlayReceiverSessionSendHIDReport");
    int (*spawn)(unsigned*,const void*,void*(*)(void*),void*)=dlsym(libc_ops,"pthread_create");
    int (*join)(unsigned,void**)=dlsym(libc_ops,"pthread_join");
    if(!tcp||!connect_tcp||!start_events||!send_hid||!request_ui||!spawn||!join)return 163;
    unsigned char addr[16]={2,0,(unsigned char)(event_port>>8),(unsigned char)event_port,127,0,0,1};
    unsigned scenario[3]={0};
    int scenario_fd=open("queue-case.bin",0);
    if(scenario_fd>=0 && (read(scenario_fd,scenario,sizeof scenario)!=sizeof scenario || close(scenario_fd)))return 168;
    if(scenario[0]>40000 || scenario[0]%250 || scenario[1]>1 || scenario[2]>1)return 169;
    struct event_peer peer={.fd=tcp(2,1,0),.shared=(int)scenario[1]};
    unsigned phone_thread, start_info[64]={0};
    if(peer.fd<0 || connect_tcp(peer.fd,addr,sizeof addr) || spawn(&phone_thread,0,phone_events,&peer) ||
       start_events(session,start_info))return 164;
    int (*pair_ctrl)(int,int,int,int*)=dlsym(libc_ops,"socketpair");
    int ctrl[2];unsigned wake_thread;
    if(!pair_ctrl || pair_ctrl(1,1,0,ctrl))return 170;
    struct wake_call wake={.fd=ctrl[0]};
    int (*set_option)(int,int,int,const void*,unsigned)=dlsym(libc_ops,"setsockopt");
    int timeout[2]={3,0};
    if(!set_option || set_option(ctrl[1],1,20,timeout,sizeof timeout))return 179;
    if(spawn(&wake_thread,0,send_wake,&wake))return 171;
    char control_header[1024];
    if(!read_header(ctrl[1],control_header,sizeof control_header) ||
       !strstr(control_header,"GET /ctrl-int/1/connect HTTP/1.1"))return 172;
    Cf uid=key(ctx,"FixtureHID");unsigned char report[]={1,2,3,4};
    if(!uid || send_hid(session,uid,report,sizeof report))return 165;
    cf.release(uid);
    for(unsigned i=0;i<2000 && !__atomic_load_n(&peer.incoming,__ATOMIC_ACQUIRE);++i)usleep(500);
    if(!__atomic_load_n(&peer.incoming,__ATOMIC_ACQUIRE))return 173;
    if(!peer.shared) {
        for(unsigned i=0;i<2000 && !__atomic_load_n(&peer.count,__ATOMIC_ACQUIRE);++i)usleep(500);
        if(!__atomic_load_n(&peer.count,__ATOMIC_ACQUIRE))return 174;
    }
    for(unsigned elapsed=0;elapsed<scenario[0];elapsed+=250) {
        ctx->ops.appearance_tick(ctx,session);
        if(__atomic_load_n(&wake.completed,__ATOMIC_ACQUIRE))return 175;
        if(peer.shared && __atomic_load_n(&peer.count,__ATOMIC_ACQUIRE))return 176;
    }
    const char accepted[]="HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n";
    if(!scenario[2] && write(ctrl[1],accepted,sizeof accepted-1)!=sizeof accepted-1)return 177;
    close(ctrl[1]);
    if(join(wake_thread,0) || ((wake.status!=0)!=(scenario[2]!=0)))return 178;
    __atomic_store_n(&peer.released,1,__ATOMIC_RELEASE);

    if(reply)cf.release(reply);cf.release(offer);
    for (unsigned i=1;i<=3;++i) {
        /* Core가 제공한 정상 completion 포인터와 빈 사용자 컨텍스트를 그대로 반환받는다. */
        const int *table=ctx->host.relative_table;
        if(!table || (unsigned)table[T_COUNT]!=CPC_ENTRY_MAGIC)return 187;
        void *completion=(unsigned char *)table+table[T_COUNT+1];
        if(request_ui(session,0,completion,0))return 166;
        void *screen=0;
        if(new_screen(&screen)||!screen)return 147;
        reply=0;int status=configure(session,request,&reply);if(reply)cf.release(reply);
        if(status)return 148;
        event(ctx,D_CP_LINK_BIND,session,(int)screen);
        if(!snapshot_page("bound.page",i,1))return 149;
        // 유효 영상 헤더·본문은 QEMU 화면 처리기에서 먼저 소비한다.
        void *libc=dlopen("libc.so",0);
        int (*pair)(int,int,int,int*)=dlsym(libc,"socketpair");
        int (*finish_send)(int,int)=dlsym(libc,"shutdown");
        int (*make_socket)(void **,int)=dlsym(library,"NetSocket_CreateWithNative");
        void (*del_socket)(void*)=dlsym(library,"NetSocket_Delete");
        int (*start)(void *,void *)=dlsym(core,"AirPlayReceiverSessionScreen_StartSession");
        void (*stop)(void*)=dlsym(core,"AirPlayReceiverSessionScreen_StopSession");
        int (*process)(void*,void*,int)=dlsym(core,"AirPlayReceiverSessionScreen_ProcessFrames");
        if(!pair||!finish_send||!make_socket||!del_socket||!start||!stop||!process)return 150;
        int fds[2];void *sock=0;
        if(start(screen,session)||pair(1,1,0,fds)||make_socket(&sock,fds[0]))return 151;
        /* libx264 baseline로 생성한 16x16 단색 IDR. 프로젝션·차량 데이터 없음. */
        static const unsigned char avcc[]={
            0x01,0x42,0xc0,0x0a,0xff,0xe1,0x00,0x16,0x67,0x42,0xc0,0x0a,
            0xd9,0x1e,0xc0,0x44,0x00,0x00,0x03,0x00,0x04,0x00,0x00,0x03,
            0x00,0x0a,0x3c,0x48,0x99,0x20,0x01,0x00,0x05,0x68,0xcb,0x83,
            0xcb,0x20,
        };
        static const unsigned char idr[]={
            0x00,0x00,0x00,0x0b,0x65,0x88,0x84,0x04,0xbc,0x98,0xa0,0x00,
            0x38,0xa3,0x80,
        };
        unsigned char config_header[128]={sizeof avcc,0,0,0,1};
        unsigned char idr_header[128]={sizeof idr};
        if(write(fds[1],config_header,sizeof config_header)!=sizeof config_header ||
           write(fds[1],avcc,sizeof avcc)!=sizeof avcc ||
           write(fds[1],idr_header,sizeof idr_header)!=sizeof idr_header ||
           write(fds[1],idr,sizeof idr)!=sizeof idr || finish_send(fds[1],1))return 152;
        if(process(screen,sock,1))return 153;
        const char *completed[]={"","frame1.page","frame2.page","frame3.page"};
        if(!snapshot_page(completed[i],i,3))return 154;
        del_socket(sock);close(fds[1]);
        if(pair(1,1,0,fds)||make_socket(&sock,fds[0]))return 155;
        int timed=process(screen,sock,1);del_socket(sock);close(fds[1]);
        if(timed!=-6722)return 156;
        event(ctx,D_CP_LINK_RESULT,session,timed);
        const char *stalled[]={"","stop1.page","stop2.page","stop3.page"};
        if(!snapshot_page(stalled[i],i,15))return 157;
        stop(screen);del_screen(screen);
        event(ctx,D_CP_LINK_TEARDOWN_IN,session,0);
        unsigned char whole=1;
        teardown(session,request,0,&whole);
        if(whole)return 158;
        event(ctx,D_CP_LINK_TEARDOWN_OUT,context,0);
        const char *retired[]={"","retire1.page","retire2.page","retire3.page"};
        if(!snapshot_page(retired[i],i,31))return 159;
    }
    if(join(phone_thread,0) || peer.count!=4 || peer.failure || close(peer.fd))return 167;
    cf.release(request);
    unsigned char done=0;teardown(session,0,0,&done);
    cf.release(session);cf.release(server);
    return done?delayed_appearance(core,ctx,scenario[0]/250,(int)scenario[1]):160;
}

int guest_main(int argc,const char **argv) {
    if(argc!=2 || strcmp(argv[1],"frame-trace"))return 140;
    want_cp=1;void *core=dlopen("libCarPlayCore.so",0);
    if(!core||!load())return 40;
    int (*bind)(void*,void*)=fn_cp[5];
    const void *table=0;
    if(bind(&env,&cp_class))return 44;
    struct anchor *a=anchor_of(core,"AirPlayCopyServerInfo",1,&table);
    if(!bound(a,table,sizeof(struct DCarPlayOpsV2)))return 45;
    return frame_history(core,a->ctx);
}
