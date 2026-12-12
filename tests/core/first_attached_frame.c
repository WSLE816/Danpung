/* Java 시험이 기록한 헤더·본문을 실제 수신 소켓과 출고 프레임 리더에 보낸다. */
#include "d_carplay_host.h"
#include <stdio.h>
#include <sys/socket.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 2) return 1;
    FILE *f = fopen(argv[1], "rb");
    unsigned char h[128], body[389], wire[518];
    if (!f) return 2;
    size_t n = fread(wire, 1, sizeof(wire), f);
    if (ferror(f) || fclose(f) || n < 16 || n == sizeof(wire)) return 3;
    int data[2], cancel[2], command[2];
    if (socketpair(AF_UNIX, SOCK_STREAM, 0, data) || pipe(cancel) || pipe(command)) return 4;
    if (write(data[1], wire, n) != (ssize_t)n || shutdown(data[1], SHUT_WR)) return 5;
    DcpFrameGrace frame = {0};
    if (read(data[0], h, 16) != 16 ||
        dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_HEADER, h, sizeof h,
                            16, -6722, 200, DCP_DEFAULT_CAP_MS)) return 6;
    if (h[0] != 133 || h[1] != 1 || h[2] || h[3]) return 7;
    if (dcp_read_frame_part(&frame, data[0], cancel[0], command[0], DCP_BODY, body, sizeof body,
                            0, -6722, 200, DCP_DEFAULT_CAP_MS)) return 8;
    if (frame.got != 517 || frame.expected != 517 || n != 517) return 9;
    for (unsigned i=0; i<sizeof body; ++i) if (body[i] != (unsigned char)(37*i+11)) return 10;
    for (unsigned i=0; i<2; ++i) { close(data[i]); close(cancel[i]); close(command[i]); }
    return 0;
}
