// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import android.content.Context;
import static kr.danpung.dnative.DCarPlayBridge.vehicle;
import android.media.AudioManager;
import java.io.File;
import java.lang.reflect.Method;
import java.util.Arrays;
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
    private static final String HSCAN_CLASS = "com.hkmc.telematics.hscan.tm_interface.TM_HSCANAdapter";
    private static final String HSCAN_JAR = "/system/framework/com.hkmc.ext.hcan.jar";
    private static final int[] SYSTEM_STREAMS = { 1, 11, 3 };
    private static final int STREAM_MUSIC = 3;

    // TD-069: the level of the volume group that CarPlay music plays in. AudioManager ignores the
    // stream on these builds, takes the audio service's wider locks and reports 45 steps in a 75-step car.
    private static final Object[] MUSIC_LEVEL = { 4, 3 }, MUSIC_MAXIMUM = { 4, 7 };
    private static volatile Method groupMember;
    // Steps of the last good regular sample. 0 after any failure, so a missing
    // service is asked again only by the next regular sample.
    private static volatile int musicSteps;

    /** Telemetry characteristics removed from VehicleState.values whenever unmeasured. */
    private static final Long[] TELEMETRY_IIDS = {
            TELEMETRY_SUMMARY, FUEL_LEVEL, FUEL_RANGE_KM, FUEL_RANGE_MILES,
            REMAINING_RANGE_KM, REMAINING_RANGE_MILES, SYSTEM_VOLUME, SYSTEM_MUTE, MEDIA_VOLUME };

    private static final List<Long> VOLUMES = Arrays.asList(SYSTEM_VOLUME, SYSTEM_MUTE, MEDIA_VOLUME);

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
            this.systemMuted = systemMuted;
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
        musicSteps = 0;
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
        // Six readings in. Rust returns at most eight IID/value pairs and
        // the summary as Unicode code points, preserving the OPACK types.
        int[] row = new int[64];
        row[0] = r.ambientHalfC;
        row[1] = r.evSocPercent;
        row[2] = r.evRangeKm;
        row[3] = r.systemVolumePct;
        row[4] = r.mediaVolumePct;
        row[5] = r.systemMuted == null ? -1 : r.systemMuted ? 1 : 0;
        int count = vehicle(40, 0, 0, 0, row, 0, 0);
        if (count < 0 || count > 8 || row[0] < 0 || row[0] > 47) return out;
        for (int i = 0; i < count; i++) {
            long iid = row[1 + 2 * i];
            int value = row[2 + 2 * i];
            if (iid == SYSTEM_MUTE) out.put(iid, Boolean.valueOf(value != 0));
            else out.put(iid, Long.valueOf(value));
        }
        if (row[0] > 0) out.put(TELEMETRY_SUMMARY, new String(row, 17, row[0]));
        return out;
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
        int turn = session.volumeTurn;
        Map<Long, Object> measured = collect();
        Boolean hidden = !measured.containsKey(FUEL_RANGE_KM);
        measured.put(FUEL_RANGE_HIDDEN, hidden);
        measured.put(REMAINING_RANGE_HIDDEN, hidden);
        synchronized (session) {
            // The phone's slider moved during these reads or still waits for the car. Its value stands.
            boolean moving = session.volumeBusy() || turn != session.volumeTurn;
            if (moving) measured.keySet().removeAll(VOLUMES);
            for (Long iid : TELEMETRY_IIDS) {
                if (measured.containsKey(iid) || (moving && VOLUMES.contains(iid))) continue;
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
            if (cachedEv != null && vehicle(41, 0, 0, 0, null, now - lastHscanMonoMs, 0) == 1)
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
                                soc = vehicle(42, 0, 0, 0, null, Double.doubleToRawLongBits(pct), 0);
                            }
                        } catch (Throwable ignored) {
                        }
                        try {
                            Object rawDist = cls.getMethod("ableDriveDistance", Byte.TYPE)
                                    .invoke(adapter, Byte.valueOf((byte) 0));
                            if (rawDist instanceof Number) {
                                int km = ((Number) rawDist).intValue();
                                range = vehicle(43, km, 0, 0, null, 0, 0);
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

    /** One Binder read of the level that the regular sample also uses. Percent, or UNSET. */
    static int musicPercent() {
        int steps = musicSteps;
        if (steps <= 0) return UNSET;
        int level = musicGroup(MUSIC_LEVEL);
        if (level >= 0 && level <= steps) return CpVolumeLink.percent(level, steps);
        musicSteps = 0;
        return UNSET;
    }

    private static int musicGroup(Object[] member) {
        try {
            Method read = groupMember;
            if (read == null) {
                groupMember = read = Class.forName("com.hkmc.media.MicomAudioManager")
                        .getMethod("getVolumeGroupInfoMember", Integer.TYPE, Integer.TYPE);
            }
            return (Integer)read.invoke(read.getDeclaringClass().newInstance(), member);
        } catch (Throwable unavailable) {
            return UNSET;
        }
    }

    private static int[] readAudioVolumes() {
        boolean known = CpMusicPanel.supported(DanpungClimate.prop("ro.build.product"));
        musicSteps = known ? musicGroup(MUSIC_MAXIMUM) : 0;
        int music = musicPercent();
        if (music != UNSET) return new int[] { music, music, music == 0 ? 1 : 0 };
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
                int percent = known ? CpVolumeLink.percent(volume, max) : vehicle(44, volume, max, 0, null, 0, 0);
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
