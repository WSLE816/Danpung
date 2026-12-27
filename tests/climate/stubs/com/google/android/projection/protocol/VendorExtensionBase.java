package com.google.android.projection.protocol;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Captures the actual CarControl worker's outgoing channel messages during host tests. */
public abstract class VendorExtensionBase {
    public static volatile VendorExtensionBase registered;
    // The worker adds to it while a test reads it.
    public final List<byte[]> sent = new CopyOnWriteArrayList<byte[]>();

    public VendorExtensionBase(GalReceiver receiver) {}
    public boolean create(int id, long handle) { registered = this; return true; }
    public void destroy() {}
    protected abstract String[] getPackageWhitelist();
    protected abstract String getServiceName();
    protected abstract void onChannelClosed();
    protected abstract void onChannelOpened();
    protected abstract int onMessage(byte[] message);
    protected void sendData(byte[] message) { sent.add(message); }
}
