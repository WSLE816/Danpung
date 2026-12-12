package android.app;

import android.content.ComponentName;
import java.util.List;

public class ActivityManager {
    public static class RunningTaskInfo {
        public ComponentName topActivity;
    }

    public List<RunningTaskInfo> getRunningTasks(int maxNum) { return null; }
}
