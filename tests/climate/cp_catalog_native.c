/* 실제 출고 카탈로그를 필터링한 bplist를 Python 독립 디코더에 돌려준다. */
#include "cp_test_policy.h"
#include <stdlib.h>
#include <stdio.h>
int main(int argc,char **argv) {
    assert(argc==3);
    int controls=atoi(argv[1]), steps=atoi(argv[2]);
    uint8_t frame[24];
    test_frame(frame,1,controls | (steps<<22),1920,2);
    DcpHostSession *s=dcp_host_new();
    assert(s && dcp_host_info(s,frame,sizeof frame,1,1)==1);
    assert(dcp_host_setup(s,15)==5);
    int n=dcp_host_catalog(s,NULL,0);
    assert(n>0);
    uint8_t *bytes=malloc((size_t)n);assert(bytes);
    assert(dcp_host_catalog(s,bytes,(size_t)n)==n);
    assert(fwrite(bytes,1,(size_t)n,stdout)==(size_t)n);
    free(bytes);dcp_host_free(s);
    return 0;
}
