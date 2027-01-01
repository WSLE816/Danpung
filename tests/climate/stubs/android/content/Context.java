package android.content;

import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import java.io.File;

public class Context {
    public static final String ACTIVITY_SERVICE = "activity", AUDIO_SERVICE = "audio", WINDOW_SERVICE = "window";
    public Object getSystemService(String name) { return ACTIVITY_SERVICE.equals(name) ? new ActivityManager() : null; }
    public boolean radioPermission;
    public int checkCallingOrSelfPermission(String name) {
        return radioPermission && "com.hkmc.permission.ACCESS_RADIO".equals(name) ? 0 : -1;
    }
    public Context getApplicationContext() { return this; }
    public ClassLoader getClassLoader() { return getClass().getClassLoader(); }
    public String getPackageName() { return ""; }
    public void startActivity(Intent intent) { throw new UnsupportedOperationException(); }
    public PackageManager getPackageManager() { throw new UnsupportedOperationException(); }
    public Resources getResources() { return null; }
    public File getFilesDir() { return new File("."); }
}
