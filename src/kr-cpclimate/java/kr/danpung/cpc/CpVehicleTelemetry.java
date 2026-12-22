// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import android.content.Context;
import android.media.AudioManager;
import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
    private static final Long[] TELEMETRY_IIDS = {
            TELEMETRY_SUMMARY, FUEL_LEVEL, FUEL_RANGE_KM, FUEL_RANGE_MILES,
            REMAINING_RANGE_KM, REMAINING_RANGE_MILES, SYSTEM_VOLUME, SYSTEM_MUTE, MEDIA_VOLUME };

    interface Source {
        Readings read();
    }

    static final class Readings {
        static final Readings EMPTY = new Readings(AaClimateMap.AMBIENT_UNKNOWN,
                UNSET, UNSET, UNSET, UNSET, null);

        final int ambientHalfC, evSocPercent, evRangeKm, systemVolumePct, mediaVolumePct;
        final Boolean systemMuted;

        Readings(int ambientHalfC, int evSocPercent, int evRangeKm,
                 int systemVolumePct, int mediaVolumePct, Boolean systemMuted) {
            this.ambientHalfC = ambientHalfC;
            this.evSocPercent = evSocPercent;
            this.evRangeKm = evRangeKm;
            this.systemVolumePct = systemVolumePct;
            this.mediaVolumePct = mediaVolumePct;
            this.systemMuted = systemVolumePct >= 0 && systemVolumePct <= 100 ? systemMuted : null;
        }

        static Readings of(Integer ambientHalfC, Integer evSocPercent, Integer evRangeKm,
                           Integer systemVolumePct, Integer mediaVolumePct, Boolean systemMuted) {
            return new Readings(ambientHalfC == null ? AaClimateMap.AMBIENT_UNKNOWN : ambientHalfC,
                    evSocPercent == null ? UNSET : evSocPercent, evRangeKm == null ? UNSET : evRangeKm,
                    systemVolumePct == null ? UNSET : systemVolumePct,
                    mediaVolumePct == null ? UNSET : mediaVolumePct, systemMuted);
        }
    }

    static volatile Source testSource;

    private static final Object HSCAN_LOCK = new Object();
    private static Class<?> cachedHscanClass;
    private static boolean hscanClassProbed;
    private static long lastHscanMonoMs;
    // Neither array escapes this class or changes after publication.
    private static final int[] NO_EV_DATA = { UNSET, UNSET };
    private static int[] cachedEv;

    private CpVehicleTelemetry() { }

    static void resetForTest() {
        testSource = null;
        synchronized (HSCAN_LOCK) {
            cachedHscanClass = null;
            hscanClassProbed = false;
            lastHscanMonoMs = 0L;
            cachedEv = null;
        }
    }

    /** The caller owns the map, including the empty result after a read failure. */
    static Map<Long, Object> collect() {
        try {
            Source injected = testSource;
            if (CarPlayPolicy.vehicleTelemetryOn()) {
                return toValues(injected != null ? injected.read() : readProduction());
            }
        } catch (Throwable unavailable) {
            // An unmeasured value must also clear a previous valid reading.
        }
        return new LinkedHashMap<Long, Object>(2);
    }

    static Map<Long, Object> toValues(Readings r) {
        Map<Long, Object> out = new LinkedHashMap<Long, Object>(16);
        if (r == null) return out;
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
            Long km = Long.valueOf(r.evRangeKm);
            Long miles = Long.valueOf(Math.round(r.evRangeKm / KM_PER_MILE));
            out.put(FUEL_RANGE_KM, km);
            out.put(FUEL_RANGE_MILES, miles);
            out.put(REMAINING_RANGE_KM, km);
            out.put(REMAINING_RANGE_MILES, miles);
        }
        if (hasSysVol) {
            out.put(SYSTEM_VOLUME, Long.valueOf(r.systemVolumePct));
            boolean muted = r.systemMuted != null ? r.systemMuted.booleanValue() : (r.systemVolumePct == 0);
            out.put(SYSTEM_MUTE, Boolean.valueOf(muted));
        }
        if (hasMediaVol) {
            out.put(MEDIA_VOLUME, Long.valueOf(r.mediaVolumePct));
        }

        StringBuilder summary = new StringBuilder(32);
        if (hasAmbient) summary.append("\uc678\uae30 ").append(formatHalfC(r.ambientHalfC));
        if (hasSoc) {
            if (summary.length() > 0) summary.append(" \u00b7 ");
            summary.append(r.evSocPercent).append('%');
        }
        if (hasRange) {
            if (summary.length() > 0) summary.append(" \u00b7 ");
            summary.append(r.evRangeKm).append("km");
        }
        if (summary.length() == 0 && (hasMediaVol || hasSysVol)) {
            summary.append("\uc74c\ub7c9 ").append(hasMediaVol ? r.mediaVolumePct : r.systemVolumePct).append('%');
        }
        if (summary.length() > 0) out.put(TELEMETRY_SUMMARY, summary.toString());
        return out;
    }

    static String formatHalfC(int halfC) {
        String sign = halfC < 0 ? "-" : "";
        int abs = halfC < 0 ? -halfC : halfC;
        return sign + (abs / 2) + "." + ((abs & 1) == 1 ? "5" : "0") + "\u00b0C";
    }

    static void sync(VehicleState session) {
        update(session, false);
    }

    static List<VehicleState.Out> refresh(VehicleState session) {
        return update(session, true);
    }

    /** A read/register request seeds the current values without notifying.
     * Later samples go through the same missing-value rules before delivery. */
    private static List<VehicleState.Out> update(VehicleState session, boolean notify) {
        if (session == null || session.themeOnly || (!session.live && testSource == null))
            return Collections.emptyList();
        Map<Long, Object> measured = collect();
        Boolean hidden = !measured.containsKey(FUEL_RANGE_KM);
        measured.put(FUEL_RANGE_HIDDEN, hidden);
        measured.put(REMAINING_RANGE_HIDDEN, hidden);
        synchronized (session) {
            for (Long iid : TELEMETRY_IIDS) {
                if (measured.containsKey(iid)) continue;
                session.values.remove(iid);
                if (iid.longValue() == MEDIA_VOLUME) session.mediaDelivered(-1);
            }
            if (notify) return session.fromCar(measured);
            session.values.putAll(measured);
            return Collections.emptyList();
        }
    }

    private static Readings readProduction() {
        int ambient = readAmbientHalfC();
        int[] ev = readHscanCached();
        int[] audio = readAudioVolumes();
        return new Readings(ambient, ev[0], ev[1], audio[0], audio[1], audio[2] == 1);
    }

    private static int readAmbientHalfC() {
        DCoreClimateClient client = DanpungClimate.dcore;
        if (client == null) {
            VehicleState.Car car = VsChannel.car;
            if (car instanceof DCoreClimateClient) client = (DCoreClimateClient)car;
        }
        return client == null ? AaClimateMap.AMBIENT_UNKNOWN : client.ambientHalfC();
    }

    private static int[] readHscanCached() {
        Context app = DanpungClimate.application;
        if (app == null) return NO_EV_DATA;
        long now = System.nanoTime() / 1000000L;
        synchronized (HSCAN_LOCK) {
            if (cachedEv != null && now >= lastHscanMonoMs && now - lastHscanMonoMs <= HSCAN_CACHE_MS)
                return cachedEv;
            int soc = UNSET;
            int range = UNSET;
            try {
                Class<?> cls = resolveHscanClass(app);
                if (cls != null) {
                    Object adapter = cls.getMethod("getDefaultAdapter", Context.class).invoke(null, app);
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
            lastHscanMonoMs = now;
            cachedEv = new int[] { soc, range };
            return cachedEv;
        }
    }

    private static Class<?> resolveHscanClass(Context app) {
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
            ClassLoader parent = app.getClassLoader();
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
        int[] levels = { UNSET, UNSET, 0 };
        AudioManager audio;
        try {
            Context app = DanpungClimate.application;
            if (app == null) return levels;
            audio = (AudioManager)app.getSystemService(Context.AUDIO_SERVICE);
        } catch (Throwable unavailable) {
            return levels;
        }
        if (audio == null) return levels;
        // The OEM system-volume fallback also ends at STREAM_MUSIC. Sample
        // it only once, so both characteristics share that same measurement.
        for (int stream : SYSTEM_STREAMS) {
            if (levels[0] != UNSET && stream != STREAM_MUSIC) continue;
            try {
                int max = audio.getStreamMaxVolume(stream);
                if (max <= 0) continue;
                int volume = audio.getStreamVolume(stream);
                if (volume < 0) continue;
                int percent = Math.min(100, Math.round(volume * 100.0f / max));
                if (stream == STREAM_MUSIC) levels[1] = percent;
                if (levels[0] == UNSET) {
                    levels[0] = percent;
                    levels[2] = volume == 0 ? 1 : 0;
                }
            } catch (Throwable unavailable) {
                // Optional streams may be missing. Keep measurements independent.
            }
        }
        return levels;
    }
}
