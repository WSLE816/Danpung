/* 유선/무선·준비·설정·장비 마스크가 /info와 SETUP 양쪽에 주는 결과. */
#include "cp_test_policy.h"
#include <stdlib.h>
int main(void) {
    /* Exercise requests that predate the LCD selection as well as normal S0. */
    static const struct { int width, display_flags, wide; } screens[] = {
        {1920, 0, 1}, {1920, 32, 0}, {1280, 1, 0}, {1280, 0, 0},
        {800, 0, 0}, {0, 0, 0}, {1920, 1, 0}
    };
    for (size_t screen=0;screen<sizeof screens/sizeof *screens;++screen)
    for (int mode=0;mode<=2;++mode)
    for (int wireless=0;wireless<2;++wireless) for(int ready=0;ready<2;++ready)
    for (int caps=-1;caps<=0;++caps) {
        uint8_t frame[24]; int flags=screens[screen].display_flags | (mode?2:0) | (mode==2?4:0);
        test_frame(frame,mode,caps,screens[screen].width,flags);
        DcpHostSession *s=dcp_host_new(); assert(s);
        int accepted=(screens[screen].wide && wireless && ready && caps>=0)?mode:0;
        assert(dcp_host_info(s,frame,sizeof frame,wireless,ready)==accepted);
        int bits=dcp_host_setup(s,15);
        int want=accepted==2?15:accepted==1?5:-1;
        assert(bits==want);
        assert(dcp_host_accepts_port(s,7130)==(accepted!=0));
        assert(dcp_host_accepts_port(s,7132)==(accepted==2));
        assert(dcp_host_accepts_port(s,7135)==(accepted==2));
        dcp_host_free(s);
    }
    uint8_t frame[24];
    test_frame(frame,2,0,1920,6);
    DcpPolicyMailbox *p=dcp_policy_new();
    DcpHostSession *s=dcp_host_new();
    assert(p && s && dcp_policy_sync(p,frame,sizeof frame)==0);
    assert(dcp_host_info_from(s,p,1,1)==2);
    test_frame(frame,2,-1,1920,6);
    assert(dcp_policy_sync(p,frame,sizeof frame)==0);
    assert(dcp_host_setup_from(s,p,15)==-1);
    test_frame(frame,2,0,1920,6);
    assert(dcp_policy_sync(p,frame,sizeof frame)==0 && dcp_host_info_from(s,p,1,1)==0);
    dcp_host_free(s);
    dcp_policy_free(p);

    /* C의 최초 공조 토큰은 재협상·재광고 이후에도 유지되고, D의 최초 토큰은 새 값을 쓴다. */
    DcpHostSession *c=dcp_host_new(), *d=dcp_host_new();
    int original=0x1fffffff;
    test_frame(frame,2,original,1920,6);
    assert(c && d && dcp_host_info(c,frame,sizeof frame,1,1)==2 && dcp_host_setup(c,15)==15);
    assert(dcp_host_session_caps(c)==original);
    int n=dcp_host_catalog(c,NULL,0);assert(n>0);
    uint8_t *first=malloc((size_t)n), *again=malloc((size_t)n), *next=malloc((size_t)n);
    assert(first && again && next);
    int first_n=dcp_host_catalog(c,first,(size_t)n);assert(first_n>0);
    test_frame(frame,2,0,1920,6);
    assert(dcp_host_info(c,frame,sizeof frame,1,1)==2 && dcp_host_setup(c,15)==15);
    assert(dcp_host_session_caps(c)==original && dcp_host_catalog(c,again,(size_t)n)==first_n);
    assert(!memcmp(first,again,(size_t)first_n));
    assert(dcp_host_info(d,frame,sizeof frame,1,1)==2 && dcp_host_setup(d,15)==15);
    int next_n=dcp_host_catalog(d,next,(size_t)n);assert(dcp_host_session_caps(d)==0 && next_n>0);
    assert(first_n!=next_n || memcmp(first,next,(size_t)first_n));
    free(first);free(again);free(next);dcp_host_free(c);dcp_host_free(d);

    /* DCP2 byte 6 bits 4..6: profiles 0..6 preserve admission, SETUP and ports.
     * Reject 7 and the high bit before touching any session state. */
    for (int code=0;code<=8;++code) for (int mode=0;mode<=2;++mode) {
        test_frame(frame,mode,0,1920,mode?(mode==2?6:2):0);
        frame[6]=(uint8_t)(code<<4);
        DcpHostSession *e=dcp_host_new(); assert(e);
        if (code>=7) {
            assert(dcp_host_info(e,frame,sizeof frame,1,1)==-1);
            assert(dcp_host_accepts_port(e,7135)==0);
        } else {
            assert(dcp_host_info(e,frame,sizeof frame,1,1)==mode);
            assert(dcp_host_setup(e,15)==(mode==2?15:mode==1?5:-1));
            assert(dcp_host_accepts_port(e,7135)==(mode==2));
            assert(dcp_host_accepts_port(e,7132)==(mode==2));
        }
        dcp_host_free(e);
    }
    return 0;
}
