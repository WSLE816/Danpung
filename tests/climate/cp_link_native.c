/* Rust 링크 워커의 실제 파일, 이전 세대 중첩, 동시 생산자와 종료 회수를 검사한다. */
#include "d_carplay_host.h"
#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#define LINK_FILE "danpung-cpc.link"
static uint32_t tick = 100;
static DcpLinkWorker *begin(int generation) {
    DcpLinkWorker *worker = dcp_link_start((const uint8_t *)".", 1, generation);
    assert(worker);
    return worker;
}
static void event(DcpLinkWorker *worker, uint32_t kind, int a, int b, int c, int d) {
    DcpLinkEvent input = {kind,tick,a,b,c,d};
    assert(dcp_link_event(worker,&input) == 1);
}
static void finish(DcpLinkWorker *worker) {
    uint32_t drops = ~0u;
    assert(dcp_link_finish(worker, &drops) == 0 && drops == 0);
}
static int read_key(const char *path,const char *wanted) {
    FILE *f=fopen(path,"r"); assert(f);
    char line[768];
    size_t size=fread(line,1,sizeof(line)-1,f);
    assert(size && size<sizeof(line)-1 && line[size-1]=='\n' && feof(f) && !ferror(f));
    line[size]='\0';
    assert(fclose(f)==0);
    char *save=NULL, *part=strtok_r(line, " \n",&save);
    int count=0, found=0, value=0;
    while (part) {
        char *sep=strchr(part,'='), *end=NULL;
        assert(sep);
        *sep++=0;
        long n=strtol(sep,&end,10);
        assert(*sep && !*end);
        ++count;
        if(!strcmp(part,wanted)){assert(!found); found=1; value=(int)n;}
        part=strtok_r(NULL," \n",&save);
    }
    assert(count==28 && found);
    return value;
}
static void await_key(const char *path,const char *key,int want) {
    for(int i=0;i<300;++i) {
        if(!access(path,F_OK) && read_key(path,key)==want) return;
        usleep(10000);
    }
    fprintf(stderr,"missing %s %s=%d\n",path,key,want);
    abort();
}
static void remains_absent(const char *path) {
    /* 생산자는 비차단이고 보통 100 ms마다 내보낸다. 여러 기록 주기 동안 확인한다. */
    for(int i=0;i<35;++i) {
        errno=0;
        assert(access(path,F_OK)<0 && errno==ENOENT);
        usleep(10000);
    }
}
static void secure_file(const char *path) {
    struct stat s; assert(!lstat(path,&s) && S_ISREG(s.st_mode) && (s.st_mode & 0777)==0600);
}
static void request(DcpLinkWorker *w,const char *p) {
    assert(dcp_link_request(w,(const uint8_t *)p,strlen(p),tick)==1);
}
struct producer {DcpLinkWorker *worker; DcpLinkEvent ev; unsigned dropped,accepted;};
static pthread_mutex_t first_submit = PTHREAD_MUTEX_INITIALIZER;
static pthread_barrier_t producers_ready;
static void *race(void *arg) {
    struct producer *p=arg;
    /* 이 세대에는 KA/LP 두 건만 선행한다. 첫 두 전송은 생산자 락 경쟁 없이
     * 빈자리가 있는 실제 링에 넣고, 나머지 각 95건은 동시에 전송한다. */
    assert(pthread_mutex_lock(&first_submit)==0);
    int rc=dcp_link_event(p->worker,&p->ev);
    assert(pthread_mutex_unlock(&first_submit)==0);
    assert(rc==1);
    ++p->accepted;
    rc=pthread_barrier_wait(&producers_ready);
    assert(rc==0 || rc==PTHREAD_BARRIER_SERIAL_THREAD);
    for(int i=1;i<96;i++) {
        int rc=dcp_link_event(p->worker,&p->ev);
        assert(rc==0 || rc==1);
        if(rc) ++p->accepted; else ++p->dropped;
    }
    return NULL;
}
int main(void) {
    DcpLinkWorker *first=begin(1);
    remains_absent(LINK_FILE);
    event(first,DCP_KEEPALIVE,1,0,0,0);event(first,DCP_LOW_POWER,1,0,0,0);
    event(first,DCP_GRACE,1,0,0,0);event(first,DCP_GRACE,2,0,0,0);
    request(first,"RTSP/1.0");tick=105;event(first,DCP_MAIN_AUDIO,0,0,0,0);
    tick=110;event(first,DCP_FRAME,0,0,0,0);
    remains_absent(LINK_FILE);
    tick=115;event(first,DCP_SCREEN,1,128,8,-6722);
    tick=120;request(first,"HTTP/1.1");
    tick=125;event(first,DCP_END,4,0,0,0);
    await_key(LINK_FILE,"first_end",4);
    assert(read_key(LINK_FILE,"dt_rtsp_ms")==25 && read_key(LINK_FILE,"dt_aud_ms")==20);
    assert(read_key(LINK_FILE,"dt_scr_ms")==15 && read_key(LINK_FILE,"dt_scr_end_ms")==10);
    DcpLinkWorker *second=begin(2);
    remains_absent(LINK_FILE);
    assert(read_key(LINK_FILE ".prev","gen")==1);
    tick=140;event(first,DCP_END,2,-20,0,0);
    event(second,DCP_KEEPALIVE,1,0,0,0);event(second,DCP_LOW_POWER,1,0,0,0);
    struct producer x={second,{DCP_END,tick,1,-71,0,0},0,0};
    struct producer y={second,{DCP_SCREEN,tick,2,80,16,-6722},0,0};
    pthread_t tx,ty;
    assert(pthread_barrier_init(&producers_ready,NULL,2)==0);
    assert(!pthread_create(&tx,NULL,race,&x) && !pthread_create(&ty,NULL,race,&y));
    assert(!pthread_join(tx,NULL) && !pthread_join(ty,NULL));
    assert(x.accepted && y.accepted);
    assert(x.accepted+x.dropped==96 && y.accepted+y.dropped==96);
    assert(pthread_barrier_destroy(&producers_ready)==0 && pthread_mutex_destroy(&first_submit)==0);
    finish(first);
    uint32_t drops=0;
    assert(dcp_link_finish(second,&drops)==0 && drops==x.dropped+y.dropped);
    assert(read_key(LINK_FILE,"gen")==2 && read_key(LINK_FILE,"first_end")==1);
    assert(read_key(LINK_FILE,"ka_prof")==1 && read_key(LINK_FILE,"lp_neg")==1);
    assert(read_key(LINK_FILE,"scr_exp")==80 && read_key(LINK_FILE ".prev","scr_exp")==128);
    assert(read_key(LINK_FILE ".prev","gen")==1 && read_key(LINK_FILE ".prev","real_end")==2);
    assert(read_key(LINK_FILE ".prev","dt_http_ms")==20);
    secure_file(LINK_FILE);secure_file(LINK_FILE ".prev");
    DcpLinkWorker *quiet=begin(3);
    event(quiet,DCP_KEEPALIVE,3,0,0,0);event(quiet,DCP_LOW_POWER,1,0,0,0);finish(quiet);
    remains_absent(LINK_FILE);assert(read_key(LINK_FILE ".prev","gen")==2);
    finish(begin(4));
    remains_absent(LINK_FILE);assert(read_key(LINK_FILE ".prev","gen")==2);
    FILE *canary=fopen("unrelated","w");assert(canary && fputs("keep",canary)>=0 && !fclose(canary));
    assert(!symlink("unrelated",LINK_FILE));
    DcpLinkWorker *recovered=begin(5);
    event(recovered,DCP_END,1,-3,0,0);
    finish(recovered);
    secure_file(LINK_FILE);
    assert(read_key(LINK_FILE,"gen")==5 && read_key(LINK_FILE,"end_err")==-3);
    assert(access(LINK_FILE ".tmp",F_OK)!=0 && access(LINK_FILE ".prev.tmp",F_OK)!=0);
    char check[6]={0};canary=fopen("unrelated","r");
    assert(canary && fread(check,1,5,canary)==4 && !strcmp(check,"keep") && !fclose(canary));
    assert(!mkdir("late",0700) && !chdir("late"));
    first=begin(1);event(first,DCP_FRAME,0,0,0,0);second=begin(2);
    remains_absent(LINK_FILE);remains_absent(LINK_FILE ".prev");
    event(first,DCP_SCREEN,2,72,5,-6722);
    await_key(LINK_FILE ".prev","gen",1);remains_absent(LINK_FILE);
    event(second,DCP_END,1,-71,0,0);finish(second);finish(first);
    assert(read_key(LINK_FILE,"gen")==2 && read_key(LINK_FILE,"first_end")==1);
    assert(read_key(LINK_FILE ".prev","last_scr_err")==-6722);
    assert(!mkdir("criteria",0700) && !chdir("criteria"));
    DcpLinkWorker *criteria=begin(1);
    request(criteria,"HTTP/1.1");
    finish(criteria);
    remains_absent(LINK_FILE);
    criteria=begin(2);
    event(criteria,DCP_GRACE,2,0,0,0);
    finish(criteria);
    remains_absent(LINK_FILE);
    for(int reason=3;reason<=4;++reason) {
        criteria=begin(reason);
        event(criteria,DCP_GRACE,reason,0,0,0);
        await_key(LINK_FILE,"gen",reason);
        finish(criteria);
    }
    criteria=begin(5);
    request(criteria,"RTSP/1.0");
    remains_absent(LINK_FILE);
    finish(criteria);
    assert(read_key(LINK_FILE,"gen")==5 && read_key(LINK_FILE ".prev","gen")==4);
    puts("generation rotation and concurrent callbacks passed");
    return 0;
}
