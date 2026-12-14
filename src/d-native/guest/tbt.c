/* SPDX-License-Identifier: GPL-3.0-or-later */
/* API 19 guest. Use the function pointer from the tested DSO's RegisterNatives
   table and a local numeric test receiver inside the isolated network namespace. */
extern int socket(int, int, int), bind(int, const void *, unsigned), listen(int, int);
extern int accept(int, void *, void *), pipe(int *), fork(void), waitpid(int, int *, int);
extern int read(int, void *, unsigned), write(int, const void *, unsigned), close(int);
extern void _exit(int);
extern int strcmp(const char *, const char *), memcmp(const void *, const void *, unsigned);
extern int poll(void *, unsigned, int);

#include "tbt.h"
enum event { COLD, WRONG, LOOKUP_FAILED, CANCELLED, CHECK_FAILED, REFUSED, SENT, CLEAR, LOST };
static void *expected_env, *expected_class;
static int *exception, checked, lookup, key, failed;
static enum event current;

static void *guard_id(void *env, void *cls, const char *name, const char *proto) {
    if (env != expected_env || cls != expected_class || strcmp(name, "canSubmitPrimaryTbt")
        || strcmp(proto, "()Z") || *exception) failed = 1;
    ++lookup;
    if (current == LOOKUP_FAILED) { *exception = 1; return 0; }
    return &key;
}
static unsigned char guard(void *env, void *cls, void *method, const void *args) {
    if (env != expected_env || cls != expected_class || method != &key || args || *exception) failed = 1;
    ++checked;
    if (current == CHECK_FAILED) { *exception = 1; return 0; }
    return current != CANCELLED;
}

static int ready(int fd) {
    struct { int fd; short events, revents; } p = {fd, 1, 0};
    return poll(&p, 1, 2000) == 1 && (p.revents & (1|16));
}
static int receiver(int server) {
    const unsigned turn[] = {0x31505444,13,65535,0x43924000,0x80000000,-3,15,1,40,-1};
    const unsigned clear[] = {0x31505444,0,0,0,0,-1,0,0,0,-1};
    if (!ready(server)) return 1;
    int client = accept(server, 0, 0);
    if (client < 0) return 2;
    if (current == COLD) return 0;
    if (write(client, current == WRONG ? "DTR2" : "DTR1", 4) != 4) return 3;
    unsigned char got[40];
    if (current <= CHECK_FAILED)
        return ready(client) && read(client, got, sizeof got) == 0 ? 0 : 4;
    for (unsigned pos = 0; pos < sizeof got; ) {
        if (!ready(client)) return 5;
        int n = read(client, got + pos, sizeof got - pos);
        if (n <= 0) return 6;
        pos += (unsigned)n;
    }
    if (memcmp(got, current == CLEAR ? clear : turn, sizeof got)) return 7;
    if (current == LOST) return 0;
    unsigned char ack = current == REFUSED ? 2 : 0;
    if (write(client, &ack, 1) != 1) return 8;
    return ready(client) && read(client, got, sizeof got) == 0 ? 0 : 9;
}

static int invoke(send_tbt method) {
    if (current == CLEAR)
        return method(expected_env, expected_class, 0, 0, 0, 0, -1, 0, 0, 0, -1);
    return method(expected_env, expected_class, 13, 65535, 0x43924000, (int)0x80000000u, -3, 15, 1, 40, -1);
}

int run_tbt(const void **slots, void *env, void *cls, send_tbt method, int *pending, int disabled) {
    static const struct { unsigned short family; char path[108]; }
        addr = {1, "\0danpung.tbt.primary.v1"};
    int server = socket(1, 1 | 04000 | 02000000, 0);
    if (server < 0 || bind(server, &addr, 2 + sizeof("danpung.tbt.primary.v1")) || listen(server, 2))
        return 110;
    expected_env = env;
    expected_class = cls;
    exception = pending;
    slots[113] = guard_id;
    slots[119] = guard;
    if (disabled) {
        int status = invoke(method);
        if (status != 1 || lookup || accept(server, 0, 0) != -1) return 111;
    } else for (current = COLD; current <= LOST; ++current) {
        checked = lookup = 0;
        int start[2];
        if (pipe(start)) return 112;
        int pid = fork();
        if (pid < 0) return 113;
        if (!pid) {
            close(start[0]);
            if (write(start[1], "1", 1) != 1) _exit(10);
            _exit(receiver(server));
        }
        close(start[1]);
        char up;
        if (!ready(start[0]) || read(start[0], &up, 1) != 1) return 114;
        close(start[0]);
        int result = invoke(method), status = 0;
        if (waitpid(pid, &status, 0) != pid || status != 0) return 120 + 10 * current + ((status >> 8) & 15);
        int expected = current == LOST ? -1 : (current == SENT || current == CLEAR ? 0 : 1);
        if (result != expected || *exception || failed || lookup != (current >= LOOKUP_FAILED)
            || checked != (current >= CANCELLED)) return 211 + current;
        if (current == LOST && (invoke(method) != 1 || accept(server, 0, 0) != -1)) return 220;
    }
    return close(server) == 0 ? 0 : 221;
}
