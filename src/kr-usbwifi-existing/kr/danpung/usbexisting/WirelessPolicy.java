// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung.usbexisting;

import java.io.File;
import java.io.FileDescriptor;
import java.lang.reflect.Method;

/** Shared PP, GPM, DiPO and iAP2 JNI boundary. Only bounded primitive snapshots cross it. */
public final class WirelessPolicy {
    private WirelessPolicy() {}

    // KitKat's hidden Android properties are shared by the in-process
    // adapters. Cache only the accessors, never a value, service or lease.
    private static volatile Method reader, writer;

    static String property(String key, String missing) throws Exception {
        Method m = reader;
        if (m == null) reader = m = Class.forName("android.os.SystemProperties")
                .getMethod("get", String.class, String.class);
        return (String)m.invoke(null, key, missing);
    }

    static String property(String key) throws Exception { return property(key, ""); }

    static void putProperty(String key, String value) throws Exception {
        Method m = writer;
        if (m == null) writer = m = Class.forName("android.os.SystemProperties")
                .getMethod("set", String.class, String.class);
        m.invoke(null, key, value);
    }

    private static final String CONTROL = "/data/nemesis/danpung-control/";
    private static final int ABI = 0x445704;
    private static volatile boolean ready;
    private static volatile long checkedAt;
    private static boolean loaded, broken;

    // Numeric only, under this class monitor. Rust owns all 14 receipts,
    // change detection, restart epochs, role retirement and rate limits.
    private static final int[] receipts = new int[14 * 7];

    public static synchronized boolean needsResync(int source) {
        return evaluate(540, source, 0, 0, receipts, 0, 0) == 1;
    }

    public static synchronized void publish(int source, long gen, int flags) {
        evaluate(541, source, flags, 0, receipts, gen, 0);
    }

    /** Selection and two availability masks only. Never send temperatures or seat levels. */
    public static synchronized void buttons(int source, int flags, int first, int latest) {
        try { evaluate(542, source, flags, first, receipts, latest, System.nanoTime()); }
        catch (Throwable unavailable) { }
    }

    // Diagnostic roles 11/12. 1 SPP, 2 same phone, 3 disabled, 4 call, 5 rear
    // camera, 6 power/display, 7 voice, 8 hold, 9 request, 10 foreground,
    // 11 explicit stop, 12 request failed, 13 waiting. No command comes back.
    public static synchronized void trace(int source, long gen, int flags) {
        try { evaluate(543, source, flags, 0, receipts, gen, 0); }
        catch (Throwable unavailable) { /* Observation cannot block projection. */ }
    }

    /** A veto only. Existing owner checks still govern every Android action. */
    public static boolean permitsAuto(int protocol) {
        return available() && nativeDecide(61, protocol, 0, 0, 0, 0L, 0L) == 1;
    }

    public static boolean permitsAuto(int protocol, int cycle) {
        return decide(61, protocol, cycle, 1, 0, 0L, 0L) == 1;
    }

    /** Opaque across processes. A negative cycle forbids new deferred work. */
    public static int powerCycle() {
        int cycle = decide(63, 0, 0, 0, 0, 0L, 0L);
        return cycle == -1 ? 0 : cycle;
    }

    /** Missing observations never exempt a real connection failure. */
    public static boolean powerInterrupted(int cycle) {
        return decide(64, cycle, 0, 0, 0, 0L, 0L) == 1;
    }

    private static native int nativeDecide(int op, int a, int b, int c, int d, long x, long y);

    private static native long nativeEvaluate(int op, int a, int b, int c, int[] words, long x, long y);

    // Packet kinds have a fixed schema per source. The provider never places
    // the passphrase in one of these buffers. Records are never sent to a socket.
    private static native byte[] nativePacket(int op, int a, int b, int c, byte[] data);

    public static byte[] packet(int op, int a, int b, int c, byte[] data) {
        return data != null && data.length <= 8192 && available() ? nativePacket(op,a,b,c,data) : null;
    }

    private static native byte[] nativeFields(int op, int a, int b, int c, char[] values);

    public static java.nio.ByteBuffer fields(int op, int a, int b, int c, String... values) {
        if (values == null || values.length > 512 || !available()) return null;
        int units = values.length;
        for (String s : values) if (s != null) {
            if (s.length() > 8192 - units) return null;
            units += s.length();
        }
        char[] words = new char[units];
        int at = 0;
        // One immutable String per copy. A caller-owned list can change
        // between passes, so check its actual bounds again.
        for (String s : values) {
            int length = s == null ? 0 : s.length();
            if (length >= units - at) return null;
            words[at++] = (char)(s == null ? -1 : length);
            if (length > 0) {
                s.getChars(0, length, words, at);
                at += length;
            }
        }
        if (at != units) return null;
        byte[] reply = nativeFields(op, a, b, c, words);
        return reply == null ? null : java.nio.ByteBuffer.wrap(reply);
    }

    public static String field(java.nio.ByteBuffer reply) {
        int n = reply.getShort() & 65535;
        if (n == 65535) return null;
        String text = new String(reply.array(), reply.position(), n, java.nio.charset.Charset.forName("UTF-8"));
        reply.position(reply.position() + n);
        return text;
    }

    public static long evaluate(int op, int a, int b, int c, int[] words, long x, long y) {
        return available() ? nativeEvaluate(op, a, b, c, words, x, y) : -1;
    }

    // 40: session reply, 41: gate, 42: counters, 43: setup, 44: publisher PID, 870: publisher cmdline.
    // Both processes pass a bounded snapshot. Rust validates the complete
    // record using the same parser as the CarPlay sender.
    public static long themeRecord(int op, byte[] bytes, int mode, long seconds) {
        if ((op != 870 && (op < 40 || op > 44)) || bytes == null || bytes.length == 0 || bytes.length > 512) return -1;
        int[] words = new int[(bytes.length + 3) >>> 2];
        try {
            for (int i = 0; i < bytes.length; i++)
                words[i >>> 2] |= (bytes[i] & 255) << ((i & 3) << 3);
            return evaluate(op, bytes.length, mode, 0, words, seconds, 0);
        } finally {
            java.util.Arrays.fill(words, 0);
        }
    }

    /** OEM WifiConfiguration reflection shared by the iAP2 and DiPO adapters.
     * Credential strings stay local. Only field presence and mode go to Rust. */
    public static String[] builtInCredentials(Object wifi, Object config, String authOverride,
                                               String factorySsid, String factoryPsk, int[] facts) {
        if (config == null) return null;
        String[] normal = { unquote(field(config, "SSID")), unquote(field(config, "preSharedKey")) };
        String connSsid = field(config, "ConnectivitySSID"), connPsk = field(config, "ConnectivityPSK");
        boolean hasMode = hasField(config, "apMode"), hasVendor = hasField(config, "vendorSpecific");
        int mode = hasMode ? intField(config, "apMode") : liveWifiApMode(wifi);
        boolean vendor = rawField(config, "vendorSpecific") != null;
        boolean havePair = connSsid != null && connPsk != null;
        int flags = (nonempty(authOverride) ? 1 : 0)
                | (nonempty(factorySsid) && nonempty(factoryPsk) ? 2 : 0)
                | (hasMode ? 4 : 0) | (hasVendor ? 8 : 0) | (vendor ? 16 : 0) | (havePair ? 32 : 0);
        String[] chosen;
        switch ((int)evaluate(906,flags,mode,0,facts,0,0)) {
            case 1: chosen = normal; break;
            case 2: chosen = new String[]{factorySsid, factoryPsk}; break;
            case 3: chosen = new String[]{connSsid,connPsk}; break;
            default: return null;
        }
        // V039 OnSendWifiInformation advertises the connectivity pair from its configuration.
        // This compares the same fields now, not a capture of the transmitted 0x5703.
        if (havePair)
            facts[3] = connSsid.equals(chosen[0]) && connPsk.equals(chosen[1]) ? 1 : 0;
        return chosen;
    }

    private static boolean nonempty(String value) { return value != null && !value.isEmpty(); }

    public static int configuredChannel(Object config, String override) {
        int band = (intField(config,"apMode") == 2 ? 1 : 0)
                | (Boolean.TRUE.equals(rawField(config,"is24GHzBand")) ? 2 : 0);
        java.nio.ByteBuffer reply = fields(445,band, intField(config,"channel24GHzBand"),
                intField(config,hasField(config,"channel") ? "channel" : "apChannel"), override);
        if (reply == null) throw new NumberFormatException("invalid AP channel");
        int channel = reply.getInt();
        if (channel < 0) throw new IllegalArgumentException("invalid AP channel");
        return channel;
    }

    public static int liveWifiApMode(Object wifi) {
        if (wifi == null) return -1;
        try {
            Object value = wifi.getClass().getMethod("getWifiApMode").invoke(wifi);
            return value instanceof Integer ? ((Integer) value).intValue() : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static boolean hasField(Object target, String name) {
        try {
            target.getClass().getField(name);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static Object rawField(Object target, String name) {
        try {
            return target.getClass().getField(name).get(target);
        } catch (Exception e) {
            return null;
        }
    }

    public static int intField(Object target, String name) {
        try {
            return target.getClass().getField(name).getInt(target);
        } catch (Exception e) { return 0; }
    }

    public static String field(Object config, String name) {
        Object value = rawField(config, name);
        return value instanceof String && !((String)value).isEmpty() ? (String)value : null;
    }

    private static String unquote(String value) {
        return value != null && value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")
            ? value.substring(1, value.length() - 1) : value;
    }

    private static synchronized boolean refresh(long now) {
        if (broken) return false;
        try {
            boolean device = "Dalvik".equals(System.getProperty("java.vm.name"));
            if (device && (new File(CONTROL + "D.off").isFile()
                    || new File(CONTROL + "D.off.safemode").isFile())) {
                ready = false;
            } else {
                if (!loaded) {
                    if (device) System.load("/system/lib/libDWireless.so");
                    else System.loadLibrary("DWireless");
                    if (nativeDecide(0, 0, 0, 0, 0, 0L, 0L) != ABI) throw new UnsatisfiedLinkError();
                    loaded = true;
                }
                ready = true;
            }
        } catch (LinkageError unavailable) {
            ready = false;
            broken = true;
        } catch (SecurityException denied) {
            ready = false;
        }
        checkedAt = now;
        return ready;
    }

    public static boolean available() {
        long now = System.nanoTime();
        long checked = checkedAt;
        if (checked != 0 && now >= checked && now - checked < 1000000000L) return ready;
        return refresh(now);
    }

    /**
     * KitKat LocalSocketImpl.accept may drop the descriptor without closing it.
     * Both provider and clients capture it before close(). A working close
     * leaves it invalid and never enters these platform-specific calls.
     */
    public static void finishSocketClose(FileDescriptor fd) {
        if (fd == null || !fd.valid()) return;
        try {
            Class.forName("libcore.io.IoUtils").getMethod("closeQuietly", FileDescriptor.class).invoke(null, fd);
        } catch (Throwable unavailable) { }
        if (!fd.valid()) return;
        try {
            Object os = Class.forName("libcore.io.Libcore").getField("os").get(null);
            Class.forName("libcore.io.Os").getMethod("close", FileDescriptor.class).invoke(os, fd);
        } catch (Throwable unavailable) { }
        if (!fd.valid()) return;
        try {
            Class.forName("android.system.Os").getMethod("close", FileDescriptor.class).invoke(null, fd);
        } catch (Throwable unavailable) { }
    }

    /** Keep the credential in this VM. The policy sees two scalar facts. */
    public static boolean passphrase(String value) {
        if (value == null) return false;
        boolean printable = true;
        for (int i = 0; i < value.length(); ++i) {
            char c = value.charAt(i);
            if (c < 32 || c > 126) { printable = false; break; }
        }
        return decide(550, value.length(), printable ? 1 : 0, 0, 0, 0, 0) == 1;
    }

    public static boolean networkName(String name, int security) {
        if (name == null) return false;
        try {
            // DataInput.readUTF accepts unpaired UTF-16 units. Encoding them
            // with replacement could select a different network.
            int bytes = java.nio.charset.Charset.forName("UTF-8").newEncoder()
                    .encode(java.nio.CharBuffer.wrap(name)).remaining();
            boolean text = true;
            for (int i = 0; i < name.length(); ++i) {
                char c = name.charAt(i);
                if (c < 32 || c == 127) { text = false; break; }
            }
            return decide(551, bytes, text ? 1 : 0, security, 0, 0, 0) == 1;
        } catch (java.nio.charset.CharacterCodingException malformed) { return false; }
    }

    public static int bounded(long value, int lo, int hi) {
        return decide(662,lo,hi,0,0,value,0);
    }

    public static int nextSequence(long value, int limit) {
        return decide(663,limit,0,0,0,value,0);
    }

    public static int autoOption(String property) {
        int length = property == null ? -1 : property.length();
        return decide(664,length,length > 0 ? property.charAt(0) : 0,0,0,0,0);
    }

    /** Read VideoSetup once per sample. Only Rust decides whether to query illumination. */
    public static int[] videoSetup(int[] sample) {
        int[] values = {-1,-1,-1};
        try {
            if (sample != null) {
                if (sample.length != 3) return values;
                int[] copy = sample.clone();
                return evaluate(462,1,0,0,copy,0,0) == 1 ? copy : values;
            }
            String name = (String)Class.forName("com.hkmc.Service").getField("VIDEOSETUP_SERVICE").get(null);
            Object binder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, name);
            if (binder == null) return values;
            Class<?> api = Class.forName("com.hkmc.setup.IVideoSetupService");
            Object service = Class.forName("com.hkmc.setup.IVideoSetupService$Stub")
                    .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            values[1] = (Integer)api.getMethod("getDim").invoke(service);
            long plan = evaluate(462,0,0,0,values,0,0);
            if (plan == 2) {
                values[2] = Boolean.TRUE.equals(api.getMethod("getIlluminateStatus").invoke(service)) ? 1 : 0;
                plan = evaluate(462,0,0,0,values,0,0);
            }
            if (plan == 1) return values;
        } catch (Throwable unavailable) {}
        return new int[]{-1,-1,-1};
    }

    // Keep the peer itself and normalized text inside the Android process.
    public static String peerKey(String value, int role) {
        if (value == null || value.length() > 17) return null;
        int colon = 0, dash = 0, hex = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ':') colon |= 1 << i;
            else if (c == '-') dash |= 1 << i;
            else if (c < 128 && Character.digit(c, 16) >= 0) hex |= 1 << i;
        }
        String digits = value.replace(":", "").replace("-", "");
        int reserved = bits("000000000000".equals(digits), "FFFFFFFFFFFF".equalsIgnoreCase(digits),
                "020000000000".equals(digits));
        return decide(797,value.length(),colon,dash,hex,reserved,role)==1 ? digits : null;
    }

    /** Bit i carries the local comparison at position i. No Android object crosses JNI. */
    // Common JNI argument widths avoid a new boolean[] on every callback.
    public static int bits(boolean a, boolean b) {
        return (a?1:0) | (b?2:0);
    }
    public static int bits(boolean a, boolean b, boolean c) {
        return (a?1:0) | (b?2:0) | (c?4:0);
    }
    public static int bits(boolean a, boolean b, boolean c, boolean d) {
        return (a?1:0) | (b?2:0) | (c?4:0) | (d?8:0);
    }
    public static int bits(boolean a, boolean b, boolean c, boolean d, boolean e) {
        return bits(a,b,c,d) | (e?16:0);
    }
    public static int bits(boolean a, boolean b, boolean c, boolean d, boolean e, boolean f) {
        return bits(a,b,c,d) | (bits(e,f)<<4);
    }
    public static int bits(boolean a, boolean b, boolean c, boolean d, boolean e, boolean f, boolean g) {
        return bits(a,b,c,d) | (bits(e,f,g)<<4);
    }
    public static int bits(boolean a, boolean b, boolean c, boolean d, boolean e, boolean f, boolean g, boolean h) {
        return bits(a,b,c,d) | (bits(e,f,g,h)<<4);
    }

    public static int bits(boolean... flags) {
        if (flags.length > 31) return -1;
        int value = 0;
        for (int i = 0; i < flags.length; i++) if (flags[i]) value |= 1 << i;
        return value;
    }

    // The native numeric formatters cannot call Java. Reuse only this
    // thread's space and leave no payload there between invocations.
    private static volatile ThreadLocal<int[]> lines;

    // The tbt and pattern processes never format these records. Keeping
    // allocation out of <clinit> lets the component compiler omit it there.
    private static synchronized ThreadLocal<int[]> lineBuffers() {
        if (lines == null) lines = new ThreadLocal<int[]>();
        return lines;
    }

    private static String renderNumeric(int[] sequence, int topic, int[] fields) {
        if (fields == null || fields.length > 256 || !available()) return null;
        ThreadLocal<int[]> buffers = lines;
        if (buffers == null) buffers = lineBuffers();
        int[] row = buffers.get();
        if (row == null) buffers.set(row = new int[256]);
        try {
            System.arraycopy(fields, 0, row, 0, fields.length);
            int offset = sequence == null ? fields.length : 1;
            int n = (int)nativeEvaluate(sequence == null ? 60 : 55, topic, fields.length, 0, row,
                    sequence == null ? 0 : sequence[0], 0);
            if (n <= 0 || n > row.length - offset) return null;
            String text = new String(row, offset, n);
            if (sequence != null) sequence[0] = row[0];
            return text;
        } finally {
            java.util.Arrays.fill(row, 0);
        }
    }

    /** The VM owns the sequence cell. Only Rust accepts fields and formats a record. */
    public static String cpObservation(int[] sequence,int stage,int[] fields) {
        if (sequence == null || sequence.length != 1) return null;
        synchronized (sequence) { return renderNumeric(sequence,stage,fields); }
    }

    public static String line(int topic, int... fields) {
        return renderNumeric(null,topic,fields);
    }

    static int mapAction(int op, int a, int b, int c, int d, long t, long u) {
        if (op < 300 || op > 349) return 0;
        int action = decide(op, a, b, c, d, t, u);
        return action < 0 ? 0 : action;
    }

    /** -1 means no action has been authorized. A missing library cannot initiate a new connection. */
    // Keep the native dispatch table and loader check unique. The shorter
    // forms let Dalvik pass scalar-only calls in up to five register words.
    public static int decide(int op, int a) {
        return decide(op,a,0,0,0,0,0);
    }
    public static int decide(int op, int a, int b) {
        return decide(op,a,b,0,0,0,0);
    }
    public static int decide(int op, int a, int b, int c) {
        return decide(op,a,b,c,0,0,0);
    }
    public static int decide(int op, int a, int b, int c, int d) {
        return decide(op,a,b,c,d,0,0);
    }

    public static int decide(int op, int a, int b, int c, int d, long x, long y) {
        if (!available()) return -1;
        return nativeDecide(op, a, b, c, d, x, y);
    }
}
