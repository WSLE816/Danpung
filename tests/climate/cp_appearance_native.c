/* /info·SETUP·승인된 스트림·응답 티켓으로 출고 외관 엔진을 구동한다. */
#include "cp_test_policy.h"
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

static void tickets(DcpHostSession *s, unsigned expected, int night, int wire_setting, uint32_t out[4]) {
    int n=dcp_host_appearance_tick(s,1,out);
    unsigned mask=0;
    for(int i=0;i<4;++i) if(out[i]) {
        mask |= 1u<<i;
        assert((out[i]&3)==(unsigned)i && ((out[i]>>2)&1)==(unsigned)night);
        assert(((out[i]>>3)&3)==(unsigned)wire_setting);
    }
    assert(mask==expected && n==__builtin_popcount(expected));
}
static void run(int mode,int setting,int night,int no_sync) {
    uint8_t frame[24];test_frame(frame,mode,0,1920,mode==2?6:2);
    frame[6]=(uint8_t)setting;frame[7]=(uint8_t)night;
    int desired=setting?setting-1:night;
    int wire=1;
    DcpHostSession *s=dcp_host_new();assert(s);
    assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
    /* The full display keeps VIEW_AREAS with or without uiSync. */
    assert(dcp_host_setup(s,no_sync?7:15)==(mode==2?(no_sync?7:15):5));
    unsigned mask=mode==2?13:1;
    uint32_t t[4],old[4];tickets(s,mask,desired,wire,t);memcpy(old,t,sizeof t);
    dcp_host_appearance_complete(s,t[0],0,200);
    if (mode==2) {
        dcp_host_appearance_complete(s,t[2],-6735,0);
        dcp_host_appearance_complete(s,t[3],0,204);
    }
    tickets(s,0,desired,wire,t);
    assert(dcp_host_stream_opened(s,(uint16_t)(mode==2&&!no_sync?7135:7130))==1);
    for(int j=0;j<240;++j)assert(dcp_host_appearance_tick(s,0,t)==0);
    tickets(s,0,desired,wire,t);
    tickets(s,mode==2?9:1,desired,wire,t);
    dcp_host_appearance_complete(s,t[0],0,503);
    if (mode==2) dcp_host_appearance_complete(s,t[3],0,200);
    for(int k=0;k<2;++k) {
        tickets(s,1,desired,wire,t);dcp_host_appearance_complete(s,t[0],0,408);
    }
    tickets(s,0,desired,wire,t);
    /* 같은 세션의 정책 반전 후 옛 티켓이 도착해도 다음 전송의 모드와 세대는 일치한다. */
    frame[6]=0;frame[7]=(uint8_t)!desired;
    assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
    dcp_host_appearance_complete(s,old[0],0,200);
    tickets(s,mode==2?9:1,!desired,1,t);
    assert(t[0]!=old[0]);
    dcp_host_free(s);
}
static void stock_screen(int mode,int setting,int night,int no_sync) {
    /* Even a stale mode request cannot open a vehicle stream. Manual
     * appearance in S0 is limited to the center display and its map. */
    for(int split=0;split<=1;++split) for(int stale=0;stale<=1;++stale) {
        uint8_t f[24];uint32_t t[4];
        test_frame(f,stale?mode:0,0,split?1920:1280,(split?32:1)|(stale?(mode==2?6:2):0));
        f[6]=(uint8_t)setting;f[7]=(uint8_t)night;
        DcpHostSession *s=dcp_host_new();assert(s);
        assert(dcp_host_info(s,f,sizeof f,1,1)==0);
        assert(dcp_host_setup(s,no_sync?7:15)==-1);
        assert(!dcp_host_accepts_port(s,7130) && !dcp_host_accepts_port(s,7135));
        /* A rejected S1/S2 request has no authority to set appearance.
         * The new, explicit S0 policy can still carry a manual selection. */
        tickets(s,!stale && setting?3:0,setting?setting-1:night,1,t);
        dcp_host_free(s);
    }
}
static void record_setting(int night,int setting) {
    FILE *out=fopen("danpung-theme.appearance","w");
    assert(out && fprintf(out,"2 %d %d %d\n",(int)getpid(),night,setting)>0 && !fclose(out));
}

/* 같은 세션에서 강제를 풀 때 기존 지도 타깃에도 USER를 보내고 다시 순정에 맡긴다. */
static void live_policy_changes(void) {
    for (int mode = 0; mode <= 2; ++mode) {
        uint8_t frame[24];
        test_frame(frame, mode, 0, 1920, mode == 2 ? 6 : mode == 1 ? 2 : 0);
        DcpHostSession *s = dcp_host_new();
        assert(s && dcp_host_info(s, frame, sizeof frame, 1, 1) == mode);
        assert(dcp_host_setup(s, 15) == (mode == 2 ? 15 : mode == 1 ? 5 : -1));
        unsigned normal = mode == 2 ? 13 : mode == 1 ? 1 : 0;
        unsigned pinned = mode == 2 ? 15 : 3;
        uint32_t out[4];
        tickets(s, normal, 0, 1, out);
        for (int i = 0; i < 4; ++i) if (out[i]) dcp_host_appearance_complete(s, out[i], 0, 200);
        for (int step = 0; step < 4; ++step) {
            const int policy[] = {1, 2, 0, 0}, night[] = {0, 1, 0, 1};
            frame[6] = (uint8_t)policy[step];
            frame[7] = (uint8_t)night[step];
            frame[15] = policy[step] ? 0x80 : 0;
            assert(dcp_host_info(s, frame, sizeof frame, 1, 1) == mode);
            unsigned expected = step == 0 ? (pinned & ~normal) : step == 3 ? normal : pinned;
            tickets(s, expected, night[step], 1, out);
            assert(dcp_host_appearance_dispatch(s, 1, out) == __builtin_popcount(expected));
            for (int i = 0; i < 4; ++i) if (out[i]) dcp_host_appearance_complete(s, out[i], 0, 200);
        }
        dcp_host_free(s);
    }
}

static void queued_auto_handoff(void) {
    for (int mode = 0; mode <= 2; ++mode) for (int version = 2; version <= 3; ++version)
    for (int setting = 0; setting <= 2; ++setting) {
        uint8_t f[25];
        test_frame(f, mode, 0, 1920, mode == 2 ? 6 : mode == 1 ? 2 : 0);
        f[6] = 1; f[7] = 255; f[15] = 0x80; f[22] = 1; f[24] = '.';
        FILE *file = fopen("danpung-theme.appearance", "w");
        assert(file && fprintf(file, version == 3 ? "3 %d 0 %d 1\n" : "2 %d 0 %d\n",
                               (int)getpid(), setting) > 0 && !fclose(file));
        DcpHostSession *s = dcp_host_new();
        assert(s && dcp_host_info(s, f, sizeof f, 1, 1) == mode);
        uint32_t queued[4];
        unsigned mask = mode == 2 ? 15 : 3;
        tickets(s, mask, 0, setting, queued);

        /* The old file and old queued commands still exist when the new policy arrives. */
        f[6] = 0; f[15] = 0;
        assert(dcp_host_info(s, f, sizeof f, 1, 1) == mode);
        assert(dcp_host_appearance_dispatch(s, 1, queued) == __builtin_popcount(mask));
        for (int i = 0; i < 4; ++i) if (queued[i]) {
            assert(((queued[i] >> 2) & 1) == 0 && ((queued[i] >> 3) & 3) == 1);
            dcp_host_appearance_complete(s, queued[i], 0, 200);
        }
        assert(!unlink("danpung-theme.appearance"));
        f[7] = 1;
        assert(dcp_host_info(s, f, sizeof f, 1, 1) == mode);
        tickets(s, mode == 2 ? 13 : mode == 1 ? 1 : 0, 1, 1, queued);
        dcp_host_free(s);
    }
}
static void check_bench_wire_setting(void) {
    uint8_t frame[25];test_frame(frame,2,0,1920,6);frame[22]=1;frame[24]='.';
    DcpHostSession *s=dcp_host_new();assert(s);
    for(unsigned i=0;i<5;++i) {
        static const int night[]={0,1,1,1,0}, setting[]={1,1,2,0,1};
        record_setting(night[i],setting[i]);
        if(!i) {assert(dcp_host_info(s,frame,sizeof frame,1,1)==2);assert(dcp_host_setup(s,15)==15);}
        uint32_t tickets[4];
        assert(dcp_host_appearance_tick(s,1,tickets)==3 && !tickets[1]);
        for(unsigned target=0;target<4;++target) {
            if(target==1)continue;
            assert(tickets[target] && (tickets[target]&3)==target &&
                   (int)((tickets[target]>>2)&1)==night[i] &&
                   (int)((tickets[target]>>3)&3)==setting[i]);
            dcp_host_appearance_complete(s,tickets[target],0,200);
        }
        for(unsigned j=0;j<8;++j) assert(dcp_host_appearance_tick(s,1,tickets)==0);
    }
    /* 손상·이전 PID·누락 행은 현재 세션의 직전 wire 값을 보존한다. */
    record_setting(0,2);
    uint32_t t[4];
    assert(dcp_host_appearance_tick(s,1,t)==3 && ((t[0]>>3)&3)==2);
    for(int i=0;i<4;++i) if(t[i]) dcp_host_appearance_complete(s,t[i],0,200);
    for(unsigned bad=0;bad<3;++bad) {
        if(bad==0) record_setting(1,3);
        if(bad==1) {
            FILE *row=fopen("danpung-theme.appearance","w");
            assert(row && fprintf(row,"2 %d 0 0\n",(int)getpid()+1)>0 && !fclose(row));
        }
        if(bad==2) assert(!unlink("danpung-theme.appearance"));
        frame[6]=(uint8_t)(bad==1 ? 1 : 2);
        assert(dcp_host_info(s,frame,sizeof frame,1,1)==2);
        assert(dcp_host_appearance_tick(s,1,t)==3 && ((t[0]>>3)&3)==2);
        assert(((t[0]>>2)&1)==(bad!=1));
        for(int i=0;i<4;++i) if(t[i]) dcp_host_appearance_complete(s,t[i],0,200);
    }
    record_setting(1,0);
    assert(dcp_host_appearance_tick(s,1,t)==3 && ((t[0]>>3)&3)==0);
    frame[14] |= 8; /* 표준 가드가 열리면 모든 외관 송신 중지 */
    assert(dcp_host_info(s,frame,sizeof frame,1,1)==0);
    assert(dcp_host_appearance_tick(s,1,t)==0);
    dcp_host_free(s);
    s=dcp_host_new();assert(s);
    record_setting(1,3);frame[14]=6;frame[6]=1;
    assert(dcp_host_info(s,frame,sizeof frame,1,1)==2 && dcp_host_setup(s,15)==15);
    assert(dcp_host_appearance_tick(s,1,t)==3 && ((t[0]>>3)&3)==1);
    dcp_host_free(s);
    s=dcp_host_new();assert(s);
    record_setting(1,3);frame[14]=6;frame[6]=0;
    assert(dcp_host_info(s,frame,sizeof frame,1,1)==2 && dcp_host_setup(s,15)==15);
    assert(dcp_host_appearance_tick(s,1,t)==3 && ((t[0]>>3)&3)==1);
    dcp_host_free(s);
    assert(unlink("danpung-theme.appearance")==0);
}
static void drain_latest(void) {
    uint8_t frame[25];test_frame(frame,2,0,1920,6);frame[22]=1;frame[24]='.';
    record_setting(1,1);
    DcpHostSession *s=dcp_host_new();assert(s);
    assert(dcp_host_info(s,frame,sizeof frame,1,1)==2 && dcp_host_setup(s,15)==15);
    uint32_t old[4],t[4];
    assert(dcp_host_appearance_tick(s,1,old)==3);
    memcpy(t,old,sizeof t);record_setting(0,2);
    assert(dcp_host_appearance_dispatch(s,1,t)==3);
    for(unsigned i=0;i<4;++i) if(i!=1) {
        assert(t[i]!=old[i] && ((t[i]>>2)&1)==0 && ((t[i]>>3)&3)==2);
        dcp_host_appearance_complete(s,t[i],0,200);
    }
    record_setting(1,0);
    assert(dcp_host_appearance_tick(s,1,t)==3);
    assert(dcp_host_appearance_dispatch(s,0,t)==0);
    assert(dcp_host_appearance_tick(s,1,t)==3);
    frame[14]|=8;assert(dcp_host_info(s,frame,sizeof frame,1,1)==0);
    assert(dcp_host_appearance_dispatch(s,1,t)==0);
    dcp_host_free(s);assert(!unlink("danpung-theme.appearance"));
}

static void status_codes(void) {
    static const unsigned codes[]={0,200,204,403,405,408,429,500,501};
    for(unsigned i=0;i<sizeof codes/sizeof *codes;++i) {
        uint8_t frame[24];test_frame(frame,2,0,1920,6);
        DcpHostSession *s=dcp_host_new();assert(s);
        assert(dcp_host_info(s,frame,sizeof frame,1,1)==2 && dcp_host_setup(s,15)==15);
        uint32_t t[4];tickets(s,13,0,1,t);
        dcp_host_appearance_complete(s,t[2],0,200);dcp_host_appearance_complete(s,t[3],0,204);
        dcp_host_appearance_complete(s,t[0],0,codes[i]);
        dcp_host_appearance_complete(s,0,0,501);
        dcp_host_appearance_complete(s,0xfffffff0,0,501);
        unsigned retry=(codes[i]==0 || codes[i]==408 || codes[i]==429 || codes[i]==500);
        tickets(s,retry,0,1,t);if(retry) dcp_host_appearance_complete(s,t[0],0,200);
        for(unsigned j=0;j<6;++j) tickets(s,0,0,1,t);
        dcp_host_free(s);
    }
}
/* 0.9.8 S2 center-map comparison profiles (DCP2 byte 6 bits 4..6, latched at session entry): only the center
 * map ticket (target 1) moves to M0=0/M2=2; the other three targets, S1 and the S0 release stay USER (1). */
static void map_profiles(void) {
    static const int map_setting[]={1,1,0,2,1};
    for(int code=0;code<5;++code) for(int mode=1;mode<=2;++mode) {
        uint8_t frame[24];test_frame(frame,mode,0,1920,mode==2?6:2);
        frame[6]=(uint8_t)(1|(code<<4));frame[15]=0x80; /* pinned light + FLAG_SYNC_MAIN_MAP */
        DcpHostSession *s=dcp_host_new();assert(s);
        assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
        assert(dcp_host_setup(s,15)==(mode==2?15:5));
        unsigned mask=mode==2?15:3;
        uint32_t t[4];
        assert(dcp_host_appearance_tick(s,1,t)==__builtin_popcount(mask));
        for(int k=0;k<4;++k) if(t[k]) {
            int want=(k==1 && mode==2)?map_setting[code]:1;
            assert(((t[k]>>2)&1)==0 && (int)((t[k]>>3)&3)==want);
            dcp_host_appearance_complete(s,t[k],0,200);
        }
        /* A later DCP2 without the profile does not change this session's latch: nothing to resend. */
        frame[6]=1;assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
        for(int j=0;j<6;++j) assert(dcp_host_appearance_tick(s,1,t)==0);
        /* The S0 release hands both main targets back to USER (1), whatever the profile was. */
        uint8_t stock[24];test_frame(stock,0,0,1920,0);stock[6]=0;
        assert(dcp_host_info(s,stock,sizeof stock,1,1)==0);
        assert(dcp_host_appearance_tick(s,1,t)==2 && !t[2] && !t[3]);
        for(int k=0;k<2;++k) {
            assert(t[k] && (t[k]&3)==(unsigned)k && ((t[k]>>3)&3)==1);
            dcp_host_appearance_complete(s,t[k],0,200);
        }
        assert(dcp_host_appearance_tick(s,1,t)==0);
        dcp_host_free(s);
    }
    /* Profile 5 only carries nightMode. Neither the previous sync flag nor a phone preference,
     * stream open, a later policy update or an S0 handoff can start any appearance target. */
    for(int mode=0;mode<=2;++mode) for(int tag=0;tag<=2;++tag) for(int sync=0;sync<=1;++sync) {
        uint8_t frame[24];
        test_frame(frame,mode,0,1920,mode==2?6:mode==1?2:0);
        frame[6]=(uint8_t)(0x50|tag);frame[15]=(uint8_t)(sync<<7);
        DcpHostSession *s=dcp_host_new();assert(s);
        assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
        assert(dcp_host_setup(s,15)==(mode==2?15:mode==1?5:-1));
        assert(dcp_host_stream_opened(s,7130)==(mode!=0));
        assert(dcp_host_stream_opened(s,7135)==(mode==2));
        uint32_t t[4];
        tickets(s,0,0,1,t);
        for(int j=0;j<6;++j) {
            frame[6]=(uint8_t)(j<3?0x50|j:j-3);
            frame[7]=(uint8_t)(j&1);frame[20]=1;frame[21]=2;
            assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
            for(int k=0;k<6;++k) tickets(s,0,0,1,t);
        }
        test_frame(frame,0,0,1920,0);
        assert(dcp_host_info(s,frame,sizeof frame,1,1)==0);
        tickets(s,0,0,1,t);
        dcp_host_free(s);
    }
    /* Profile 6 S2 leaves runtime changes to OEM night mode, including return to auto.
     * S0/S1 keep one UI update per selection and one on release. */
    for(int mode=0;mode<=2;++mode) {
        uint8_t frame[24];uint32_t t[4];
        test_frame(frame,mode,0,1920,mode==2?6:mode==1?2:0);
        frame[6]=0x60;frame[7]=1;
        DcpHostSession *s=dcp_host_new();assert(s);
        assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
        assert(dcp_host_setup(s,15)==(mode==2?15:mode==1?5:-1));
        tickets(s,0,1,1,t);
        for(int phase=0;phase<3;++phase) {
            frame[6]=(uint8_t)(phase==2?0x60:0x61+phase);
            frame[15]=phase==2?0:0x80;
            assert(dcp_host_info(s,frame,sizeof frame,1,1)==mode);
            tickets(s,mode==2?0:1,phase!=0,1,t);
            if(mode!=2) dcp_host_appearance_complete(s,t[0],0,200);
            tickets(s,0,1,1,t);
        }
        dcp_host_free(s);
    }
    /* Profile 7, invalid policy 3 and bit 7 remain reserved. */
    const uint8_t invalid[]={0x63,0x70,0x80,0xe1};
    for(unsigned i=0;i<sizeof invalid;++i) {
        uint8_t frame[24];test_frame(frame,2,0,1920,6);frame[6]=invalid[i];
        DcpHostSession *s=dcp_host_new();assert(s && dcp_host_info(s,frame,sizeof frame,1,1)==-1);
        dcp_host_free(s);
    }
}
int main(int argc,char **argv) {
    if(argc>1 && !strcmp(argv[1],"map-profile")) { map_profiles(); return 0; }
    if(argc>1 && !strcmp(argv[1],"overlay")) {
        assert(argc>=4 && argc<=6);
        int mode=argc>=5 ? atoi(argv[4]) : 2;
        assert(mode==1 || mode==2);
        uint8_t f[24],in[8192],out[16384];
        test_frame(f,mode,0,1920,mode==2?6:2);f[6]=(uint8_t)atoi(argv[2]);f[7]=(uint8_t)atoi(argv[3]);
        if (f[6]==0x61 || f[6]==0x62) f[15]=0x80; /* profile 6 explicit selection */
        DcpHostSession *s=dcp_host_new();assert(s && dcp_host_info(s,f,sizeof f,1,1)==mode);
        assert(dcp_host_setup(s,15)==(mode==2?15:5));
        if(argc==6) {
            /* Change the live policy after admission. The session must keep its original appearance profile. */
            f[6]=(uint8_t)atoi(argv[5]);
            if (f[6]==0x61 || f[6]==0x62) f[15]=0x80;
            else f[15]=0;
            assert(dcp_host_info(s,f,sizeof f,1,1)==mode);
        }
        size_t n=fread(in,1,sizeof in,stdin);assert(n && feof(stdin));
        int count=dcp_host_display_overlay(s,in,n,(DcpDimensions){1920,720},out,sizeof out);
        assert(count>0 && fwrite(out,1,(size_t)count,stdout)==(size_t)count);dcp_host_free(s);
        return 0;
    }
    if(argc==3 && !strcmp(argv[1],"catalog")) {
        int mode=atoi(argv[2]);
        uint8_t f[24],out[32768];
        assert(mode==1 || mode==2);
        test_frame(f,mode,0x1fffffff,1920,mode==2?6:2);
        DcpHostSession *s=dcp_host_new();
        assert(s && dcp_host_info(s,f,sizeof f,1,1)==mode);
        assert(dcp_host_setup(s,15)==(mode==2?15:5));
        int n=dcp_host_catalog(s,out,sizeof out);
        assert(n>0 && fwrite(out,1,(size_t)n,stdout)==(size_t)n);
        dcp_host_free(s);return 0;
    }
    if(argc>1 && !strcmp(argv[1],"http-status")) { status_codes(); return 0; }
    if(argc>1 && !strcmp(argv[1],"v2-setting")) {
        check_bench_wire_setting(); drain_latest(); live_policy_changes(); queued_auto_handoff(); return 0;
    }
    for(int mode=1;mode<=2;++mode) for(int setting=0;setting<3;++setting)
        for(int night=0;night<2;++night) for(int no_sync=0;no_sync<2;++no_sync)
            {
                run(mode,setting,night,no_sync);
                stock_screen(mode,setting,night,no_sync);
            }
    map_profiles();
    return 0;
}
