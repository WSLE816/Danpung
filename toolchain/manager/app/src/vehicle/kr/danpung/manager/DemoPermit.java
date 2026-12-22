// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

/** One foreground visit. A late reply cannot re-open an expired session. */
final class DemoPermit {
    static final String ACTION = "kr.danpung.manager.VEHICLE_DEMO";
    static final String DIPO = "com.daudio.app.dipo";
    static final int MAX_AGE = 1800;
    private static final String PREFIX = "demo_guard=1\ndemo_session=";
    private int session;
    private boolean closed;

    static boolean origin(String action, String caller, int creatorUid, int packageUid) {
        return ACTION.equals(action) && DIPO.equals(caller) && creatorUid > 0 && creatorUid == packageUid;
    }

    boolean accept(int result, String reply, long age) {
        if (closed) return false;
        if (result != 0 || reply == null || !reply.startsWith(PREFIX)
                || age < 0 || age >= MAX_AGE) return deny();
        int end = reply.endsWith("\n") ? reply.length() - 1 : reply.length();
        int first = PREFIX.length();
        if (end <= first || end > first + 4 || reply.charAt(first) == '0') return deny();
        int n = 0;
        for (int i = first; i < end; ++i) {
            int d = reply.charAt(i) - '0';
            if (d < 0 || d > 9) return deny();
            n = 10 * n + d;
        }
        if (session != 0 && n != session) return deny();
        session = n;
        return true;
    }

    private boolean deny() {
        close();
        return false;
    }

    void close() { closed = true; }
}
