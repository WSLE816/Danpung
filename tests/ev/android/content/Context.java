// SPDX-License-Identifier: GPL-3.0-or-later
package android.content;

public abstract class Context {
    public abstract void sendBroadcast(Intent intent, String permission);

    // Standalone app_process is not a registered Android application.
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter,
            String permission, android.os.Handler handler) {
        throw new SecurityException("Unable to find app for caller");
    }
}
