/* SPDX-License-Identifier: GPL-3.0-or-later */
#define _POSIX_C_SOURCE 200809L
#include "d_carplay_host.h"

#include <assert.h>
#include <errno.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

enum { FRAME_SIZE = 197769, HEADER_SIZE = 128, INITIAL_BYTES = 20272 };

static uint8_t sample(size_t pos) {
    return (uint8_t)(pos * 37 + 19);
}

static int64_t monotonic_ms(void) {
    struct timespec t;
    assert(!clock_gettime(CLOCK_MONOTONIC, &t));
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void *write_tail(void *arg) {
    const int fd = *(const int *)arg;
    /* 순정 200 ms 타임아웃 시점부터 674 ms 뒤에 나머지 바이트가 도착한다. */
    struct timespec pause = {.tv_nsec = 674000000};
    while (nanosleep(&pause, &pause) < 0)
        assert(errno == EINTR);

    uint8_t chunk[8192];
    for (size_t pos = INITIAL_BYTES; pos < FRAME_SIZE;) {
        size_t len = FRAME_SIZE - pos;
        if (len > sizeof chunk)
            len = sizeof chunk;
        for (size_t i = 0; i < len; ++i)
            chunk[i] = sample(pos + i);
        ssize_t n = send(fd, chunk, len, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR)
            continue;
        if (n <= 0)
            return arg;
        pos += (size_t)n;
    }
    return NULL;
}

static void replay(int recover) {
    int data[2], cancel[2], command[2];
    assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, data));
    assert(!pipe(cancel));
    assert(!pipe(command));
    DcpFrameGrace frame = {0};
    uint8_t *bytes = malloc(FRAME_SIZE);
    assert(bytes);
    memset(bytes, 0xCD, FRAME_SIZE);
    for (size_t i = 0; i < INITIAL_BYTES; ++i)
        bytes[i] = sample(i);

    uint32_t cap = recover ? DCP_DEFAULT_CAP_MS : 600;
    assert(!dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_HEADER,
                                bytes, HEADER_SIZE, HEADER_SIZE, 0, 45000, cap));
    pthread_t producer;
    if (recover)
        assert(!pthread_create(&producer, NULL, write_tail, &data[1]));
    int64_t start = monotonic_ms();
    int rc = dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_BODY,
                                 bytes + HEADER_SIZE, FRAME_SIZE - HEADER_SIZE,
                                 INITIAL_BYTES - HEADER_SIZE, -6722, 45000, cap);
    int64_t elapsed = monotonic_ms() - start;
    if (recover) {
        if (rc != 0)
            assert(!shutdown(data[0], SHUT_RDWR));
        void *write_error;
        assert(!pthread_join(producer, &write_error));
        assert(!write_error);
    }
    assert(frame.expected == FRAME_SIZE);
    assert(frame.got == (uint32_t)(recover ? FRAME_SIZE : INITIAL_BYTES));
    assert(rc == (recover ? 0 : -6722));
    for (size_t i = 0; i < frame.got; ++i)
        assert(bytes[i] == sample(i));
    for (size_t i = frame.got; i < FRAME_SIZE; ++i)
        assert(bytes[i] == 0xCD);
    printf("frame cap=%u elapsed_ms=%lld rc=%d got=%u expected=%u\n",
           cap, (long long)elapsed, rc, frame.got, frame.expected);
    close(data[0]);
    close(data[1]);
    close(cancel[0]);
    close(cancel[1]);
    close(command[0]);
    close(command[1]);
    free(bytes);
}

void queue_frame_test(void) {
    replay(0);
    replay(1);
}
