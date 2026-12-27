// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.manager;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * 업데이트 부품의 호스트 시험. 인터넷은 쓰지 않고 이 프로그램이 연 로컬 HTTPS 서버만 쓴다. -Dkitkat=true면 같은 시험을 차량처럼 다시
 * 시도하는 클라이언트로 돌린다. 기다리지 않는지는 걸린 시간이 아니라 순서로 확인한다. 느린 PC에서도 결과가 같아야 한다.
 */
public final class ManagerUpdateTest {
    private static final String SITE = "github.com", API = "api.github.com", FILES = "release-assets.githubusercontent.com";
    private static final String REPO = "/WSLE816/Danpung/releases", LIST = API + "/repos/WSLE816/Danpung/releases?per_page=30";
    private static final String GOOD = "1.0.4-r1";
    /** 목록을 읽을 때 설치돼 있는 버전. */
    private static final UpdateVersion NOW = UpdateVersion.parse(GOOD);
    private static int checks;
    private static File work;
    private static KeyStore keys;
    private static String[] roots;
    private static final boolean KITKAT = Boolean.getBoolean("kitkat");

    private static void check(String why, boolean ok) {
        checks++;
        if (!ok) throw new AssertionError("FAIL: " + why);
    }

    private static void same(String why, Object want, Object got) {
        check(why + "\n  want " + want + "\n  got  " + got, want == null ? got == null : want.equals(got));
    }

    private interface Work { void run() throws Exception; }

    private static UpdateFailure fails(String why, String word, Work work) throws Exception {
        try {
            work.run();
        } catch (UpdateFailure failure) {
            if (!word.equals(failure.word)) throw new AssertionError("FAIL: " + why + " word=" + failure.word, failure);
            checks++;
            return failure;
        }
        throw new AssertionError("FAIL: " + why + " did not fail");
    }

    private static UpdateVersion v(String text) { return UpdateVersion.parse(text); }

    private static String sha(byte[] data) throws Exception {
        StringBuilder out = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data)) out.append(String.format("%02x", b));
        return out.toString();
    }

    private static byte[] utf(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    // ---- 버전과 고를 수 있는 범위 ---------------------------------------------------------------------

    private static void versions() {
        String[] rising = {"0.9.7-r6", "0.9.8-r11", "0.9.9-r5", "1.0.0-r4", "1.0.1-r7", "1.0.2-r7", "1.0.3-r1", "1.0.3-r4",
            "1.0.3-r10", "1.0.4-r0", "1.0.10-r0", "1.1.0-r0", "2.0.0-r0"};
        for (int i = 0; i < rising.length; i++) for (int j = 0; j < rising.length; j++) {
            same(rising[i] + " vs " + rising[j], Integer.signum(i - j), v(rising[i]).compareTo(v(rising[j])));
            same("equals", i == j, v(rising[i]).equals(v(rising[j])));
        }
        same("text", "1.0.3-r4", v("1.0.3-r4").toString());
        same("tag", "v1.0.3-r4", v("1.0.3-r4").tag());
        same("asset", "Danpung_1.0.3-r4_Native_Install.zip", v("1.0.3-r4").asset());
        same("package-version", "1.0.3.4", v("1.0.3-r4").packageVersion());
        same("of tag", v("1.0.3-r4"), UpdateVersion.ofTag("v1.0.3-r4"));
        for (String bad : new String[] {null, "", "1.0.3", "v1.0.3-r4", "1.0.3-r4 ", "1.0.3-r4\n", "01.0.3-r4", "1.0.3-r04", "1.0.3-r",
            "1.0.3.4", "1.0.3-r1000", "1.0.3-r-4", "../1.0.3-r4", "1.0.3-r4/..", "\u0661.0.3-r4"}) same("bad " + bad, null, v(bad));
        for (String bad : new String[] {null, "", "1.0.3-r4", "V1.0.3-r4", "vv1.0.3-r4"}) same("bad tag", null, UpdateVersion.ofTag(bad));
    }

    private static void offer(String target, String current, String nemesis, boolean registered, String refuse, String... notices) {
        UpdateOffer offer = UpdateOffer.of(v(target), v(current), nemesis, registered);
        same("refuse " + target + " from " + current + " on " + nemesis, refuse, offer.refuse);
        same("notices " + target, Arrays.asList(notices), offer.notices);
    }

    private static void offers() {
        offer("1.0.4-r1", "1.0.4-r0", "1.17.4", true, null);
        for (String nemesis : new String[] {"1.17.10", "1.18", "1.18.0", "2.0.0"})
            offer("1.0.4-r1", "1.0.4-r0", nemesis, true, null);
        for (String nemesis : new String[] {"1.17.3", "1.17.2", "1.17.1", "1.16.9", "0.99.99", null, "", "1.17", "unknown",
                "1.17.4-beta", "1.17.4.0", "1.18.", "2", "1.17.10000", "1.18.0\n1.17.2"})
            offer("1.0.4-r1", "1.0.4-r0", nemesis, true, "nemesis");
        offer("1.0.4-r1", "1.0.4-r0", "1.17.4", false, "vehicle");
        offer("1.0.4-r0", "1.0.4-r0", "1.17.4", true, "installed");
        offer("1.0.3-r4", "1.0.4-r0", "1.17.4", true, null, "older", "no_updater");
        offer("1.0.2-r7", "1.0.4-r0", "1.17.4", true, null, "older", "no_updater", "settings_lost", "climate_on");
        offer("1.0.1-r7", "1.0.4-r0", "1.17.4", true, null, "older", "no_updater", "settings_lost", "climate_off");
        offer("1.0.0-r4", "1.0.4-r0", "1.17.4", true, null, "older", "no_updater", "settings_lost", "climate_off", "guidance_lost",
            "old_step");
        // NEMESIS를 올려도 설치할 수 없는 버전은 이전 NEMESIS에서도 그 이유로 닫고, 나머지는 잃는 것을 함께 알린다.
        offer("1.0.4-r0", "1.0.4-r0", "1.17.3", true, "installed");
        offer("0.9.9-r5", "1.0.4-r0", "1.17.3", true, "unchecked");
        offer("1.0.4-r1", "1.0.4-r0", "1.17.3", false, "vehicle");
        offer("1.0.2-r7", "1.0.4-r0", "1.17.3", true, "nemesis", "older", "no_updater", "settings_lost", "climate_on");
        // 대조하지 않은 이전 버전은 모두 닫는다. 지금 버전을 읽지 못해도 새 버전으로 여기지 않는다.
        for (String target : new String[] {"0.9.9-r5", "0.9.8-r11", "0.9.7-r6", "1.0.3-r3", "1.0.2-r6"})
            offer(target, "1.0.4-r0", "1.17.4", true, "unchecked");
        // 업데이트 기능이 있는 1.0.4부터는 표에 적지 않아도 지금보다 낮은 정식판을 고를 수 있다. 표에 있는 버전의 안내는 바뀌지 않는다.
        for (String[] pair : new String[][] {{"1.0.4-r0", "1.0.4-r1"}, {"1.0.4-r9", "1.0.4-r10"}, {"1.0.4-r1", "1.0.5-r0"}, {"1.1.0-r0", "2.0.0-r0"}}) {
            offer(pair[0], pair[1], "1.17.4", true, null, "older", "settings_newer");
            offer(pair[0], pair[1], "1.17.3", true, "nemesis", "older", "settings_newer");
            offer(pair[0], pair[1], "1.17.4", false, "vehicle");
            offer(pair[1], pair[0], "1.17.4", true, null);
        }
        offer("1.0.3-r4", "2.0.0-r0", "1.17.4", true, null, "older", "no_updater");
        offer("1.0.0-r4", "2.0.0-r0", "1.17.4", true, null, "older", "no_updater", "settings_lost", "climate_off", "guidance_lost", "old_step");
        for (String target : new String[] {"0.9.9-r5", "1.0.0-r3", "1.0.3-r3", "1.0.3-r5"}) offer(target, "2.0.0-r0", "1.17.4", true, "unchecked");
        for (String target : new String[] {"1.0.4-r1", "1.0.3-r4"}) offer(target, "none", "1.17.4", true, "unchecked");
    }

    // ---- JSON과 목록 -----------------------------------------------------------------------------------

    private static void json() throws Exception {
        Map<?, ?> map = (Map<?, ?>) UpdateJson.parse(" {\"a\":[1,-2.5e3,true,false,null],\"\\uac00\\n\\\"\":\"\\/\\u0041\",\"b\":{}} \n");
        same("array", Arrays.asList(1L, -2500.0, true, false, null), map.get("a"));
        same("escapes", "/A", map.get("\uac00\n\""));
        same("empty", Collections.emptyMap(), map.get("b"));
        same("big number", 123456789012345678L, UpdateJson.parse("123456789012345678"));
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 100000; i++) deep.append('[');
        for (String bad : new String[] {"", " ", "{", "}", "[1,]", "[1 2]", "{\"a\":1,}", "{a:1}", "{\"a\" 1}", "{\"a\":1}x", "{\"a\":1}{}",
            "{\"a\":1,\"a\":2}", "\"", "\"\\x\"", "\"\\u12\"", "\"\\u12g4\"", "\"a\nb\"", "01", "1.", ".5", "+1", "--1", "NaN", "tru", "nul",
            "'a'", "[1", "\"\\", deep.toString()})
            fails("json " + bad.substring(0, Math.min(20, bad.length())), "data", () -> UpdateJson.parse(bad));
    }

    private static String asset(String name, long size, String digest) {
        return "{\"url\":\"https://api.github.com/x\",\"id\":1,\"name\":\"" + name + "\",\"label\":\"\",\"uploader\":{\"login\":\"x\"},"
            + "\"content_type\":\"application/zip\",\"state\":\"uploaded\",\"size\":" + size + ",\"digest\":" + digest
            + ",\"browser_download_url\":\"https://evil.example/" + name + "\"}";
    }

    private static String release(String tag, String... assets) {
        return "{\"tag_name\":\"" + tag + "\",\"name\":\"\ub2e8\ud48d Danpung " + tag.substring(1) + "\",\"draft\":false,\"immutable\":false,"
            + "\"prerelease\":false,\"body\":\"a \\\"quoted\\\" note\",\"assets\":[" + String.join(",", assets) + "]}";
    }

    private static final String HASH = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    private static String native_(String version) { return asset("Danpung_" + version + "_Native_Install.zip", 4766429, "\"sha256:" + HASH + "\""); }

    private static String names(List<UpdateCatalog.Release> releases) {
        StringBuilder out = new StringBuilder();
        for (UpdateCatalog.Release r : releases) out.append(r.version).append(' ');
        return out.toString().trim();
    }

    private static void catalog() throws Exception {
        String sums = asset("SHA256SUMS", 102, "\"sha256:" + HASH + "\"");
        String fine = release("v1.0.3-r4", native_("1.0.3-r4"), sums);
        String list = "[" + release("v1.0.2-r7", native_("1.0.2-r7"), sums) + "," + fine + ","
            + release("v0.9.8-r11", asset("Danpung_0.9.8-r11_Fast_Install.zip", 8174301, "\"sha256:" + HASH + "\""),
                asset("Danpung_0.9.8-r11_Universal_Install.zip", 9881202, "\"sha256:" + HASH + "\""), sums) + "]";
        List<UpdateCatalog.Release> found = UpdateCatalog.releases(list);
        same("newest first, Native only", "1.0.3-r4 1.0.2-r7", names(found));
        same("size", 4766429L, found.get(0).size);
        same("digest", HASH, found.get(0).sha256);
        same("address is built, not copied", "https://github.com/WSLE816/Danpung/releases/download/v1.0.3-r4/Danpung_1.0.3-r4_Native_Install.zip",
            found.get(0).url());
        String[][] broken = {
            {"\"draft\":false", "\"draft\":true"}, {"\"draft\":false", "\"draft\":\"false\""}, {"\"draft\":false,", ""},
            {"\"prerelease\":false", "\"prerelease\":true"}, {"\"prerelease\":false,", ""},
            {"\"tag_name\":\"v1.0.3-r4\"", "\"tag_name\":\"v1.0.3-r5\""}, {"\"tag_name\":\"v1.0.3-r4\"", "\"tag_name\":\"1.0.3-r4\""},
            {"\"tag_name\":\"v1.0.3-r4\"", "\"tag_name\":null"}, {"Danpung_1.0.3-r4_Native", "Danpung_1.0.2-r7_Native"},
            {"Danpung_1.0.3-r4_Native", "../Danpung_1.0.3-r4_Native"}, {"\"state\":\"uploaded\"", "\"state\":\"starter\""},
            {"\"size\":4766429", "\"size\":0"}, {"\"size\":4766429", "\"size\":-1"}, {"\"size\":4766429", "\"size\":16777217"},
            {"\"size\":4766429", "\"size\":\"4766429\""}, {"\"size\":4766429", "\"size\":4766429.5"},
            {"\"digest\":\"sha256:" + HASH + "\"", "\"digest\":null"}, {"\"digest\":\"sha256:" + HASH + "\"", "\"digest\":\"sha512:" + HASH + "\""},
            {"\"digest\":\"sha256:0", "\"digest\":\"sha256:"}, {"\"digest\":\"sha256:0123456789abcdef", "\"digest\":\"sha256:0123456789ABCDEF"},
        };
        for (String[] change : broken) {
            String next = fine.replace(change[0], change[1]);
            check("fixture changed " + change[0], !next.equals(fine));
            same("dropped alone: " + change[1], "1.0.2-r7", names(UpdateCatalog.releases("[" + next + "," + release("v1.0.2-r7", native_("1.0.2-r7")) + "]")));
        }
        same("two Native files", "", names(UpdateCatalog.releases("[" + release("v1.0.3-r4", native_("1.0.3-r4"), native_("1.0.3-r4")) + "]")));
        same("a second Native file of another version", "",
            names(UpdateCatalog.releases("[" + release("v1.0.3-r4", native_("1.0.3-r4"), native_("1.0.2-r7")) + "]")));
        same("odd entries", "", names(UpdateCatalog.releases("[1,null,\"x\",[],{},{\"assets\":[1,null,{\"name\":3}]}]")));
        for (String bad : new String[] {"{}", "{\"message\":\"Not Found\"}", "null", "\"x\"", "<html>", "[" + fine})
            fails("list " + bad.substring(0, Math.min(12, bad.length())), "data", () -> UpdateCatalog.releases(bad));

        String entry = "<entry>\n    <id>tag:github.com,2008:Repository/1234/%s</id>\n    <title>x</title></entry>";
        String feed = "<feed><id>tag:github.com,2008:https://github.com/x/releases</id>" + String.format(entry, "v1.0.4-r9") + String.format(entry, "v1.0.2-r7")
            + String.format(entry, "v1.0.3-r4") + String.format(entry, "v1.0.3-r3") + String.format(entry, "v0.9.9-r5") + String.format(entry, "latest") + String.format(entry, "v1.0.3-r4&lt;") + "</feed>";
        found = UpdateCatalog.feed(feed, v("1.0.3-r4"), v("1.0.4-r9"));
        same("feed keeps the stable version and the older ones to return to", "1.0.3-r4 1.0.2-r7", names(found));
        same("feed has no digest", null, found.get(0).sha256);
        // 새 버전은 GitHub가 최신이라고 알린 하나뿐이다. 그보다 낮아도 지금보다 높으면 시험판인지 알 수 없어 새 버전으로 보이지 않게 한다.
        String later = feed.replace("</feed>", String.format(entry, "v1.0.5-r0") + String.format(entry, "v1.0.6-r0") + "</feed>");
        same("older than the installed one", "1.0.5-r0 1.0.4-r9 1.0.3-r4 1.0.2-r7", names(UpdateCatalog.feed(later, v("1.0.5-r0"), v("1.0.5-r0"))));
        same("between the installed one and the latest", "1.0.5-r0 1.0.3-r4 1.0.2-r7", names(UpdateCatalog.feed(later, v("1.0.5-r0"), v("1.0.4-r0"))));
        same("the installed one", "1.0.5-r0 1.0.4-r9 1.0.3-r4 1.0.2-r7", names(UpdateCatalog.feed(later, v("1.0.5-r0"), v("1.0.4-r9"))));
        same("above the latest", "1.0.5-r0 1.0.4-r9 1.0.3-r4 1.0.2-r7", names(UpdateCatalog.feed(later, v("1.0.5-r0"), v("1.0.7-r0"))));

        String line = HASH + "  Danpung_1.0.3-r4_Native_Install.zip\n";
        same("sums", HASH, UpdateCatalog.sum(line, v("1.0.3-r4")));
        same("sums with other files", HASH, UpdateCatalog.sum(HASH.replace('0', '1') + "  Danpung_1.0.3-r4_Fast_Install.zip\n" + line, v("1.0.3-r4")));
        same("sums with CRLF", HASH, UpdateCatalog.sum(line.replace("\n", "\r\n"), v("1.0.3-r4")));
        fails("no Native file", "data", () -> UpdateCatalog.sum(line.replace("Native", "Fast"), v("1.0.3-r4")));
        for (String bad : new String[] {line + line, line.replace("1.0.3-r4", "1.0.3-r5"), line.substring(1), line.toUpperCase().replace("_NATIVE_INSTALL.ZIP", "_Native_Install.zip"),
            line.replace("  ", " "), line.replace("Danpung", "x/Danpung")}) fails("sums " + bad, "data", () -> UpdateCatalog.sum(bad, v("1.0.3-r4")));
    }

    // ---- 네트워크 판정 ---------------------------------------------------------------------------------

    private static final String HEAD = "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT\n";

    private static String route(String device, int metric) { return device + "\t00000000\t0102A8C0\t0003\t0\t0\t" + metric + "\t00000000\t0\t0\t0\n"; }

    /** 값을 바꿀 수 있는 네트워크. 시험 서버는 항상 loopback이므로 장치 이름은 따로 정한다. */
    private static class Net extends UpdateNetwork {
        volatile int type = 1;
        volatile boolean modem;
        volatile String routes = HEAD + route("wlan0", 0), device = "wlan0";
        volatile long now = System.currentTimeMillis();
        @Override int type() { return type; }
        @Override boolean modemAllowed() { return modem; }
        @Override String routes() throws IOException {
            if (routes == null) throw new IOException("unreadable");
            return routes;
        }
        @Override String device(InetAddress local) throws IOException { return device; }
        @Override long now() { return now; }
    }

    private static void policy(String why, String word, int type, boolean modem, String routes) throws Exception {
        Net net = new Net();
        net.type = type;
        net.modem = modem;
        net.routes = routes;
        if (word == null) { net.check(); checks++; } else fails(why, word, net::check);
    }

    private static void network() throws Exception {
        String local = "wlan0\t0001A8C0\t00000000\t0001\t0\t0\t0\t00FFFFFF\t0\t0\t0\n";
        policy("no network", "offline", -1, false, HEAD + route("wlan0", 0));
        policy("no network with the option on", "offline", -1, true, HEAD + route("rmnet0", 0));
        policy("wifi", null, 1, false, HEAD + route("wlan0", 0) + local);
        policy("bluetooth", null, 7, false, HEAD + route("bnep0", 0));
        policy("bluetooth pan", null, 7, false, HEAD + route("bt-pan", 0));
        policy("usb tethering", null, 9, false, HEAD + route("usb0", 0));
        policy("ethernet", null, 9, false, HEAD + route("eth0", 0));
        policy("usb reported as mobile", "modem", 0, false, HEAD + route("usb0", 0));
        policy("eth reported as mobile", "modem", 0, false, HEAD + route("eth0", 0));
        for (String device : new String[] {"rmnet0", "rmnet_usb0", "ccmni0", "ppp0", "pdp0", "wwan0", "qmi0", "cdma_rmnet0", "uwbr0", "tun0", "lo", "p2p0", "x"})
            for (int type : new int[] {0, 1, 5, 7, 9}) policy(device + " " + type, "modem", type, false, HEAD + route(device, 0));
        // 실차 기록: 무선 투영 중에는 wlan0이 켜져 있어도 기본 경로는 모뎀이다.
        policy("wlan0 is only up", "modem", 0, false, HEAD + route("rmnet0", 0) + local);
        policy("option on", null, 0, true, HEAD + route("rmnet0", 0));
        policy("option on does not need the route", null, 0, true, null);
        policy("route unreadable", "modem", 1, false, null);
        policy("no route", "modem", 1, false, HEAD + local);
        policy("empty", "modem", 1, false, "");
        policy("lowest metric is wifi", null, 1, false, HEAD + route("rmnet0", 100) + route("wlan0", 10));
        policy("lowest metric is the modem", "modem", 1, false, HEAD + route("wlan0", 100) + route("rmnet0", 10));
        policy("same metric", "modem", 1, false, HEAD + route("wlan0", 0) + route("rmnet0", 0));
        policy("same metric, other order", "modem", 1, false, HEAD + route("rmnet0", 0) + route("wlan0", 0));
        policy("route is down", "modem", 1, false, HEAD + route("wlan0", 0).replace("0003", "0002"));
        policy("broken number", "modem", 1, false, HEAD + route("wlan0", 0).replace("0003", "zzzz"));
        Net net = new Net();
        net.now = 1420050600000L;   // 2015-01-01 03:30 KST
        fails("clock", "clock", net::check);
        net.routes = HEAD + route("rmnet0", 0);
        fails("the network answer comes first", "modem", net::check);
        check("socket on wifi", new Net().permits(null));
        for (String device : new String[] {null, "rmnet0", "lo"}) {
            net.device = device;
            check("socket on " + device, !net.permits(null));
        }
        net.modem = true;
        check("socket with the option on", net.permits(null));
        long day = 24 * 60 * 60 * 1000L, now = UpdateNetwork.BUILT;
        check("first check", UpdateNetwork.due(0, now));
        check("same day", !UpdateNetwork.due(now, now + day - 1));
        check("next day", UpdateNetwork.due(now, now + day));
        check("clock went back", UpdateNetwork.due(now, now - 1));
    }

    // ---- 로컬 HTTPS 서버 -------------------------------------------------------------------------------

    private static final class Request {
        String host, path, protocol;
        final Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    }

    private interface Handler { void answer(Request request, OutputStream out) throws Exception; }

    /** CONNECT를 받아 그 자리에서 해당 호스트의 인증서로 TLS를 연다. 제품 코드는 실제 GitHub 주소를 그대로 쓴다. */
    private static final class Server extends Thread {
        final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        final Map<String, Handler> routes = new ConcurrentHashMap<>();
        final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
        final List<String> tunnels = Collections.synchronizedList(new ArrayList<>());
        final List<Throwable> handshakes = Collections.synchronizedList(new ArrayList<>());
        volatile String alias = "good";
        volatile String[] protocols = {"TLSv1.2", "TLSv1.3"};

        Server() throws IOException { setDaemon(true); start(); }

        @Override public void run() {
            while (!socket.isClosed()) {
                try {
                    Socket raw = socket.accept();
                    Thread worker = new Thread(() -> serve(raw));
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException closed) {
                    return;
                }
            }
        }

        private void serve(Socket raw) {
            try (Socket plain = raw) {
                InputStream in = plain.getInputStream();
                String[] connect = line(in).split(" ");
                while (!line(in).isEmpty()) { }
                String host = connect[1].substring(0, connect[1].indexOf(':'));
                tunnels.add(host);
                plain.getOutputStream().write(utf("HTTP/1.1 200 OK\r\n\r\n"));
                KeyStore one = KeyStore.getInstance("PKCS12");
                one.load(null, null);
                one.setKeyEntry("key", (PrivateKey) keys.getKey(alias, "changeit".toCharArray()), "changeit".toCharArray(), keys.getCertificateChain(alias));
                KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                managers.init(one, "changeit".toCharArray());
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(managers.getKeyManagers(), null, null);
                try (SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(plain, null, plain.getPort(), true)) {
                    tls.setUseClientMode(false);
                    tls.setEnabledProtocols(protocols);
                    try {
                        tls.startHandshake();
                    } catch (IOException refused) {
                        handshakes.add(refused);
                        return;
                    }
                    InputStream secure = new BufferedInputStream(tls.getInputStream());
                    Request request = new Request();
                    request.host = host;
                    request.protocol = tls.getSession().getProtocol();
                    String[] first = line(secure).split(" ");
                    request.path = first[1];
                    for (String header = line(secure); !header.isEmpty(); header = line(secure))
                        request.headers.put(header.substring(0, header.indexOf(':')), header.substring(header.indexOf(':') + 1).trim());
                    requests.add(request);
                    Handler handler = routes.get(host + request.path);
                    OutputStream out = tls.getOutputStream();
                    if (handler == null) out.write(utf("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"));
                    else handler.answer(request, out);
                    out.flush();
                }
            } catch (Exception closed) {
                // 클라이언트가 먼저 끊는 시험이 있다.
            }
        }

        private static String line(InputStream in) throws IOException {
            StringBuilder out = new StringBuilder();
            for (int c = in.read(); c != '\n'; c = in.read()) {
                if (c < 0) throw new IOException("end");
                if (c != '\r') out.append((char) c);
            }
            return out.toString();
        }

        String paths() {
            StringBuilder out = new StringBuilder();
            synchronized (requests) { for (Request r : requests) out.append(r.host).append(r.path).append('\n'); }
            return out.toString().trim();
        }
    }

    private static Handler reply(int status, byte[] body, String... headers) {
        return (request, out) -> {
            out.write(utf("HTTP/1.1 " + status + " X\r\nContent-Length: " + body.length + "\r\n" + (headers.length == 0 ? "" : String.join("\r\n", headers) + "\r\n") + "\r\n"));
            out.write(body);
        };
    }

    private static Handler moved(String to) { return reply(302, new byte[0], "Location: " + to, "Set-Cookie: id=1"); }

    /** Range를 지원하는 파일 서버. cut이 0보다 크면 그만큼 보내고 끊는다. */
    private static Handler file(byte[] data, int cut) {
        return (request, out) -> {
            String range = request.headers.get("Range");
            int from = range == null ? 0 : Integer.parseInt(range.replaceAll("bytes=([0-9]+)-", "$1"));
            if (from >= data.length) {
                reply(416, new byte[0], "Content-Range: bytes */" + data.length).answer(request, out);
                return;
            }
            out.write(utf("HTTP/1.1 " + (range == null ? "200 OK" : "206 Partial Content") + "\r\nContent-Length: " + (data.length - from) + "\r\n"
                + (range == null ? "" : "Content-Range: bytes " + from + "-" + (data.length - 1) + "/" + data.length + "\r\n") + "\r\n"));
            out.write(data, from, cut > 0 ? Math.min(cut, data.length - from) : data.length - from);
        };
    }

    private static final class Http extends UpdateHttp {
        volatile List<InetSocketAddress> to;
        volatile KitKatHttps.Dial dial = KitKatHttps.DIRECT;
        /** 이름 조회가 답하지 않는 상태. */
        volatile CountDownLatch lookup;
        final CountDownLatch looking = new CountDownLatch(1);
        volatile HttpsURLConnection last;
        Http(UpdateNetwork network, Server server) throws UpdateFailure {
            super(network, roots);
            to(server.socket.getLocalPort());
        }
        void to(int... ports) {
            List<InetSocketAddress> next = new ArrayList<>();
            for (int port : ports) next.add(new InetSocketAddress("127.0.0.1", port));
            to = next;
        }
        @Override InetAddress[] addresses(String host) throws IOException {
            CountDownLatch stuck = lookup;
            if (stuck != null) {
                looking.countDown();
                await(stuck);
            }
            InetAddress[] out = new InetAddress[to.size()];
            Arrays.fill(out, InetAddress.getLoopbackAddress());
            return out;
        }
        @Override URLConnection open(URL url) throws IOException {
            last = KITKAT ? new KitKatHttps(url, to, dial) : (HttpsURLConnection) url.openConnection(new Proxy(Proxy.Type.HTTP, to.get(0)));
            return last;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static void background(Runnable work) {
        Thread thread = new Thread(work);
        thread.setDaemon(true);
        thread.start();
    }

    /** 버린 요청까지 모두 끝날 때까지 기다린다. */
    private static void idle() throws InterruptedException {
        for (Thread thread : Thread.getAllStackTraces().keySet()) if (thread.getName().equals("danpung-update")) thread.join();
    }

    private static void https() throws Exception {
        Server server = new Server();
        Net net = new Net();
        Http http = new Http(net, server);
        UpdateWatch watch = new UpdateWatch();
        String list = "[" + release("v1.0.3-r4", native_("1.0.3-r4")) + "]";
        server.routes.put(LIST, reply(200, utf(list)));
        server.routes.put(SITE + REPO + "/latest", moved("https://github.com" + REPO + "/tag/v1.0.3-r4"));

        UpdateCatalog.Listing listing = UpdateCatalog.load(http, NOW, watch);
        same("list", "1.0.3-r4", names(listing.releases));
        same("installed is the latest", "current", listing.state(v("1.0.3-r4")));
        Request seen = server.requests.get(0);
        same("only TLS 1.2 is offered", "TLSv1.2", seen.protocol);
        same("nothing that identifies the car is sent", KITKAT
            ? "{Accept=application/vnd.github+json, Accept-Encoding=identity, Connection=close, Host=api.github.com, User-Agent=Danpung}"
            : "{Accept=application/vnd.github+json, Accept-Encoding=identity, Cache-Control=no-cache, Connection=close, Host=api.github.com, Pragma=no-cache, User-Agent=Danpung}",
            seen.headers.toString());
        same("latest", v("1.0.3-r4"), UpdateCatalog.latest(http, watch));
        same("latest is not followed", LIST + "\n" + SITE + REPO + "/latest\n" + SITE + REPO + "/latest", server.paths());
        for (String to : new String[] {"https://github.com" + REPO, "https://github.com" + REPO + "/tag/x", "https://github.com/other/Danpung/releases/tag/v9.0.0-r0",
            "http://github.com" + REPO + "/tag/v9.0.0-r0"}) {
            server.routes.put(SITE + REPO + "/latest", moved(to));
            fails("latest " + to, "data", () -> UpdateCatalog.latest(http, watch));
        }
        server.routes.put(SITE + REPO + "/latest", reply(200, utf("x")));
        fails("latest without a redirect", "data", () -> UpdateCatalog.latest(http, watch));

        // 넘겨받을 수 있는 곳은 파일 서버뿐이다. 막힌 주소에는 연결하지도 않는다.
        String start = "https://github.com/x";
        server.routes.put(FILES + "/ok", reply(200, utf("body")));
        server.routes.put(SITE + "/x", moved("https://" + FILES + "/ok"));
        same("asset host", "body", http.text(start, 100, watch));
        check("cookies are not returned", !server.requests.get(server.requests.size() - 1).headers.containsKey("Cookie"));
        for (String to : new String[] {"http://" + FILES + "/ok", "https://evil.example/ok", "https://github.com/other", "https://api.github.com/x",
            "https://" + FILES + ":8443/ok", "https://user@" + FILES + "/ok", "https://" + FILES + ".evil.example/ok", "https://" + FILES + "@evil.example/ok",
            "file:///etc/hosts", "/relative", "", "ftp://" + FILES + "/ok"}) {
            server.routes.put(SITE + "/x", moved(to));
            server.tunnels.clear();
            fails("redirect " + to, "redirect", () -> http.text(start, 100, watch));
            same("nothing was sent to " + to, "[github.com]", server.tunnels.toString());
        }
        server.routes.put(SITE + "/x", reply(302, new byte[0]));
        fails("redirect without an address", "redirect", () -> http.text(start, 100, watch));
        server.routes.put(SITE + "/x", moved("https://" + FILES + "/loop"));
        server.routes.put(FILES + "/loop", moved("https://" + FILES + "/loop"));
        fails("redirect loop", "redirect", () -> http.text(start, 100, watch));
        for (String address : new String[] {"http://github.com/x", "https://evil.example/x", "https://" + FILES + "/ok"})
            fails("first address " + address, "redirect", () -> http.text(address, 100, watch));

        // 조회 제한이면 태그 피드로 바꾼다. 피드도 안 되면 처음 이유를 알린다.
        server.routes.put(LIST, reply(403, utf("{}"), "X-RateLimit-Remaining: 0", "X-RateLimit-Reset: 1800000000"));
        fails("limit and no feed", "limit", () -> UpdateCatalog.load(http, NOW, watch));
        same("limit time", 1800000000000L, fails("limit", "limit", () -> http.text("https://" + LIST, 100, watch)).retryAt);
        server.routes.put(SITE + REPO + "/latest", moved("https://github.com" + REPO + "/tag/v1.0.3-r4"));
        server.routes.put(SITE + REPO + ".atom", reply(200, utf("<id>tag:github.com,2008:Repository/1/v1.0.4-r0</id><id>tag:github.com,2008:Repository/1/v1.0.3-r4</id>")));
        listing = UpdateCatalog.load(http, NOW, watch);
        same("feed", "1.0.3-r4", names(listing.releases));
        same("installed is the latest in the feed", "current", listing.state(v("1.0.3-r4")));
        // 조회 제한에 걸려도 1.0.4 이후의 이전 버전으로 돌아갈 수 있다.
        server.routes.put(SITE + REPO + "/latest", moved("https://github.com" + REPO + "/tag/v1.0.5-r0"));
        server.routes.put(SITE + REPO + ".atom", reply(200, utf("<id>tag:github.com,2008:Repository/1/v1.0.5-r0</id><id>tag:github.com,2008:Repository/1/v1.0.4-r2</id>")));
        same("older versions in the feed", "1.0.5-r0 1.0.4-r2", names(UpdateCatalog.load(http, v("1.0.5-r0"), watch).releases));
        same("nothing between in the feed", "1.0.5-r0", names(UpdateCatalog.load(http, NOW, watch).releases));
        server.routes.put(SITE + REPO + "/latest", moved("https://github.com" + REPO + "/tag/v1.0.3-r4"));
        server.routes.put(SITE + REPO + ".atom", reply(200, utf("<html>another form</html>")));
        fails("a feed without releases is not an empty list", "limit", () -> UpdateCatalog.load(http, NOW, watch));
        server.routes.put(LIST, reply(429, utf("{}"), "Retry-After: 60"));
        same("retry after", net.now + 60000, fails("429", "limit", () -> http.text("https://" + LIST, 100, watch)).retryAt);
        server.routes.put(LIST, reply(403, utf("{}"), "X-RateLimit-Remaining: 12"));
        fails("403 for another reason", "http", () -> UpdateCatalog.load(http, NOW, watch));
        server.routes.put(LIST, reply(500, utf("x")));
        fails("500", "http", () -> UpdateCatalog.load(http, NOW, watch));
        server.routes.put(LIST, reply(206, utf("x")));
        fails("206 without a range", "http", () -> UpdateCatalog.load(http, NOW, watch));
        server.routes.remove(LIST);
        fails("404", "missing", () -> UpdateCatalog.load(http, NOW, watch));

        // 읽지 못한 것을 최신이라고 알리지 않는다.
        String old = release("v1.0.4-r0", native_("1.0.4-r0")), next = release("v1.0.5-r0", native_("1.0.5-r0")), bare = next.replace("\"sha256:" + HASH + "\"", "null");
        for (String empty : new String[] {"[]", "[" + bare + "]", "[" + release("v1.0.5-r0") + "]"}) {
            server.routes.put(LIST, reply(200, utf(empty)));
            fails("no release could be read", "data", () -> UpdateCatalog.load(http, NOW, watch));
        }
        server.routes.put(SITE + REPO + "/latest", moved("https://github.com" + REPO + "/tag/v1.0.5-r0"));
        for (String unread : new String[] {"[" + bare + "," + old + "]", "[" + release("v1.0.5-r0") + "," + old + "]", "[" + old + "]"}) {
            server.routes.put(LIST, reply(200, utf(unread)));
            listing = UpdateCatalog.load(http, NOW, watch);
            same("the rest can be chosen", "1.0.4-r0", names(listing.releases));
            same("the newest could not be read", "unknown", listing.state(v("1.0.4-r0")));
            same("a readable newer version", "newer", listing.state(v("1.0.3-r4")));
        }
        server.routes.put(LIST, reply(200, utf("[" + old + "," + next + "]")));
        listing = UpdateCatalog.load(http, NOW, watch);
        same("newer", "newer", listing.state(v("1.0.4-r0")));
        same("current", "current", listing.state(v("1.0.5-r0")));
        same("a test build is ahead", "current", listing.state(v("1.0.6-r0")));
        same("installed version unreadable", "unknown", listing.state(null));
        server.routes.put(SITE + REPO + "/latest", reply(500, new byte[0]));
        listing = UpdateCatalog.load(http, NOW, watch);
        same("no answer about the latest", "unknown", listing.state(v("1.0.5-r0")));
        same("the list stays", "newer", listing.state(v("1.0.4-r0")));
        UpdateWatch early = new UpdateWatch();
        server.routes.put(SITE + REPO + "/latest", (request, out) -> early.cancel());
        fails("cancel while asking for the latest", "cancelled", () -> UpdateCatalog.load(http, NOW, early));

        // 받기 직전의 지문 확인
        String sums = SITE + REPO + "/download/v1.0.3-r4/SHA256SUMS", line = HASH + "  Danpung_1.0.3-r4_Native_Install.zip\n";
        UpdateCatalog.Release known = new UpdateCatalog.Release(v("1.0.3-r4"), 5, HASH), unknown = new UpdateCatalog.Release(v("1.0.3-r4"), 0, null);
        same("digest from the API is enough", HASH, UpdateCatalog.confirm(http, known, watch).sha256);
        fails("no digest anywhere", "missing", () -> UpdateCatalog.confirm(http, unknown, watch));
        server.routes.put(sums, reply(200, utf(line)));
        same("digest from SHA256SUMS", HASH, UpdateCatalog.confirm(http, unknown, watch).sha256);
        same("both agree", HASH, UpdateCatalog.confirm(http, known, watch).sha256);
        server.routes.put(sums, reply(200, utf(line.replace("Native", "Other"))));
        fails("SHA256SUMS does not list the file", "data", () -> UpdateCatalog.confirm(http, known, watch));
        server.routes.put(sums, reply(200, utf(line.replace('0', '1').replaceFirst("Danpung_1.1.3", "Danpung_1.0.3"))));
        fails("the two digests differ", "differs", () -> UpdateCatalog.confirm(http, known, watch));

        // 크기, 시간, 취소
        server.routes.put(SITE + "/x", reply(200, new byte[101]));
        fails("too large", "size", () -> http.text(start, 100, watch));
        server.routes.put(SITE + "/x", (request, out) -> {
            out.write(utf("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"));
            for (int i = 0; i < 1000; i++) out.write(utf("400\r\n" + new String(new char[1024]).replace('\0', 'x') + "\r\n"));
        });
        fails("endless chunks", "size", () -> http.text(start, 100000, watch));
        server.routes.put(SITE + "/x", (request, out) -> { out.write(utf("HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\nshort")); });
        fails("body cut", "connection", () -> http.text(start, 100, watch));
        http.readMs = 300;
        server.routes.put(SITE + "/x", (request, out) -> Thread.sleep(60000));
        fails("no answer", "timeout", () -> http.text(start, 100, watch));
        http.textMs = 700;
        // 서버가 끝까지 보냈거나 다 잤으면 기다린 것이다.
        CountDownLatch waited = new CountDownLatch(1);
        server.routes.put(SITE + "/x", (request, out) -> {
            out.write(utf("HTTP/1.1 200 OK\r\nContent-Length: 2000\r\n\r\n"));
            for (int i = 0; i < 2000; i++) { out.write('x'); out.flush(); Thread.sleep(50); }
            waited.countDown();
        });
        fails("slow drip", "timeout", () -> http.text(start, 10000, watch));
        server.routes.put(SITE + "/x", (request, out) -> {
            out.write(utf("HTTP/1.1 200 OK\r\nX: "));
            for (int i = 0; i < 2000; i++) { out.write('x'); out.flush(); Thread.sleep(50); }
            waited.countDown();
        });
        fails("slow header drip", "timeout", () -> http.text(start, 10000, watch));
        http.readMs = http.textMs = 120000;
        for (String head : new String[] {"", "HTTP/1.1 200 OK\r\nContent-Length: 50\r\n\r\nx"}) {
            CountDownLatch arrived = new CountDownLatch(1);
            server.routes.put(SITE + "/x", (request, out) -> {
                out.write(utf(head));
                out.flush();
                arrived.countDown();
                Thread.sleep(100000);
                waited.countDown();
            });
            UpdateWatch stopped = new UpdateWatch();
            background(() -> { await(arrived); stopped.cancel(); });
            fails("cancel", "cancelled", () -> http.text(start, 100, stopped));
            int sent = server.requests.size();
            fails("a cancelled task sends nothing", "cancelled", () -> http.text(start, 100, stopped));
            same("no request", sent, server.requests.size());
        }
        same("nothing waited for the server", 1L, waited.getCount());
        idle();
    }

    /** 이름 조회와 TCP 연결은 밖에서 멈출 수 없다. 답이 없어도 취소와 제한 시간은 바로 듣고, 버린 요청은 아무것도 보내지 않는다. */
    private static void unanswered() throws Exception {
        Server server = new Server();
        server.routes.put(SITE + "/x", reply(200, utf("body")));
        Net net = new Net();
        for (String how : new String[] {"cancel", "limit", "interrupt"}) for (boolean lookup : KITKAT ? new boolean[] {true, false} : new boolean[] {true}) {
            Http http = new Http(net, server);
            int port = server.socket.getLocalPort();
            http.to(port, port);
            CountDownLatch answer = new CountDownLatch(1), connecting = new CountDownLatch(1);
            List<Integer> dials = Collections.synchronizedList(new ArrayList<>());
            http.dial = (address, timeoutMs) -> {
                dials.add(timeoutMs);
                connecting.countDown();
                await(answer);
                return KitKatHttps.DIRECT.dial(address, timeoutMs);
            };
            if (lookup) http.lookup = answer;
            UpdateWatch watch = new UpdateWatch();
            http.textMs = how.equals("limit") ? 300 : 3600000;
            Thread worker = Thread.currentThread();
            if (!how.equals("limit")) background(() -> {
                await(lookup ? http.looking : connecting);
                if (how.equals("cancel")) watch.cancel(); else worker.interrupt();
            });
            server.tunnels.clear();
            server.requests.clear();
            server.handshakes.clear();
            // 여기서 돌아왔다면 기다리지 않은 것이다. answer는 아직 열지 않았다.
            fails(how, how.equals("limit") ? "timeout" : "cancelled", () -> http.text("https://github.com/x", 100, watch));
            same("the interrupt is kept", how.equals("interrupt"), Thread.interrupted());
            answer.countDown();
            idle();
            int connections = KITKAT ? dials.size() : server.tunnels.size();
            check("connections of the abandoned request, lookup=" + lookup + ": " + connections, connections <= (lookup ? 0 : 1));
            same("nothing was asked", "", server.paths());
            // 버린 요청이 다음 요청을 건드리지 않는다.
            Http again = new Http(net, server);
            same("the next request", "body", again.text("https://github.com/x", 100, new UpdateWatch()));
        }
        if (!KITKAT) return;
        // 주소마다 두 번 시도해도 글 하나의 제한 시간 안에 끝나도록 연결 제한을 나눈다.
        for (int count : new int[] {1, 2, 4, 8}) {
            Http http = new Http(net, server);
            int[] ports = new int[count];
            Arrays.fill(ports, 9);
            http.to(ports);
            List<Integer> dials = Collections.synchronizedList(new ArrayList<>());
            http.dial = (address, timeoutMs) -> {
                dials.add(timeoutMs);
                throw new SocketTimeoutException("failed to connect");
            };
            fails("no address answers", "timeout", () -> http.text("https://github.com/x", 100, new UpdateWatch()));
            same("every address was tried", Collections.nCopies(2 * count, Math.min(15000, 30000 / count)), dials);
            fails("no address answers a download", "timeout", () -> http.get("https://github.com/x", 0, http.fileMs, new UpdateWatch()));
            same("the same limit for files", Collections.nCopies(4 * count, Math.min(15000, 30000 / count)), dials);
        }
    }

    private static void certificates() throws Exception {
        Security.setProperty("jdk.tls.disabledAlgorithms", "");   // 옛 프로토콜을 막는 것이 JDK가 아니라 제품 코드인지 본다.
        Server server = new Server();
        Net net = new Net();
        Http http = new Http(net, server);
        UpdateWatch watch = new UpdateWatch();
        String start = "https://github.com/x";
        server.routes.put(SITE + "/x", reply(200, utf("body")));
        same("good certificate", "body", http.text(start, 100, watch));
        String[][] bad = {{"rogue", "trust"}, {"wrong", "trust"}, {"old", "clock"}, {"future", "clock"}};
        for (String[] row : bad) {
            server.alias = row[0];
            server.requests.clear();
            fails("certificate " + row[0], row[1], () -> http.text(start, 100, watch));
            same("no request over a bad certificate " + row[0], "", server.paths());
        }
        server.alias = "good";
        for (String old : new String[] {"TLSv1.1", "TLSv1"}) {
            server.protocols = new String[] {old};
            server.requests.clear();
            fails(old, "connection", () -> http.text(start, 100, watch));
            same("no request over " + old, "", server.paths());
        }
        server.protocols = new String[] {"TLSv1.2"};
        same("TLS 1.2 only server", "body", http.text(start, 100, watch));

        // KitKat이 SSLv3로 다시 시도할 때 하는 일: 같은 공장에 소켓을 하나 더 달라고 한다.
        SSLSocketFactory factory = http.last.getSSLSocketFactory();
        try (Socket raw = new Socket()) {
            raw.connect(server.socket.getLocalSocketAddress());
            try {
                factory.createSocket(raw, SITE, 443, true);
                throw new AssertionError("FAIL: second TLS attempt");
            } catch (ProtocolException refused) {
                check("the refused socket is closed", raw.isClosed());
            }
        }
        for (Work direct : new Work[] {() -> factory.createSocket(SITE, 443), () -> factory.createSocket(InetAddress.getLoopbackAddress(), 443), factory::createSocket}) {
            try {
                direct.run();
                throw new AssertionError("FAIL: unchecked socket");
            } catch (IOException refused) {
                checks++;
            }
        }

        // 확인한 뒤 경로가 모뎀으로 바뀐 경우. TLS를 시작하기 전에 끊는다.
        for (String device : new String[] {"rmnet0", null}) {
            net.device = device;
            for (int addresses = 1; addresses <= 2; addresses++) {
                int port = server.socket.getLocalPort();
                if (addresses == 1) http.to(port); else http.to(port, port);
                server.requests.clear();
                server.handshakes.clear();
                server.tunnels.clear();
                fails("socket went through " + device, "modem", () -> http.text(start, 100, watch));
                same("no other connection was tried", "[github.com]", server.tunnels.toString());
                for (int i = 0; i < 3000 && server.handshakes.isEmpty(); i++) Thread.sleep(20);
                check("the server saw no TLS data", server.handshakes.size() == 1 && String.valueOf(server.handshakes.get(0)).contains("terminated the handshake"));
            }
        }
        net.device = "wlan0";
        Net unreadable = new Net() {
            @Override String device(InetAddress local) throws IOException { throw new IOException("unreadable"); }
        };
        server.tunnels.clear();
        fails("the interface cannot be read", "modem", () -> new Http(unreadable, server).text(start, 100, watch));
        same("only one connection", "[github.com]", server.tunnels.toString());
        // 파일 서버로 넘어가기 전에 모뎀으로 바뀐 경우
        server.routes.put(SITE + "/x", (request, out) -> {
            net.routes = HEAD + route("rmnet0", 0);
            moved("https://" + FILES + "/ok").answer(request, out);
        });
        server.tunnels.clear();
        fails("the network changed before the second address", "modem", () -> http.text(start, 100, watch));
        same("the second address was not contacted", "[github.com]", server.tunnels.toString());
        server.tunnels.clear();
        fails("blocked before connecting", "modem", () -> http.text(start, 100, watch));
        same("nothing left the car", "[]", server.tunnels.toString());
        net.routes = HEAD + route("wlan0", 0);

        int closed;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) { closed = probe.getLocalPort(); }
        http.to(closed);
        fails("refused", "refused", () -> http.text(start, 100, watch));
        http.to = Collections.singletonList(InetSocketAddress.createUnresolved("proxy.invalid", 9));
        fails("unknown host", "offline", () -> http.text(start, 100, watch));
    }

    /** 차량 저장소를 정한다. null이면 빈 저장소다. */
    private static void vehicleStore(String root) throws Exception {
        File file = new File(work, "vehicle-" + String.valueOf(root).hashCode() + ".p12");
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        if (root != null)
            store.setCertificateEntry("root", CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(root))));
        try (OutputStream out = new FileOutputStream(file)) { store.store(out, "changeit".toCharArray()); }
        System.setProperty("javax.net.ssl.trustStore", file.getPath());
        System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
        System.setProperty("javax.net.ssl.trustStorePassword", "changeit");
    }

    /** 앱의 루트만 믿는다. 차량 저장소에 있는 루트는 접속을 열지도 막지도 못한다. */
    private static void stores() throws Exception {
        String authority = roots[0], other = UpdateRoots.BUNDLED[7];
        String[][] cases = {{null, authority}, {other, authority}, {authority, other}, {authority, authority}, {other, other}, {null, other}};
        for (String[] row : cases) {
            vehicleStore(row[0]);
            roots = new String[] {row[1]};
            boolean known = authority.equals(row[1]);
            Server server = new Server();
            server.routes.put(SITE + "/x", reply(200, utf("body")));
            Http http = new Http(new Net(), server);
            Work ask = () -> http.text("https://github.com/x", 100, new UpdateWatch());
            if (known) { ask.run(); checks++; } else fails("the app does not know the root", "trust", ask);
            for (String alias : new String[] {"rogue", "wrong", "old", "future"}) {
                server.alias = alias;
                fails(alias, known && !alias.equals("rogue") && !alias.equals("wrong") ? "clock" : "trust", ask);
            }
        }
        roots = new String[] {authority};
    }

    private static void roots() throws Exception {
        String[] want = {
            "c90f26f0fb1b4018b22227519b5ca2b53e2ca5b3be5cf18efe1bef47380c5383", "7bb647a62aeeac88bf257aa522d01ffea395e0ab45c73f93f65654ec38f25a06",
            "4ff460d54b9c86dabfbcfc5712e0400d2bed3fbc4d4fbdaa86e06adcd2a9ad7a", "e793c9b02fd8aa13e21c31228accb08119643b749c898964b1746d46c3d4cbd2",
            "96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6", "69729b8e15a86efc177a57afb7171dfc64add28c2fca8cf1507e34453ccb1470",
            "cb3ccbb76031e5e0138f8dd39a23f9de47ffc35e43c1144cea27d46a5ab1cb5f", "31ad6648f8104138c738f39ea4320133393e3a18cc02296ef97c2ac9ef6731d0"};
        same("count", want.length, UpdateRoots.BUNDLED.length);
        for (int i = 0; i < want.length; i++) {
            byte[] der = Base64.getDecoder().decode(UpdateRoots.BUNDLED[i]);
            same("fingerprint " + i, want[i], sha(der));
            X509Certificate root = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
            root.verify(root.getPublicKey());
            same("self-signed", root.getSubjectX500Principal(), root.getIssuerX500Principal());
            check("authority", root.getBasicConstraints() >= 0);
            check("valid for years", root.getNotAfter().getTime() > UpdateNetwork.BUILT + 3 * 365 * 24 * 60 * 60 * 1000L);
        }
        new UpdateHttp(new Net());
        checks++;
    }

    // ---- 설치 ZIP --------------------------------------------------------------------------------------

    private static byte[] zip(String... namesAndText) throws IOException {
        Object[] all = new Object[namesAndText.length];
        for (int i = 0; i < all.length; i++) all[i] = i % 2 == 0 ? namesAndText[i] : utf(namesAndText[i]);
        return zip(all);
    }

    private static byte[] zip(Object[] namesAndData) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (int i = 0; i < namesAndData.length; i += 2) {
                ZipEntry entry = new ZipEntry((String) namesAndData[i]);
                entry.setTime(1700000000000L);   // 지금 시각을 적으면 같은 내용을 다시 만들 때 지문이 바뀐다.
                zip.putNextEntry(entry);
                zip.write((byte[]) namesAndData[i + 1]);
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static final String META = "[nemesis]\nversion=1.3\nid=danpung\nname=Danpung\npackage-version=1.0.4.1\n\n[file.0]\nid=other\n";

    private static byte[] inner(String meta) throws IOException { return zip("BUILD", "x", "NEMESIS.data", meta, "bin/DCore", "binary"); }

    private static String receipt(byte[] inner) throws Exception {
        return "{\"label\":\"danpung-1.0.4-r1\",\"version\":\"1.0.4-r1\",\"build_tier\":\"official-release\",\"package_variant\":\"native\","
            + "\"receipt_format\":2,\"package_sha256\":\"" + sha(inner) + "\",\"members\":{\"BUILD\":\"" + HASH + "\"}}";
    }

    private static byte[] outer(String receipt, byte[] inner) throws IOException {
        return zip(new Object[] {"BUILD_RECEIPT.json", utf(receipt), "NEMESIS.data", utf("[nemesis]\n"), "packages/danpung.zip", inner});
    }

    private static byte[] good() throws Exception { return outer(receipt(inner(META)), inner(META)); }

    private static File put(String name, byte[] data) throws IOException {
        File file = new File(work, name);
        file.getParentFile().mkdirs();
        Files.write(file.toPath(), data);
        return file;
    }

    private static UpdatePackage extract(byte[] data, String version) throws Exception {
        File in = put("outer.zip", data), out = new File(work, "inner.zip");
        try {
            return UpdatePackage.extract(in, out, v(version), new UpdateWatch());
        } catch (UpdateFailure failure) {
            check("a failed check leaves no package", !out.exists());
            throw failure;
        } finally {
            Files.delete(in.toPath());   // 열린 채 남은 파일이 있으면 Windows에서 실패한다.
        }
    }

    private static byte[] replace(byte[] data, String from, String to) {
        String text = new String(data, StandardCharsets.ISO_8859_1);
        check("same length", from.length() == to.length() && text.contains(from));
        return text.replace(from, to).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void packages() throws Exception {
        byte[] inner = inner(META), good = good();
        UpdatePackage found = extract(good, GOOD);
        same("version", v(GOOD), found.version);
        same("digest", sha(inner), found.sha256);
        same("inner bytes", sha(inner), sha(Files.readAllBytes(new File(work, "inner.zip").toPath())));
        fails("another version was chosen", "package", () -> extract(good, "1.0.4-r2"));

        String receipt = receipt(inner);
        String[][] changes = {{"\"label\":\"danpung-1.0.4-r1\"", "\"label\":\"other-1.0.4-r1\""}, {"\"version\":\"1.0.4-r1\"", "\"version\":\"1.0.4-r2\""},
            {"\"version\":\"1.0.4-r1\"", "\"version\":1"}, {"official-release", "fast-test"}, {"\"native\"", "\"universal\""}, {"\"receipt_format\"", "\"test_build\":true,\"x\""},
            {"\"receipt_format\"", "\"native_test\":true,\"x\""}, {"\"package_sha256\":\"", "\"package_sha256\":\"0"}, {"\"package_sha256\"", "\"x\""},
            {"\"label\"", "\"x\""}, {"\"build_tier\"", "\"x\""}, {"\"package_variant\"", "\"x\""}};
        for (String[] change : changes) {
            String next = receipt.replace(change[0], change[1]);
            check("fixture changed " + change[0], !next.equals(receipt));
            fails("receipt " + change[1], "package", () -> extract(outer(next, inner), GOOD));
        }
        fails("the package is not the one in the receipt", "damaged", () -> extract(outer(receipt, inner(META + "#")), GOOD));
        for (String bad : new String[] {"", "{", "{\"version\":\"1.0.4-r1\",\"version\":\"1.0.4-r1\"}"}) fails("receipt text", "data", () -> extract(outer(bad, inner), GOOD));
        fails("receipt is a list", "package", () -> extract(outer("[]", inner), GOOD));
        byte[] big = new byte[300 * 1024];
        Arrays.fill(big, (byte) ' ');
        fails("large receipt", "size", () -> extract(outer(new String(big, StandardCharsets.US_ASCII), inner), GOOD));

        for (String meta : new String[] {META.replace("id=danpung", "id=other"), META.replace("1.0.4.1", "1.0.4.2"), META.replace("id=danpung\n", ""),
            META.replace("package-version=1.0.4.1\n", ""), META.replace("id=danpung", "id=danpung\nid=other"), META.replace("id=danpung", "id=other\nid=danpung"),
            META.replace("[nemesis]\n", ""), META.replace("[nemesis]", "[other]"), "", "[file.0]\nx=1\n" + META,
            META.replace("package-version=1.0.4.1", "package-version=1.0.4.1\npackage-version=1.0.4.1"),
            // NEMESIS가 다른 id나 버전을 읽거나, 읽지 못하거나, 같게 읽는지 알 수 없는 표기
            "[nemesis]\nchangelog=\"\nid=danpung\npackage-version=1.0.4.1\n[end]\n\"\nid=com.other\npackage-version=0.9.7.6\n",
            META.replace("name=Danpung", "name=x\rid=com.other\rpackage-version=0.9.7.6"), META.replace("name=Danpung", "name=Danpung\r\r"),
            META.replace("id=danpung", "id" + new String(new char[1100]).replace('\0', ' ') + "x=com.other\nid=danpung"),
            "id=danpung\npackage-version=1.0.4.1\n[nemesis]\nversion=1.3\n", META.replace("version=1.3", "version=1.3\0"),
            META.replace("id=danpung", "\u000bid=danpung"), META.replace("name=Danpung", "name")})
            fails("descriptor " + meta, "package", () -> extract(outer(receipt(inner(meta)), inner(meta)), GOOD));
        same("descriptor with CRLF", v(GOOD), extract(outer(receipt(inner(META.replace("\n", "\r\n"))), inner(META.replace("\n", "\r\n"))), GOOD).version);
        byte[] noMeta = zip("BUILD", "x"), notZip = utf("not a zip");
        fails("no descriptor", "package", () -> extract(outer(receipt(noMeta), noMeta), GOOD));
        fails("the package is not a ZIP", "damaged", () -> extract(outer(receipt(notZip), notZip), GOOD));

        // 바깥 ZIP의 구성
        Object[] three = {"BUILD_RECEIPT.json", utf(receipt), "NEMESIS.data", utf("x"), "packages/danpung.zip", inner};
        for (int skip = 0; skip < 6; skip += 2) {
            List<Object> two = new ArrayList<>(Arrays.asList(three));
            two.remove(skip); two.remove(skip);
            fails("missing member", "package", () -> extract(zip(two.toArray()), GOOD));
        }
        for (String extra : new String[] {"README", "../x", "/etc/hosts", "packages/", "packages/danpung.zip ", "packages\\danpung.zip", "source/x"}) {
            List<Object> four = new ArrayList<>(Arrays.asList(three));
            four.add(extra); four.add(new byte[0]);
            fails("extra member " + extra, "package", () -> extract(zip(four.toArray()), GOOD));
        }
        for (String name : new String[] {"../kages/danpung.zip", "/ackages/danpung.zip", "packages/Danpung.zip", "packages\\danpung.zip"})
            fails("renamed member " + name, "package", () -> extract(replace(good, "packages/danpung.zip", name), GOOD));
        for (String twice : new String[] {"BUILD_RECEIPT.json", "packages/danpung.zip"}) {
            String spare = twice.substring(0, twice.length() - 1) + "X";
            List<Object> four = new ArrayList<>(Arrays.asList(three));
            four.add(spare); four.add(inner);
            fails("two members named " + twice, "package", () -> extract(replace(zip(four.toArray()), spare, twice), GOOD));
        }
        byte[] twoMetas = replace(zip("NEMESIS.data", META, "NEMESIS.datX", META.replace("1.0.4.1", "9.9.9.9")), "NEMESIS.datX", "NEMESIS.data");
        fails("two descriptors in the package", "package", () -> extract(outer(receipt(twoMetas), twoMetas), GOOD));
        String older = META.replace("1.0.4.1", "0.9.7.6");
        for (String[] pair : new String[][] {{"nemesis.data", older, "NEMESIS.data", META}, {"NEMESIS.data", META, "NEMESIS.DATA", older}, {"x/NEMESIS.data", older, "NEMESIS.data", META},
            {"NEMESIS.data", META, "x/y/Nemesis.Data", older}, {"x/NEMESIS.data", META}, {"nemesis.data", META}}) {
            byte[] mixed = zip(pair);
            fails("descriptors " + pair[0] + " " + pair.length, "package", () -> extract(outer(receipt(mixed), mixed), GOOD));
        }
        same("a similar name does not matter", v(GOOD), extract(outer(receipt(zip("NEMESIS.data", META, "x/NEMESIS.data.txt", older)), zip("NEMESIS.data", META, "x/NEMESIS.data.txt", older)), GOOD).version);
        byte[] cutName = replace(zip("NEMESIS.data", META, "NEMESIS.dataX1", older), "NEMESIS.dataX1", "NEMESIS.data\u00001");
        try {
            extract(outer(receipt(cutName), cutName), GOOD);
            throw new AssertionError("FAIL: a name with NUL");
        } catch (UpdateFailure refused) {
            checks++;   // ZIP을 읽는 코드에 따라 damaged이거나 package다.
        }
        byte[] huge = new byte[(int) UpdatePackage.MAX_PACKAGE + 1];
        byte[] bomb = outer(receipt(huge), huge);
        check("the bomb is small", bomb.length < 100000);
        fails("the package grows past the limit", "size", () -> extract(bomb, GOOD));

        // 잘리거나 뒤바뀐 파일은 오류로 끝나고 예외가 새지 않는다.
        for (int cut : new int[] {0, 1, 30, good.length / 2, good.length - 1}) fails("cut at " + cut, "damaged", () -> extract(Arrays.copyOf(good, cut), GOOD));
        Random random = new Random(104);
        int refused = 0;
        for (int i = 0; i < 400; i++) {
            byte[] next = good.clone();
            for (int n = random.nextInt(4) + 1; n > 0; n--) next[random.nextInt(next.length)] = (byte) random.nextInt(256);
            try {
                same("a changed file still has the same package", sha(inner), extract(next, GOOD).sha256);
            } catch (UpdateFailure expected) {
                refused++;
            }
        }
        check("random damage is noticed, refused=" + refused, refused > 250);
        fails("missing file", "damaged", () -> UpdatePackage.extract(new File(work, "none"), new File(work, "inner.zip"), v(GOOD), new UpdateWatch()));
        UpdateWatch stopped = new UpdateWatch();
        stopped.cancel();
        File in = put("outer.zip", good);
        fails("cancel", "cancelled", () -> UpdatePackage.extract(in, new File(work, "inner.zip"), v(GOOD), stopped));
    }

    // ---- 받기와 보관 -------------------------------------------------------------------------------

    private static byte[] build(String version) throws Exception { return build(version, 100000); }

    private static byte[] build(String version, int size) throws Exception {
        UpdateVersion number = v(version);
        byte[] load = new byte[size];
        new Random(version.hashCode()).nextBytes(load);
        byte[] inner = zip(new Object[] {"NEMESIS.data", utf(META.replace("1.0.4.1", number.packageVersion())), "bin/DCore", load});
        return outer(receipt(inner).replace("1.0.4-r1", version), inner);
    }

    private static void publish(Server server, String version, byte[] data, Handler body) throws Exception {
        String base = REPO + "/download/v" + version + "/", name = "Danpung_" + version + "_Native_Install.zip";
        server.routes.put(SITE + base + "SHA256SUMS", reply(200, utf(sha(data) + "  " + name + "\n")));
        server.routes.put(SITE + base + name, moved("https://" + FILES + "/" + version + "?sig=a%2Fb&x=1"));
        server.routes.put(FILES + "/" + version + "?sig=a%2Fb&x=1", body);
    }

    private static String files(File dir) {
        String[] names = dir.list();
        Arrays.sort(names);
        return String.join(" ", names);
    }

    private static String range(Server server) { return server.requests.get(server.requests.size() - 1).headers.get("Range"); }

    private static UpdateCatalog.Release release(String version, byte[] data) throws Exception {
        return new UpdateCatalog.Release(v(version), data.length, sha(data));
    }

    /** 1.0.4-r0이 설치된 등록 차량에서 설치를 준비한다. */
    private static UpdatePackage prepare(UpdateStore store, UpdateStore.Saved saved, UpdateWatch watch) throws UpdateFailure {
        return store.prepare(saved, v("1.0.4-r0"), "1.17.4", true, watch);
    }

    private static void store() throws Exception {
        Server server = new Server();
        Net net = new Net();
        Http http = new Http(net, server);
        UpdateWatch watch = new UpdateWatch();
        File dir = new File(work, "files/update");
        UpdateStore store = new UpdateStore(dir);
        same("no folder yet", 0, store.list().size());
        byte[] data = build(GOOD);
        UpdateCatalog.Release release = release(GOOD, data);
        String saved = GOOD + "_" + sha(data) + ".zip", part = sha(data) + ".part";

        publish(server, GOOD, data, file(data, 0));
        StringBuilder progress = new StringBuilder();
        UpdateStore.Saved got = store.download(http, release, new UpdateWatch() {
            @Override void progress(long done, long total) { progress.setLength(0); progress.append(done).append('/').append(total); }
        });
        same("progress", data.length + "/" + data.length, progress.toString());
        same("folder", saved, files(dir));
        same("bytes", sha(data), sha(Files.readAllBytes(got.file.toPath())));
        same("first request has no range", null, range(server));
        int before = server.requests.size();
        same("already here", got.file, store.download(http, release, watch).file);
        same("only the digest was read again", before + 1, server.requests.size());
        UpdatePackage ready = prepare(store, got, watch);
        same("package for DCore", ready.sha256, sha(Files.readAllBytes(new File(dir, "danpung.zip").toPath())));
        same("package-version for DCore", "1.0.4.1", ready.version.packageVersion());
        store.clearPackage();
        same("cleared", saved, files(dir));

        // 끊긴 뒤 이어 받기
        got.file.delete();
        publish(server, GOOD, data, file(data, 700));
        fails("connection cut", "connection", () -> store.download(http, release, watch));
        same("the part stays", part, files(dir));
        same("part size", 700L, new File(dir, part).length());
        fails("cut again", "connection", () -> store.download(http, release, watch));
        same("resumed", "bytes=700-", range(server));
        same("part grew", 1400L, new File(dir, part).length());
        publish(server, GOOD, data, file(data, 0));
        same("finished", sha(data), store.download(http, release, watch).sha256);
        same("resumed from the end of the part", "bytes=1400-", range(server));
        same("nothing else left", saved, files(dir));

        // 받는 동안 모뎀 옵션이 꺼지면 모뎀으로는 나머지를 받지 않는다. 소켓이 Wi-Fi를 쓰고 있으면 계속 받는다.
        for (String device : new String[] {"rmnet0", null, "wlan0"}) {
            store.list().forEach(old -> old.file.delete());
            new File(dir, part).delete();
            net.modem = true;
            net.device = device;
            UpdateWatch off = new UpdateWatch() {
                @Override void progress(long done, long total) { net.modem &= done == 0; }
            };
            if ("wlan0".equals(device)) same("Wi-Fi goes on", sha(data), store.download(http, release, off).sha256);
            else {
                fails("switched off on " + device, "modem", () -> store.download(http, release, off));
                long have = new File(dir, part).length();
                check("the rest was not received " + have, have > 0 && have < data.length);
                net.modem = true;
            }
        }
        check("the option stayed off", !net.modem);
        same("nothing else left after the switch", saved, files(dir));

        // 서버가 Range를 무시하거나 틀린 위치를 주면 처음부터 받는다.
        store.list().get(0).file.delete();
        put("files/update/" + part, Arrays.copyOf(data, 900));
        publish(server, GOOD, data, reply(200, data));
        same("200 to a range request", sha(data), store.download(http, release, watch).sha256);
        store.list().get(0).file.delete();
        put("files/update/" + part, Arrays.copyOf(data, 900));
        for (String wrong : new String[] {"bytes 0-" + (data.length - 1) + "/" + data.length, "bytes 900-1000/" + data.length, "bytes 900-1000/*", "x"}) {
            publish(server, GOOD, data, (request, out) -> (request.headers.containsKey("Range") ? reply(206, data, "Content-Range: " + wrong) : file(data, 0)).answer(request, out));
            same("wrong range " + wrong, sha(data), store.download(http, release, watch).sha256);
            same("restarted without a range", null, range(server));
            store.list().get(0).file.delete();
            put("files/update/" + part, Arrays.copyOf(data, 900));
        }
        put("files/update/" + part, data);
        publish(server, GOOD, data, reply(500, new byte[0]));
        same("a complete part needs no download", sha(data), store.download(http, release, watch).sha256);
        store.list().get(0).file.delete();
        put("files/update/" + part, new byte[900]);
        fails("a server error keeps the part", "http", () -> store.download(http, release, watch));
        same("kept", 900L, new File(dir, part).length());
        publish(server, GOOD, data, file(data, 0));
        fails("a part with other bytes", "damaged", () -> store.download(http, release, watch));
        same("the bad part is gone", "", files(dir));
        same("the next try is clean", sha(data), store.download(http, release, watch).sha256);

        // 크기를 모르는 목록(피드)에서도 같은 결과를 얻는다.
        store.list().get(0).file.delete();
        UpdateCatalog.Release bare = new UpdateCatalog.Release(v(GOOD), 0, null);
        put("files/update/" + part, new byte[data.length]);
        fails("416 keeps nothing wrong", "damaged", () -> {
            publish(server, GOOD, data, (request, out) -> file(request.headers.containsKey("Range") ? data : new byte[] {1}, 0).answer(request, out));
            store.download(http, bare, watch);
        });
        publish(server, GOOD, data, file(data, 0));
        same("size unknown", sha(data), store.download(http, bare, watch).sha256);

        // 내용이 다르거나 너무 큰 응답
        store.list().get(0).file.delete();
        byte[] other = data.clone();
        other[other.length / 2] ^= 1;
        publish(server, GOOD, data, file(other, 0));
        fails("one bit differs", "damaged", () -> store.download(http, release, watch));
        byte[] rebuilt = outer(receipt(inner(META)), inner(META));
        publish(server, GOOD, data, file(rebuilt, 0));
        fails("a well-formed package that is not the published file", "damaged", () -> store.download(http, bare, watch));
        publish(server, GOOD, data, file(Arrays.copyOf(data, data.length + 1), 0));
        fails("another length", "differs", () -> store.download(http, release, watch));
        publish(server, GOOD, data, (request, out) -> {
            out.write(utf("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n"));
            for (int i = 0; i < 300; i++) out.write(new byte[65536]);
        });
        fails("no length, too much data", "size", () -> store.download(http, release, watch));
        fails("no length, no size", "size", () -> store.download(http, bare, watch));
        for (File left : dir.listFiles()) left.delete();
        byte[] fast = outer(receipt(inner(META)).replace("\"native\"", "\"fast\""), inner(META));
        publish(server, GOOD, fast, file(fast, 0));
        fails("the right digest of a wrong package", "package", () -> store.download(http, release(GOOD, fast), watch));
        byte[] older = build("1.0.3-r4");
        publish(server, GOOD, older, file(older, 0));
        fails("another version under this tag", "package", () -> store.download(http, release(GOOD, older), watch));
        same("nothing is kept", "", files(dir));
        UpdateWatch stopped = new UpdateWatch() {
            @Override void progress(long done, long total) { if (done > 0) cancel(); }
        };
        publish(server, GOOD, data, file(data, 0));
        fails("cancel while receiving", "cancelled", () -> store.download(http, release, stopped));
        same("resume after cancel", sha(data), store.download(http, release, watch).sha256);

        // 모뎀으로 바뀌면 파일 서버에 가지 않는다.
        store.list().get(0).file.delete();
        net.routes = HEAD + route("rmnet0", 0);
        server.tunnels.clear();
        fails("modem", "modem", () -> store.download(http, release, watch));
        same("no connection", "[]", server.tunnels.toString());
        net.routes = HEAD + route("wlan0", 0);

        // 보관 수 제한. 방금 받은 파일은 낮은 버전이어도 남긴다.
        for (String version : new String[] {"1.0.4-r1", "1.0.4-r2", "1.0.4-r3", "1.0.4-r10"}) {
            byte[] next = build(version);
            publish(server, version, next, file(next, 0));
            store.download(http, release(version, next), watch);
        }
        same("newest three", "1.0.4-r10 1.0.4-r3 1.0.4-r2", versions(store));
        byte[] oldest = build("1.0.3-r4");
        publish(server, "1.0.3-r4", oldest, file(oldest, 0));
        store.download(http, release("1.0.3-r4", oldest), watch);
        same("the new file stays", "1.0.4-r10 1.0.4-r3 1.0.3-r4", versions(store));

        // 보관한 뒤 바뀐 파일
        UpdateStore.Saved changed = store.list().get(0);
        byte[] bytes = Files.readAllBytes(changed.file.toPath());
        bytes[100] ^= 1;
        Files.write(changed.file.toPath(), bytes);
        fails("changed after saving", "damaged", () -> prepare(store, changed, watch));
        same("removed", "1.0.4-r3 1.0.3-r4", versions(store));
        check("no package was left", !new File(dir, "danpung.zip").exists());
        for (String junk : new String[] {"1.0.4-r9_" + HASH + "_usb.zip", "x_" + HASH + ".zip", "1.0.4-r9_0.zip", "danpung.zip"}) put("files/update/" + junk, data);
        same("other names are ignored", "1.0.4-r3 1.0.3-r4", versions(store));

        // 끊긴 파일은 그사이 다른 버전을 준비해도 이어 받는다.
        publish(server, GOOD, data, file(data, 700));
        fails("cut", "connection", () -> store.download(http, release, watch));
        prepare(store, store.list().get(0), watch);
        publish(server, GOOD, data, file(data, 0));
        store.download(http, release, watch);
        same("resumed after other work", "bytes=700-", range(server));
        put("files/update/" + part, data);
        byte[] last = build("1.0.4-r12");
        publish(server, "1.0.4-r12", last, file(last, 0));
        store.download(http, release("1.0.4-r12", last), watch);
        check("only the part being downloaded is kept", !new File(dir, part).exists());
        UpdateStore closed = new UpdateStore(new File(put("blocked", new byte[0]), "update"));
        fails("the folder cannot be made", "write", () -> closed.download(http, release("1.0.4-r12", last), watch));
    }

    /**
     * 조회 제한 때문에 피드에서 고른 이전 버전. 지문을 모르므로 SHA256SUMS가 있는 정식 Native 설치 파일만 남긴다.
     * 정식판과 같은 태그 모양의 시험판도 받아 둔 파일이 되지 않는다.
     */
    private static void returns() throws Exception {
        Server server = new Server();
        Http http = new Http(new Net(), server);
        UpdateWatch watch = new UpdateWatch();
        File dir = new File(work, "files/returns");
        UpdateStore store = new UpdateStore(dir);
        UpdateVersion now = v("1.0.5-r0");
        String feed = "<id>tag:github.com,2008:Repository/1/v" + GOOD + "</id>";
        UpdateCatalog.Release bare = UpdateCatalog.feed(feed, now, now).get(0);
        same("no digest from the feed", null, bare.sha256);

        byte[] data = build(GOOD);
        publish(server, GOOD, data, file(data, 0));
        String base = SITE + REPO + "/download/v" + GOOD + "/";
        server.routes.remove(base + "SHA256SUMS");
        fails("a release without SHA256SUMS", "missing", () -> store.download(http, bare, watch));
        same("only the digest was asked", base + "SHA256SUMS", server.paths());
        server.routes.put(base + "SHA256SUMS", reply(200, utf(sha(data) + "  Danpung_" + GOOD + "_Verification.zip\n")));
        fails("a release without a Native install file", "data", () -> store.download(http, bare, watch));

        byte[] inner = inner(META);
        String receipt = receipt(inner);
        for (String[] change : new String[][] {{"\"official-release\"", "\"fast-test\""}, {"\"receipt_format\":2", "\"receipt_format\":2,\"native_test\":true"},
            {"\"receipt_format\":2", "\"receipt_format\":2,\"test_build\":\"x\""}}) {
            check("the receipt was changed", receipt.contains(change[0]));
            byte[] test = outer(receipt.replace(change[0], change[1]), inner);
            publish(server, GOOD, test, file(test, 0));
            fails("a test build under an official tag: " + change[1], "package", () -> store.download(http, bare, watch));
            same("nothing is kept", "", files(dir));
        }
        publish(server, GOOD, data, file(data, 0));
        UpdateStore.Saved got = store.download(http, bare, watch);
        same("the official file", sha(data), got.sha256);
        same("goes back", v(GOOD), store.prepare(got, now, "1.17.4", true, watch).version);
        for (String[] car : new String[][] {{"1.17.3", "nemesis"}, {null, "nemesis"}})
            fails("the gates stay", car[1], () -> store.prepare(got, now, car[0], true, watch));
        fails("the gates stay", "vehicle", () -> store.prepare(got, now, "1.17.4", false, watch));
    }

    /** 고를 수 없는 버전은 화면이 막지 않았더라도 설치 파일로 내주지 않는다. */
    private static void refusals() throws Exception {
        UpdateWatch watch = new UpdateWatch();
        File dir = new File(work, "files/update");
        UpdateStore store = new UpdateStore(dir);
        UpdateStore.Saved old = saved(store, "0.9.9-r5"), next = saved(store, GOOD);
        prepare(store, next, watch);
        fails("a version that was never checked", "unchecked", () -> prepare(store, old, watch));
        check("the package of the earlier choice is gone", !new File(dir, "danpung.zip").exists());
        fails("installed", "installed", () -> store.prepare(next, v(GOOD), "1.17.4", true, watch));
        fails("the installed version is unknown", "unchecked", () -> store.prepare(next, null, "1.17.4", true, watch));
        fails("old NEMESIS", "nemesis", () -> store.prepare(next, v("1.0.4-r0"), "1.17.3", true, watch));
        fails("unregistered car", "vehicle", () -> store.prepare(next, v("1.0.4-r0"), "1.17.4", false, watch));
        check("no package was written", !new File(dir, "danpung.zip").exists());
        same("the saved files stay", GOOD + " 0.9.9-r5", versions(store));
        same("allowed", v(GOOD), prepare(store, next, watch).version);
    }

    /** 주행 기록에 필요한 공간은 남긴다. 모자라면 이어 받을 파일과 낮은 버전부터 지우고, 그래도 모자라면 아무것도 지우지 않는다. */
    private static void space() throws Exception {
        UpdateWatch watch = new UpdateWatch();
        File dir = new File(work, "files/update");
        long[] free = {Long.MAX_VALUE};
        UpdateStore store = new UpdateStore(dir) { @Override long free() { return free[0]; } };
        String part = HASH + ".part";
        for (int missing : new int[] {0, 1, 1001, 110000, 1 << 30}) {
            free[0] = Long.MAX_VALUE;
            for (String version : new String[] {"1.0.4-r1", "1.0.4-r2", "1.0.4-r3"}) saved(store, version);
            store.clearPackage();
            put("files/update/" + part, new byte[1000]);
            UpdateStore.Saved chosen = store.list().get(1);
            String before = files(dir);
            free[0] = UpdateStore.MARGIN + UpdatePackage.MAX_PACKAGE - missing;
            if (missing == 1 << 30) {
                fails("no space", "space", () -> prepare(store, chosen, watch));
                same("nothing was deleted in vain", before, files(dir));
                continue;
            }
            same("prepared", v("1.0.4-r2"), prepare(store, chosen, watch).version);
            same("the part goes first, missing=" + missing, missing == 0, new File(dir, part).exists());
            same("then the lowest version, never the chosen one", missing < 1001 ? "1.0.4-r3 1.0.4-r2 1.0.4-r1" : missing < 2000 ? "1.0.4-r3 1.0.4-r2" : "1.0.4-r2",
                versions(store));
        }
        for (File left : dir.listFiles()) left.delete();
        Server server = new Server();
        byte[] data = build("1.0.4-r5");
        publish(server, "1.0.4-r5", data, file(data, 0));
        free[0] = UpdateStore.MARGIN + data.length + UpdatePackage.MAX_PACKAGE - 1;
        fails("download", "space", () -> store.download(new Http(new Net(), server), release("1.0.4-r5", data), watch));
        same("only the digest was asked", 1, server.requests.size());
        free[0]++;
        same("download with just enough", v("1.0.4-r5"), store.download(new Http(new Net(), server), release("1.0.4-r5", data), watch).version);
        // 실제 크기의 패키지는 DCore가 요구하는 공간이 더 크다. 받기 전과 넘기기 전에 같은 양을 확인한다.
        byte[] large = build("1.0.4-r6", 7000000);
        publish(server, "1.0.4-r6", large, file(large, 0));
        for (File left : dir.listFiles()) left.delete();
        free[0] = UpdateStore.MARGIN + 6L * large.length + (1 << 20) - 1;
        int sent = server.requests.size();
        fails("no room to install it afterwards", "space", () -> store.download(new Http(new Net(), server), release("1.0.4-r6", large), watch));
        same("only the digest was asked", sent + 1, server.requests.size());
        free[0]++;
        UpdateStore.Saved chosen = store.download(new Http(new Net(), server), release("1.0.4-r6", large), watch);
        prepare(store, chosen, watch);
        long inner = new File(dir, "danpung.zip").length();
        free[0] = UpdateStore.MARGIN + 4 * inner + (1 << 20) - 1;
        fails("no room for the copies", "space", () -> prepare(store, chosen, watch));
        same("only the saved file is left", chosen.file.getName(), files(dir));
        saved(store, "1.0.4-r1");
        same("an older saved version makes room", v("1.0.4-r6"), prepare(store, chosen, watch).version);
        same("by being deleted", "1.0.4-r6", versions(store));
    }

    /** 받아 둔 설치 ZIP. */
    private static UpdateStore.Saved saved(UpdateStore store, String version) throws Exception {
        byte[] data = build(version);
        put("files/update/" + version + "_" + sha(data) + ".zip", data);
        for (UpdateStore.Saved s : store.list()) if (s.version.equals(v(version))) return s;
        throw new AssertionError("FAIL: " + version + " is not listed");
    }

    private static String versions(UpdateStore store) {
        StringBuilder out = new StringBuilder();
        for (UpdateStore.Saved s : store.list()) out.append(s.version).append(' ');
        return out.toString().trim();
    }

    /** 공개한 실제 설치 ZIP을 받고, 끊고, 이어 받는다. */
    private static void published(File real) throws Exception {
        byte[] data = Files.readAllBytes(real.toPath());
        String version = "1.0.3-r4";
        Server server = new Server();
        Http http = new Http(new Net(), server);
        UpdateWatch watch = new UpdateWatch();
        UpdateStore store = new UpdateStore(new File(work, "files/update"));
        same("the published digest", "3e2949574376a2164d2c7b7ff4023d58768f100bab432724b8525fba4f4fe45b", sha(data));
        publish(server, version, data, file(data, 3000000));
        fails("cut", "connection", () -> store.download(http, release(version, data), watch));
        publish(server, version, data, file(data, 0));
        UpdateStore.Saved saved = store.download(http, release(version, data), watch);
        same("resumed", "bytes=3000000-", range(server));
        UpdatePackage ready = prepare(store, saved, watch);
        same("package", "863868136d830863223a9c56ad3e320abb491b8e03e18c287287ec2b4a8e8ef8", ready.sha256);
        same("package-version", "1.0.3.4", ready.version.packageVersion());
        fails("the wrong version", "package", () -> UpdatePackage.extract(real, new File(work, "x"), v("1.0.3-r3"), watch));
    }

    public static void main(String[] args) throws Exception {
        work = new File(args[1]);
        keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(args[2])) { keys.load(in, "changeit".toCharArray()); }
        Certificate authority = keys.getCertificate("ca");
        roots = new String[] {Base64.getEncoder().encodeToString(authority.getEncoded())};
        vehicleStore(UpdateRoots.BUNDLED[7]);
        if (KITKAT) HttpsURLConnection.setDefaultHostnameVerifier(KitKatHttps.NAMES);
        switch (args[0]) {
            case "versions": versions(); offers(); break;
            case "catalog": json(); catalog(); break;
            case "network": network(); break;
            case "https": https(); break;
            case "unanswered": unanswered(); break;
            case "certificates": certificates(); stores(); roots(); break;
            case "packages": packages(); break;
            case "store": store(); returns(); break;
            case "refusals": refusals(); break;
            case "space": space(); break;
            case "published": published(new File(args[3])); break;
            default: throw new IllegalArgumentException(args[0]);
        }
        System.out.println("ManagerUpdateTest " + args[0] + " checks=" + checks);
    }
}
