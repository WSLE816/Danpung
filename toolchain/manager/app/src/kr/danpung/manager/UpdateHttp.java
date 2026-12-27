// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.MalformedURLException;
import java.net.NoRouteToHostException;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.security.cert.CertificateException;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;

/**
 * GitHub 전용 HTTPS GET. TLS 1.2만 쓰고, 넘겨받을 주소는 GitHub 파일 서버로 한정한다. 요청하기 전에 네트워크를 확인하고,
 * TCP로 연결한 뒤 TLS를 시작하기 전에 소켓이 실제로 쓰는 장치를 다시 확인한다. 보내는 값은 고정된 이름과 형식뿐이며
 * 차량이나 사용자를 구분할 수 있는 값은 보내지 않는다. 작업 스레드에서만 부른다.
 */
class UpdateHttp {
    static final String API = "api.github.com", SITE = "github.com";
    private static final List<String> FILES =
        Arrays.asList("release-assets.githubusercontent.com", "objects.githubusercontent.com");
    private static final int HOPS = 2;

    int connectMs = 15000, readMs = 20000, textMs = 60000, fileMs = 20 * 60000;
    private final UpdateNetwork network;
    private final SSLSocketFactory tls;

    UpdateHttp(UpdateNetwork network) throws UpdateFailure { this(network, UpdateRoots.BUNDLED); }

    UpdateHttp(UpdateNetwork network, String[] roots) throws UpdateFailure {
        this.network = network;
        try {
            SSLContext context = SSLContext.getInstance("TLSv1.2");
            context.init(null, new TrustManager[] {UpdateRoots.trust(roots)}, null);
            tls = context.getSocketFactory();
        } catch (GeneralSecurityException e) {
            throw new UpdateFailure("trust", e);
        } catch (IOException e) {
            throw new UpdateFailure("trust", e);
        }
    }

    /** 시험은 여기를 바꿔 로컬 서버로 보낸다. */
    URLConnection open(URL url) throws IOException { return url.openConnection(Proxy.NO_PROXY); }

    InetAddress[] addresses(String host) throws IOException { return InetAddress.getAllByName(host); }

    /** 주소 하나에 연결하는 제한. KitKat은 주소마다 두 번 시도하므로, 모두 답이 없어도 textMs 안에 끝나게 나눈다. */
    private int connectLimit(String host) throws IOException {
        return Math.max(1000, Math.min(connectMs, textMs / (2 * addresses(host).length)));
    }

    /** 본문을 UTF-8 글로 읽는다. limit 바이트를 넘으면 size. */
    String text(String address, int limit, UpdateWatch watch) throws UpdateFailure {
        Reply reply = get(address, 0, textMs, watch);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n = reply.read(buffer); n >= 0; n = reply.read(buffer)) {
                if (out.size() + n > limit) throw new UpdateFailure("size");
                out.write(buffer, 0, n);
            }
            return out.toString("UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new UpdateFailure("data", impossible);
        } finally {
            reply.close();
        }
    }

    /** 주소가 넘기는 곳만 읽고 따라가지 않는다. 넘기지 않으면 data. */
    String target(String address, UpdateWatch watch) throws UpdateFailure {
        Reply reply = new Reply(address(address, SITE), 0, textMs, watch);
        try {
            String next = reply.moved() ? reply.header("Location") : null;
            if (next == null) throw new UpdateFailure("data");
            return next;
        } finally {
            reply.close();
        }
    }

    /** from이 0보다 크면 그 위치부터 이어 받는다. 돌려준 응답은 200이나 206이며 부른 쪽이 닫는다. */
    Reply get(String address, long from, int budgetMs, UpdateWatch watch) throws UpdateFailure {
        URL url = address(address, API, SITE);
        for (int hop = 0; ; hop++) {
            Reply reply = new Reply(url, from, budgetMs, watch);
            boolean keep = false;
            try {
                if (!reply.moved()) {
                    if (reply.status != 200 && !(reply.status == 206 && from > 0)) throw reply.refused();
                    keep = true;
                    return reply;
                }
                String next = reply.header("Location");
                if (hop == HOPS || next == null) throw new UpdateFailure("redirect");
                url = address(next, FILES.toArray(new String[0]));
            } finally {
                if (!keep) reply.close();
            }
        }
    }

    private static URL address(String text, String... hosts) throws UpdateFailure {
        try {
            URL url = new URL(text);
            if ("https".equals(url.getProtocol()) && Arrays.asList(hosts).contains(url.getHost())
                    && (url.getPort() == -1 || url.getPort() == 443) && url.getUserInfo() == null) return url;
        } catch (MalformedURLException broken) {
            // 아래에서 막는다.
        }
        throw new UpdateFailure("redirect");
    }

    /**
     * 요청 하나와 응답 하나. 연결과 응답 헤더는 도우미 스레드가 맡는다. 이름 조회와 TCP 연결은 밖에서 멈출 수 없어서, 취소하거나 제한
     * 시간이 지나면 부른 쪽은 기다리지 않고 돌아간다. 버린 요청은 TLS를 시작하지 못하고 끝난다. 본문은 부른 쪽이 읽고, 그동안 도우미가
     * 제한 시간을 지킨다. 조금씩 흘려 보내는 서버는 읽기 제한에 걸리지 않기 때문이다.
     */
    final class Reply {
        /** 아래 값은 watch를 잠그고 주고받는다. */
        private final UpdateWatch watch;
        /** System.nanoTime() 기준. 차량 시각은 요청 도중에 바뀔 수 있다. */
        private final long end;
        private boolean answered, closed;
        private Exception error;
        private Socket raw;
        int status;
        private HttpsURLConnection connection;
        private InputStream in;
        private long left;
        private volatile boolean expired, wrongName, modem, silent;
        /** 모뎀 옵션 덕분에 장치를 가리지 않고 받는 중이다. */
        private boolean open;

        Reply(final URL url, final long from, int budgetMs, UpdateWatch watch) throws UpdateFailure {
            this.watch = watch;
            watch.check();
            network.check();
            open = network.modemAllowed();
            end = System.nanoTime() + budgetMs * 1000000L;
            Thread helper = new Thread("danpung-update") {
                @Override public void run() { request(url, from); }
            };
            helper.setDaemon(true);
            helper.start();
            synchronized (watch) {
                try {
                    while (!answered && !watch.cancelled() && !expired) pause();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    watch.cancel();
                }
                if (answered && error == null) return;
                close();
            }
            throw failure(error);
        }

        /** watch를 잠근 채 부른다. 누가 깨우거나 제한 시간이 될 때까지 기다린다. */
        private void pause() throws InterruptedException {
            long ms = (end - System.nanoTime()) / 1000000L;
            if (ms > 0) watch.wait(ms); else expired = true;
        }

        /** 도우미 스레드. 응답을 넘긴 뒤 close()까지 기다렸다가 연결을 정리한다. */
        private void request(URL url, long from) {
            HttpsURLConnection made = null;
            Exception failed = new IOException("unfinished");
            try {
                made = (HttpsURLConnection) open(url);
                connection = made;
                ask(url, from);
                failed = null;
            } catch (IOException e) {
                failed = e;
            } catch (RuntimeException e) {
                // KitKat의 HTTP 코드는 다른 스레드가 소켓을 닫으면 IOException 대신 이것을 던질 때가 있다.
                failed = e;
            } finally {
                synchronized (watch) {
                    error = failed;
                    answered = true;
                    watch.notifyAll();
                    try {
                        while (!closed && !expired) pause();
                        // 본문을 남긴 채 스트림을 닫으면 나머지를 끝까지 읽으려 할 수 있어 소켓부터 닫는다.
                        watch.cut(raw);
                        while (!closed) watch.wait();
                    } catch (InterruptedException impossible) {
                        watch.cut(raw);
                    }
                }
                try {
                    if (made != null) made.disconnect();
                } catch (RuntimeException ignored) {
                    // 이미 닫힌 연결이다.
                }
            }
        }

        private void ask(URL url, long from) throws IOException {
            connection.setSSLSocketFactory(new Tls());
            final HostnameVerifier names = HttpsURLConnection.getDefaultHostnameVerifier();
            connection.setHostnameVerifier(new HostnameVerifier() {
                @Override public boolean verify(String host, SSLSession session) {
                    boolean ok = names.verify(host, session);
                    if (!ok) wrongName = true;
                    return ok;
                }
            });
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(connectLimit(url.getHost()));
            connection.setReadTimeout(readMs);
            // 기본값에는 차종과 빌드가 들어간다.
            connection.setRequestProperty("User-Agent", "Danpung");
            connection.setRequestProperty("Accept", API.equals(url.getHost()) ? "application/vnd.github+json" : "*/*");
            // 연결을 남기면 다음 요청이 네트워크를 다시 확인하지 않고 쓴다.
            connection.setRequestProperty("Connection", "close");
            // 압축을 받으면 KitKat이 풀면서 길이를 지워 도중에 끊긴 응답을 가려낼 수 없다.
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (from > 0) connection.setRequestProperty("Range", "bytes=" + from + "-");
            synchronized (watch) {
                if (closed) throw new ProtocolException("stopped during the name lookup");
            }
            status = connection.getResponseCode();
            in = status == 200 || status == 206 ? connection.getInputStream() : null;
            left = number("Content-Length");
        }

        boolean moved() { return status >= 301 && status <= 308 && status != 304; }

        String header(String name) { return connection.getHeaderField(name); }

        /** 숫자 헤더. 없거나 숫자가 아니면 -1. */
        long number(String name) {
            String value = header(name);
            return value != null && value.matches("[0-9]{1,15}") ? Long.parseLong(value) : -1;
        }

        int read(byte[] buffer) throws UpdateFailure {
            try {
                // 받는 동안 옵션이 꺼지면 모뎀으로는 나머지를 받지 않는다.
                if (open && !(open = network.modemAllowed()) && (raw == null || !network.permits(raw.getLocalAddress()))) {
                    modem = true;
                    throw failure(null);
                }
                int n = in.read(buffer);
                watch.check();
                if (expired) throw new UpdateFailure("timeout");
                // 정한 길이보다 짧게 끝나도 오류 없이 끝을 알리는 구현이 있다. 길이가 없으면 left는 음수다.
                if (n < 0 && left > 0) throw new UpdateFailure("connection");
                if (n > 0) left -= n;
                return n;
            } catch (IOException e) {
                throw failure(e);
            } catch (RuntimeException e) {
                throw failure(e);
            }
        }

        /** 소켓을 닫고 도우미를 끝낸다. 여러 번 불러도 된다. */
        void close() {
            synchronized (watch) {
                closed = true;
                watch.cut(raw);
                watch.notifyAll();
            }
        }

        UpdateFailure refused() {
            if (status == 404) return new UpdateFailure("missing");
            if (status == 416) return new UpdateFailure("range");
            long wait = number("Retry-After");
            if (status != 429 && !(status == 403 && (wait >= 0 || number("X-RateLimit-Remaining") == 0)))
                return new UpdateFailure("http");
            long reset = number("X-RateLimit-Reset");
            return new UpdateFailure("limit", null, wait >= 0 ? network.now() + wait * 1000 : reset > 0 ? reset * 1000 : 0);
        }

        private UpdateFailure failure(Exception e) {
            if (watch.cancelled()) return new UpdateFailure("cancelled", e);
            if (expired) return new UpdateFailure("timeout", e);
            if (modem) return new UpdateFailure("modem", e);
            if (wrongName) return new UpdateFailure("trust", e);
            if (UpdateRoots.dated(e)) return new UpdateFailure("clock", e);
            if (silent) return new UpdateFailure("timeout", e);
            Throwable cause = e;
            for (int i = 0; cause != null && i < 16; i++, cause = cause.getCause()) {
                String text = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.US);
                if (cause instanceof CertificateException || cause instanceof SSLPeerUnverifiedException)
                    return new UpdateFailure("trust", e);
                if (cause instanceof UnknownHostException || cause instanceof NoRouteToHostException
                        || text.contains("unreachable") || text.contains("no route")) return new UpdateFailure("offline", e);
                if (cause instanceof SocketTimeoutException) return new UpdateFailure("timeout", e);
                if (cause instanceof ConnectException && text.contains("refused")) return new UpdateFailure("refused", e);
            }
            return new UpdateFailure("connection", e);
        }

        /**
         * 이미 연결된 소켓에 TLS 1.2를 씌운다. 원래 소켓 객체를 그대로 돌려줘야 KitKat이 서버 이름(SNI)을 보낸다.
         * 한 번만 쓸 수 있다. KitKat은 실패하면 남은 주소에 다시 연결하고 SSLv3로도 낮춰 시도한다. ProtocolException만은 다시 시도하지
         * 않으므로 거절할 때는 모두 이것을 던진다.
         */
        private final class Tls extends SSLSocketFactory {
            private long since;

            @Override public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
                synchronized (watch) {
                    if (raw != null || closed || watch.cancelled()) {
                        // 다시 시도하는 동안 처음 오류가 가려진다. 읽기 제한만큼 지났으면 답이 없었던 것이다.
                        if (raw != null && System.nanoTime() - since >= readMs * 1000000L) silent = true;
                        socket.close();
                        throw new ProtocolException("no further TLS attempt");
                    }
                    raw = socket;
                    since = System.nanoTime();
                    watch.attach(socket);
                }
                if (!allowed(socket)) {
                    modem = true;
                    socket.close();
                    throw new ProtocolException("interface not allowed");
                }
                SSLSocket secure = (SSLSocket) tls.createSocket(socket, host, port, autoClose);
                secure.setEnabledProtocols(new String[] {"TLSv1.2"});
                return secure;
            }

            private boolean allowed(Socket socket) {
                try {
                    return network.permits(socket.getLocalAddress());
                } catch (IOException unknown) {
                    return false;
                }
            }

            @Override public String[] getDefaultCipherSuites() { return tls.getDefaultCipherSuites(); }
            @Override public String[] getSupportedCipherSuites() { return tls.getSupportedCipherSuites(); }
            // 직접 여는 소켓은 검사를 거치지 않으므로 내주지 않는다. 인자 없는 createSocket()은 부모가 거절한다.
            @Override public Socket createSocket(String host, int port) throws IOException { throw unused(); }
            @Override public Socket createSocket(InetAddress host, int port) throws IOException { throw unused(); }
            @Override public Socket createSocket(String host, int port, InetAddress local, int from) throws IOException { throw unused(); }
            @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int from) throws IOException { throw unused(); }
            private IOException unused() { return new IOException("unused"); }
        }
    }
}
