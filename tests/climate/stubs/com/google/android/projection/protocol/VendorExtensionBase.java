package com.google.android.projection.protocol;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Captures the actual CarControl worker's outgoing channel messages during host tests. */
public abstract class VendorExtensionBase {
    public static volatile VendorExtensionBase registered;
    // The worker adds to it while a test reads it.
    public final List<byte[]> sent = new CopyOnWriteArrayList<byte[]>();

    public VendorExtensionBase(GalReceiver receiver) {}
    public static Runnable registering;
    public int serviceId;
    public boolean create(int id, long handle) {
        serviceId = id;
        registered = this;
        if (registering != null) registering.run();
        return true;
    }
    public static Runnable destroying;
    public void destroy() {
        Runnable r=destroying;
        destroying=null;
        if(r!=null)r.run();
    }
    protected abstract String[] getPackageWhitelist();
    protected abstract String getServiceName();
    protected abstract void onChannelClosed();
    protected abstract void onChannelOpened();
    protected abstract int onMessage(byte[] message);
    protected void sendData(byte[] message) { sent.add(message); }
}
