// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;

/**
 * 지금 연결로 GitHub에 접속해도 되는지 정한다. NEMESIS의 내장 모뎀 옵션이 꺼져 있으면 Wi-Fi, 핫스팟, 유선으로 확인된
 * 연결만 쓴다. 옵션 값이나 경로를 읽지 못했거나 처음 보는 이름이면 모뎀으로 보고 막는다.
 */
abstract class UpdateNetwork {
    /** 이 앱을 만든 날(2026-12-23 UTC). 차량 시각이 이보다 앞서면 인증서를 확인할 수 없다. */
    static final long BUILT = 1797984000000L;
    private static final long DAY = 24 * 60 * 60 * 1000L;
    private static final int WIFI = 1, BLUETOOTH = 7, ETHERNET = 9;   // ConnectivityManager.TYPE_*

    /** ConnectivityManager가 연결됐다고 알린 활성 네트워크의 종류. 연결이 없으면 -1. */
    abstract int type();

    /** 이번 작업에서 DCore가 옵션을 켜짐으로 읽었을 때만 true. 작업 도중에 꺼지면 false로 바뀐다. */
    abstract boolean modemAllowed();

    String routes() throws IOException {
        BufferedReader in = new BufferedReader(new FileReader("/proc/net/route"));
        try {
            StringBuilder out = new StringBuilder();
            for (String line = in.readLine(); line != null && out.length() < 65536; line = in.readLine())
                out.append(line).append('\n');
            return out.toString();
        } finally {
            in.close();
        }
    }

    /** 이 주소를 가진 네트워크 장치의 이름. 없으면 null. */
    String device(InetAddress local) throws IOException {
        NetworkInterface found = NetworkInterface.getByInetAddress(local);
        return found == null ? null : found.getName();
    }

    long now() { return System.currentTimeMillis(); }

    /** 주소를 열기 전에 부른다. 이름 조회도 여기서 막아야 모뎀으로 나가지 않는다. */
    final void check() throws UpdateFailure {
        int type = type();
        if (type < 0) throw new UpdateFailure("offline");
        if (!modemAllowed()) {
            String routes;
            try {
                routes = routes();
            } catch (IOException unreadable) {
                throw new UpdateFailure("modem", unreadable);
            }
            if (!allowed(routes, type)) throw new UpdateFailure("modem");
        }
        if (now() < BUILT) throw new UpdateFailure("clock");
    }

    /** 연결한 소켓이 실제로 쓰는 장치를 다시 본다. 확인한 뒤 경로가 바뀌었거나 IPv6가 다른 길로 나갔을 수 있다. */
    final boolean permits(InetAddress local) throws IOException {
        return modemAllowed() || allowedDevice(device(local), type());
    }

    /** /proc/net/route의 기본 경로가 허용된 장치인지. 우선순위가 같은 경로가 여럿이면 모두 허용돼야 한다. */
    static boolean allowed(String routes, int type) {
        long best = Long.MAX_VALUE;
        boolean open = false;
        for (String line : routes.split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 8 || !"00000000".equals(f[1]) || !"00000000".equals(f[7])) continue;
            long metric;
            try {
                if ((Integer.parseInt(f[3], 16) & 1) == 0) continue;   // RTF_UP
                metric = Long.parseLong(f[6]);
            } catch (NumberFormatException broken) {
                return false;
            }
            boolean allowed = allowedDevice(f[0], type);
            if (metric < best) open = allowed;
            else if (metric == best) open &= allowed;
            best = Math.min(best, metric);
        }
        return open;
    }

    static boolean allowedDevice(String name, int type) {
        if (name == null) return false;
        if (name.startsWith("wlan") || name.startsWith("bnep") || name.startsWith("bt-pan") || name.startsWith("rndis")) return true;
        // 이 이름은 모뎀도 쓸 수 있어 Android가 알린 종류까지 맞아야 한다.
        return (name.startsWith("usb") || name.startsWith("eth") || name.startsWith("en"))
            && (type == WIFI || type == BLUETOOTH || type == ETHERNET);
    }

    /** 자동 확인은 하루 한 번. 시계가 뒤로 갔으면 지난 기록을 믿지 않고 다시 확인한다. */
    static boolean due(long last, long now) { return now < last || now - last >= DAY; }
}
