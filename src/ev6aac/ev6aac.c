/* SPDX-License-Identifier: GPL-3.0-or-later
 * Test-only ARM caller for the original five AudioConverter symbols.
 * See ev6aac.rs for the implementation. This file is never linked into libev6aac.so.
 * The guest uses synthetic codecs and buffers only.
 */
typedef unsigned int U;
typedef struct { U rate, format, flags, bytes, frames, stride, channels, bits, reserved; } Format;
typedef struct { U count; struct { U channels, bytes; unsigned char *data; } first; } List;
typedef struct { long long start; U frames, bytes; } Packet;
typedef int (*Input)(void *, U *, List *, Packet **, void *);
extern void *dlopen(const char *, int);
extern void *dlsym(void *, const char *);
extern char *dlerror(void);
extern int write(int, const void *, unsigned);
extern unsigned strlen(const char *);
_Static_assert(sizeof(Format)==36 && sizeof(Packet)==16 && sizeof(List)==16, "ARM converter ABI");

static unsigned char pcm[3840];
static int calls;
static int read_packet(void *c, U *n, List *list, Packet **desc, void *user) {
    (void)c; (void)n; (void)desc;
    if (++calls > 8) return -1;
    list->first.data = pcm;
    list->first.bytes = user ? 1 : sizeof(pcm);
    return 0;
}

int guest_main(int argc, char **argv) {
    void *lib = dlopen("libev6aac.so", 0), *c = 0;
    if (argc != 2) return 13;
    if (!lib) {
        const char *why = dlerror();
        if (why) write(2, why, strlen(why));
        return 1;
    }
    int (*create)(const Format *, const Format *, void **) = dlsym(lib, "ev6_AudioConverterNew");
    int (*dispose)(void *) = dlsym(lib, "ev6_AudioConverterDispose");
    int (*reset)(void *) = dlsym(lib, "ev6_AudioConverterReset");
    int (*set)(void *, U, U, const void *) = dlsym(lib, "ev6_AudioConverterSetProperty");
    int (*fill)(void *, Input, void *, U *, List *, Packet *) = dlsym(lib, "ev6_AudioConverterFillComplexBuffer");
    if (!create || !dispose || !reset || !set || !fill) return 2;
    Format in = {48000, 0x6c70636d, 0, 0, 1, 4, 2, 16, 0}, out = in;
    out.format = 0x6f707573; out.frames = 960;
    if (reset(0) != -6705 || dispose(0) != -6705 || create(&in, &in, &c) != -6735 || c) return 3;
    int rc = create(&in, &out, &c);
    if (argv[1][0] == 'm') return rc == -6735 && !c ? 0 : 4;
    if (rc || !c || set(c, 1, 0, 0)) return 5;
    unsigned char data[128];
    U count = 1;
    Packet desc = {-1, 9, 0};
    List list = {1, {2, sizeof(data), data}};
    if (fill(c, read_packet, 0, &count, &list, &desc) || count != 1 || list.first.bytes != 3 ||
        data[0] != 0x5a || desc.start || desc.frames || desc.bytes != 3) return 6;
    count = 1; list.first.bytes = sizeof(data); calls = 0;
    if (fill(c, read_packet, data, &count, &list, 0) != -6705 || calls != 1 || count || list.first.bytes) return 7;
    pcm[0] = 1;
    count = 1; list.first.bytes = sizeof(data); calls = 0;
    if (fill(c, read_packet, 0, &count, &list, 0) != -6705 || calls != 3 || count || list.first.bytes) return 8;
    if (reset(c) || dispose(c)) return 9;
    for (int i = 0; i < 2; ++i) {
        if (i) out.format = 0x61616320;
        if (create(&out, &in, &c) || !c) return 10;
        calls = 0;
        for (int j = 0; j < 2; ++j) {
            count = 2; list.first.bytes = sizeof(data);
            if (fill(c, read_packet, 0, &count, &list, 0) || count != 2 || list.first.bytes != 8 ||
                calls != 1 || data[0] != (i ? 41 : 21) + 4*j) return 11;
        }
        if (reset(c) || dispose(c)) return 12;
    }
    return 0;
}
