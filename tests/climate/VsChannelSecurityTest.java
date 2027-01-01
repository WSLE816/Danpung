// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.cpc;

import kr.danpung.test.RuntimeFixture;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import kr.danpung.dnative.DCarPlayBridge;
import kr.danpung.dnative.HostDCarPlayBridgeTest;

/**
 * Regression tests for VsChannel IPv4-mapped IPv6 (::ffff:a.b.c.d) normalization on KitKat
 * and VsChannel / ThemeChannels reconnect AEAD key-wipe, nonce, and danpung-cpc.vs summary races.
 */
public final class VsChannelSecurityTest {
    private static final VsChannel.Log QUIET = new VsChannel.Log() {
        @Override
        public void log(String m) {
        }
    };

    private static int assertions;

    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
        assertions++;
    }

    private static Inet6Address ipv4Mapped(int a, int b, int c, int d) throws Exception {
        byte[] raw = new byte[16];
        raw[10] = (byte) 0xff;
        raw[11] = (byte) 0xff;
        raw[12] = (byte) a;
        raw[13] = (byte) b;
        raw[14] = (byte) c;
        raw[15] = (byte) d;
        Inet6Address mapped = Inet6Address.getByAddress(null, raw, 0);
        check(mapped.getAddress().length == 16, "real 16-byte Inet6Address instance");
        return mapped;
    }

    private static Socket socketWithPeer(final InetAddress peer) {
        return new Socket() {
            @Override
            public InetAddress getInetAddress() {
                return peer;
            }
        };
    }

    private static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteTree(c);
        }
        f.delete();
    }

    static void testIpv4MappedIpv6Normalization() throws Exception {
        File tempRoot = Files.createTempDirectory("vs-ipv6-norm-").toFile();
        File savedProcNet = VsChannel.procNetDir;
        try {
            File emptyProcNet = new File(tempRoot, "proc-net");
            check(emptyProcNet.mkdirs(), "empty proc-net created");
            VsChannel.procNetDir = emptyProcNet;
            RuntimeFixture.pinPeer(null);
            VsChannel.clearSessionPeer();

            Inet6Address mappedPrivate = ipv4Mapped(192, 168, 43, 1);
            Inet6Address mappedOtherPrivate = ipv4Mapped(192, 168, 43, 99);
            Inet6Address mappedPublic = ipv4Mapped(8, 8, 8, 8);
            Inet6Address mappedLoopback = ipv4Mapped(127, 0, 0, 1);
            Inet6Address mappedTen = ipv4Mapped(10, 1, 2, 3);
            Inet6Address mapped172Lo = ipv4Mapped(172, 16, 0, 1);
            Inet6Address mapped172Hi = ipv4Mapped(172, 31, 255, 254);
            Inet6Address mapped172Below = ipv4Mapped(172, 15, 255, 255);
            Inet6Address mapped172Above = ipv4Mapped(172, 32, 0, 1);
            Inet6Address mappedLinkLocal = ipv4Mapped(169, 254, 10, 20);
            InetAddress v4Peer = InetAddress.getByName("192.168.43.1");

            // 1. Without pinned peer: ::ffff:192.168.43.1 ACCEPTED, ::ffff:8.8.8.8 REJECTED.
            check(VsChannel.acceptFrom(mappedPrivate) && VsChannel.localPeer(socketWithPeer(mappedPrivate)),
                    "::ffff:192.168.43.1 accepted without pinned peer");
            check(!VsChannel.acceptFrom(mappedPublic) && !VsChannel.localPeer(socketWithPeer(mappedPublic)),
                    "::ffff:8.8.8.8 rejected without pinned peer");
            check(VsChannel.localAddress(mappedPrivate), "::ffff:192.168.43.1 is localAddress");
            check(!VsChannel.localAddress(mappedPublic), "::ffff:8.8.8.8 is not localAddress");

            // 2. Private/loopback range boundaries on 16-byte IPv4-mapped IPv6 addresses.
            check(VsChannel.acceptFrom(mappedLoopback), "::ffff:127.0.0.1 accepted as loopback");
            check(VsChannel.acceptFrom(mappedTen), "::ffff:10.1.2.3 accepted");
            check(VsChannel.acceptFrom(mapped172Lo) && VsChannel.acceptFrom(mapped172Hi),
                    "::ffff:172.16/12 bounds accepted");
            check(!VsChannel.acceptFrom(mapped172Below) && !VsChannel.acceptFrom(mapped172Above),
                    "outside ::ffff:172.16/12 rejected");
            check(VsChannel.acceptFrom(mappedLinkLocal), "::ffff:169.254.10.20 accepted");

            // 3. Pure 16-byte IPv6 ranges: ::1, fe80::/10, fc00::/7, fec0::/10 accepted; global 2001:4860::8888 rejected.
            InetAddress v6Loop = InetAddress.getByName("::1");
            InetAddress v6Link = InetAddress.getByName("fe80::1234");
            InetAddress v6Ula = InetAddress.getByName("fd12:3456:789a::1");
            InetAddress v6Site = InetAddress.getByName("fec0::1");
            InetAddress v6Global = InetAddress.getByName("2001:4860:4860::8888");
            check(VsChannel.acceptFrom(v6Loop), "::1 accepted");
            check(VsChannel.acceptFrom(v6Link), "fe80::/10 accepted");
            check(VsChannel.acceptFrom(v6Ula), "fc00::/7 ULA accepted");
            check(VsChannel.acceptFrom(v6Site), "fec0::/10 site-local accepted");
            check(!VsChannel.acceptFrom(v6Global) && !VsChannel.localAddress(v6Global),
                    "global IPv6 2001:4860:4860::8888 rejected");

            // 4. Cross-family matching: IPv4 AirPlay peer 192.168.43.1 matches ::ffff:192.168.43.1 socket!
            check(VsChannel.sameIp(v4Peer, mappedPrivate) && VsChannel.sameIp(mappedPrivate, v4Peer),
                    "sameIp matches IPv4 192.168.43.1 with 16-byte ::ffff:192.168.43.1");
            check(!VsChannel.sameIp(v4Peer, mappedOtherPrivate),
                    "sameIp distinguishes 192.168.43.1 from ::ffff:192.168.43.99");

            RuntimeFixture.pinPeer(v4Peer);
            check(VsChannel.acceptFrom(socketWithPeer(mappedPrivate)),
                    "pinned IPv4 192.168.43.1 accepts 16-byte ::ffff:192.168.43.1 socket");
            check(!VsChannel.acceptFrom(socketWithPeer(mappedOtherPrivate)),
                    "pinned IPv4 192.168.43.1 rejects ::ffff:192.168.43.99 socket");
            check(!VsChannel.acceptFrom(socketWithPeer(mappedPublic)),
                    "pinned IPv4 192.168.43.1 rejects ::ffff:8.8.8.8 socket");
            check(VsChannel.acceptFrom(socketWithPeer(mappedLoopback)),
                    "pinned peer still permits ::ffff:127.0.0.1 loopback");

            // Reverse direction: pinned 16-byte ::ffff:192.168.43.1 accepts 4-byte IPv4 192.168.43.1!
            RuntimeFixture.pinPeer(mappedPrivate);
            check(VsChannel.acceptFrom(socketWithPeer(v4Peer)),
                    "pinned ::ffff:192.168.43.1 accepts 4-byte IPv4 192.168.43.1");

            // A proc snapshot is deterministic and isolated from the host's own sockets.
            RuntimeFixture.pinPeer(null);
            if (java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN) {
                File tcp = new File(emptyProcNet, "tcp");
                File tcp6 = new File(emptyProcNet, "tcp6");
                String v4 = " 0: 00000000:1B58 012BA8C0:2020 01 0000:0000\n";
                String v6 = " 1: 00000000000000000000000000000000:1b58 0000000000000000FFFF0000012BA8C0:2020 01 0\n";
                Files.write(tcp.toPath(), ("header\n" + v4).getBytes(StandardCharsets.US_ASCII));
                check(VsChannel.acceptFrom(mappedPrivate) && !VsChannel.acceptFrom(mappedOtherPrivate), "established tcp peer");
                Files.write(tcp.toPath(), ("header\n" + v4.replace("01 0000", "06 0000")
                        + v4.replace(":1B58", ":1B59")).getBytes(StandardCharsets.US_ASCII));
                check(VsChannel.acceptFrom(mappedOtherPrivate), "ignore wrong state and port");
                Files.write(tcp6.toPath(), ("header\n" + v6).getBytes(StandardCharsets.US_ASCII));
                check(VsChannel.acceptFrom(v4Peer) && !VsChannel.acceptFrom(mappedOtherPrivate), "established tcp6 mapped peer");
                Files.delete(tcp6.toPath());
            }

            // Loopback ::ffff:127.0.0.1 must never be pinned as sessionPeer.
            RuntimeFixture.pinPeer(null);
            VsChannel.sessionGen = 77;
            VsChannel.pinSessionPeer(77, mappedLoopback);
            check(VsChannel.acceptFrom(socketWithPeer(mappedOtherPrivate)),
                    "::ffff:127.0.0.1 was not pinned as sessionPeer");
            VsChannel.pinSessionPeer(77, mappedPrivate);
            check(VsChannel.acceptFrom(socketWithPeer(v4Peer))
                    && !VsChannel.acceptFrom(socketWithPeer(mappedOtherPrivate)),
                    "pinned ::ffff:192.168.43.1 sessionPeer matches IPv4 192.168.43.1 and rejects .99");
        } finally {
            RuntimeFixture.pinPeer(null);
            VsChannel.clearSessionPeer();
            VsChannel.procNetDir = savedProcNet;
            deleteTree(tempRoot);
        }
    }

    /** In-memory bidirectional piped socket pair for deterministic reconnect race tests without TCP port flakiness. */
    private static final class DuplexPipeSocket extends Socket {
        private final InetAddress peer;
        private final PipedInputStream serverIn;
        private final PipedOutputStream clientToServer;
        private final PipedInputStream clientIn;
        private final PipedOutputStream serverToClient;
        final ChaChaPoly phoneCipher;
        private volatile boolean closed;

        DuplexPipeSocket(InetAddress peer, byte[] carKeys64) throws IOException {
            this.peer = peer;
            this.serverIn = new PipedInputStream(65536);
            this.clientToServer = new PipedOutputStream(this.serverIn);
            this.clientIn = new PipedInputStream(65536);
            this.serverToClient = new PipedOutputStream(this.clientIn);
            byte[] phoneReadKey = Arrays.copyOfRange(carKeys64, 32, 64);
            byte[] phoneWriteKey = Arrays.copyOfRange(carKeys64, 0, 32);
            this.phoneCipher = new ChaChaPoly(phoneReadKey, phoneWriteKey);
        }

        @Override
        public InetAddress getInetAddress() {
            return peer;
        }

        @Override
        public InputStream getInputStream() {
            return serverIn;
        }

        @Override
        public OutputStream getOutputStream() {
            return serverToClient;
        }

        @Override
        public boolean isClosed() {
            return closed;
        }

        @Override
        public synchronized void close() throws IOException {
            if (closed) return;
            closed = true;
            try { clientToServer.close(); } catch (IOException ignored) { }
            try { serverToClient.close(); } catch (IOException ignored) { }
            try { serverIn.close(); } catch (IOException ignored) { }
            try { clientIn.close(); } catch (IOException ignored) { }
        }

        void closePhoneToCar() throws IOException {
            clientToServer.close();
        }

        void sendPackage(int kind, int type, long token, byte[] body) throws IOException {
            byte[] pkg = VsChannel.pack(kind, type, token, body);
            byte[] sealed = phoneCipher.seal(pkg);
            clientToServer.write(sealed);
            clientToServer.flush();
        }

        byte[] readPackage() throws IOException {
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            while (true) {
                byte[] head = new byte[2];
                readExact(clientIn, head, 0, 2);
                int n = (head[0] & 0xff) | ((head[1] & 0xff) << 8);
                byte[] frame = new byte[2 + n + 16];
                frame[0] = head[0];
                frame[1] = head[1];
                readExact(clientIn, frame, 2, n + 16);
                int used = phoneCipher.open(frame, frame.length, plain);
                check(used == frame.length, "phone authenticated car AEAD frame");
                byte[] have = plain.toByteArray();
                if (have.length >= VsChannel.HEADER) {
                    int size = VsChannel.be32(have, 0);
                    if (have.length >= size) {
                        check(have.length == size, "exact package length");
                        return have;
                    }
                }
            }
        }
    }

    private static void readExact(InputStream in, byte[] buf, int off, int len) throws IOException {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, off + got, len - got);
            if (n < 0) throw new IOException("unexpected EOF " + got + "/" + len);
            got += n;
        }
    }

    private static byte[] distinctKey(int seed) {
        byte[] k = new byte[64];
        for (int i = 0; i < 64; i++) {
            k[i] = (byte) ((seed * 53 + i * 17 + 11) & 0xff);
        }
        return k;
    }

    private static byte[] uiSyncEnvelope(String uuid, long type, long ssn, long psn, Map<String, Object> cmd) {
        Map<String, Object> h = new LinkedHashMap<String, Object>();
        h.put("type", Long.valueOf(type));
        h.put("ssn", Long.valueOf(ssn));
        h.put("psn", Long.valueOf(psn));
        h.put("version", Long.valueOf(2L));
        if (cmd != null) h.put("data", Bplist.encode(cmd));
        Map<String, Object> frame = new LinkedHashMap<String, Object>();
        frame.put("displayUUID", uuid);
        frame.put("data", Bplist.encode(h));
        return OpackCodec.encode(frame);
    }

    @SuppressWarnings("unchecked")
    static void testVsChannelAndThemeChannelsReconnectRaces() throws Exception {
        File tempRoot = Files.createTempDirectory("vs-race-test-").toFile();
        File filesDir = new File(tempRoot, "files");
        File procNet = new File(tempRoot, "proc-net");
        File climateFlag = new File(tempRoot, "cpclimate.on");
        File themeFlag = new File(tempRoot, "cptheme.on");
        check(filesDir.mkdirs() && procNet.mkdirs() && climateFlag.createNewFile() && themeFlag.createNewFile(),
                "race test directories created");

        File savedProcNet = VsChannel.procNetDir;
        File savedClimateDir = DanpungClimate.dir;
        File savedClimateFlag = DanpungClimate.activeClimateFlag;
        File savedThemeFlag = DanpungClimate.activeThemeFlag;
        int savedCarplayOverride = DanpungClimate.carplayOverride;
        String savedRail = DanpungClimate.rail;
        String savedClimateProp = android.os.SystemProperties.get(DanpungClimate.PROP_ON);
        String savedThemeProp = android.os.SystemProperties.get(DanpungClimate.PROP_THEME);

        HostDCarPlayBridgeTest.KeyRingHandle keyRing = null;
        try {
            CpStreamBridgeFixture.install();
            VsChannel.procNetDir = procNet;
            VsChannel.clearSessionPeer();

            DanpungClimate.dir = filesDir;
            DanpungClimate.activeClimateFlag = climateFlag;
            DanpungClimate.activeThemeFlag = themeFlag;
            DanpungClimate.projectionWidthPx = 1920;
            DanpungClimate.carplayOverride = 1;
            DanpungClimate.rail = null;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, "1");
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, "1");

            int packedLayout = (127 << 22) | CpClimateCatalog.ALL;
            keyRing = HostDCarPlayBridgeTest.installKeyRingForTest(new File(tempRoot, "bridge"), packedLayout);
            // Rearm each one-shot native selector with distinct test data on the next connection.
            DCarPlayBridge.takeVsKey(0, new byte[64]);
            DCarPlayBridge.takeStreamKey(3, new byte[64]);

            InetAddress loopback = InetAddress.getByName("127.0.0.1");

            // =========================================================================
            // 1. VsChannel reconnect race: stale Connection 1 exiting AFTER Connection 2
            //    must NEVER wipe Connection 2's AEAD key, advance Connection 2's nonces,
            //    or overwrite Connection 2's danpung-cpc.vs summary!
            // =========================================================================
            VehicleState[] sharedState = new VehicleState[1];
            VsChannel[] lanes = new VsChannel[2];
            final VsChannel ch0 = new VsChannel(0, filesDir, QUIET, sharedState, lanes);
            lanes[0] = ch0;

            byte[] vsKeyA = distinctKey(1);
            byte[] vsKeyB = distinctKey(2);
            check(!Arrays.equals(vsKeyA, vsKeyB), "distinct VS keys A and B");

            keyRing.supply(0, vsKeyA);
            final DuplexPipeSocket vsSock1 = new DuplexPipeSocket(loopback, vsKeyA);
            synchronized (sharedState) {
                ch0.current = vsSock1;
            }
            final CountDownLatch vs1Exited = new CountDownLatch(1);
            Thread vsThread1 = new Thread("vs-conn-1") {
                @Override
                public void run() {
                    try {
                        ch0.serve(vsSock1);
                    } finally {
                        vs1Exited.countDown();
                    }
                }
            };
            vsThread1.setDaemon(true);
            vsThread1.start();

            // Connection 1 exchanges encrypted SYNC/REPLY (nonce 0) and writes gen 1 danpung-cpc.vs.
            vsSock1.sendPackage(VsChannel.SYNC, 0, 0x1111L, new byte[0]);
            byte[] vs1Reply = vsSock1.readPackage();
            check(VsChannel.be32(vs1Reply, 4) == VsChannel.REPLY, "VS conn 1 SYNC/REPLY succeeded");
            VehicleState gen1Vs;
            synchronized (sharedState) {
                gen1Vs = sharedState[0];
            }
            check(gen1Vs != null, "VS conn 1 created VehicleState gen1");
            int gen1Id = gen1Vs.sessionGen;

            // Now Connection 2 supersedes Connection 1 on lane 0 BEFORE Connection 1 exits!
            keyRing.supply(0, vsKeyB);
            final DuplexPipeSocket vsSock2 = new DuplexPipeSocket(loopback, vsKeyB);
            synchronized (sharedState) {
                ch0.current = vsSock2;
            }
            final CountDownLatch vs2Exited = new CountDownLatch(1);
            Thread vsThread2 = new Thread("vs-conn-2") {
                @Override
                public void run() {
                    try {
                        ch0.serve(vsSock2);
                    } finally {
                        vs2Exited.countDown();
                    }
                }
            };
            vsThread2.setDaemon(true);
            vsThread2.start();

            // Connection 2 exchanges encrypted SYNC/REPLY (nonce 0) with vsKeyB and rotates danpung-cpc.vs to gen 2!
            vsSock2.sendPackage(VsChannel.SYNC, 0, 0x2222L, new byte[0]);
            byte[] vs2Reply0 = vsSock2.readPackage();
            check(VsChannel.be32(vs2Reply0, 4) == VsChannel.REPLY, "VS conn 2 first SYNC/REPLY succeeded");
            VehicleState gen2Vs;
            synchronized (sharedState) {
                gen2Vs = sharedState[0];
            }
            check(gen2Vs != null && gen2Vs.sessionGen > gen1Id, "VS conn 2 created VehicleState gen2 > gen1");
            int gen2Id = gen2Vs.sessionGen;

            // Send one more frame on stale vsSock1 AND close vsSock1 so Thread 1 runs streamOpen check + finally!
            vsSock1.sendPackage(VsChannel.SYNC, 0, 0x9999L, new byte[0]);
            vsSock1.closePhoneToCar();
            check(vs1Exited.await(3, TimeUnit.SECONDS), "stale VS conn 1 thread exited");

            // Also verify stale session send() returns false without touching vsKeyB write nonce.
            check(!ch0.send(gen1Vs, new byte[] { 0x04 }), "stale gen1 send rejected");

            // CRITICAL CHECK A (Astra P2-5): danpung-cpc.vs on disk must STILL be gen2Id, NOT overwritten by gen1Id!
            File vsSummaryFile = new File(filesDir, VsChannel.VS_FILE);
            String vsSummaryAfterStaleExit = new String(
                    Files.readAllBytes(vsSummaryFile.toPath()), StandardCharsets.US_ASCII);
            check(vsSummaryAfterStaleExit.startsWith("1 " + gen2Id + " "),
                    "stale VS conn 1 finally did NOT overwrite gen 2 danpung-cpc.vs: " + vsSummaryAfterStaleExit);

            // CRITICAL CHECK B (Neon P1-3): Connection 2's AEAD key and nonces in slot 0 are completely intact!
            byte[] readReq = VehicleState.wrap(VehicleState.dict(
                    "command", "readRequest",
                    "transactionID", Long.valueOf(7L),
                    "values", Collections.singletonList(Long.valueOf(1284L))));
            vsSock2.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L, readReq);
            byte[] vs2ReadPkg = vsSock2.readPackage();
            Map<Object, Object> outer = (Map<Object, Object>) OpackCodec.decode(
                    Arrays.copyOfRange(vs2ReadPkg, VsChannel.HEADER, vs2ReadPkg.length));
            Map<Object, Object> body = (Map<Object, Object>) OpackCodec.decode((byte[]) outer.get("pluginData"));
            check("0.9.7-r4".equals(((Map<Object, Object>) body.get("values")).get(Long.valueOf(1284L))),
                    "VS conn 2 AEAD key & nonces survived stale conn 1 exit");

            // Clean exit of Connection 2 DOES wipe slot 0 AEAD key and preserves gen 2 summary.
            vsSock2.closePhoneToCar();
            check(vs2Exited.await(3, TimeUnit.SECONDS), "active VS conn 2 thread exited cleanly");
            check(DCarPlayBridge.streamSeal(0, new byte[4], 0, 4, new byte[32], 0) == -1,
                    "active VS conn 2 exit wiped slot 0 AEAD key");
            String vsSummaryFinal = new String(Files.readAllBytes(vsSummaryFile.toPath()), StandardCharsets.US_ASCII);
            check(vsSummaryFinal.startsWith("1 " + gen2Id + " "),
                    "final danpung-cpc.vs preserved gen 2 summary: " + vsSummaryFinal);

            // =========================================================================
            // 2. ThemeChannels reconnect race: stale serveSync Connection 1 exiting AFTER
            //    Connection 2 must NEVER wipe SYNC_LANE (slot 3) AEAD key or corrupt UI_SYNC!
            // =========================================================================
            ThemeChannels.Listener syncListener = new ThemeChannels.Listener(filesDir, 7135, true);
            byte[] themeKeyA = distinctKey(3);
            byte[] themeKeyB = distinctKey(4);

            keyRing.supply(3, themeKeyA);
            final DuplexPipeSocket themeSock1 = new DuplexPipeSocket(loopback, themeKeyA);
            synchronized (syncListener) {
                syncListener.current = themeSock1;
            }
            final ThemeChannels.Count count1 = new ThemeChannels.Count();
            final CountDownLatch theme1Exited = new CountDownLatch(1);
            Thread themeThread1 = new Thread("theme-conn-1") {
                @Override
                public void run() {
                    try {
                        ThemeChannels.serveSync(themeSock1, filesDir, count1, syncListener);
                    } catch (IOException ignored) {
                    } finally {
                        theme1Exited.countDown();
                    }
                }
            };
            themeThread1.setDaemon(true);
            themeThread1.start();

            // Connection 1 performs RESET -> 1 reply.
            themeSock1.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L,
                    uiSyncEnvelope("Cluster_Display", 0L, 0L, 1L, null));
            byte[] t1Reset = themeSock1.readPackage();
            check(VsChannel.be32(t1Reset, 4) == VsChannel.ASYNC, "Theme conn 1 RESET reply succeeded");

            // Connection 2 supersedes Connection 1 BEFORE Connection 1 exits!
            keyRing.supply(3, themeKeyB);
            final DuplexPipeSocket themeSock2 = new DuplexPipeSocket(loopback, themeKeyB);
            synchronized (syncListener) {
                syncListener.current = themeSock2;
            }
            final ThemeChannels.Count count2 = new ThemeChannels.Count();
            final CountDownLatch theme2Exited = new CountDownLatch(1);
            Thread themeThread2 = new Thread("theme-conn-2") {
                @Override
                public void run() {
                    try {
                        ThemeChannels.serveSync(themeSock2, filesDir, count2, syncListener);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    } finally {
                        theme2Exited.countDown();
                    }
                }
            };
            themeThread2.setDaemon(true);
            themeThread2.start();

            // Connection 2 performs RESET (reopened UI_SYNC -> ssn=1) with themeKeyB!
            themeSock2.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L,
                    uiSyncEnvelope("Cluster_Display", 0L, 0L, 1L, null));
            byte[] t2Reset = themeSock2.readPackage();
            check(VsChannel.be32(t2Reset, 4) == VsChannel.ASYNC, "Theme conn 2 RESET reply succeeded");

            // Wake and close stale Connection 1 so its loop + finally block run while Connection 2 is live!
            themeSock1.sendPackage(VsChannel.SYNC, 0, 0x5555L, new byte[0]);
            themeSock1.closePhoneToCar();
            check(theme1Exited.await(3, TimeUnit.SECONDS), "stale Theme conn 1 thread exited");

            // Connection 2 now sends RESET_COMPLETE (ssn=1, psn=2) -> must receive 3 encrypted replies with themeKeyB!
            themeSock2.sendPackage(VsChannel.ASYNC, VsChannel.COMMAND, 0L,
                    uiSyncEnvelope("Cluster_Display", 1L, 1L, 2L, null));
            for (int r = 0; r < 3; r++) {
                byte[] rcReply = themeSock2.readPackage();
                check(VsChannel.be32(rcReply, 4) == VsChannel.ASYNC,
                        "Theme conn 2 RESET_COMPLETE reply #" + r + " survived stale conn 1 exit");
            }
            check(count2.ready == 1 && count2.resets == 1, "Theme conn 2 UI_SYNC state ready=1 resets=1");

            // Clean exit of Connection 2 wipes SYNC_LANE (slot 3).
            themeSock2.closePhoneToCar();
            check(theme2Exited.await(3, TimeUnit.SECONDS), "active Theme conn 2 thread exited cleanly");
            check(DCarPlayBridge.streamSeal(ThemeChannels.SYNC_LANE, new byte[4], 0, 4, new byte[32], 0) == -1,
                    "active Theme conn 2 exit wiped slot 3 AEAD key");
        } finally {
            if (keyRing != null) keyRing.close();
            CpStreamBridgeFixture.uninstall();
            RuntimeFixture.pinPeer(null);
            VsChannel.clearSessionPeer();
            VsChannel.procNetDir = savedProcNet;
            RuntimeFixture.resetPolicy();
            DanpungClimate.dir = savedClimateDir;
            DanpungClimate.activeClimateFlag = savedClimateFlag;
            DanpungClimate.activeThemeFlag = savedThemeFlag;
            DanpungClimate.carplayOverride = savedCarplayOverride;
            DanpungClimate.rail = savedRail;
            android.os.SystemProperties.set(DanpungClimate.PROP_ON, savedClimateProp);
            android.os.SystemProperties.set(DanpungClimate.PROP_THEME, savedThemeProp);
            deleteTree(tempRoot);
        }
    }

    static void testDiagnosticPublication() throws Exception {
        java.nio.file.Path dir=Files.createTempDirectory("vs-diagnostic-");
        java.nio.file.Path file=dir.resolve(VsChannel.VS_FILE);
        java.nio.file.Path prior=dir.resolve(VsChannel.VS_PREV_FILE);
        java.nio.file.Path next=dir.resolve(VsChannel.VS_TMP_FILE);
        try {
            VehicleState s=new VehicleState(null,false,false,0x3fffff,7);
            s.sessionGen=4;
            for (int n : new int[]{63,95}) {
                s.traffic[0]=n;
                int first=s.noteRx(0,199), second=s.noteRx(0,200);
                check(first==3 && second==0 && s.traffic[0]==n+2,"each reader owns its checkpoint");
            }
            check(s.noteRx(0x636d6e64,201)==1,"command always checkpoints");
            s.traffic[0]=-1; s.traffic[1]=Integer.MAX_VALUE; s.boundLanes=6;
            VsChannel.writeVsSummary(dir.toFile(),s,true);
            if(!dir.getFileSystem().supportedFileAttributeViews().contains("posix")) return;
            String snapshot=new String(Files.readAllBytes(file),StandardCharsets.US_ASCII);
            check("1 4 2 0 99999999 0 0 0 0\n".equals(snapshot),"bounded counters and wire order");
            s.sessionGen=5;
            // A stale directory at the temporary path must not rotate gen 4.
            Files.createDirectory(next);
            VsChannel.writeVsSummary(dir.toFile(),s,true);
            check(Files.isDirectory(next) && !Files.exists(prior) && Files.isRegularFile(file),"cannot stage, no rotation");
            Files.delete(next);
            // An unusable previous slot must preserve the latest complete summary too.
            Files.createDirectory(prior);
            VsChannel.writeVsSummary(dir.toFile(),s,true);
            check(Files.isDirectory(prior) && snapshot.equals(new String(Files.readAllBytes(file),
                    StandardCharsets.US_ASCII)), "blocked previous slot preserves current generation");
            Files.delete(prior);
            VsChannel.writeVsSummary(dir.toFile(),s,true);
            check(snapshot.equals(new String(Files.readAllBytes(prior),StandardCharsets.US_ASCII))
                    && new String(Files.readAllBytes(file),StandardCharsets.US_ASCII).startsWith("1 5 ")
                    && !Files.exists(next), "retry rotates exactly one generation");
            check("rw-------".equals(java.nio.file.attribute.PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(file))),"private VS summary");
        } finally { deleteTree(dir.toFile()); }
    }

    private static void frameReader() throws IOException {
        byte[] buf = new byte[VsChannel.MAX_FRAME_BYTES];
        byte[] msg = new byte[buf.length];
        msg[1] = 64;
        InputStream split = new java.io.ByteArrayInputStream(msg) {
            public int read(byte[] b, int off, int n) { return super.read(b, off, Math.min(1, n)); }
        };
        check(VsChannel.readFrame(split, buf) == msg.length && Arrays.equals(msg, buf), "one byte at a time");
        check(VsChannel.readFrame(split, buf) == -1, "EOF between records");
        for (int n : new int[]{1,2,17,18,msg.length-1,msg.length}) {
            if (n == msg.length) msg[0] = 1;
            try {
                VsChannel.readFrame(new java.io.ByteArrayInputStream(msg,0,n), buf);
                throw new AssertionError("accepted partial or oversized frame " + n);
            } catch (IOException expected) { check(true, "closed"); }
        }
    }

    public static void main(String[] args) throws Exception {
        System.load(args[0]);
        frameReader();
        testDiagnosticPublication();
        testIpv4MappedIpv6Normalization();
        testVsChannelAndThemeChannelsReconnectRaces();
        System.out.println("VsChannel IPv4-mapped IPv6 normalization and VsChannel/ThemeChannels reconnect AEAD/summary race defense: "
                + assertions + " checks");
    }
}
