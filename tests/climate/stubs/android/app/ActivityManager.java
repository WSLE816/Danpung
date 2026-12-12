package android.app;

import android.content.ComponentName;
import java.util.Collections;
import java.util.List;

public class ActivityManager {
    public static class RunningTaskInfo { public ComponentName topActivity; }
    public static class RunningAppProcessInfo {
        public int pid = 42, uid = 1000;
        public String processName = "com.daudio.app.dipo";
        public String[] pkgList = {processName};
    }
    public List<RunningTaskInfo> getRunningTasks(int count) { return Collections.emptyList(); }
    public List<RunningAppProcessInfo> getRunningAppProcesses() { return Collections.singletonList(new RunningAppProcessInfo()); }
}
