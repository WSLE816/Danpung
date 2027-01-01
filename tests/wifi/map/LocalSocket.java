// SPDX-License-Identifier: GPL-3.0-or-later
package android.net;
import java.io.*;
import java.util.concurrent.CountDownLatch;

public final class LocalSocket {
    private static volatile int uid;
    private static volatile String data;
    private static volatile ByteArrayOutputStream out;
    private static volatile CountDownLatch done;
    private static volatile Runnable beforeGo;
    public static void arm(int u, String value, ByteArrayOutputStream stream, CountDownLatch closed, Runnable callback) {
        uid=u; data=value; out=stream; done=closed; beforeGo=callback;
    }
    public void connect(LocalSocketAddress addr) throws IOException {
        if (!addr.name.matches("dp105\\.(aa|cp)\\.[0-9a-f]{16}") || addr.space != LocalSocketAddress.Namespace.ABSTRACT)
            throw new IOException();
    }
    public void setSoTimeout(int ms) { if (ms != 15000) throw new AssertionError(); }
    public Credentials getPeerCredentials() { return new Credentials(uid); }
    public InputStream getInputStream() throws IOException {
        if (beforeGo != null) beforeGo.run();
        return new ByteArrayInputStream(data.getBytes("US-ASCII"));
    }
    public OutputStream getOutputStream() { return out; }
    public void close() { done.countDown(); }
}
