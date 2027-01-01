// SPDX-License-Identifier: GPL-3.0-or-later
package android.app;
import android.content.*;

interface IApplicationThread {}

public interface IActivityManager {
    int startActivity(IApplicationThread caller, String pkg, Intent intent, String type,
            android.os.IBinder to, String who, int request, int flags, String path,
            android.os.ParcelFileDescriptor fd, android.os.Bundle options);
}
