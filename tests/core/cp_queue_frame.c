/* 실제 프레임 재조립의 결과를 같은 ARM 세션의 DPS1 발행에 넘긴다. */
#define main original_screen_cases
#include "screen_grace_test.c"
#undef main
int main(int argc,char **argv) {
    CHECK(argc==3);
    unsigned sequence=(unsigned)strtoul(argv[2],NULL,10);
    CHECK(sequence>0 && sequence<=255);
    int stalled=!strcmp(argv[1],"stalled");
    CHECK(stalled||!strcmp(argv[1],"ok"));
    enum { TOTAL=197769, GOT=20272 };
    unsigned char head[128],body[TOTAL-128];
    struct cpc_screen_frame f;
    struct cpc_screen_io io=fixture();
    unsigned start=io.now;
    buffered_header(&f,&io,head);
    fill(body,128,GOT-128);body[0]=(unsigned char)sequence;io.cursor=GOT;
    add(&io,stalled?DCP_DEFAULT_CAP_MS+1:1,TOTAL-GOT,0,0);
    int rc=cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,TOTAL-128,GOT-128,CPC_SCREEN_TIMEOUT);
    CHECK(f.got==(stalled?GOT:TOTAL));
    CHECK(rc==(stalled?CPC_SCREEN_TIMEOUT:0));
    CHECK(body[0]==sequence);
    if(!rc){expect_bytes(head,0,128);expect_bytes(body+1,129,TOTAL-129);}
    printf("%d %u %u\n",rc,f.got,io.now-start);return 0;
}
