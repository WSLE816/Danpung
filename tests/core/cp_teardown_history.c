/* 단건 TEARDOWN·전체 종료·저전력 상태별 실제 v2 진단 파일을 확인한다. */
#define main link_suite_original
#include "../climate/cp_link_native.c"
#undef main
int main(int argc,char **argv) {
    assert(argc==2);
    DcpLinkWorker *w=begin(1);
    request(w,"RTSP/1.0");event(w,DCP_MAIN_AUDIO,0,0,0,0);event(w,DCP_FRAME,0,0,0,0);
    int cause=0, error=0;
    if(!strcmp(argv[1],"partial")) cause=4;
    else if(!strcmp(argv[1],"whole")) cause=3;
    else if(!strcmp(argv[1],"server")) {cause=2;error=-1;}
    else if(!strcmp(argv[1],"control")) {cause=1;error=-32;}
    else {assert(!strcmp(argv[1],"lp"));event(w,DCP_LOW_POWER,1,0,0,0);}
    if(cause) event(w,DCP_END,cause,error,0,0);
    if(cause==4){tick+=80;event(w,DCP_MAIN_AUDIO,0,0,0,0);event(w,DCP_FRAME,0,0,0,0);}
    finish(w);
    assert(read_key(LINK_FILE,"first_end")==cause && read_key(LINK_FILE,"real_end")== (cause==4?0:cause));
    if(cause) assert(read_key(LINK_FILE,"end_err")==error);
    else assert(read_key(LINK_FILE,"lp_neg")==1);
    w=begin(2);event(w,DCP_FRAME,0,0,0,0);finish(w);
    assert(read_key(LINK_FILE,"gen")==2 && read_key(LINK_FILE,"first_end")==0);
    assert(read_key(LINK_FILE ".prev","first_end")==cause);
    return 0;
}
