// SPDX-License-Identifier: GPL-3.0-or-later
package android.os;

/** Test-only Android API. The host test decides which filesystem events reach the app. */
public abstract class FileObserver {
    public static final int MOVED_TO = 128, CLOSE_WRITE = 8, DELETE_SELF = 1024, MOVE_SELF = 2048;
    public static volatile FileObserver last;
    public static volatile boolean denied;
    public final int mask;
    public final String directory;

    public FileObserver(String path, int events) {
        directory = path;
        mask = events;
    }

    public void startWatching() {
        if (denied) throw new SecurityException("mock watch rejected");
        last = this;
    }

    public void stopWatching() {
        if (last == this) last = null;
    }

    public abstract void onEvent(int event, String path);
}
