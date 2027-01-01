# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit & regression tests for Wireless CarPlay 0x4301 StartSession, pre-SETUP theme guard, and DCore logd filters."""

from __future__ import annotations

import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
import unittest

from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
if str(REPO) not in sys.path:
    sys.path.insert(0, str(REPO))
from tools import test_kit  # noqa: E402
WIRELESS_JAVA = REPO / "src/kr-usbwifi-existing/kr/danpung/usbexisting/WirelessPolicy.java"
CPTHEME_JAVA = REPO / "src" / "kr-cptheme" / "java" / "kr" / "danpung" / "cpc"
# Host-only regression harness (not a DEX chain input): lives with the other tests/core Java harnesses.
CPTHEME_TEST = REPO / "tests" / "core" / "CpLayoutDiagGuardTest.java"
CPCLIMATE_JAVA = REPO / "src" / "kr-cpclimate" / "java" / "kr" / "danpung" / "cpc"
DP_MANAGER = REPO / "packaging" / "runtime" / "dp-manager"
CONTROL_SH = DP_MANAGER / "control.sh"
LOGD_SH = DP_MANAGER / "logd.sh"
LOGD_MOD_RS = REPO / "src" / "d-native" / "crates" / "d-core" / "src" / "logd" / "mod.rs"
LOGD_DETAIL_RS = REPO / "src" / "d-native" / "crates" / "d-core" / "src" / "logd" / "detail.rs"

STUBS: dict[str, str] = {
    # Let the normal Linux JVM expose true socket descriptors to legacy KitKat port-probing code.
    # A newly opened unrelated TCP listener must not become the port in the generated 0x4301.
    "libcore/io/Libcore.java": """\
package libcore.io;
import java.nio.file.Files;
import java.nio.file.Paths;
public final class Libcore {
    public static final Os os = new Os();
    public static final class Os {
        public Stat stat(String path) throws Exception {
            Stat result = new Stat();
            result.st_mode = ((Number)Files.getAttribute(Paths.get(path), "unix:mode")).intValue();
            result.st_ino = ((Number)Files.getAttribute(Paths.get(path), "unix:ino")).longValue();
            return result;
        }
    }
    public static final class Stat { public int st_mode; public long st_ino; }
}
""",
    "android/os/SystemProperties.java": """\
package android.os;
import java.util.HashMap;
import java.util.Map;
public final class SystemProperties {
    public static final Map<String, String> MAP = new HashMap<String, String>();
    public static synchronized String get(String key) {
        String v = MAP.get(key);
        return v == null ? "" : v;
    }
    public static synchronized void set(String key, String value) {
        if (value == null || value.length() == 0) MAP.remove(key);
        else MAP.put(key, value);
    }
    public static synchronized void clear() { MAP.clear(); }
}
""",
    "android/os/SystemClock.java": """\
package android.os;
public final class SystemClock {
    public static volatile long nowMs = 1000L;
    public static long elapsedRealtime() { return nowMs; }
}
""",
    "android/os/Process.java": """\
package android.os;
public final class Process {
    public static int myPid() { return Integer.getInteger("test.dipo.pid",4242); }
}
""",
    "android/os/Looper.java": """\
package android.os;
public final class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
""",
    "android/os/Handler.java": """\
package android.os;
public class Handler {
    public Handler(Looper looper) { }
    public boolean post(Runnable r) { if (r != null) r.run(); return true; }
}
""",
    "android/util/Log.java": """\
package android.util;
public final class Log {
    public static int i(String tag, String msg) { return 0; }
    public static int w(String tag, String msg) { return 0; }
    public static int e(String tag, String msg) { return 0; }
}
""",
    "android/util/DisplayMetrics.java": """\
package android.util;
public class DisplayMetrics {
    public int widthPixels = 1920;
    public int heightPixels = 720;
}
""",
    "android/view/Display.java": """\
package android.view;
import android.util.DisplayMetrics;
public class Display {
    public int widthPixels = 1920;
    public void getRealMetrics(DisplayMetrics dm) { dm.widthPixels = widthPixels; }
    public void getMetrics(DisplayMetrics dm) { dm.widthPixels = widthPixels; }
}
""",
    "android/view/WindowManager.java": """\
package android.view;
public interface WindowManager {
    Display getDefaultDisplay();
}
""",
    "android/content/res/Resources.java": """\
package android.content.res;
import android.util.DisplayMetrics;
public class Resources {
    public DisplayMetrics dm = new DisplayMetrics();
    public DisplayMetrics getDisplayMetrics() { return dm; }
}
""",
    "android/content/Intent.java": """\
package android.content;
public class Intent {
    private final String action;
    public Intent(String action) { this.action = action; }
    public String getAction() { return action; }
}
""",
    "android/content/IntentFilter.java": """\
package android.content;
public class IntentFilter {
    public void addAction(String action) { }
}
""",
    "android/content/BroadcastReceiver.java": """\
package android.content;
public abstract class BroadcastReceiver {
    public abstract void onReceive(Context context, Intent intent);
}
""",
    "android/content/Context.java": """\
package android.content;
import android.content.res.Resources;
import java.io.File;
public class Context {
    public static final String WINDOW_SERVICE = "window";
    public File filesDir;
    public Object wifiService;
    public Object windowService;
    public Resources resources = new Resources();
    public File getFilesDir() { return filesDir; }
    public Context getApplicationContext() { return this; }
    public Object getSystemService(String name) {
        if ("wifi".equals(name)) return wifiService;
        if (WINDOW_SERVICE.equals(name)) return windowService;
        return null;
    }
    public Resources getResources() { return resources; }
    public Intent registerReceiver(BroadcastReceiver r, IntentFilter f) { return null; }
    public void unregisterReceiver(BroadcastReceiver r) { }
}
""",
    "android/widget/Toast.java": """\
package android.widget;
import android.content.Context;
public class Toast {
    public static final int LENGTH_LONG = 1;
    public static int shown;
    public static String lastText;
    public static Toast makeText(Context c, CharSequence text, int duration) {
        lastText = text == null ? null : text.toString();
        return new Toast();
    }
    public void show() { shown++; }
}
""",
    "kr/danpung/cpc/DanpungClimate.java": """\
package kr.danpung.cpc;
import android.content.Context;
import java.io.File;
public final class DanpungClimate {
    static final String READY = "danpung-cpc.ready";
    static final String FLAG = "/data/nemesis/danpung-control/cpclimate.on";
    static final String PROP_ON = "persist.danpung.cp.climate";
    static final int COMPACT_WIDTH_MAX = 1280;
    static volatile boolean themeGuarded;
    static volatile boolean up = true;
    static volatile int screenWidthPx = 1920, projectionWidthPx = 1920, expectedWidthPx, widthWhy = 1;
    static int expectedWidth() { return 0; }
    static String viewport() {
        if (screenWidthPx > 0 && screenWidthPx != 1920) return "compact";
        if (projectionWidthPx == 1920) return "wide";
        return projectionWidthPx > 0 && screenWidthPx == 1920 ? "split" : "pending";
    }
    static void reportViewport() { setProp("sys.danpung.cpview", viewport()); }
    static volatile boolean compact;
    static int evaluateCalls;
    static int clearIfAllOffCalls;
    static int startedCalls;
    static String prop(String key) { return android.os.SystemProperties.get(key); }
    static void setProp(String key, String value) { android.os.SystemProperties.set(key, value); }
    static boolean isThemeGuarded() {
        return themeGuarded || "1".equals(prop("sys.danpung.cptheme.guard"));
    }
    static boolean controlsOn(File flag) { return "wide".equals(viewport()) && !isThemeGuarded() && flag != null && flag.isFile() && "1".equals(prop(PROP_ON)); }
    static File activeControl, activeBootId;
    static final String PROP_GUARD = "sys.danpung.cpc.guard";
    static int climateLink() { return 0; }
    static int guardCount(long now) { return 0; }
    static boolean isStdGuarded() { return false; }
    static void guardTick() { }
    static void guardBusy() { }
    static boolean pairAllowed(File climate, File theme) {
        return "1".equals(prop(PROP_ON)) && "1".equals(prop(DanpungTheme.PROP)) && climate.isFile() && theme.isFile();
    }
    static boolean pairRequested(File climate, File theme) { return "wide".equals(viewport()) && pairAllowed(climate, theme); }
    static boolean isCompactScreen(Context ctx) { return compact; }
    static int publishScreenWidth(Context ctx) { return screenWidthPx; }
    static void evaluate(String why, File cFlag, File tFlag) { evaluateCalls++; }
    static void clearIfAllOff(File cFlag, File tFlag) { clearIfAllOffCalls++; }
    static boolean crashGuardTripped(File dir) { return false; }
    static void detach(Context context, boolean completed) { }
    static void panelChanged() {}
    static Runnable onStarted;
    static void started(int transport) {
        startedCalls++;
        if (onStarted != null) onStarted.run();
    }
    static void reset() {
        themeGuarded = false;
        up = true;
        screenWidthPx = projectionWidthPx = 1920;
        expectedWidthPx = 0;
        compact = false;
        evaluateCalls = 0;
        clearIfAllOffCalls = 0;
        startedCalls = 0;
    }
}
""",
    "kr/danpung/cpc/VehicleState.java": """\
package kr.danpung.cpc;
final class VehicleState {
    static volatile String variant = "";
}
""",
    "kr/danpung/cpc/CarPlayPolicy.java": """\
package kr.danpung.cpc;
final class CarPlayPolicy { static final int S0 = 0, S1 = 1, S2 = 2; static void forget() { } }
""",
    "kr/danpung/cpc/VsChannel.java": """\
package kr.danpung.cpc;
import java.io.Closeable;
import java.net.InetAddress;
final class VsChannel {
    static volatile KeyReads keys = new KeyReads();
    static final class KeyReads {
        final int[] counts = new int[2];
    }
    static void close(Closeable c) {
        if (c != null) try { c.close(); } catch (Throwable ignored) { }
    }
    static byte[] readKey(java.io.File dir, String name, KeyReads kr) { return null; }
    static InetAddress localAddress() { return null; }
}
""",
    "kr/danpung/cpc/ChaChaPoly.java": """\
package kr.danpung.cpc;
final class ChaChaPoly {
    ChaChaPoly(byte[] key, boolean send) { }
    byte[] decrypt(byte[] aad, byte[] in, int off, int len) { return new byte[0]; }
    byte[] encrypt(byte[] aad, byte[] plain) { return new byte[0]; }
}
""",
    "kr/danpung/cpc/Bplist.java": """\
package kr.danpung.cpc;
import java.util.Collections;
import java.util.List;
final class Bplist {
    static List<String> strings(byte[] data) { return Collections.emptyList(); }
}
""",
    "kr/danpung/cpc/AaDiag.java": """\
package kr.danpung.cpc;
final class AaDiag {
    static boolean on() { return false; }
}
""",
    "kr/danpung/cpc/ThemeChannels.java": """\
package kr.danpung.cpc;
import java.io.File;
final class ThemeChannels {
    final Listener cluster;
    final Listener sync;
    boolean open = true;
    ThemeChannels(File dir) {
        cluster = new Listener();
        sync = new Listener();
    }
    void start() { open = true; }
    boolean ready() { return open; }
    boolean alive() { return open; }
    void endSession() { cluster.count = new Count(); sync.count = new Count(); }
    void close() { open = false; }
    static final class Count {
        volatile int accepted, refused, key = -1, resets, ready, messages;
        volatile long bytes;
    }
    static final class Listener {
        volatile Count count = new Count();
    }
}
""",
}

# DanpungTheme maps the car's day/night through the real cp_appearance policy (pure Java, no Android types).
STUBS["kr/danpung/cpc/CpAppearance.java"] = (
    REPO / "src" / "kr-cpclimate" / "java" / "kr" / "danpung" / "cpc" / "CpAppearance.java"
).read_text(encoding="utf-8")

# Exercise the exact service, public Binder interface, transport and reflection used on V039.
STUBS.update({
    "android/os/IBinder.java": "package android.os; public interface IBinder {}",
    "android/os/ServiceManager.java": """package android.os;
public final class ServiceManager {
    public static IBinder video;
    public static IBinder getService(String name) { return "video".equals(name) ? video : null; }
}""",
    "com/hkmc/Service.java": """package com.hkmc;
public final class Service { public static final String VIDEOSETUP_SERVICE = "video"; }""",
    "com/hkmc/setup/IVideoSetupService.java": """package com.hkmc.setup;
public interface IVideoSetupService {
    int getDim(); boolean getIlluminateStatus();
    final class Stub {
        public static IVideoSetupService asInterface(android.os.IBinder b) { return (IVideoSetupService)b; }
    }
}""",
})

HARNESS_JAVA = """\
package kr.danpung.cpc;

import android.content.Context;
import android.os.SystemProperties;
import android.widget.Toast;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class BootstrapGuardTestRunner {
    static final String DEV_ID = "AA:BB:CC:DD:EE:FF";
    static final String PAIR_ID = "11111111-2222-3333-4444-555555555555";
    static final String SRC_VER = "366.0";

    static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    /** Exact Java port of src/kr-cptheme/native/theme.c:valid_reply() + item_span.c:dp_check_item_span(). */
    static boolean dpCheckItemSpan(byte[] buf, int off, int len) {
        int pos = 0;
        while (pos < len) {
            if (len - pos < 4) return false;
            int plen = ((buf[off + pos] & 0xff) << 8) | (buf[off + pos + 1] & 0xff);
            if (plen < 4 || plen > len - pos) return false;
            pos += plen;
        }
        return pos == len;
    }

    static boolean nativeValidReply(byte[] buf) {
        if (buf == null || buf.length < 6 || buf.length > 512) return false;
        if ((buf[0] & 0xff) != 0x40 || (buf[1] & 0xff) != 0x40) return false;
        int total = ((buf[2] & 0xff) << 8) | (buf[3] & 0xff);
        if (total != buf.length) return false;
        if ((buf[4] & 0xff) != 0x43 || (buf[5] & 0xff) != 0x01) return false;
        int pos = 6;
        int seen = 0;
        while (pos < buf.length) {
            if (buf.length - pos < 4) return false;
            int plen = ((buf[pos] & 0xff) << 8) | (buf[pos + 1] & 0xff);
            int pid = ((buf[pos + 2] & 0xff) << 8) | (buf[pos + 3] & 0xff);
            if (plen < 4 || plen > buf.length - pos) return false;
            if (pid < 1 || pid > 7 || (seen & (1 << pid)) != 0) return false;
            if ((pid == 1 || pid == 7) && !dpCheckItemSpan(buf, pos + 4, plen - 4)) return false;
            seen |= 1 << pid;
            pos += plen;
        }
        return seen == 0xfe;
    }

    static final class Tlv {
        final int id;
        final byte[] data;
        Tlv(int id, byte[] data) { this.id = id; this.data = data; }
    }

    static List<Tlv> parseTlvs(byte[] buf, int off, int len) {
        List<Tlv> out = new ArrayList<Tlv>();
        int pos = 0;
        while (pos < len) {
            int plen = ((buf[off + pos] & 0xff) << 8) | (buf[off + pos + 1] & 0xff);
            int pid = ((buf[off + pos + 2] & 0xff) << 8) | (buf[off + pos + 3] & 0xff);
            byte[] data = Arrays.copyOfRange(buf, off + pos + 4, off + pos + plen);
            out.add(new Tlv(pid, data));
            pos += plen;
        }
        return out;
    }

    static Tlv findTop(byte[] frame, int id) {
        for (Tlv t : parseTlvs(frame, 6, frame.length - 6)) {
            if (t.id == id) return t;
        }
        return null;
    }

    static String nulString(byte[] data) {
        check(data.length >= 2 && data[data.length - 1] == 0, "expected NUL-terminated string");
        for (int i = 0; i < data.length - 1; i++) {
            check(data[i] != 0, "unexpected embedded NUL inside TLV string");
        }
        return new String(data, 0, data.length - 1, StartSession.UTF8);
    }

    static int u32be(byte[] data) {
        check(data.length == 4, "expected u32");
        return ((data[0] & 0xff) << 24) | ((data[1] & 0xff) << 16) | ((data[2] & 0xff) << 8) | (data[3] & 0xff);
    }

    public static final class FakeWifiConfigV039 {
        public String SSID = "\\"HotspotSSID\\"";
        public String preSharedKey = "\\"HotspotPass123\\"";
        public String ConnectivitySSID = "ConnAP_5G";
        public String ConnectivityPSK = "ConnPass1234";
        public Object vendorSpecific = new Object();
        public int apMode = 2;
        public int channel = 149;
        public boolean is24GHzBand = true;
        public int channel24GHzBand = 6;
    }

    public static final class FakeWifiConfigLegacy {
        public String SSID = "\\"LegacySSID\\"";
        public String preSharedKey = "\\"LegacyPass123\\"";
        public int channel = 36;
    }

    public static final class FakeWifiManager {
        public Object config;
        public int liveApMode = -1;
        public Runnable onReading;
        public Object getWifiApConfiguration() {
            Runnable hook = onReading;
            onReading = null;
            if (hook != null) hook.run();
            return config;
        }
        public int getWifiApMode() { return liveApMode; }
    }

    public static final class FakeApLease {
        public String ssid;
        public String psk;
        public String iface;
        public String ipv4;
        public int channel;
    }

    static void writeFile(File f, String content) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(content.getBytes(StartSession.UTF8));
        } finally {
            out.close();
        }
    }

    static void testStartSessionAddressesAndEncoding() throws Exception {
        // Keep the observed V039 wireless route even when IPv4 aliases would fill all four slots.
        List<InetAddress> mixed = Arrays.asList(
            InetAddress.getByName("fe80::1234:56ff:fe78:9abc"),
            InetAddress.getByName("8.8.8.8"),
            InetAddress.getByName("192.168.0.1"),
            InetAddress.getByName("192.168.0.1"),
            InetAddress.getByName("10.0.0.1"),
            InetAddress.getByName("172.16.5.1"),
            InetAddress.getByName("fe80::aaaa:bbbb"),
            InetAddress.getByName("fe80::cccc:dddd")
        );
        List<String> selected = StartSession.selectAddresses(mixed);
        check(selected.size() == 3, "all three link-local addresses retained");
        for (String address : selected) check(address.startsWith("fe80:") && !address.contains("%"), "link-local route");

        List<InetAddress> crowded = Arrays.asList(InetAddress.getByName("10.0.0.1"),
            InetAddress.getByName("10.0.0.2"), InetAddress.getByName("10.0.0.3"),
            InetAddress.getByName("10.0.0.4"), InetAddress.getByName("fe80::1"));
        check(StartSession.selectAddresses(crowded).size() == 1
              && StartSession.selectAddresses(crowded).get(0).startsWith("fe80:"),
              "four IPv4 aliases must not hide the wireless IPv6 endpoint");
        check(StartSession.selectAddresses(Arrays.asList(InetAddress.getByName("192.168.0.1"),
              InetAddress.getByName("192.168.0.1"), InetAddress.getByName("8.8.8.8")))
              .equals(Arrays.asList("192.168.0.1")), "IPv4-only AP fallback, deduplication and scope");

        // An iAP2 list is a single parameter containing NUL-terminated strings in order.
        byte[] frameNoChan = StartSession.encode(
            "TestCarAP", "TestPass1234", 0,
            Arrays.asList("192.168.0.1", "fe80::211:22ff:fe33:4455"),
            DEV_ID, PAIR_ID, SRC_VER, 7000
        );
        check(nativeValidReply(frameNoChan), "channel=0 frame must pass native theme.c valid_reply()");
        Tlv wireless = findTop(frameNoChan, 1);
        check(wireless != null, "top-level param 1 present");
        List<Tlv> wSubs = parseTlvs(wireless.data, 0, wireless.data.length);
        int chanCount = 0, addressLists = 0;
        byte[] expectedAddresses = ("192.168.0.1" + (char)0 + "fe80::211:22ff:fe33:4455" + (char)0)
            .getBytes(StartSession.UTF8);
        for (Tlv sub : wSubs) {
            if (sub.id == 2) chanCount++;
            if (sub.id == 3) {
                addressLists++;
                check(Arrays.equals(expectedAddresses, sub.data), "complete IP list in one attribute");
            }
        }
        check(chanCount == 0, "channel=0 must OMIT Sub-TLV 2");
        check(addressLists == 1, "exactly one wireless address-list attribute");
        check(u32be(findTop(frameNoChan, 2).data) == 7000, "default port 7000");

        // 3. encode(): positive channel emits Sub-TLV 2 and custom port emits port in param 2.
        byte[] frameWithChan = StartSession.encode(
            "TestCarAP", "TestPass1234", 36,
            Arrays.asList("192.168.43.1"),
            DEV_ID, PAIR_ID, SRC_VER, 49152
        );
        check(nativeValidReply(frameWithChan), "channel=36 frame must pass native theme.c valid_reply()");
        List<Tlv> wSubs2 = parseTlvs(findTop(frameWithChan, 1).data, 0, findTop(frameWithChan, 1).data.length);
        int seenChan = -1;
        for (Tlv sub : wSubs2) {
            if (sub.id == 2) {
                check(sub.data.length == 1, "Sub-TLV 2 must be 1 byte");
                seenChan = sub.data[0] & 0xff;
            }
        }
        check(seenChan == 36, "Sub-TLV 2 must encode channel 36");
        check(u32be(findTop(frameWithChan, 2).data) == 49152, "custom port 49152");

        // 4. 4 max-length addresses stay <= MAX_FRAME (512).
        String maxV6 = "fe80:0000:0000:0000:1111:2222:3333:4444";
        byte[] frame4 = StartSession.encode(
            "12345678901234567890123456789012",
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            149,
            Arrays.asList("192.168.100.1", maxV6, "fe80::2", "fe80::3"),
            DEV_ID, PAIR_ID, SRC_VER, 7000
        );
        check(frame4.length <= StartSession.MAX_FRAME, "4 addresses must fit <= 512: " + frame4.length);
        check(nativeValidReply(frame4), "4-address frame passes native valid_reply()");

        // 5. >4 addresses rejected.
        boolean threw = false;
        try {
            StartSession.encode("TestCarAP", "TestPass1234", 0,
                Arrays.asList("192.168.0.1", "10.0.0.1", "172.16.0.1", "fe80::1", "fe80::2"),
                DEV_ID, PAIR_ID, SRC_VER, 7000);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, ">4 addresses must throw IllegalArgumentException");
    }

    static void testStartSessionCredentialsLeaseAndPort(File dir) throws Exception {
        // 1. V039 credential selection order matching NetworkManagementService.startAccessPoint().
        FakeWifiConfigV039 cfg = new FakeWifiConfigV039();
        FakeWifiManager wm = new FakeWifiManager();
        wm.config = cfg;

        // (a) wifi.info.auth set -> normal SSID/preSharedKey (unquoted)
        String[] c1 = StartSession.resolveBuiltInCredentials(wm, cfg, "wpa2", "FactSSID", "FactPass12");
        check(Arrays.equals(c1, new String[] { "HotspotSSID", "HotspotPass123" }), "auth override selects SSID/PSK");

        // (b) factory_ssid & factory_pw set -> factory creds
        String[] c2 = StartSession.resolveBuiltInCredentials(wm, cfg, "", "FactSSID", "FactPass12");
        check(Arrays.equals(c2, new String[] { "FactSSID", "FactPass12" }), "factory override selects factory creds");

        // (c) vendorSpecific != null && apMode == 2 -> ConnectivitySSID/PSK
        String[] c3 = StartSession.resolveBuiltInCredentials(wm, cfg, "", "", "");
        check(Arrays.equals(c3, new String[] { "ConnAP_5G", "ConnPass1234" }), "V039 apMode==2 selects Connectivity creds");

        // (d) apMode == 1 -> SSID/preSharedKey
        cfg.apMode = 1;
        String[] c4 = StartSession.resolveBuiltInCredentials(wm, cfg, "", "", "");
        check(Arrays.equals(c4, new String[] { "HotspotSSID", "HotspotPass123" }), "V039 apMode==1 selects normal creds");

        // NMS configures credentials and RF channel from one WifiConfiguration snapshot.
        wm.liveApMode = 2;
        String[] c5 = StartSession.resolveBuiltInCredentials(wm, cfg, "", "", "");
        check(Arrays.equals(c5, c4), "transition must use snapshot mode despite a different live binder result");
        check(StartSession.configuredChannel(cfg, "") == 6, "non-connectivity 2.4GHz band channel");
        check(StartSession.configuredChannel(cfg, "11") == 11, "factory channel override");
        cfg.apMode = 2;
        wm.liveApMode = 1;
        check(Arrays.equals(StartSession.resolveBuiltInCredentials(wm, cfg, "", "", ""), c3),
              "reverse transition must select the connectivity snapshot");
        check(StartSession.configuredChannel(cfg, "") == 149, "connectivity ignores the other band channel");

        // (f) vendorSpecific == null -> normal SSID/preSharedKey even when apMode == 2
        cfg.vendorSpecific = null;
        String[] c6 = StartSession.resolveBuiltInCredentials(wm, cfg, "", "", "");
        check(Arrays.equals(c6, new String[] { "HotspotSSID", "HotspotPass123" }), "vendorSpecific==null selects normal creds");

        // (g) non-V039 legacy config
        FakeWifiConfigLegacy legacy = new FakeWifiConfigLegacy();
        String[] c7 = StartSession.resolveBuiltInCredentials(null, legacy, "", "", "");
        check(Arrays.equals(c7, new String[] { "LegacySSID", "LegacyPass123" }), "legacy config selects normal creds");

        // 2. mergeLeaseAddresses & isSiteLocalIpv4
        check(StartSession.isSiteLocalIpv4("192.168.0.1"), "192.168.0.1 valid");
        check(StartSession.isSiteLocalIpv4("10.42.0.1"), "10.42.0.1 valid");
        check(StartSession.isSiteLocalIpv4("172.16.0.1") && StartSession.isSiteLocalIpv4("172.31.255.1"), "172.16-31 valid");
        check(!StartSession.isSiteLocalIpv4("172.15.0.1") && !StartSession.isSiteLocalIpv4("172.32.0.1"), "172 outside /12 rejected");
        check(!StartSession.isSiteLocalIpv4("8.8.8.8") && !StartSession.isSiteLocalIpv4("127.0.0.1"), "non-RFC1918 rejected");
        check(!StartSession.isSiteLocalIpv4("192.168.01.1"), "leading zero rejected");

        List<String> merged = StartSession.mergeLeaseAddresses(Arrays.asList("fe80::1"), "192.168.43.1");
        check(merged.equals(Arrays.asList("fe80::1")), "link-local interface route precedes lease IPv4");
        check(StartSession.mergeLeaseAddresses(Collections.<String>emptyList(), "192.168.43.1")
              .equals(Arrays.asList("192.168.43.1")), "empty interface uses the current lease IPv4");
        List<String> mergedBad = StartSession.mergeLeaseAddresses(Arrays.asList("fe80::1"), "8.8.8.8");
        check(mergedBad.equals(Arrays.asList("fe80::1")), "non-RFC1918 lease ipv4 rejected: " + mergedBad);

        // 3. build() end-to-end: built-in AP carries channel TLV as in the working 0.9.3 0x4301.
        writeFile(new File(dir, "cpc-airplay"),
            "deviceID=" + DEV_ID + "\\npi=" + PAIR_ID + "\\nsourceVersion=" + SRC_VER + "\\n");
        cfg.vendorSpecific = new Object();
        cfg.apMode = 2;
        cfg.channel = 149;
        wm.liveApMode = 2;
        Context ctx = new Context();
        ctx.filesDir = dir;
        ctx.wifiService = wm;
        SystemProperties.clear();
        StartSession.testBuiltInAddresses = Arrays.asList("192.168.0.1", "fe80::1");
        StartSession.testExternalLease = null;
        StartSession.testExternalOwned = false;
        try {
            byte[] builtIn;
            // DiPO owns other sockets and can prepare this frame before the AirPlay server starts.
            java.net.ServerSocket otherService = new java.net.ServerSocket(0);
            try {
                check(otherService.getLocalPort() != 7000, "unrelated test listener");
                int[] facts = new int[9];
                builtIn = StartSession.build(ctx, dir, facts);
                check(facts[0] == 3 && facts[1] == 2 && facts[2] == 1 && facts[3] == 1
                    && facts[4] == 149 && facts[5] == 1 && facts[6] == 1 && facts[7] == builtIn.length
                    && facts[8] == -1, "numeric frame fields and independent unknown RF");
                File captured = new File(dir, "cpc-airplay");
                check(StartSession.identityMatch(builtIn, captured, captured.lastModified()) == -1, "old cache is unknown");
                check(StartSession.identityMatch(builtIn, captured, -1) == 1, "fresh matching /info identity");
                byte[] other = builtIn.clone();
                other[other.length - 1] ^= 1;
                int at = 6;
                while (at < other.length && (other[at + 3] & 255) != 3)
                    at += (other[at] & 255) * 256 + (other[at + 1] & 255);
                other[at + 4] ^= 1;
                check(StartSession.identityMatch(other, captured, -1) == 0, "changed /info identity");
            } finally {
                otherService.close();
            }
            check(builtIn != null && nativeValidReply(builtIn), "built-in build() produces valid frame");
            check(u32be(findTop(builtIn, 2).data) == 7000, "must advertise V039 AirPlay, not the unrelated listener");
            List<Tlv> wSubs = parseTlvs(findTop(builtIn, 1).data, 0, findTop(builtIn, 1).data.length);
            String builtSsid = null;
            int builtChannel = -1;
            for (Tlv sub : wSubs) {
                if (sub.id == 0) builtSsid = nulString(sub.data);
                if (sub.id == 2 && sub.data.length == 1) builtChannel = sub.data[0] & 255;
            }
            check("ConnAP_5G".equals(builtSsid), "built-in build() used V039 ConnectivitySSID");
            check(builtChannel == 149, "built-in 0x4301 uses AP channel as in working 0.9.3");
            cfg.channel = 0;
            byte[] automatic = StartSession.build(ctx, dir);
            Tlv wifi = findTop(automatic, 1);
            int automaticChannel = -1;
            for (Tlv sub : parseTlvs(wifi.data, 0, wifi.data.length))
                if (sub.id == 2 && sub.data.length == 1) automaticChannel = sub.data[0] & 255;
            check(automaticChannel == 0, "built-in automatic selection carries one zero channel byte");

            // External Class 3 ApLease with channel=0 -> omits Sub-TLV 2, places lease.ipv4 first.
            FakeApLease lease = new FakeApLease();
            lease.ssid = "ExtUsbAp";
            lease.psk = "ExtUsbPass99";
            lease.iface = "nonexistent_dp_if0";
            lease.ipv4 = "192.168.55.1";
            lease.channel = 0;
            StartSession.testExternalLease = lease;
            byte[] extNoChan = StartSession.build(ctx, dir);
            check(extNoChan != null && nativeValidReply(extNoChan), "external lease ch=0 valid");
            List<Tlv> extSubs = parseTlvs(findTop(extNoChan, 1).data, 0, findTop(extNoChan, 1).data.length);
            boolean extHasChan = false;
            List<String> extIps = new ArrayList<String>();
            for (Tlv sub : extSubs) {
                if (sub.id == 2) extHasChan = true;
                if (sub.id == 3) extIps.add(nulString(sub.data));
            }
            check(!extHasChan, "external lease ch=0 omits Sub-TLV 2");
            check(extIps.equals(Arrays.asList("192.168.55.1")), "external lease ipv4 included: " + extIps);

            // External Class 3 ApLease with channel=149 -> emits Sub-TLV 2 = 149.
            lease.channel = 149;
            byte[] extChan = StartSession.build(ctx, dir);
            check(extChan != null && nativeValidReply(extChan), "external lease ch=149 valid");
            int extChanVal = -1;
            for (Tlv sub : parseTlvs(findTop(extChan, 1).data, 0, findTop(extChan, 1).data.length)) {
                if (sub.id == 2) extChanVal = sub.data[0] & 0xff;
            }
            check(extChanVal == 149, "external lease ch=149 emits Sub-TLV 2=149");
        } finally {
            StartSession.testBuiltInAddresses = null;
            StartSession.testExternalLease = null;
            StartSession.testExternalOwned = false;
        }


    }

    static void writeBytes(File f, byte[] data) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    static DanpungTheme.Worker makeWorker(File dir, File themeFlag, File climateFlag, Object wifiService,
            List<String> lines, List<String> props) throws Exception {
        DanpungTheme.reset();
        CpLayoutDiag.reset();
        DanpungClimate.reset();
        SystemProperties.clear();
        Toast.shown = 0;
        Toast.lastText = null;
        lines.clear();
        props.clear();
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) k.delete();

        SystemProperties.set(DanpungTheme.PROP, "1");
        SystemProperties.set(DanpungClimate.PROP_ON, "1");
        SystemProperties.set("sys.danpung.d.carplay", "1");
        writeFile(climateFlag, "1\\n");
        writeFile(themeFlag, "1\\n");
        writeFile(new File(dir, DanpungClimate.READY), "4242\\n");
        writeFile(new File(dir, "cpc-airplay"),
            "deviceID=" + DEV_ID + "\\npi=" + PAIR_ID + "\\nsourceVersion=" + SRC_VER + "\\n");

        CpLayoutDiag.sink = new CpLayoutDiag.Sink() {
            @Override public void line(String text) { lines.add(text); }
            @Override public void prop(String key, String value) {
                props.add(key + "=" + value);
                SystemProperties.set(key, value);
            }
        };
        CpLayoutDiag.testWanted = 1;
        CpLayoutDiag.testNow = 10000L;
        CpLayoutDiag.attached(dir, false);

        Context ctx = new Context();
        ctx.filesDir = dir;
        ctx.wifiService = wifiService;
        byte[] frame = StartSession.build(ctx, dir);
        check(frame != null, "makeWorker initial frame build must succeed");
        writeFile(new File(dir, DanpungTheme.READY), android.os.Process.myPid()+"\\n");
        writeBytes(new File(dir, DanpungTheme.REPLY), frame);

        DanpungTheme.Worker w = new DanpungTheme.Worker(ctx, dir, themeFlag, climateFlag);
        // Set up worker without launching background thread; drive refresh() deterministically.
        w.channels = new ThemeChannels(dir);
        w.published = frame;
        w.lastState = 3;
        w.lastWhy = 0;
        return w;
    }

    static void verifyAllCpsessLinesSchema(List<String> lines) {
        for (String l : lines) {
            if (!l.startsWith("cpsess ")) continue;
            check(l.startsWith("cpsess v=2 "), "expected cpsess v=2: " + l);
            String[] parts = l.split(" ");
            String[] expectedKeys = {
                "v", "seq", "ev", "n", "tr", "up", "st", "why", "id", "cr", "trd", "rp", "dur",
                "c32", "c35", "k32", "k35", "sk", "sr", "sy", "sm", "kr", "ka", "gd", "ge", "ow", "sw", "hd", "gn"
            };
            check(parts.length == expectedKeys.length + 1, "CPSESS2 field count mismatch: " + l);
            for (int i = 0; i < expectedKeys.length; i++) {
                String kv = parts[i + 1];
                int eq = kv.indexOf('=');
                check(eq > 0 && expectedKeys[i].equals(kv.substring(0, eq)),
                    "CPSESS2 key[" + i + "] expected " + expectedKeys[i] + " in " + l);
                int val = Integer.parseInt(kv.substring(eq + 1));
                if ("ge".equals(expectedKeys[i])) check(val >= -1 && val <= 8, "CPSESS2 ge out of range: " + l);
                if ("gd".equals(expectedKeys[i])) check(val >= 0 && val <= 2, "CPSESS2 gd out of range: " + l);
            }
        }
    }

    static void testPreSessionGuard(File root) throws Exception {
        File dir = new File(root, "theme-files");
        dir.mkdirs();
        File themeFlag = new File(root, "cptheme.on");
        File climateFlag = new File(root, "cpclimate.on");
        List<String> lines = new ArrayList<String>();
        List<String> props = new ArrayList<String>();

        // Keep StartSession.build() returning null only when we don't care about re-publish,
        // or inject wifi/addresses so refresh() stays in state=3 unless guarded.
        FakeWifiConfigV039 cfg = new FakeWifiConfigV039();
        FakeWifiManager wm = new FakeWifiManager();
        wm.config = cfg;
        wm.liveApMode = 2;
        StartSession.testBuiltInAddresses = Arrays.asList("192.168.0.1", "fe80::1");

        try {
            // ACC interrupted an already-open, otherwise valid attempt. Keep real failures countable.
            File power = new File(root, "power");
            check(power.isDirectory(), "isolated power properties");
            File stop = new File(power, "sys.danpung.accstop");
            File generation = new File(power, "sys.danpung.accgen");
            List<String> crossed = new ArrayList<String>();
            for (int trial=0; trial<4; trial++) {
                writeFile(stop, "0");
                writeFile(generation, "7");
                DanpungTheme.Worker cut = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
                cut.context.wifiService = wm;
                SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v2;1;500;1;500;1");
                writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
                CpLayoutDiag.testNow = 10000L;
                cut.refresh();
                if (trial >= 2) {
                    cut.beginSession();
                    writeFile(new File(dir, CpLayoutDiag.REC_SETUP), "2 15 15 1 1 3 1 1 1 1 1 1 1 1\\n");
                    CpLayoutDiag.testNow = 11000L;
                    cut.onSessionStarted(1);
                }
                if ((trial & 1) == 0) writeFile(stop, "1");
                else writeFile(generation, "8");
                if (trial < 2) {
                    CpLayoutDiag.testNow = 20000L;
                    cut.refresh();
                    CpLayoutDiag.testNow = 20250L;
                    cut.refresh();
                } else {
                    CpLayoutDiag.testNow = 14000L;
                    cut.finishSession(1, 0);
                }
                if (CpLayoutDiag.currentGuardStrikes() != 0 || DanpungTheme.healthGuarded())
                    crossed.add((trial < 2 ? "pre" : "post") + ((trial & 1) == 0 ? "-off" : "-resume"));
                verifyAllCpsessLinesSchema(lines);
                cut.close();
            }
            check(crossed.isEmpty(), "power interruption counted as CP failure " + crossed);
            writeFile(stop, "0");
            writeFile(generation, "9");

            // A new request after a quick restart must get its own full window,
            // even when it falls inside the usual same-boot coalescing period.
            for (int delta : new int[]{1000, 6000, 10050}) {
                writeFile(generation, "10");
                DanpungTheme.Worker fresh = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
                fresh.context.wifiService = wm;
                SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v2;1;500;1;500;1");
                writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
                CpLayoutDiag.testNow = 10000L;
                fresh.refresh();
                if (delta > 10000) {
                    CpLayoutDiag.testNow = 20000L;
                    fresh.refresh();
                    check(fresh.isBootstrapSettling(), "previous attempt is settling");
                }
                writeFile(generation, "11");
                writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
                CpLayoutDiag.testNow = 10000L + delta;
                fresh.refresh();
                CpLayoutDiag.testNow = 19999L + delta;
                fresh.refresh();
                check(fresh.isBootstrapActive() && !fresh.isBootstrapSettling()
                        && CpLayoutDiag.currentGuardStrikes()==0, "stale deadline affected the next power cycle " + delta);
                CpLayoutDiag.testNow = 20000L + delta;
                fresh.refresh();
                CpLayoutDiag.testNow += 250L;
                fresh.refresh();
                check(CpLayoutDiag.currentGuardStrikes()==1 && !fresh.isBootstrapActive(),
                        "new timeout in next power cycle must count once " + delta);
                fresh.close();
            }

            // The queued retry was also started before OFF. Opening it after
            // the settle window must not make the old retry a new attempt.
            writeFile(generation, "12");
            DanpungTheme.Worker queued = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            queued.context.wifiService = wm;
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v2;1;500;1;500;1");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            queued.refresh();
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 16000L;
            queued.refresh();
            check(queued.isBootstrapSettling(), "second request queued");
            writeFile(generation, "13");
            for (long time : new long[]{16250L, 26000L, 26250L}) {
                CpLayoutDiag.testNow = time;
                queued.refresh();
            }
            check(!queued.isBootstrapActive() && CpLayoutDiag.currentGuardStrikes()==0,
                    "queued request must keep its original power generation");
            queued.close();
            // A lost observation alone is insufficient to excuse a failure.
            DanpungTheme.Worker uncertain = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            uncertain.context.wifiService = wm;
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v2;1;500;1;500;1");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            uncertain.refresh();
            writeFile(generation, "bad");
            CpLayoutDiag.testNow = 20000L;
            uncertain.refresh();
            CpLayoutDiag.testNow = 20250L;
            uncertain.refresh();
            check(CpLayoutDiag.currentGuardStrikes()==1, "missing generation must not excuse failure");
            uncertain.close();
            writeFile(generation, "14");

            // --- Scenario 1: 2 consecutive pre-SETUP timeouts -> trips guard & deletes READY/REPLY immediately ---
            DanpungTheme.Worker w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            final List<Boolean> ownerFailNotifs = new ArrayList<Boolean>();
            DanpungTheme.testBootstrapFailHook = new DanpungTheme.BootstrapFailHook() {
                @Override public void onBootstrapFailed(boolean guardTripped) {
                    if (guardTripped) {
                        check(!new File(dir, DanpungTheme.READY).exists() && !new File(dir, DanpungTheme.REPLY).exists(),
                            "READY/REPLY must already be deleted before onThemeBootstrapFailed(true)");
                    }
                    ownerFailNotifs.add(Boolean.valueOf(guardTripped));
                }
            };
            w.context.wifiService = wm;
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v1;0;0"); // boot init seq=0 MUST NOT exempt!
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            check(w.isBootstrapActive() && !w.isBootstrapSettling(), "tx=1 opened episode");
            check(CpLayoutDiag.currentGuardStrikes() == 0, "no strike yet at t=10s");

            // At t=19999ms (< 10s), still waiting
            CpLayoutDiag.testNow = 19999L;
            w.refresh();
            check(!w.isBootstrapSettling() && CpLayoutDiag.currentGuardStrikes() == 0, "no strike at 9999ms");

            // At t=20000ms (== 10s), arms 250ms settle
            CpLayoutDiag.testNow = 20000L;
            w.refresh();
            check(w.isBootstrapSettling() && CpLayoutDiag.currentGuardStrikes() == 0, "settle armed at 10s, not yet incremented");

            // At t=20250ms (+250ms), settles -> strike 1, READY/REPLY still active for retry #2, Owner notified(false)
            CpLayoutDiag.testNow = 20250L;
            w.refresh();
            check(!w.isBootstrapActive(), "episode 1 cleared after settle");
            check(CpLayoutDiag.currentGuardStrikes() == 1, "strike 1 recorded");
            check(!DanpungTheme.healthGuarded(), "not guarded after 1 strike");
            check(new File(dir, DanpungTheme.READY).isFile() && new File(dir, DanpungTheme.REPLY).isFile(), "still ready for retry 2");
            check(ownerFailNotifs.equals(Arrays.asList(Boolean.FALSE)), "Strike #1 (nextTx<=0) must notify Owner(false): " + ownerFailNotifs);

            // Transient O_TRUNC (0-byte REC_REQUEST) keeps maxObservedTx monotonic and does not re-arm
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "");
            CpLayoutDiag.testNow = 21000L;
            w.refresh();
            check(w.maxObservedTx() == 1 && w.ackedTx() == 1 && !w.isBootstrapActive(), "O_TRUNC null keeps monotonic maxObservedTx");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 21250L;
            w.refresh();
            check(!w.isBootstrapActive(), "re-reading already-acked tx=1 must not re-arm");

            // Attempt #2: tx=2 -> +10s -> +250ms settle -> strike 2 trips guard & withdraws READY/REPLY immediately!
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 25000L;
            w.refresh();
            check(w.isBootstrapActive(), "tx=2 opened episode 2");
            CpLayoutDiag.testNow = 35000L;
            w.refresh();
            check(w.isBootstrapSettling(), "episode 2 armed settle");
            CpLayoutDiag.testNow = 35250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 2, "strike 2 recorded");
            check(DanpungTheme.healthGuarded(), "guard tripped after 2 consecutive pre-SETUP failures");
            check("1".equals(SystemProperties.get(DanpungTheme.PROP_GUARD)), "sys.danpung.cptheme.guard=1 set");
            check(!new File(dir, DanpungTheme.READY).exists(), "READY deleted immediately on guard trip");
            check(!new File(dir, DanpungTheme.REPLY).exists(), "REPLY deleted immediately on guard trip");
            check(w.lastState == 5 && w.lastWhy == DanpungTheme.WHY_HEALTH_GUARD, "state=5 why=51");
            SystemProperties.set(DanpungTheme.PROP_RETRY, "q20");
            w.refresh();
            check(DanpungTheme.healthGuarded() && "busy".equals(SystemProperties.get(DanpungTheme.PROP_RETRY)),
                "expired manual retry keeps fallback");
            for (String malformed : new String[]{"q+35", "q035", "q\uff13\uff15", "q36", "q29", "q-1", "q"}) {
                SystemProperties.set(DanpungTheme.PROP_RETRY, malformed);
                w.refresh();
                check(DanpungTheme.healthGuarded() && CpLayoutDiag.currentGuardStrikes() == 2,
                    "non-canonical or expired retry cannot clear the guard " + malformed);
            }
            w.beginSession();
            w.refresh();
            SystemProperties.set(DanpungTheme.PROP_RETRY, "q35");
            w.refresh();
            check(DanpungTheme.healthGuarded(), "manual retry preserves stock session between create and start");
            w.onSessionStarted(1);
            SystemProperties.set(DanpungTheme.PROP_RETRY, "q35");
            w.refresh();
            check(DanpungTheme.healthGuarded(), "manual retry preserves active stock CarPlay");
            w.finishSession(1);
            w.refresh();
            check(DanpungTheme.healthGuarded(), "refused request cannot re-arm after disconnection");
            SystemProperties.set(DanpungTheme.PROP_RETRY, "q35");
            w.refresh();
            check(!DanpungTheme.healthGuarded() && CpLayoutDiag.currentGuardStrikes() == 0
                && "done".equals(SystemProperties.get(DanpungTheme.PROP_RETRY)), "explicit new idle retry clears both strikes");
            check(w.ackedTx() == 2 && !w.isBootstrapActive(), "manual retry does not consume previous tx again");
            check(ownerFailNotifs.equals(Arrays.asList(Boolean.FALSE, Boolean.TRUE)),
                "Strike #2 must notify Owner(true) after READY/REPLY cleared: " + ownerFailNotifs);
            verifyAllCpsessLinesSchema(lines);
            w.close();

            // --- Scenario 2: Coalescing duplicate 0x4300 within < 6s -> ONLY 1 strike ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 11500L; // < 6s
            w.refresh();
            check(w.isBootstrapActive() && !w.isBootstrapSettling(), "duplicate 0x4300 < 6s coalesced");
            CpLayoutDiag.testNow = 20000L;
            w.refresh();
            CpLayoutDiag.testNow = 20250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "coalesced tx=1..2 counts as EXACTLY 1 strike");
            check(!w.isBootstrapActive() && w.ackedTx() == 2, "both tx=1 and tx=2 consumed");
            w.close();

            // --- Scenario 3: Fast retry supersede (>= 6s) -> Episode 1 strikes (no detach while tx=2 in flight), Episode 2 trips & notifies(true) ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            final List<Boolean> supNotifs = new ArrayList<Boolean>();
            DanpungTheme.testBootstrapFailHook = new DanpungTheme.BootstrapFailHook() {
                @Override public void onBootstrapFailed(boolean guardTripped) {
                    supNotifs.add(Boolean.valueOf(guardTripped));
                }
            };
            w.context.wifiService = wm;
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 16500L; // >= 6s supersede
            w.refresh();
            check(w.isBootstrapSettling(), "supersede at +6.5s arms Episode 1 settle");
            CpLayoutDiag.testNow = 16750L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "Episode 1 settled as strike 1");
            check(supNotifs.isEmpty(), "Strike #1 supersede (nextTx>0) must NOT detach in-flight retry: " + supNotifs);
            check(w.isBootstrapActive() && !w.isBootstrapSettling(), "Episode 2 automatically opened for tx=2");
            CpLayoutDiag.testNow = 26500L; // +10s from supersededStartMs=16500
            w.refresh();
            check(w.isBootstrapSettling(), "Episode 2 armed settle at +10s");
            CpLayoutDiag.testNow = 26750L;
            w.refresh();
            check(DanpungTheme.healthGuarded() && CpLayoutDiag.currentGuardStrikes() == 2, "Episode 2 tripped guard");
            check(supNotifs.equals(Arrays.asList(Boolean.TRUE)), "Episode 2 guard trip notifies Owner(true): " + supNotifs);
            verifyAllCpsessLinesSchema(lines);
            w.close();

            // --- Scenario 4: ppswitch <up> window [start-5000, end+1000] & async settle exemption ---
            check(DanpungTheme.parseSwitchUp("v1;0;0") == -1L, "seq=0 boot init has parseSwitchUp=-1");
            check(DanpungTheme.parseSwitchUp("v1;1;12345") == 12345L, "seq=1 parses up");
            check(DanpungTheme.preSessionSwitchExempt("v1;1;5000", "v1;1;5000", 10000L, 20000L), "start-5000 exempt");
            check(!DanpungTheme.preSessionSwitchExempt("v1;1;4999", "v1;1;4999", 10000L, 20000L), "start-5001 NOT exempt");
            check(DanpungTheme.preSessionSwitchExempt("v1;1;21000", "v1;1;21000", 10000L, 20000L), "end+1000 exempt");
            check(!DanpungTheme.preSessionSwitchExempt("v1;0;0", "v1;0;0", 1000L, 11000L), "boot init v1;0;0 NOT exempt");

            String initial = "v2;0;0;0;0;0";
            String inbound = "v2;2;5440;2;5440;1";
            check(!DanpungTheme.preSessionSwitchExempt(initial, inbound, 10000L, 20000L), "late publication of the initiating CP tap");
            check(!DanpungTheme.preSessionSwitchExempt(inbound, "v2;3;12000;2;5440;1", 10000L, 20000L), "later callbacks of the same CP pick");
            check(DanpungTheme.preSessionSwitchExempt(inbound, "v2;4;12000;4;12000;1", 10000L, 20000L), "a second explicit CP selection supersedes");
            String outbound = "v2;2;5000;2;5000;2";
            check(DanpungTheme.preSessionSwitchExempt(outbound, outbound, 10000L, 20000L), "recent AA selection predating observed CP request");
            check(!DanpungTheme.preSessionSwitchExempt(initial, "v2;2;4999;2;4999;2", 10000L, 20000L), "AA selection outside debounce");
            check(DanpungTheme.preSessionSwitchExempt(inbound, "v2;4;20100;4;20100;2", 10000L, 20000L), "outgoing AA selection during settlement");
            check(!DanpungTheme.preSessionSwitchExempt(inbound, "v2;4;21001;4;21001;2", 10000L, 20000L), "future AA selection outside sample window");
            check(DanpungTheme.parseSwitchSeq("v2;2;5440;2;5440;-1") == -1, "malformed direction");
            check(DanpungTheme.parseSwitchUp("v2;2;123456789;2;123456789;1") == 123456789L, "multiple days of uptime");

            // Two vehicle-observed pick-to-request intervals, replayed as separate failed attempts.
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            int[] pickAges = {4910, 4560};
            for (int i = 0; i < pickAges.length; i++) {
                int tx = i + 1, seq = 2 * tx, now = 10000 + 15000 * i, pick = now - pickAges[i];
                SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v2;" + seq + ";" + pick + ";" + seq + ";" + pick + ";1");
                writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 " + tx + " " + tx + " 1\\n");
                CpLayoutDiag.testNow = now;
                w.refresh();
                SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v2;" + (seq+1) + ";" + (now+200) + ";" + seq + ";" + pick + ";1");
                CpLayoutDiag.testNow = now + 10000;
                w.refresh();
                CpLayoutDiag.testNow = now + 10250;
                w.refresh();
                check(CpLayoutDiag.currentGuardStrikes() == tx && DanpungTheme.healthGuarded() == (tx == 2),
                    "incoming CP tap must allow the stock fallback after two consecutive failed requests");
            }
            w.close();

            // Async SwitchPropWorker writes ppswitch DURING the 250ms settle window -> exempt!
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v1;0;0");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            CpLayoutDiag.testNow = 20000L;
            w.refresh();
            check(w.isBootstrapSettling(), "settling armed");
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v1;1;20100");
            CpLayoutDiag.testNow = 20250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 0, "async ppswitch during 250ms settle window exempts strike");
            w.close();

            // --- Scenario 5: Manual Owner cancelPreSession() & finishSession(1, 1) -> exempt ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            w.cancelPreSession();
            CpLayoutDiag.testNow = 21000L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 0 && !w.isBootstrapActive(), "cancelPreSession exempts strike");
            w.close();

            // --- Scenario 6: Unstarted created() + finishSession(1, 0) without SETUP -> settles after 250ms -> strike! ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            CpLayoutDiag.testNow = 11000L;
            w.beginSession();
            CpLayoutDiag.testNow = 12000L;
            w.finishSession(1, 0);
            check(w.isBootstrapSettling() && CpLayoutDiag.currentGuardStrikes() == 0, "unstarted finish arms 250ms settle");
            CpLayoutDiag.testNow = 12250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "unstarted finish without SETUP records strike 1");
            // Unstarted created() + finishSession(1, 1) (ow=1) -> exempt!
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 15000L;
            w.refresh();
            CpLayoutDiag.testNow = 16000L;
            w.beginSession();
            CpLayoutDiag.testNow = 17000L;
            w.finishSession(1, 1);
            CpLayoutDiag.testNow = 18000L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "owner disconnect ow=1 exempts pre-session strike");
            w.close();

            // --- Scenario 7: Unstarted orphan (> 30s) calls CpLayoutDiag.forget() AND arms settle -> strike ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            writeFile(new File(dir, CpLayoutDiag.REC_SETUP), "2 7 7 1 1 3 1 1 1 1 1 1 0 1\\n"); // stale tx=0
            writeFile(new File(dir, CpLayoutDiag.REC_INFO), "1 0 0 0 0 0 0 0 0 0 0 0 0 0\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            CpLayoutDiag.testNow = 11000L;
            w.beginSession();
            // Still open at +20s -> PRE_SESSION_TIMEOUT_MS must NOT fire while openSessions > 0
            CpLayoutDiag.testNow = 30000L;
            w.refresh();
            check(!w.isBootstrapSettling() && CpLayoutDiag.currentGuardStrikes() == 0, "no timeout while openSessions > 0");
            // At +31s after beginSession (42000ms > 11000+30000) -> orphan expires, forget() deletes stale files, settle armed
            CpLayoutDiag.testNow = 42000L;
            w.refresh();
            check(!new File(dir, CpLayoutDiag.REC_SETUP).exists(), "orphan expiry must call CpLayoutDiag.forget() on REC_SETUP");
            check(!new File(dir, CpLayoutDiag.REC_INFO).exists(), "orphan expiry must call CpLayoutDiag.forget() on REC_INFO");
            check(w.isBootstrapSettling(), "orphan expiry arms pre-session settle");
            CpLayoutDiag.testNow = 42250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "orphan expiry settles as strike 1");
            w.close();

            // --- Scenario 8: SETUP handoff check (stale tx < startTx vs matching tx >= startTx) ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            // Stale REC_SETUP with setup[12]=1 while episode is tx=2 -> must NOT suppress pre-session guard!
            writeFile(new File(dir, CpLayoutDiag.REC_SETUP), "2 7 7 1 1 3 1 1 1 1 1 2 1 1\\n");
            check(!CpLayoutDiag.hasMatchingSetup(2), "stale setup[12]=1 must not match episodeStartTx=2");
            check(CpLayoutDiag.hasMatchingSetup(1), "setup[12]=1 matches episodeStartTx=1");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            CpLayoutDiag.testNow = 20000L;
            w.refresh();
            CpLayoutDiag.testNow = 20250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "stale setup[12]=1 did not suppress tx=2 pre-session strike");

            // Matching non-themed en=7 REC_SETUP with setup[12]=3 -> hands off without pre-session strike!
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 3 3 1\\n");
            CpLayoutDiag.testNow = 25000L;
            w.refresh();
            CpLayoutDiag.testNow = 26000L;
            w.beginSession();
            writeFile(new File(dir, CpLayoutDiag.REC_SETUP), "2 7 7 1 1 3 1 1 1 1 1 3 3 1\\n");
            CpLayoutDiag.testNow = 27000L;
            w.finishSession(1, 0);
            CpLayoutDiag.testNow = 28000L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "matching en=7 SETUP handed off without false pre-session strike");
            w.close();

            // --- Scenario 9: Unified guardStrikes across SETUP (strike 1 pre-SETUP + strike 2 post-SETUP -> trips!) ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            final List<Boolean> s9Notifs = new ArrayList<Boolean>();
            DanpungTheme.testBootstrapFailHook = new DanpungTheme.BootstrapFailHook() {
                @Override public void onBootstrapFailed(boolean guardTripped) {
                    s9Notifs.add(Boolean.valueOf(guardTripped));
                }
            };
            w.context.wifiService = wm;
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v1;0;0");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            CpLayoutDiag.testNow = 20000L;
            w.refresh();
            CpLayoutDiag.testNow = 20250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "pre-SETUP strike 1");

            // Attempt 2 reaches SETUP + started(1) -> guardStrikes MUST stay 1 across started()!
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 25000L;
            w.refresh();
            w.beginSession();
            writeFile(new File(dir, CpLayoutDiag.REC_SETUP), "2 15 15 1 1 3 1 1 1 1 1 2 2 1\\n");
            CpLayoutDiag.testNow = 26000L;
            w.onSessionStarted(1);
            check(!w.isBootstrapActive() && CpLayoutDiag.currentGuardStrikes() == 1, "guardStrikes=1 preserved across started()");
            // Drops at +3s with sy=0 -> strike 2 trips guard & notifies Owner(true)!
            CpLayoutDiag.testNow = 29000L;
            w.finishSession(1, 0);
            check(DanpungTheme.healthGuarded() && CpLayoutDiag.currentGuardStrikes() == 2, "pre-SETUP + post-SETUP unified strike 2 tripped guard");
            check(s9Notifs.equals(Arrays.asList(Boolean.FALSE, Boolean.TRUE)), "post-SETUP finishSession trip notifies Owner(true): " + s9Notifs);
            verifyAllCpsessLinesSchema(lines);
            w.close();

            // --- Scenario 10: Pre-SETUP strike 1 + healthy sy==1 session resets guardStrikes to 0 ---
            w = makeWorker(dir, themeFlag, climateFlag, wm, lines, props);
            w.context.wifiService = wm;
            SystemProperties.set(DanpungTheme.PROP_PPSWITCH, "v1;0;0");
            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 1 1 1\\n");
            CpLayoutDiag.testNow = 10000L;
            w.refresh();
            CpLayoutDiag.testNow = 20000L;
            w.refresh();
            CpLayoutDiag.testNow = 20250L;
            w.refresh();
            check(CpLayoutDiag.currentGuardStrikes() == 1, "pre-SETUP strike 1 before healthy session");

            writeFile(new File(dir, CpLayoutDiag.REC_REQUEST), "1 2 2 1\\n");
            CpLayoutDiag.testNow = 25000L;
            w.refresh();
            w.beginSession();
            ThemeChannels ch = new ThemeChannels(dir);
            ch.sync.count.ready = 1;
            w.channels = ch;
            writeFile(new File(dir, CpLayoutDiag.REC_SETUP), "2 15 15 1 1 3 1 1 1 1 1 2 2 1\\n");
            CpLayoutDiag.testNow = 26000L;
            w.onSessionStarted(1);
            CpLayoutDiag.testNow = 30000L;
            w.finishSession(1, 0);
            check(CpLayoutDiag.currentGuardStrikes() == 0 && !DanpungTheme.healthGuarded(), "healthy sy=1 session resets unified guardStrikes to 0");

            // A capped eight-digit diagnostic timestamp is not an elapsed-time source.
            ch.sync.count.ready = 0;
            CpLayoutDiag.testNow = 100000200L;
            CpLayoutDiag.sessionStarted(1, ch);
            CpLayoutDiag.testNow += 60000L;
            CpLayoutDiag.sessionEnded(1, ch, 1, 0, 0);
            check(CpLayoutDiag.currentGuardStrikes() == 0, "60s wireless session after 100000000ms was counted as a short failure");
            CpLayoutDiag.testNow += 1L;
            CpLayoutDiag.sessionStarted(1, ch);
            CpLayoutDiag.testNow += 3000L;
            CpLayoutDiag.sessionEnded(1, ch, 1, 0, 0);
            check(CpLayoutDiag.currentGuardStrikes() == 1, "3s failure still counted at high uptime");
            verifyAllCpsessLinesSchema(lines);
            w.close();
        } finally {
            StartSession.testBuiltInAddresses = null;
            DanpungTheme.reset();
            CpLayoutDiag.reset();
            DanpungClimate.reset();
            SystemProperties.clear();
        }
    }

    public static final class Video implements android.os.IBinder, com.hkmc.setup.IVideoSetupService {
        int dim; boolean lit, fail;
        public int getDim(){return dim;}
        public boolean getIlluminateStatus(){if(fail)throw new IllegalStateException();return lit;}
    }
    static void testVideoMode() {
        Video v=new Video();
        check(DanpungTheme.Worker.vehicleAppearance()==-1,"missing video service");
        android.os.ServiceManager.video=v;
        for(int dim : new int[]{0,3}) {
            v.dim=dim;v.lit=true;
            check(DanpungTheme.Worker.vehicleAppearance()==0,"automatic day");
            v.lit=false;
            check(DanpungTheme.Worker.vehicleAppearance()==1,"automatic night");
        }
        v.fail=true;
        check(DanpungTheme.Worker.vehicleAppearance()==-1,"failed illumination read");
        v.dim=1;check(DanpungTheme.Worker.vehicleAppearance()==0,"fixed day");
        v.dim=2;check(DanpungTheme.Worker.vehicleAppearance()==1,"fixed night");
        v.dim=-1;check(DanpungTheme.Worker.vehicleAppearance()==-1,"unknown dim state");
        android.os.ServiceManager.video=null;
    }
    static void testDiagnosticOwnership(File root) throws Exception {
        File dir=new File(root, "ownership");
        check(dir.mkdir(),"diagnostics fixture");
        List<String> failed=new ArrayList<String>();
        CpLayoutDiag.reset();
        DanpungClimate.reset();
        SystemProperties.clear();
        CpLayoutDiag.attached(dir,false);
        File info=new File(dir,CpLayoutDiag.REC_INFO);
        File setup=new File(dir,CpLayoutDiag.REC_SETUP);
        File prior=new File(dir,CpLayoutDiag.REC_SETUP+".prev");
        String line="2 15 15 1 1 3 1 7 1 1 1 8 8 1\\n";
        writeFile(info,"1 0 0 0 0 0 0 0 0 0 0 0 0 0\\n");
        writeFile(setup,line);
        writeFile(prior,"previous");
        CpLayoutDiag.sessionCreated();
        if (!CpLayoutDiag.hasMatchingSetup(8)) failed.add("v1 info removed live native SETUP");
        if (!"previous".equals(new String(java.nio.file.Files.readAllBytes(prior.toPath()),"US-ASCII")))
            failed.add("v1 info replaced previous SETUP");

        final java.util.concurrent.CountDownLatch inWriter=new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release=new java.util.concurrent.CountDownLatch(1);
        CpLayoutDiag.sink=new CpLayoutDiag.Sink() {
            public void line(String s) { }
            public void prop(String k,String v) {
                inWriter.countDown();
                try { release.await(5,java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { throw new AssertionError("interrupted"); }
                SystemProperties.set(k,v);
            }
        };
        CpLayoutDiag.testAsync=true;
        try {
            CpLayoutDiag.theme(2,21);
            check(inWriter.await(2,java.util.concurrent.TimeUnit.SECONDS),"blocked properties");
            DanpungTheme.tripHealthGuard(null);
            if (!"1".equals(SystemProperties.get(DanpungTheme.PROP_GUARD))) failed.add("guard stuck behind diagnostics");
            // A busy writer may drop diagnostics. A guard cannot share that queue.
            for (int i=0;i<110;i++) CpLayoutDiag.theme(1,11+(i%3));
        } finally {
            release.countDown();
            for (int n=0;n<400 && CpLayoutDiag.pending.get()!=0;n++) Thread.sleep(5L);
            CpLayoutDiag.sink=null;
            CpLayoutDiag.testAsync=false;
        }
        check(CpLayoutDiag.pending.get()==0,"drain diagnostics");
        if (!"1".equals(SystemProperties.get(DanpungTheme.PROP_GUARD))) failed.add("lost guard on queue overflow");
        check(failed.isEmpty(),"ownership "+failed);
    }

    static void testRetiredWorker(File root) throws Exception {
        File dir = new File(root, "worker-end");
        check(dir.mkdir(), "worker fixture");
        File climate = new File(root, "cpclimate.on"), theme = new File(root, "cptheme.on");
        FakeWifiManager wifi = new FakeWifiManager();
        wifi.config = new FakeWifiConfigV039();
        wifi.liveApMode = 2;
        StartSession.testBuiltInAddresses = Arrays.asList("192.168.0.1");
        File reply = new File(dir, DanpungTheme.REPLY);
        List<String> failed = new ArrayList<String>();
        try {
            for (int caseId=0; caseId<5; caseId++) {
                final int kind = caseId;
                final DanpungTheme.Worker old = makeWorker(dir, theme, climate, wifi,
                        new ArrayList<String>(), new ArrayList<String>());
                old.refresh();
                check(old.published != null && reply.exists(), "initial publication");
                if (kind==0) {
                    old.close();
                    old.beginSession();
                    if (old.openSessions()!=0) failed.add("late create");
                    if (old.acceptSessionStarted(1)) failed.add("late start");
                    if (old.finishSession(1)) failed.add("late finish");
                } else if (kind==1) {
                    old.close();
                    java.lang.reflect.Field f = CpLayoutDiag.class.getDeclaredField("frameSummary");
                    f.setAccessible(true);
                    f.set(null, "current");
                    old.close();
                    if (!"current".equals(f.get(null))) failed.add("second close erased next frame");
                } else if (kind==4) {
                    java.lang.reflect.Field f=DanpungTheme.class.getDeclaredField("worker");
                    f.setAccessible(true);
                    f.set(null, old);
                    try {
                        old.beginSession();
                        DanpungClimate.onStarted = new Runnable() {
                            public void run() { DanpungTheme.finishCurrent(1,1); }
                        };
                        if (DanpungTheme.started(1) || CpLayoutDiag.wirelessSession())
                            failed.add("late session status after finalization");
                    } finally {
                        DanpungClimate.onStarted = null;
                        f.set(null, null);
                        old.close();
                    }
                } else {
                    wifi.onReading = new Runnable() {
                        public void run() {
                            if (kind==2) old.close();
                            else {
                                old.selectViewport(1280);
                                old.selectViewport(1920);
                            }
                        }
                    };
                    old.refresh();
                    check(wifi.onReading==null,"must exercise nested read");
                    if (old.published!=null || reply.exists()) failed.add("revived reply "+kind);
                    if (kind==3) {
                        old.refresh();
                        if (old.published==null || !reply.exists()) failed.add("fresh refresh");
                    }
                    old.close();
                }
            }
        } finally { StartSession.testBuiltInAddresses = null; }
        check(failed.isEmpty(), "retired worker "+failed);
    }

    static void testBootstrapModeChanges(File root) throws Exception {
        File dir = new File(root, "switch-modes");
        check(dir.mkdir(), "create worker fixture");
        File climate = new File(root, "cpclimate.on"), theme = new File(root, "cptheme.on");
        FakeWifiManager wifi = new FakeWifiManager();
        wifi.config = new FakeWifiConfigV039();
        StartSession.testBuiltInAddresses = Arrays.asList("192.168.0.1");
        DanpungTheme.Worker w = makeWorker(dir, theme, climate, wifi, new ArrayList<String>(), new ArrayList<String>());
        File reply = new File(dir, DanpungTheme.REPLY);
        try {
            w.refresh();
            check(nativeValidReply(StartSession.readBounded(reply, 512)), "S2 requires exact item mask 0xfe");
            File ready=new File(dir,DanpungTheme.READY);
            List<String> broken=new ArrayList<String>();
            byte[] pid=StartSession.readBounded(ready,16), stable=w.published.clone();
            byte[] stale=stable.clone();stale[0]^=1;
            writeFile(ready,"7\\n");
            writeBytes(reply,stale);
            w.refresh();
            if(!Arrays.equals(pid,StartSession.readBounded(ready,16)))broken.add("pid");
            if(!Arrays.equals(stable,StartSession.readBounded(reply,512)))broken.add("reply");
            writeFile(ready,android.os.Process.myPid()+"\\n");
            writeBytes(reply,stable);
            w.beginSession();
            writeBytes(reply,stale);
            w.refresh();
            if(!Arrays.equals(stale,StartSession.readBounded(reply,512)))broken.add("rewrote during session");
            if(ready.exists())broken.add("advertised unmatched reply");
            w.finishSession(1,1);
            w.refresh();
            if(!Arrays.equals(stable,StartSession.readBounded(reply,512))||
                    !Arrays.equals(pid,StartSession.readBounded(ready,16)))broken.add("did not recover");
            check(broken.isEmpty(),"CP publication repair "+broken);
            w.selectViewport(1280);
            check(!reply.exists() && !new File(dir, DanpungTheme.READY).exists()
                    && w.channels() == null && w.publishedFacts == null && "".equals(VehicleState.variant),
                    "split withdraws wide state synchronously");
            check(theme.isFile() && climate.isFile() && !DanpungTheme.enabled(climate, theme),
                    "both switches survive temporary S0");
            w.selectViewport(1920);
            w.refresh();
            check(nativeValidReply(StartSession.readBounded(reply, 512)) && w.channels().ready(),
                    "fresh offer even when both LCD selections precede one worker tick");
            SystemProperties.set(DanpungTheme.PROP, "0");
            check(theme.delete(), "disable theme marker");
            w.refresh();
            byte[] standard = StartSession.readBounded(reply, 512);
            check(standard == null && !new File(dir, DanpungTheme.READY).exists()
                    && w.channels() == null && "".equals(VehicleState.variant), "S1 withdraws StartSession reply and theme listeners");
            SystemProperties.set(DanpungTheme.PROP, "1");
            w.refresh();
            check(!reply.exists(), "role mismatch withdraws old reply");
            check(theme.createNewFile(), "enable theme marker");
            w.refresh();
            check(findTop(StartSession.readBounded(reply, 512), 7) != null && w.channels().ready(),
                    "S2 republishes asset with theme listeners");
            SystemProperties.set(DanpungClimate.PROP_ON, "0");
            SystemProperties.set(DanpungTheme.PROP, "0");
            w.refresh();
            check(!reply.exists() && !new File(dir, DanpungTheme.READY).exists(), "S0 revokes bootstrap");
        } finally {
            w.close();
            StartSession.testBuiltInAddresses = null;
        }
    }
    public static void main(String[] args) throws Exception {
        testVideoMode();
        File tmp = new File(args[0]);
        testStartSessionAddressesAndEncoding();
        testStartSessionCredentialsLeaseAndPort(tmp);
        testPreSessionGuard(tmp);
        testBootstrapModeChanges(tmp);
        testRetiredWorker(tmp);
        testDiagnosticOwnership(tmp);
        System.out.println("BootstrapGuardTestRunner: ALL CHECKS PASSED");
    }
}
"""


def _cache_root() -> Path:
    return Path(
        os.environ.get(
            "DANPUNG_CACHE",
            Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "danpung",
        )
    )


def _find_mksh() -> str | None:
    cache_root = _cache_root()
    for cand in (
        os.environ.get("MKSH"),
        str(cache_root / "privacy-mksh-R43" / "mksh"),
        shutil.which("mksh"),
        str(cache_root / "mksh-root" / "bin" / "mksh"),
        "/bin/mksh",
        "/usr/bin/mksh",
    ):
        if cand and os.path.isfile(cand):
            return cand
    return None


def _root_prefix() -> list[str]:
    if os.name == "posix" and os.geteuid() != 0:
        unshare = shutil.which("unshare")
        if not unshare:
            raise RuntimeError("비루트 Linux 실행에는 unshare -r 지원이 필요합니다.")
        return [unshare, "-r"]
    return []


def _linux_dcore() -> Path:
    supplied = Path(os.environ.get("DANPUNG_DCORE_BIN", ""))
    return supplied if supplied.is_file() else test_kit.program("bin/DCore")


class CpBootstrapGuardTests(unittest.TestCase):
    def _delegate_if_windows(self, method_name: str) -> bool:
        if os.name != "nt":
            return False
        # WSL은 컴파일하지 않는다. DANPUNG_HISTORY_CHAIN_OUT의 시험 묶음을 넘겨받는다.
        proc = subprocess.run(
            ["wsl.exe", "--cd", str(REPO), "--exec", "python3", "-I", "-B", "tests/core/" + Path(__file__).name,
             f"CpBootstrapGuardTests.{method_name}"],
            env=dict(os.environ, WSLENV="DANPUNG_HISTORY_CHAIN_OUT/p:DANPUNG_DCORE_BIN/p:PYTHONDONTWRITEBYTECODE",
                     PYTHONDONTWRITEBYTECODE="1"),
            capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=180,
        )
        self.assertEqual(
            proc.returncode,
            0,
            f"WSL {method_name} 실패:\n{proc.stdout}\n{proc.stderr}",
        )
        return True

    def test_manager_retry_waits_for_the_theme_worker(self) -> None:
        if self._delegate_if_windows("test_manager_retry_waits_for_the_theme_worker"):
            return
        dcore = _linux_dcore()
        prefix = _root_prefix()
        boot_id = "00000000-0000-4000-8000-000000000001"
        retry_property = "sys.danpung.cpretry"
        guard_property = "sys.danpung.cptheme.guard"
        for mode, answer, accepted in (
            ("ready", "done", False),
            ("guarded", "done", True),
            ("guarded", "delayed", True),
            ("guarded", "busy", False),
            ("guarded", "pending", False),
            ("guarded", "done_without_guard_clear", False),
            ("guarded", "stale_done", False),
            ("guarded", "write_error", False),
        ):
            with self.subTest(mode=mode, answer=answer), tempfile.TemporaryDirectory(prefix="dp-cpretry-") as td:
                root = Path(td)
                props = root / "props"
                control_dir = root / "data" / "nemesis" / "danpung-control"
                manager_dir = root / "data" / "nemesis" / "apps" / "danpung" / "dp-manager"
                prop_disk = root / "data" / "property"
                proc_random = root / "proc" / "sys" / "kernel" / "random"
                for d in (props, control_dir, manager_dir, prop_disk, proc_random):
                    d.mkdir(parents=True, exist_ok=True)
                (proc_random / "boot_id").write_text(f"{boot_id}\n", encoding="utf-8", newline="\n")
                (root / "proc" / "uptime").write_text("12.34 0.00\n", encoding="utf-8", newline="\n")
                (props / "ro.build.product").write_text("NEEV.KOR.0000.V039.001.260902", encoding="utf-8")
                (props / "sys.boot_completed").write_text("1", encoding="utf-8")
                (props / "persist.danpung.cp.theme").write_text("1", encoding="utf-8")
                (control_dir / "cptheme.on").write_text("on\n", encoding="utf-8", newline="\n")
                if mode == "guarded":
                    (props / "sys.danpung.cptheme.guard").write_text("1", encoding="utf-8")
                else:
                    (props / "sys.danpung.cptheme").write_text("v1;1;3;0;0", encoding="utf-8")

                # KitKat init closes the property socket after processing a write. A DiPO worker
                # can consume q12 before that close, so a writer cannot require q12 as its readback.
                getprop = root / "system/bin/getprop"
                getprop.parent.mkdir(parents=True)
                getprop.write_text(
                    '#!/bin/sh\nvalue="$DANPUNG_ROOT/props/$1"\nif [ -f "$value" ]; then cat "$value"; fi\n',
                    encoding="ascii", newline="\n",
                )
                getprop.chmod(0o755)
                setprop = getprop.with_name("setprop")
                setprop.write_text("#!/bin/sh\nexit 1\n", encoding="ascii", newline="\n")
                setprop.chmod(0o755)
                env = dict(os.environ, DANPUNG_ROOT=str(root), PYTHONDONTWRITEBYTECODE="1")
                env.pop("DANPUNG_PROP_MOCK_DIR", None)
                cpretry = props / retry_property
                if answer in ("stale_done", "write_error"):
                    cpretry.write_text("done", encoding="ascii")
                socket_path = root / "dev/socket/property_service"
                socket_path.parent.mkdir(parents=True)
                writes = []
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as server:
                    if answer != "write_error":
                        server.bind(str(socket_path))
                        server.listen(1)
                        server.settimeout(0.05)
                    with subprocess.Popen([*prefix, str(dcore), "ctl", "cp-theme-retry"], env=env,
                                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as proc:
                        try:
                            deadline = time.monotonic() + 15
                            delayed_at = None
                            while proc.poll() is None and answer != "write_error":
                                self.assertLess(time.monotonic(), deadline, "DCore retry did not return")
                                if delayed_at is not None and time.monotonic() >= delayed_at:
                                    (props / guard_property).write_text("0", encoding="ascii")
                                    cpretry.write_text("done", encoding="ascii")
                                    delayed_at = None
                                try:
                                    conn, _ = server.accept()
                                except TimeoutError:
                                    continue
                                with conn:
                                    conn.settimeout(2)
                                    message = conn.recv(164, socket.MSG_WAITALL)
                                    self.assertEqual(len(message), 164)
                                    self.assertEqual(int.from_bytes(message[:4], "little"), 1)
                                    key = message[4:36].split(b"\0", 1)[0].decode("ascii")
                                    value = message[36:].split(b"\0", 1)[0].decode("ascii")
                                    self.assertEqual(key, retry_property)
                                    self.assertIn(value, ("", "q12"))
                                    writes.append(value)
                                    if value == "":
                                        cpretry.write_text("", encoding="ascii")
                                    elif answer != "stale_done":
                                        cpretry.write_text("q12", encoding="ascii")
                                        if answer in ("done", "delayed", "busy", "done_without_guard_clear"):
                                            cpretry.write_text("busy", encoding="ascii")
                                        if answer == "delayed":
                                            delayed_at = time.monotonic() + 0.4
                                        elif answer in ("done", "done_without_guard_clear"):
                                            if answer == "done":
                                                (props / guard_property).write_text("0", encoding="ascii")
                                            cpretry.write_text("done", encoding="ascii")
                            stdout, stderr = proc.communicate(timeout=15)
                        finally:
                            if proc.poll() is None:
                                proc.kill()
                self.assertEqual(proc.returncode == 0, accepted, f"writes={writes!r}\n{stdout}\n{stderr}")
                self.assertEqual(writes, ["", "q12"] if mode == "guarded" and answer != "write_error" else [])
                if accepted:
                    self.assertIn("테마 보호를 해제했습니다.", stdout)
                else:
                    self.assertIn("거부:", stdout)

    def test_native_climate_theme_pair(self) -> None:
        if self._delegate_if_windows("test_native_climate_theme_pair"):
            return
        from tests.core.carplay_host_fixture import compile_host

        with tempfile.TemporaryDirectory(prefix="cp-pair-") as td:
            for name in ("cp_pair_native", "cp_appearance_native"):
                work = Path(td) / name
                work.mkdir()
                target = work / "test"
                compile_host(REPO / "tests" / "climate" / (name + ".c"), target)
                subprocess.run([str(target)], cwd=work, check=True)

    def test_receiver_dhcp_and_timeout_form_one_redacted_event_window(self) -> None:
        if self._delegate_if_windows("test_receiver_dhcp_and_timeout_form_one_redacted_event_window"):
            return
        dcore = _linux_dcore()
        mod_src = LOGD_MOD_RS.read_text(encoding="utf-8")
        spec_block = mod_src.split("pub const BASIC_TAG_SPEC:", 1)[1].split("];", 1)[0]
        basic_tags = dict(re.findall(r'\("([^"]+)",\s*(\d+)\)', spec_block))
        for tag in ("TccCarPlay", "hostapd", "dnsmasq"):
            self.assertEqual(basic_tags.get(tag), "4", f"{tag} missing or wrong priority in BASIC_TAG_SPEC")
        start = "[ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = false"
        ack = "DHCPACK(wlan0) 192.0.2.56 02:00:00:00:00:56 SYNTHETIC-PEER"
        feed = [
            (0, "dnsmasq", ack),
            (1, "CarPlay_", start),
            (1, "TccCarPlay", "[AirPlay] Registering Bonjour _airplay._tcp. port 7000"),
            (1, "TccCarPlay", "[AirPlay] AirPlay servers started"),
            (1, "TccCarPlay", "[CarPlayControl] CarPlayControlClientStart: 0/0x0 "),
            (1, "TccCarPlay", "[AirPlay] Registering Bonjour _airplay._tcp. port SYNTHETIC-PEER"),
            (2, "hostapd", "wlan0: AP-STA-CONNECTED 02:00:00:00:00:56"),
            (2, "dnsmasq", ack),
            (7, "CarPlay_", "[ DipoService ] displayConnectionError() mConnectionErrorCnt:1"),
            (8, "dnsmasq", ack),
            (9, "CarPlay_", start),
            (40, "dnsmasq", ack),
            (41, "CarPlay_", start),
            (42, "CarPlayService", "[ CarPlayService ] onSessionStarted() : transportType(1)"),
            (43, "dnsmasq", ack),
        ]
        lines = "".join(f"11-30 12:00:{sec:02d}.000 101 102 I {tag}: {msg}\n"
                        for sec, tag, msg in feed)
        with tempfile.TemporaryDirectory(prefix="dp-cpnet-") as tmp:
            subprocess.run([str(dcore), "logd", "basic", tmp], input=lines,
                           capture_output=True, text=True, timeout=30, check=True)
            events = (Path(tmp) / "events.txt").read_text(encoding="utf-8")
        self.assertEqual(re.findall(r"cpnet v=1 seq=(\d+) stage=(\d+)", events),
                         [("1", str(stage)) for stage in (1, 2, 3, 4, 6, 7, 12)] + [("2", "1"), ("3", "1")])
        self.assertRegex(events, r"stage=12 port=7000 tables=[0-3] tcp=\d+")
        self.assertIn("systemevent v=1 domain=2 event=4", events)
        for secret in ("SYNTHETIC-PEER", "192.0.2.56", "02:00:00:00:00:56"):
            self.assertNotIn(secret, events)

    def test_midnight_handshake_and_dhcp_burst(self) -> None:
        if self._delegate_if_windows("test_midnight_handshake_and_dhcp_burst"):
            return
        dcore = _linux_dcore()
        start = "CarPlay_: [ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = false"
        bonjour = "TccCarPlay: [AirPlay] Registering Bonjour _airplay._tcp. port 7000"
        dhcp = "dnsmasq: DHCPACK(wlan0) 192.0.2.56 SYNTHETIC-PEER"
        accepted = "TccCarPlay: [HTTPServer] Accepted connection from SYNTHETIC-PEER"
        verify = "TccCarPlay: [AirPlay] Control pair-verify SYNTHETIC-PEER"
        timeout = "CarPlay_: [ DipoService ] displayConnectionError() mConnectionErrorCnt:1"
        feed = [("12-31 23:59:54", start), ("12-31 23:59:54", bonjour)]
        feed.extend([("12-31 23:59:55", dhcp)] * 8)
        feed.extend([
            ("01-01 00:00:01", accepted), ("01-01 00:00:02", verify),
            ("01-01 00:00:24", timeout), ("01-01 23:59:54", start),
            ("01-03 00:00:01", accepted), ("01-02 00:00:25", verify),
        ])
        lines = "".join(f"{stamp}.000 101 102 I {message}\n" for stamp, message in feed)
        with tempfile.TemporaryDirectory(prefix="dp-cpnet-") as tmp:
            subprocess.run([str(dcore), "logd", "basic", tmp],
                           input=lines, capture_output=True, text=True, timeout=30, check=True)
            events = (Path(tmp) / "events.txt").read_text(encoding="utf-8")
        rows = re.findall(r"cpnet v=1 seq=(\d+) stage=(\d+) port=\d+ tables=(\d+)", events)
        self.assertEqual([int(stage) for _, stage, _ in rows], [1, 2] + [7] * 8 + [17, 18, 12, 1])
        # Only the first ACK takes a snapshot. Later handshake and timeout stages keep theirs.
        table_mask = rows[1][2]
        self.assertEqual([tables for _, stage, tables in rows if stage == "7"], [table_mask] + ["0"] * 7)
        self.assertEqual([tables for _, stage, tables in rows if stage in {"17", "18", "12"}], [table_mask] * 3)
        self.assertNotIn("SYNTHETIC-PEER", events)

    def test_two_local_attempts_and_unattributed_fallback(self) -> None:
        if self._delegate_if_windows("test_two_local_attempts_and_unattributed_fallback"):
            return
        dcore = _linux_dcore()
        start = "I CarPlay_: [ DipoService ] startCarPlaySession() : isCpPhoneBtAudioPlaying = false"
        timeout = "I CarPlay_: [ DipoService ] displayConnectionError() mConnectionErrorCnt:1"
        def request(tx, ev=0):
            return f"I DanpungPPOwner: cpreq v=1 seq=1 ev={ev} n=0 rec=1 rx={tx} tx={tx} last={int(tx>0)}"
        frame = ("I DanpungPPOwner: cpframe v=1 tx=0 src=3 mode=2 vendor=1 cfg5703=1 "
                 "channel=0 rf=-1 v4=0 v6=1 port=7000 bytes=192 id=-1")
        feed = [request(0), frame, frame+" PRIVATE-FIELD", start, request(1), timeout, start,
                request(2), "D iAP2: AC : Recv -> StopLocationInformation", timeout, start,
                request(2, 2), "I dnsmasq: DHCPACK(wlan0) PRIVATE-FIELD", timeout,
                start, request(3), request(4), timeout]
        lines = "".join(f"11-30 12:00:{i:02d}.000 101 102 {msg}\n" for i,msg in enumerate(feed))
        with tempfile.TemporaryDirectory(prefix="dp-failure-") as tmp:
            subprocess.run([str(dcore), "logd", "basic", tmp], input=lines,
                           capture_output=True, text=True, check=True, timeout=30)
            events = (Path(tmp) / "events.txt").read_text(encoding="utf-8")
        self.assertEqual(re.findall(r"fail=(\d+) tx=(-?\d+) prev=(\d+)", events),
                         [("1", "1", "0"), ("5", "2", "1"), ("3", "0", "5"), ("1", "-1", "5")])
        self.assertEqual(events.count("cpframe v=1"), 1)
        self.assertNotIn("PRIVATE-FIELD", events)

    def test_detailfilter_redacts_wifi_credentials_with_stock_separators(self) -> None:
        if self._delegate_if_windows("test_detailfilter_redacts_wifi_credentials_with_stock_separators"):
            return
        tools_dir = str(REPO / "tools")
        if tools_dir not in sys.path:
            sys.path.insert(0, tools_dir)
        import package_format

        mksh = _find_mksh()
        package_format.check_livepatch_scripts(
            {"dp-manager/logd.sh": LOGD_SH.read_bytes()},
            [],
            mksh=Path(mksh) if mksh else None,
        )
        dcore = _linux_dcore()
        messages = [
            "get wifiMacAddress [02 00 00 00 00 56]",
            "callback [02 00 00 00 00 56]",
            "doSendAccessoryConfigurationInformation() ssid : SYNTHETIC-PEER",
            "BSSID\t:\t02:00:00:00:00:56",
            "psk : SYNTHETIC-KEY",
            "WiFi accessory configuration sent",
        ]
        lines = "".join(f"11-30 10:41:18.00{i} 101 102 I Iap2Service: {msg}\n"
                        for i, msg in enumerate(messages))
        with tempfile.TemporaryDirectory(prefix="dp-detailfilter-") as tmp:
            subprocess.run([str(dcore), "logd", "detail", tmp], input=lines, capture_output=True,
                           text=True, timeout=30, check=True)
            detail = (Path(tmp) / "detail.txt").read_text(encoding="utf-8")
        self.assertEqual(detail.count("<WITHHELD>"), len(messages) - 1)
        self.assertIn(messages[-1], detail)
        for secret in ("02 00 00 00 00 56", "02:00:00:00:00:56", "SYNTHETIC-PEER", "SYNTHETIC-KEY"):
            self.assertNotIn(secret, detail)

    def test_java_start_session_and_pre_setup_guard(self) -> None:
        # The worker creates owner-only files and replaces them by POSIX rename.
        if not test_kit.recording() and self._delegate_if_windows("test_java_start_session_and_pre_setup_guard"):
            return
        with tempfile.TemporaryDirectory(prefix="dp-cp-guard-") as td:
            root = Path(td)
            src_dir = root / "src"
            cls_dir = root / "cls"
            work_dir = root / "work"
            src_dir.mkdir()
            cls_dir.mkdir()
            work_dir.mkdir()

            for rel, code in STUBS.items():
                p = src_dir / rel
                p.parent.mkdir(parents=True, exist_ok=True)
                p.write_text(code, encoding="utf-8", newline="\n")

            runner = src_dir / "kr" / "danpung" / "cpc" / "BootstrapGuardTestRunner.java"
            runner.write_text(HARNESS_JAVA, encoding="utf-8", newline="\n")

            sources = [str(p) for p in src_dir.rglob("*.java")]
            for name in ("StartSession.java", "DanpungTheme.java", "CpLayoutDiag.java"):
                sources.append(str(CPTHEME_JAVA / name))
            sources.append(str(CPTHEME_TEST))
            from tools.build import ensure_wireless_host, javac, jdk
            ensure_wireless_host()
            sources.append(str(WIRELESS_JAVA))
            sources.append(str(REPO/"src/kr-lanes/NativeFiles.java"))

            java = jdk("java")
            cp = javac(
                ["-encoding", "UTF-8", "-d", str(cls_dir), *sources],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(cp.returncode, 0, f"javac failed:\n{cp.stdout}\n{cp.stderr}")

            # 1. Existing CpLayoutDiagGuardTest 6/6 regression scenarios
            r1 = subprocess.run(
                [java, "-cp", str(cls_dir), "kr.danpung.cpc.CpLayoutDiagGuardTest"],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(r1.returncode, 0, f"CpLayoutDiagGuardTest failed:\n{r1.stdout}\n{r1.stderr}")
            self.assertIn("ALL CHECKS PASSED", r1.stdout)

            # 2. Full StartSession + Pre-SETUP guard test matrix
            power = work_dir / "power"
            power.mkdir()
            r2 = subprocess.run(
                [java, "-cp", str(cls_dir), "kr.danpung.cpc.BootstrapGuardTestRunner", str(work_dir)],
                env=dict(os.environ, DANPUNG_HUB_HOST_MOCK=str(power)),
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(r2.returncode, 0, f"BootstrapGuardTestRunner failed:\n{r2.stdout}\n{r2.stderr}")
            self.assertIn("ALL CHECKS PASSED", r2.stdout)

    def test_zero_0x7f_magic_and_lf_hygiene(self) -> None:
        for removed in ("detailfilter.sh", "logfilter.sh"):
            self.assertFalse((DP_MANAGER / removed).exists(), f"Retired helper script still present: {removed}")
        rx = re.compile(r"\b0x7f[0-9a-fA-F]{6}\b")
        targets = [
            CPTHEME_JAVA / "StartSession.java",
            CPTHEME_JAVA / "DanpungTheme.java",
            CPTHEME_JAVA / "CpLayoutDiag.java",
            REPO / "src" / "kr-projection-owner" / "DanpungProjectionOwner.java",
            CONTROL_SH,
            LOGD_SH,
        ]
        for path in targets:
            raw = path.read_bytes()
            self.assertNotIn(b"\r\n", raw, f"CRLF found in {path}")
            self.assertFalse(raw.startswith(b"\xef\xbb\xbf"), f"UTF-8 BOM found in {path}")
            text = raw.decode("utf-8")
            if path.suffix == ".java":
                self.assertIsNone(rx.search(text), f"Forbidden 0x7f...... literal in {path}")

    def test_detailfilter_static_and_mksh_spp_drop(self) -> None:
        if self._delegate_if_windows("test_detailfilter_static_and_mksh_spp_drop"):
            return
        tools_dir = str(REPO / "tools")
        if tools_dir not in sys.path:
            sys.path.insert(0, tools_dir)
        import package_format

        mksh = _find_mksh()
        # Enforce full LivePatch KitKat mksh script rules on the logd.sh trampoline (LF, no heredocs, no banned cmds, no /system writes)
        package_format.check_livepatch_scripts(
            {"dp-manager/logd.sh": LOGD_SH.read_bytes()},
            [],
            mksh=Path(mksh) if mksh else None,
        )
        if mksh:
            syn = subprocess.run([mksh, "-n", str(LOGD_SH)], capture_output=True, text=True, check=False)
            self.assertEqual(syn.returncode, 0, f"mksh -n failed:\n{syn.stderr}")

        detail_rs = LOGD_DETAIL_RS.read_text(encoding="utf-8")
        self.assertIn("HfDeviceBTCMSppApi", detail_rs, "HfDeviceBTCMSppApi drop rule missing in detail.rs")
        self.assertIn("Valid byte:", detail_rs, "SPP Valid byte drop rule missing in detail.rs")

        dcore = _linux_dcore()
        with tempfile.TemporaryDirectory(prefix="dp-detailfilter-") as td:
            out_dir = Path(td)
            feed_lines: list[str] = []
            # Feed 5,000 SPP Valid byte dumps within a SINGLE second, interleaved with CarPlay_/DipoService/openSpp lines.
            for i in range(5000):
                feed_lines.append(
                    f"11-30 10:41:18.{i % 1000:03d}  1829  1846 D HfDeviceBTCMSppApi: Valid byte: [B@4206f730"
                )
                if i == 0:
                    feed_lines.append("11-30 10:41:18.001  1829  1846 D HfDeviceBTCMSppApi: openSpp start")
                elif i == 2500:
                    feed_lines.append("11-30 10:41:18.500  2048  2050 D CarPlay_: setInitialModeScreen() called")
                elif i == 4999:
                    feed_lines.append("11-30 10:41:18.999  2048  2050 D DipoService: updateInitAppState() done")
            feed = "\n".join(feed_lines) + "\n"

            run = subprocess.run(
                [str(dcore), "logd", "detail", str(out_dir)],
                input=feed,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(run.returncode, 0, f"DCore logd detail failed:\n{run.stdout}\n{run.stderr}")
            detail = (out_dir / "detail.txt").read_text(encoding="utf-8")
            stats = (out_dir / "detail.stats").read_text(encoding="utf-8")

            self.assertNotIn("Valid byte:", detail, "SPP Valid byte lines must never be stored")
            self.assertIn("HfDeviceBTCMSppApi: openSpp start", detail)
            self.assertIn("CarPlay_: setInitialModeScreen() called", detail)
            self.assertIn("DipoService: updateInitAppState() done", detail)
            self.assertIn("rate_dropped=0", stats, f"SPP flood starved rate bucket!\n{stats}")
            self.assertIn("dump_dropped=5000", stats, f"Expected dump_dropped=5000:\n{stats}")


if __name__ == "__main__":
    unittest.main()
