// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.Socket;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;

/**
 * 차량(KitKat)의 HttpsURLConnection처럼 실패한 요청을 다시 시도하는 시험용 클라이언트. PC의 Java는 이렇게 하지 않아 차이를 놓친다.
 *
 * <p>V039와 V040의 okhttp.odex에서 확인한 순서다. 주소마다 보통 TLS로 연결한다. TLS 협상이 실패하면 같은 주소에 SSLv3로 바로, 그 밖의
 * 오류면 다른 주소를 먼저 시도한 뒤 다시 연결한다. 인증서 오류와 ProtocolException만 다시 시도하지 않는다. 남은 주소가 없으면 마지막
 * 오류를 던진다. 시험 서버가 호스트를 알 수 있도록 TLS 앞에 CONNECT를 보내는 것만 다르다.
 */
final class KitKatHttps extends HttpsURLConnection {
    /** TCP 연결 하나. 시험은 여기서 멈추거나 실패하게 한다. */
    interface Dial { Socket dial(InetSocketAddress address, int timeoutMs) throws IOException; }

    static final Dial DIRECT = (address, timeoutMs) -> {
        Socket socket = new Socket();
        socket.connect(address, timeoutMs);
        return socket;
    };

    /** 인증서의 DNS 이름과 같은지 본다. PC의 Java에 들어 있는 기본 확인기는 언제나 거절한다. */
    static final HostnameVerifier NAMES = (host, session) -> {
        try {
            Certificate first = session.getPeerCertificates()[0];
            for (List<?> name : ((X509Certificate) first).getSubjectAlternativeNames()) if (host.equals(name.get(1))) return true;
        } catch (IOException | CertificateException broken) {
            // 아래에서 거절한다.
        }
        return false;
    };

    private final List<InetSocketAddress> addresses;
    private final Dial dial;
    private final Map<String, String> asked = new TreeMap<>(String.CASE_INSENSITIVE_ORDER), answer = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private Socket socket;
    private InputStream body;
    private IOException failure;

    KitKatHttps(URL url, List<InetSocketAddress> addresses, Dial dial) {
        super(url);
        this.addresses = addresses;
        this.dial = dial;
        asked.put("Host", url.getHost());
        asked.put("Connection", "Keep-Alive");
        asked.put("Accept-Encoding", "gzip");
        asked.put("User-Agent", "Dalvik/1.6.0 (Linux; U; Android 4.4.2; CAR Build/1)");
    }

    @Override public void setRequestProperty(String name, String value) { asked.put(name, value); }

    @Override public int getResponseCode() throws IOException {
        if (failure != null) throw failure;
        if (responseCode > 0) return responseCode;
        LinkedList<Route> routes = new LinkedList<>();
        for (InetSocketAddress address : addresses) routes.add(new Route(address, true));
        while (true) {
            Route route = routes.removeFirst();
            try {
                if (route.address.isUnresolved()) throw new UnknownHostException(route.address.getHostString());
                attempt(route.address, route.modern);
                return responseCode;
            } catch (IOException e) {
                boolean handshake = e instanceof SSLHandshakeException;
                if (route.modern && handshake) routes.addFirst(new Route(route.address, false));
                else if (route.modern) routes.addLast(new Route(route.address, false));
                if (e instanceof ProtocolException || handshake && e.getCause() instanceof CertificateException || routes.isEmpty())
                    throw failure = e;
                disconnect();
            }
        }
    }

    private static final class Route {
        final InetSocketAddress address;
        final boolean modern;
        Route(InetSocketAddress address, boolean modern) { this.address = address; this.modern = modern; }
    }

    private void attempt(InetSocketAddress address, boolean modern) throws IOException {
        socket = dial.dial(address, getConnectTimeout());
        socket.setSoTimeout(getReadTimeout());
        String host = url.getHost();
        send("CONNECT " + host + ":443 HTTP/1.1\r\n\r\n");
        while (!line(socket.getInputStream()).isEmpty()) { }
        SSLSocket tls = (SSLSocket) getSSLSocketFactory().createSocket(socket, host, 443, true);
        socket = tls;
        if (!modern) tls.setEnabledProtocols(new String[] {"SSLv3"});
        tls.startHandshake();
        if (!getHostnameVerifier().verify(host, tls.getSession())) throw new IOException("Hostname '" + host + "' was not verified");
        StringBuilder request = new StringBuilder("GET " + url.getFile() + " HTTP/1.1\r\n");
        for (Map.Entry<String, String> header : asked.entrySet()) request.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        send(request.append("\r\n").toString());
        InputStream in = tls.getInputStream();
        int status = Integer.parseInt(line(in).split(" ")[1]);
        for (String header = line(in); !header.isEmpty(); header = line(in))
            answer.put(header.substring(0, header.indexOf(':')), header.substring(header.indexOf(':') + 1).trim());
        body = new Body(in);
        responseCode = status;
    }

    private void send(String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) throw new IOException("unexpected end of stream");
            if (c != '\r') out.write(c);
        }
        return out.toString("UTF-8");
    }

    /** Content-Length나 chunked로 정해진 만큼만 읽는다. 둘 다 없으면 연결이 끝날 때까지다. */
    private final class Body extends InputStream {
        private final InputStream in;
        private final boolean chunked = "chunked".equals(answer.get("Transfer-Encoding"));
        private long left = chunked ? 0 : answer.containsKey("Content-Length") ? Long.parseLong(answer.get("Content-Length")) : -1;
        private boolean started, done;

        Body(InputStream in) { this.in = in; }

        @Override public int read() { throw new UnsupportedOperationException(); }

        @Override public int read(byte[] buffer, int from, int size) throws IOException {
            if (chunked && left == 0 && !done) {
                if (started) line(in);
                started = true;
                left = Long.parseLong(line(in), 16);
                done = left == 0;
            }
            if (left == 0) return -1;
            int n = in.read(buffer, from, left < 0 ? size : (int) Math.min(size, left));
            if (n < 0 && left > 0) throw new IOException("unexpected end of stream");
            if (n > 0 && left > 0) left -= n;
            return n;
        }
    }

    @Override public InputStream getInputStream() throws IOException {
        getResponseCode();
        return body;
    }

    @Override public String getHeaderField(String name) { return answer.get(name); }

    @Override public void disconnect() {
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
            // 이미 닫혔다.
        }
    }

    @Override public void connect() throws IOException { getResponseCode(); }
    @Override public boolean usingProxy() { return false; }
    @Override public String getCipherSuite() { return null; }
    @Override public Certificate[] getLocalCertificates() { return null; }
    @Override public Certificate[] getServerCertificates() { return null; }
}
