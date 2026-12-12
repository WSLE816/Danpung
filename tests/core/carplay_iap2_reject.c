/* 후보 iAP2 DSO에 연결된 실제 패킷 소유권을 정상 미연결 세션에서 확인한다. */
#include "../../src/d-native/guest/cpcore.c"
extern int write(int, const void *, unsigned);

int guest_main(int argc, const char **argv) {
    if (argc != 2) return 1;
    want_iap2 = 1;
    void *session = dlopen("libiap2session.so", 0);
    if (!session || !load()) return 2;
    int (*bind)(void *, void *) = fn_iap2[1];
    if (bind(&env, &iap2_class)) return 3;
    const void *table = 0;
    struct anchor *anchor = anchor_of(session, "iAP2SessionPacketCreate", 2, &table);
    if (!bound(anchor, table, sizeof(struct DIap2OpsV2)) || mapped("libCarPlayCore.so")) return 4;

    const char *names[] = {"iAP2SessionPacketCreate", "iAP2SessionMalloc",
                          "iAP2ControlSessionSendPacket", "iAP2SessionPacketDestroy", "iAP2SessionFree"};
    void *symbols[5];
    for (unsigned i = 0; i < sizeof symbols / sizeof *symbols; ++i) {
        symbols[i] = dlsym(session, names[i]);
        if (!symbols[i]) return 5;
    }
    int fd = open("observer.bin", 577, 0600);
    if (fd < 0 || write(fd, symbols, sizeof symbols) != sizeof symbols || close(fd)) return 6;
    if (!strcmp(argv[1], "locate")) return 0;
    if (strcmp(argv[1], "refuse")) return 7;
    const struct DIap2CtxV2 *ctx = anchor->ctx;
    return ctx->ops.theme_notify(ctx, 3, 7, 0, 0);
}
