package android.net;

import java.io.*;

/**
 * 호스트 탐지선: 0.9.7-r3의 공조 경로에는 LocalSocket이 없다(DCC4는 DAaBridge·DCL1로만 오간다).
 * 어떤 코드든 연결을 시도하면 횟수가 남고 연결은 실패한다.
 */
public class LocalSocket {
    public static volatile int connects;
    public void connect(LocalSocketAddress address) throws IOException {
        connects++;
        throw new IOException("no local climate socket on the D-native rail");
    }
    public void setSoTimeout(int timeout) {}
    public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
    public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
    public FileDescriptor getFileDescriptor() { return null; }
    public void close() throws IOException {}
}
