/* 첫 헤더 부재, 완성 뒤 비전면, 본문 도중 정지를 제품 리더로 구별한다. */
#define main standard_suite
#include "screen_grace_test.c"
#undef main

int main(int argc,char **argv) {
    CHECK(argc==2);
    struct cpc_screen_io io=fixture();
    struct cpc_screen_frame f;
    unsigned char h[128],body[16]; unsigned frames=0;
    if(strcmp(argv[1],"absent")==0){
        cpc_screen_frame_begin(&f);
        CHECK(cpc_screen_read_part(&f,&io,CPC_SCREEN_HEADER,h,sizeof(h),0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_TIMEOUT);
        CHECK(!f.got && !f.header_done);
    } else {
        buffered_header(&f,&io,h); fill(body,128,sizeof(body));
        CHECK(!cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,sizeof(body),sizeof(body),0));
        expect_bytes(h,0,128);expect_bytes(body,128,sizeof(body));frames++;
        if(strcmp(argv[1],"stalled")==0) {
            buffered_header(&f,&io,h);add(&io,2,0,0,-6753);
            CHECK(cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,sizeof(body),3,CPC_SCREEN_TIMEOUT)==-6753);
            CHECK(f.got==131 && f.got<f.expected);
        }else CHECK(strcmp(argv[1],"complete")==0);
    }
    printf("%u\n",frames);return 0;
}
