package com.google.android.projection.protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Captures the actual CarControl worker's outgoing channel messages during host tests. */
public abstract class VendorExtensionBase {
    public static volatile VendorExtensionBase registered;
    public final List<byte[]> sent = Collections.synchronizedList(new ArrayList<byte[]>());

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
