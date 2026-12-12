// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure read-only OEM vehicle telemetry provider for CarPlay CAF VehicleState.
 * Zero write transactions and zero exceptions propagated; unmeasured values leave characteristics absent so
 * VehicleState answers NO_VALUE (-6727). 0.9.7-r4: the retired cp_vehicle switch no longer hides telemetry.
 */
final class CpVehicleTelemetry {
    static final long TELEMETRY_SUMMARY = 1308L;
    static final long FUEL_LEVEL = 1538L;
    static final long FUEL_RANGE_KM = 1541L, FUEL_RANGE_MILES = 1542L, FUEL_RANGE_HIDDEN = 1543L;
    static final long REMAINING_RANGE_KM = 1794L, REMAINING_RANGE_MILES = 1795L, REMAINING_RANGE_HIDDEN = 1796L;
    static final long SYSTEM_VOLUME = 2306L, SYSTEM_MUTE = 2309L, MEDIA_VOLUME = 2317L;

    static final int UNSET = -1;
    static final long DCORE_MAX_AGE_MS = 5000L;
    static final long HSCAN_CACHE_MS = 5000L;
    private static final double KM_PER_MILE = 1.609344;
    private static final String HSCAN_CLASS = "com.hkmc.telematics.hscan.tm_interface.TM_HSCANAdapter";
    private static final String HSCAN_JAR = "/system/framework/com.hkmc.ext.hcan.jar";
    private static final int[] SYSTEM_STREAMS = { 1, 11, 3 };
    private static final int STREAM_MUSIC = 3;

    /** Telemetry characteristics removed from VehicleState.values whenever unmeasured. */
    static final Set<Long> TELEMETRY_IIDS = Collections.unmodifiableSet(new LinkedHashSet<Long>(Arrays.asList(
            TELEMETRY_SUMMARY, FUEL_LEVEL, FUEL_RANGE_KM, FUEL_RANGE_MILES,
            REMAINING_RANGE_KM, REMAINING_RANGE_MILES, SYSTEM_VOLUME, SYSTEM_MUTE, MEDIA_VOLUME)));

    interface Source {
        Readings read();
    }

    static final class Readings {
        static final Readings EMPTY = new Readings();

        final int ambientHalfC;
        final int evSocPercent;
        final int evRangeKm;
        final int systemVolumePct;
        final int mediaVolumePct;
        final Boolean systemMuted;

        Readings() {
            this.ambientHalfC = AaClimateMap.AMBIENT_UNKNOWN;
            this.evSocPercent = UNSET;
            this.evRangeKm = UNSET;
            this.systemVolumePct = UNSET;
            this.mediaVolumePct = UNSET;
            this.systemMuted = null;
        }

        Readings(int ambientHalfC, int evSocPercent, int evRangeKm,
                 int systemVolumePct, int mediaVolumePct, boolean systemMuted) {
            this.ambientHalfC = ambientHalfC;
            this.evSocPercent = evSocPercent;
            this.evRangeKm = evRangeKm;
            this.systemVolumePct = systemVolumePct;
            this.mediaVolumePct = mediaVolumePct;
            this.systemMuted = systemVolumePct >= 0 && systemVolumePct <= 100 ? Boolean.valueOf(systemMuted) : null;
        }

        static Readings of(Integer ambientHalfC, Integer evSocPercent, Integer evRangeKm,
                           Integer systemVolumePct, Integer mediaVolumePct, Boolean systemMuted) {
            return new Readings(
                    ambientHalfC == null ? AaClimateMap.AMBIENT_UNKNOWN : ambientHalfC.intValue(),
                    evSocPercent == null ? UNSET : evSocPercent.intValue(),
                    evRangeKm == null ? UNSET : evRangeKm.intValue(),
                    systemVolumePct == null ? UNSET : systemVolumePct.intValue(),
                    mediaVolumePct == null ? UNSET : mediaVolumePct.intValue(),
                    systemMuted, true);
        }

        private Readings(int ambientHalfC, int evSocPercent, int evRangeKm,
                         int systemVolumePct, int mediaVolumePct, Boolean systemMuted, boolean raw) {
            this.ambientHalfC = ambientHalfC;
            this.evSocPercent = evSocPercent;
            this.evRangeKm = evRangeKm;
            this.systemVolumePct = systemVolumePct;
            this.mediaVolumePct = mediaVolumePct;
            this.systemMuted = systemMuted;
        }
    }

    static volatile Source testSource;

    private static final Object HSCAN_LOCK = new Object();
    private static Class<?> cachedHscanClass;
    private static boolean hscanClassProbed;
    private static long lastHscanMonoMs;
    private static boolean hasHscanSample;
    private static int cachedSoc = UNSET;
    private static int cachedRangeKm = UNSET;

    private static volatile Field latestField;
    private static volatile Field snapReceivedField;
    private static volatile Field snapCapsField;
    private static volatile Field snapWordsField;

    private CpVehicleTelemetry() { }

    static void resetForTest() {
        testSource = null;
        synchronized (HSCAN_LOCK) {
            cachedHscanClass = null;
            hscanClassProbed = false;
            lastHscanMonoMs = 0L;
            hasHscanSample = false;
            cachedSoc = UNSET;
            cachedRangeKm = UNSET;
        }
    }

    static Map<Long, Object> collect() {
        try {
            if (!CarPlayPolicy.vehicleTelemetryOn()) return Collections.emptyMap();
            Source injected = testSource;
            Readings r = injected != null ? injected.read() : readProduction();
            if (r == null) return Collections.emptyMap();
            return toValues(r);
        } catch (Throwable ignored) {
            return Collections.emptyMap();
        }
    }

    static Map<Long, Object> toValues(Readings r) {
        if (r == null) return Collections.emptyMap();
        Map<Long, Object> out = new LinkedHashMap<Long, Object>();
        boolean hasAmbient = r.ambientHalfC != AaClimateMap.AMBIENT_UNKNOWN
                && r.ambientHalfC >= -100 && r.ambientHalfC <= 140;
        boolean hasSoc = r.evSocPercent >= 0 && r.evSocPercent <= 100;
        boolean hasRange = r.evRangeKm >= 0 && r.evRangeKm < 2000;
        boolean hasSysVol = r.systemVolumePct >= 0 && r.systemVolumePct <= 100;
        boolean hasMediaVol = r.mediaVolumePct >= 0 && r.mediaVolumePct <= 100;

        if (hasSoc) {
            out.put(FUEL_LEVEL, Long.valueOf(r.evSocPercent));
        }
        if (hasRange) {
            long km = r.evRangeKm;
            long miles = Math.round(km / KM_PER_MILE);
            out.put(FUEL_RANGE_KM, Long.valueOf(km));
            out.put(FUEL_RANGE_MILES, Long.valueOf(miles));
            out.put(REMAINING_RANGE_KM, Long.valueOf(km));
            out.put(REMAINING_RANGE_MILES, Long.valueOf(miles));
        }
        if (hasSysVol) {
            out.put(SYSTEM_VOLUME, Long.valueOf(r.systemVolumePct));
            boolean muted = r.systemMuted != null ? r.systemMuted.booleanValue() : (r.systemVolumePct == 0);
            out.put(SYSTEM_MUTE, Boolean.valueOf(muted));
        }
        if (hasMediaVol) {
            out.put(MEDIA_VOLUME, Long.valueOf(r.mediaVolumePct));
        }

        List<String> summaryParts = new ArrayList<String>(3);
        if (hasAmbient) summaryParts.add("\uc678\uae30 " + formatHalfC(r.ambientHalfC));
        if (hasSoc) summaryParts.add(r.evSocPercent + "%");
        if (hasRange) summaryParts.add(r.evRangeKm + "km");
        if (summaryParts.isEmpty() && (hasMediaVol || hasSysVol)) {
            int vol = hasMediaVol ? r.mediaVolumePct : r.systemVolumePct;
            summaryParts.add("\uc74c\ub7c9 " + vol + "%");
        }
        if (!summaryParts.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < summaryParts.size(); i++) {
                if (i > 0) sb.append(" \u00b7 ");
                sb.append(summaryParts.get(i));
            }
            out.put(TELEMETRY_SUMMARY, sb.toString());
        }
        return out;
    }

    static String formatHalfC(int halfC) {
        String sign = halfC < 0 ? "-" : "";
        int abs = halfC < 0 ? -halfC : halfC;
        return sign + (abs / 2) + "." + ((abs & 1) == 1 ? "5" : "0") + "\u00b0C";
    }

    /** Synchronously updates session.values before readRequest / registerRequest without emitting extra Out frames. */
    static void sync(VehicleState session) {
        if (session == null || session.themeOnly || (!session.live && testSource == null)) return;
        Map<Long, Object> measured = collect();
        synchronized (session) {
            for (Long iid : TELEMETRY_IIDS) {
                if (measured.containsKey(iid)) {
                    session.values.put(iid, measured.get(iid));
                } else {
                    session.values.remove(iid);
                }
            }
            Boolean rangeHidden = measured.containsKey(FUEL_RANGE_KM) ? Boolean.FALSE : Boolean.TRUE;
            session.values.put(FUEL_RANGE_HIDDEN, rangeHidden);
            session.values.put(REMAINING_RANGE_HIDDEN, rangeHidden);
        }
    }

    /** Refreshes telemetry into session and returns any updateNotify frames for followed characteristics. */
    static List<VehicleState.Out> refresh(VehicleState session) {
        if (session == null || session.themeOnly || (!session.live && testSource == null)) {
            return new ArrayList<VehicleState.Out>();
        }
        Map<Long, Object> measured = collect();
        synchronized (session) {
            for (Long iid : TELEMETRY_IIDS) {
                if (!measured.containsKey(iid)) {
                    session.values.remove(iid);
                }
            }
            Boolean rangeHidden = measured.containsKey(FUEL_RANGE_KM) ? Boolean.FALSE : Boolean.TRUE;
            Map<Long, Object> updates = new LinkedHashMap<Long, Object>(measured);
            updates.put(FUEL_RANGE_HIDDEN, rangeHidden);
            updates.put(REMAINING_RANGE_HIDDEN, rangeHidden);
            return session.fromCar(updates);
        }
    }

    private static Readings readProduction() {
        int ambient = readAmbientHalfC();
        int[] ev = readHscanCached();
        int[] audio = readAudioVolumes();
        return new Readings(ambient, ev[0], ev[1], audio[0], audio[1], audio[2] == 1);
    }

    private static int readAmbientHalfC() {
        try {
            DCoreClimateClient client = DanpungClimate.dcore;
            if (client == null) {
                VehicleState.Car c = VsChannel.car;
                if (c instanceof DCoreClimateClient) client = (DCoreClimateClient) c;
            }
            if (client == null) return AaClimateMap.AMBIENT_UNKNOWN;
            Field lf = latestField;
            if (lf == null) {
                lf = DCoreClimateClient.class.getDeclaredField("latest");
                lf.setAccessible(true);
                latestField = lf;
            }
            Object snap = lf.get(client);
            if (snap == null) return AaClimateMap.AMBIENT_UNKNOWN;
            Class<?> sc = snap.getClass();
            Field rf = snapReceivedField;
            if (rf == null) {
                rf = sc.getDeclaredField("received");
                rf.setAccessible(true);
                snapReceivedField = rf;
            }
            Field cf = snapCapsField;
            if (cf == null) {
                cf = sc.getDeclaredField("caps");
                cf.setAccessible(true);
                snapCapsField = cf;
            }
            Field wf = snapWordsField;
            if (wf == null) {
                wf = sc.getDeclaredField("words");
                wf.setAccessible(true);
                snapWordsField = wf;
            }
            long received = rf.getLong(snap);
            long age = System.nanoTime() / 1000000L - received;
            if (age < 0L || age > DCORE_MAX_AGE_MS) return AaClimateMap.AMBIENT_UNKNOWN;
            if (cf.getInt(snap) < 0) return AaClimateMap.AMBIENT_UNKNOWN;
            int[] words = (int[]) wf.get(snap);
            if (words == null || AaClimateMap.step(words) != AaClimateMap.ANSWERED) {
                return AaClimateMap.AMBIENT_UNKNOWN;
            }
            int halfC = words[AaClimateMap.AMBIENT_HALF_C];
            if (halfC != AaClimateMap.AMBIENT_UNKNOWN && halfC >= -100 && halfC <= 140) {
                return halfC;
            }
        } catch (Throwable ignored) {
        }
        return AaClimateMap.AMBIENT_UNKNOWN;
    }

    private static int[] readHscanCached() {
        Object app = DanpungClimate.application;
        if (app == null) return new int[] { UNSET, UNSET };
        long now = System.nanoTime() / 1000000L;
        synchronized (HSCAN_LOCK) {
            if (hasHscanSample && now >= lastHscanMonoMs && now - lastHscanMonoMs <= HSCAN_CACHE_MS) {
                return new int[] { cachedSoc, cachedRangeKm };
            }
            int soc = UNSET;
            int range = UNSET;
            try {
                Class<?> cls = resolveHscanClass(app);
                if (cls != null) {
                    Class<?> contextCls = Class.forName("android.content.Context");
                    Object adapter = cls.getMethod("getDefaultAdapter", contextCls).invoke(null, app);
                    if (adapter != null) {
                        try {
                            Object rawSoc = cls.getMethod("remainBatteryPercentage").invoke(adapter);
                            if (rawSoc instanceof Number) {
                                double pct = ((Number) rawSoc).doubleValue();
                                if (!Double.isNaN(pct) && !Double.isInfinite(pct) && pct >= 0.0 && pct <= 100.0) {
                                    int floored = (int) Math.floor(pct);
                                    if (floored >= 0 && floored <= 100) soc = floored;
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        try {
                            Object rawDist = cls.getMethod("ableDriveDistance", Byte.TYPE)
                                    .invoke(adapter, Byte.valueOf((byte) 0));
                            if (rawDist instanceof Number) {
                                int km = ((Number) rawDist).intValue();
                                if (km > 0 && km < 2000) range = km;
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            cachedSoc = soc;
            cachedRangeKm = range;
            lastHscanMonoMs = now;
            hasHscanSample = true;
            return new int[] { soc, range };
        }
    }

    private static Class<?> resolveHscanClass(Object app) {
        if (cachedHscanClass != null) return cachedHscanClass;
        if (hscanClassProbed) return null;
        hscanClassProbed = true;
        try {
            cachedHscanClass = Class.forName(HSCAN_CLASS);
            return cachedHscanClass;
        } catch (Throwable ignored) {
        }
        try {
            File jar = new File(HSCAN_JAR);
            if (!jar.isFile()) return null;
            ClassLoader parent = (ClassLoader) app.getClass().getMethod("getClassLoader").invoke(app);
            ClassLoader loader = (ClassLoader) Class.forName("dalvik.system.PathClassLoader")
                    .getConstructor(String.class, ClassLoader.class)
                    .newInstance(jar.getPath(), parent);
            cachedHscanClass = Class.forName(HSCAN_CLASS, true, loader);
            return cachedHscanClass;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int[] readAudioVolumes() {
        int sysPct = UNSET, mediaPct = UNSET, sysMuted = 0;
        try {
            Object app = DanpungClimate.application;
            if (app == null) return new int[] { UNSET, UNSET, 0 };
            Object audio = app.getClass().getMethod("getSystemService", String.class).invoke(app, "audio");
            if (audio == null) return new int[] { UNSET, UNSET, 0 };
            Class<?> ac = audio.getClass();
            Method getVol = ac.getMethod("getStreamVolume", Integer.TYPE);
            Method getMax = ac.getMethod("getStreamMaxVolume", Integer.TYPE);
            for (int i = 0; i < SYSTEM_STREAMS.length; i++) {
                int[] res = readStream(audio, getVol, getMax, SYSTEM_STREAMS[i]);
                if (res != null) {
                    sysPct = res[0];
                    sysMuted = res[1] == 0 ? 1 : 0;
                    break;
                }
            }
            int[] media = readStream(audio, getVol, getMax, STREAM_MUSIC);
            if (media != null) {
                mediaPct = media[0];
            }
        } catch (Throwable ignored) {
        }
        return new int[] { sysPct, mediaPct, sysMuted };
    }

    private static int[] readStream(Object audio, Method getVol, Method getMax, int stream) {
        try {
            Object maxObj = getMax.invoke(audio, Integer.valueOf(stream));
            Object volObj = getVol.invoke(audio, Integer.valueOf(stream));
            if (!(maxObj instanceof Number) || !(volObj instanceof Number)) return null;
            int max = ((Number) maxObj).intValue();
            int vol = ((Number) volObj).intValue();
            if (max <= 0 || vol < 0) return null;
            int pct = Math.round(vol * 100.0f / max);
            if (pct < 0) pct = 0;
            else if (pct > 100) pct = 100;
            return new int[] { pct, vol };
        } catch (Throwable ignored) {
            return null;
        }
    }
}
