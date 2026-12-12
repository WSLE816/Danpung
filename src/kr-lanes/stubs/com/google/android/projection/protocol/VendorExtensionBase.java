package com.google.android.projection.protocol;

public abstract class VendorExtensionBase {
    public VendorExtensionBase(GalReceiver receiver) {
    }

    public boolean create(int serviceId, long nativeGalReceiver) {
        throw new UnsupportedOperationException("stub");
    }

    public void destroy() {
        throw new UnsupportedOperationException("stub");
    }

    protected abstract String[] getPackageWhitelist();

    protected abstract String getServiceName();

    protected abstract void onChannelClosed();

    protected abstract void onChannelOpened();

    protected abstract int onMessage(byte[] message);

    protected void sendData(byte[] message) {
        throw new UnsupportedOperationException("stub");
    }
}
