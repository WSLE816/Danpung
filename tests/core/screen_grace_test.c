/* Verify the patched frame reader at its I/O interface using memory only. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <poll.h>
#include <sys/socket.h>
#include <time.h>
#include "d_carplay_host.h"

#ifndef CPC_SCREEN_GRACE_MS
#define CPC_SCREEN_GRACE_MS DCP_DEFAULT_CAP_MS
#endif
#define CPC_SCREEN_HEADER_BYTES 128u
enum { CPC_SCREEN_HEADER = DCP_HEADER, CPC_SCREEN_BODY = DCP_BODY,
       CPC_SCREEN_TIMEOUT = -6722, CPC_SCREEN_CANCEL = -6723, CPC_SCREEN_INVALID = -22,
       CPC_SCREEN_INTR = -4, CPC_SCREEN_AGAIN = -11 };
#define cpc_screen_frame DcpFrameGrace
#define cpc_screen_frame_begin(f) memset((f), 0, sizeof(*(f)))

#define CHECK(x) do { if (!(x)) { fprintf(stderr, "line %d: %s\n", __LINE__, #x); exit(1); } } while (0)

struct step {
    unsigned delay, amount;
    int poll_status, recv_status, invalidate;
};
struct cpc_screen_io {
    unsigned now, sender_left, cursor;
    int live, polls, reads, clock_calls, clock_error;
    struct step steps[8];
    unsigned count;
};
static struct cpc_screen_io fixture(void) {
    struct cpc_screen_io io = {0};
    io.now = 1000;
    io.sender_left = 45000;
    io.live = 1;
    return io;
}
static unsigned char sample(unsigned absolute) { return (unsigned char)(37u * absolute + 19u); }
static int cpc_screen_clock_ms(struct cpc_screen_io *io, unsigned *now) {
    io->clock_calls++;
    *now = io->now;
    return io->clock_error;
}
static int cpc_screen_poll(struct cpc_screen_io *io, int timeout_ms) {
    CHECK(timeout_ms > 0 && (unsigned)timeout_ms <= CPC_SCREEN_GRACE_MS && (unsigned)io->polls < io->count);
    struct step st = io->steps[io->polls++];
    if (st.delay >= (unsigned)timeout_ms) {
        io->now += (unsigned)timeout_ms;
        return CPC_SCREEN_TIMEOUT;
    }
    io->now += st.delay;
    if (st.invalidate) io->live = 0;
    return st.poll_status;
}
static int cpc_screen_recv(struct cpc_screen_io *io, unsigned char *dst,
                           unsigned size, unsigned *got) {
    struct step st = io->steps[io->polls-1];
    io->reads++;
    if (st.recv_status != 0) return st.recv_status;
    CHECK(st.amount <= size);
    for (unsigned i=0; i<st.amount; ++i) dst[i] = sample(io->cursor++);
    *got = st.amount;
    return 0;
}
/* I/O 경계만 가상화한다. 읽기·마감·순서·누적 바이트 계산은 정적 라이브러리에서 수행한다. */
static _Thread_local struct cpc_screen_io *active_io;
int __real_clock_gettime(clockid_t clock, struct timespec *time);
int __real_poll(struct pollfd *fds, nfds_t count, int ms);
ssize_t __real_recv(int fd, void *buffer, size_t len, int flags);

int __wrap_clock_gettime(clockid_t clock, struct timespec *time) {
    if (!active_io || clock != CLOCK_MONOTONIC) return __real_clock_gettime(clock, time);
    unsigned now;
    if (cpc_screen_clock_ms(active_io, &now)) return -1;
    time->tv_sec = now / 1000;
    time->tv_nsec = (long)(now % 1000) * 1000000;
    return 0;
}
int __wrap_poll(struct pollfd *fds, nfds_t count, int ms) {
    if (!active_io) return __real_poll(fds, count, ms);
    CHECK(count == 3 && fds[0].fd == 71 && fds[1].fd == 72 && fds[2].fd == 73);
    int status = cpc_screen_poll(active_io, ms);
    if (status == CPC_SCREEN_TIMEOUT) return 0;
    if (status == CPC_SCREEN_CANCEL || !active_io->live) { fds[1].revents = POLLIN; return 1; }
    if (status) { errno = -status; return -1; }
    fds[0].revents = POLLIN;
    return 1;
}
ssize_t __wrap_recv(int fd, void *buffer, size_t len, int flags) {
    if (!active_io || fd != 71) return __real_recv(fd, buffer, len, flags);
    unsigned n = 0;
    int rc = cpc_screen_recv(active_io, buffer, (unsigned)len, &n);
    if (rc == -6753) return 0;
    if (rc) { errno = -rc; return -1; }
    return n;
}
static int cpc_screen_read_part(DcpFrameGrace *frame, struct cpc_screen_io *io, unsigned phase,
                                unsigned char *buffer, unsigned len, unsigned got, int status) {
    CHECK(!active_io);
    active_io = io;
    int result = dcp_read_frame_part(frame, 71, 72, 73, phase, buffer, len, got, status,
                                     io->sender_left, CPC_SCREEN_GRACE_MS);
    active_io = NULL;
    return result;
}

static void add(struct cpc_screen_io *io, unsigned delay, unsigned size, int poll, int recv) {
    CHECK(io->count < 8);
    io->steps[io->count++] = (struct step){delay, size, poll, recv, 0};
}
static void fill(unsigned char *dst, unsigned start, unsigned size) {
    for (unsigned i=0; i<size; ++i) dst[i] = sample(start+i);
}
static void expect_bytes(const unsigned char *dst, unsigned start, unsigned size) {
    for (unsigned i=0; i<size; ++i) CHECK(dst[i] == sample(start+i));
}
static void buffered_header(struct cpc_screen_frame *f,struct cpc_screen_io *io,unsigned char *header) {
    cpc_screen_frame_begin(f);
    fill(header,0,128);
    CHECK(!cpc_screen_read_part(f,io,CPC_SCREEN_HEADER,header,128,128,0));
    CHECK(!io->polls && !io->reads && !io->clock_calls && f->header_done);
}
static void normal_and_recovery(void) {
    unsigned char header[128], body[16];
    struct cpc_screen_frame f;
    struct cpc_screen_io io=fixture();
    buffered_header(&f,&io,header);
    fill(body,128,16);
    CHECK(!cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,16,16,0));
    CHECK(!io.polls && !io.clock_calls && !f.used && f.got==144);

    /* Some header data was supplied by the ordinary reader. Both pieces of
     * this same frame must share exactly one deadline. */
    io=fixture(); cpc_screen_frame_begin(&f);
    fill(header,0,120); io.cursor=120;
    add(&io,100,8,0,0); add(&io,40,16,0,0);
    CHECK(!cpc_screen_read_part(&f,&io,CPC_SCREEN_HEADER,header,128,120,CPC_SCREEN_TIMEOUT));
    unsigned deadline=f.deadline_ms;
    CHECK(f.used && f.header_done && f.got==128 && deadline==1000+CPC_SCREEN_GRACE_MS);
    CHECK(!cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,16,0,CPC_SCREEN_TIMEOUT));
    CHECK(f.deadline_ms==deadline && f.got==144);
    expect_bytes(header,0,128); expect_bytes(body,128,16);

    /* A completed header is positive frame progress even when the first byte
     * of the body has not been returned yet. Also cover a partially read body. */
    for (unsigned partial=0; partial<=8; partial+=8) {
        io=fixture(); buffered_header(&f,&io,header);
        fill(body,128,partial); io.cursor=128+partial;
        add(&io,15,0,CPC_SCREEN_INTR,0);
        add(&io,10,0,0,CPC_SCREEN_AGAIN);
        add(&io,45,16-partial,0,0);
        CHECK(!cpc_screen_read_part(&f,&io,CPC_SCREEN_BODY,body,16,partial,CPC_SCREEN_TIMEOUT));
        CHECK(f.used && f.got==144 && f.deadline_ms==1000+CPC_SCREEN_GRACE_MS);
        expect_bytes(body,128,16);
    }
}
static void limits(void) {
    unsigned char header[128], body[16];
    struct cpc_screen_frame f;
    struct cpc_screen_io io=fixture();
    cpc_screen_frame_begin(&f);
    CHECK(cpc_screen_read_part(&f,&io,1,header,128,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_TIMEOUT);
    CHECK(!f.used && !io.polls);
    buffered_header(&f,&io,header);
    for (int i=0; i<4; ++i) add(&io,CPC_SCREEN_GRACE_MS/3-1,1,0,0);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_TIMEOUT);
    CHECK(f.got==131 && io.now==1000+CPC_SCREEN_GRACE_MS && io.reads==3);
    io=fixture(); io.sender_left=5; io.now=~0u-2u; buffered_header(&f,&io,header);
    add(&io,1,1,0,0); add(&io,10,15,0,0);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_TIMEOUT);
    CHECK(io.now==2u && f.got==129);
    io=fixture(); io.sender_left=0; buffered_header(&f,&io,header);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_TIMEOUT);
    CHECK(io.polls==0);
}
static void cancellation_and_errors(void) {
    unsigned char header[128], body[16];
    struct cpc_screen_frame f;
    struct cpc_screen_io io=fixture();
    buffered_header(&f,&io,header);
    add(&io,1,16,CPC_SCREEN_CANCEL,0);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_CANCEL && !io.reads);
    io=fixture(); buffered_header(&f,&io,header);
    add(&io,1,16,0,0); io.steps[0].invalidate=1;
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_CANCEL && !io.reads);
    io=fixture(); buffered_header(&f,&io,header);
    add(&io,1,0,0,-104);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==104);
    io=fixture(); buffered_header(&f,&io,header);
    add(&io,1,0,0,-6753);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==-6753);
    io=fixture(); buffered_header(&f,&io,header);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,8,-104)==-104 && !f.used);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,17,0)==CPC_SCREEN_INVALID);
    CHECK(cpc_screen_read_part(&f,&io,2,body,~0u,0,0)==CPC_SCREEN_INVALID);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,8,0)==CPC_SCREEN_INVALID);
    CHECK(cpc_screen_read_part(&f,&io,2,NULL,0,0,0)==0);
    io=fixture(); io.clock_error=1; buffered_header(&f,&io,header);
    CHECK(cpc_screen_read_part(&f,&io,2,body,16,0,CPC_SCREEN_TIMEOUT)==CPC_SCREEN_TIMEOUT && !io.polls);
}
int main(void) {
    normal_and_recovery(); limits(); cancellation_and_errors();
    puts("screen grace: part ordering, frame progress, shared deadline, clock wrap, cancellation and bounds passed");
    return 0;
}
