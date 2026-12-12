/* 합성 입력을 프레임 리더에 통과시킨 뒤 같은 세대의 링크 기록과 비교한다. */
#define _GNU_SOURCE
#include <dirent.h>
typedef DIR history_fd_directory;
#define main original_link_suite
#include "../climate/cp_link_native.c"
#undef main
#define main original_screen_suite
#include "screen_grace_test.c"
#undef main

static DcpLinkWorker *worker;
static unsigned read_frame(unsigned gen, unsigned wait, int expected) {
    enum { total = 197769, received = 20272, header_len = CPC_SCREEN_HEADER_BYTES };
    unsigned char header[header_len], *body = malloc(total-header_len);
    CHECK(body != NULL);
    struct cpc_screen_frame f;
    struct cpc_screen_io io = fixture();
    buffered_header(&f, &io, header);
    fill(body,header_len,received-header_len);
    io.cursor = received;
    add(&io,wait,total-received,0,0);
    int rc = cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,total-header_len,
                                  received-header_len,CPC_SCREEN_TIMEOUT);
    CHECK(rc == expected && f.expected == total);
    if (!rc) {
        CHECK(f.got == total);
        expect_bytes(header,0,header_len);
        expect_bytes(body,header_len,total-header_len);
        event(worker,DCP_FRAME,0,0,0,0);
    } else {
        CHECK(f.got == received);
        event(worker,DCP_SCREEN,2,total,f.got,rc);
        await_key(LINK_FILE,"scr_got",received);
        CHECK(read_key(LINK_FILE,"gen") == (int)gen);
        CHECK(read_key(LINK_FILE,"scr_got") == received);
    }
    free(body);
    return rc == 0;
}

static int open_fds(void) {
    history_fd_directory *dir=opendir("/proc/self/fd");
    CHECK(dir);
    int n=0;
    const int scan_fd=dirfd(dir);
    struct dirent *entry;
    while ((entry=readdir(dir)) != NULL) {
        char *end=NULL;
        long fd=strtol(entry->d_name,&end,10);
        if(end!=entry->d_name && *end=='\0' && fd!=scan_fd) n++;
    }
    CHECK(closedir(dir)==0);
    return n;
}

static void churn(void) {
    unsigned gen=0;
    int base=open_fds();
    for (unsigned cycle=0; cycle<16; cycle++) {
        for (unsigned i=0;i<4;i++) {
            worker=begin((int)++gen);
            CHECK(read_frame(gen,20,0)==1);
            if(i==1 || i==3) CHECK(read_frame(gen,30000,CPC_SCREEN_TIMEOUT)==0);
            if(i==2) tick-=1; else tick+=17;
            event(worker,DCP_END,1,-71,0,0);
            event(worker,DCP_END,1,-71,0,0);
            finish(worker);
            CHECK(read_key(LINK_FILE,"gen") == (int)gen);
            CHECK(open_fds()==base);
        }
    }
    printf("sessions=%u fd_base=%d fd_final=%d\n",gen,base,open_fds());
}

int main(int argc, char **argv) {
    CHECK(argc == 2);
    if (!strcmp(argv[1],"churn")) { churn(); return 0; }
    unsigned ends = 0, frames = 0, gen = 1, manual = 0;
    worker=begin(gen);
    frames += read_frame(gen,1,0);
    if (!strcmp(argv[1],"control-live")) {
        tick += 10000; request(worker,"RTSP/1.0");
        frames += read_frame(gen,30000,CPC_SCREEN_TIMEOUT);
        tick += 31000; event(worker,DCP_MAIN_AUDIO,0,0,0,0);
        CHECK(read_key(LINK_FILE,"first_end") == 0);
        CHECK(read_key(LINK_FILE,"gen") == (int)gen);
        finish(worker);
        return 0;
    }
    int twice = !strcmp(argv[1],"two-stalls");
    int first = !strcmp(argv[1],"final-one"), second = !strcmp(argv[1],"final-two");
    CHECK(first || second || twice || !strcmp(argv[1],"manual"));
    if (first || second || twice) {
        frames += read_frame(gen,30000,CPC_SCREEN_TIMEOUT);
        tick += first ? 30980 : second ? 31190 : 30000;
        event(worker,DCP_END,1,-71,0,0); finish(worker); ends++;
        CHECK(read_key(LINK_FILE,"real_end") == 1);
        tick += first ? 5810 : second ? 5460 : 7700;
        worker=begin(++gen);
        CHECK(access(LINK_FILE,F_OK)!=0 && read_key(LINK_FILE ".prev","gen") == 1);
        frames += read_frame(gen,10,0);
    }
    if (twice || (!first && !second)) {
        for (int i = 0; i < (twice ? 2 : 1); i++) {
            frames += read_frame(gen,30000,CPC_SCREEN_TIMEOUT);
            tick += twice ? (i ? 37230 : 56040) : 108350;
            CHECK(read_key(LINK_FILE,"gen") == (int)gen);
            CHECK(read_key(LINK_FILE,"first_end") == 0);
            /* 수동 재개 후의 입력. 자동 복구 성공으로 집계하지 않는다. */
            manual++;
            frames += read_frame(gen,200,0);
        }
    }
    finish(worker);
    CHECK(ends == (unsigned)(first || second || twice));
    CHECK(frames == (unsigned)(twice ? 4 : 2));
    printf("complete_frames=%u full_ends=%u manual_reentries=%u\n",frames,ends,manual);
    return 0;
}
