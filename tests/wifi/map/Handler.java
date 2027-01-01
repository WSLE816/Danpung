// SPDX-License-Identifier: GPL-3.0-or-later
package android.os;
public final class Handler {
    public static long delay;
    public boolean post(Runnable job) {
        SystemClock.T+=delay;
        job.run();
        return true;
    }
}
