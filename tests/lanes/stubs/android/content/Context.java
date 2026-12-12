package android.content;

import android.os.Handler;

public abstract class Context {
    public abstract Object getSystemService(String name);

    public final java.util.List<Object[]> registered = new java.util.ArrayList<Object[]>();
    public final java.util.List<Intent> broadcasts = new java.util.ArrayList<Intent>();
    public boolean failRegister;

    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter, String broadcastPermission, Handler scheduler) {
        if (failRegister) throw new SecurityException("synthetic register failure");
        registered.add(new Object[] {receiver, filter, broadcastPermission, scheduler});
        return null;
    }

    public void sendBroadcast(Intent intent) {
        broadcasts.add(intent);
    }
}
