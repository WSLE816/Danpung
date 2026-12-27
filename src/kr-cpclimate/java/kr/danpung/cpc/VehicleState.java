// SPDX-License-Identifier: GPL-3.0-or-later
// From CarPlay Ultra-Lite 1.0.0 (cp-climate contributors, GPL-3.0-or-later) mod/src/ioniq6/cpclimate/VehicleState.java,
// modified 2026-11-11 for Danpung (package kr.danpung.cpc; climate only). Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import static kr.danpung.dnative.DCarPlayBridge.vehicle;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The car's side of CarPlay's vehicle state protocol, as M3: answers the phone's configRequest,
 * registerRequest, readRequest, writeRequest and controlRequest from LIVI's description (VsData)
 * and keeps what the phone writes, with LIVI's rules for how one value moves another (auto
 * climate, max A/C, synced zones, levels and their on switches, mute). Nothing reaches the car
 * yet: a write only changes what the phone is told. A port of LIVI vehicle_state.rs handle()
 * and rules.rs; tests/VehicleStateTest.java checks it answers byte for byte as LIVI does.
 * Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
 */
final class VehicleState {
    static final int NORMAL = 0, HIGH = 1;     // lanes, numbered as VsChannel numbers them

    static final long PLUGIN_ID = 0;
    static final long NO_VALUE = -6727, WRITTEN = 0, NO_SUCH_COMMAND = -6735;

    static final long HVAC_ON = 514, COMPRESSOR = 515, MAX_AC = 516, FAN_AUTO = 526, RECIRCULATION = 528;
    static final long AUTO_CLIMATE = 530, DRIVER_TARGET = 520, PASSENGER_TARGET = 534, ZONES_SYNCED = 538;
    static final long[] VENTS = { 548, 558 };   // upper and lower: the Ioniq 6 has no body-only vent
    static final long FAN_LEVEL = 525, FAN_ON = 524;
    /** level, then its on switch: the two seat heaters and the fan */
    static final long[][] LEVELLED = { { 1026, 1027 }, { 1030, 1031 }, { 1034, 1035 },
            {1038,1039}, {1042,1043}, {1046,1047}, { FAN_LEVEL, FAN_ON } };
    static final double TEMPERATURE_LO = 16.0;
    static final long VOLUME = 2306, MUTE = 2309;
    static final long HISTORY = 3584, TEMPORARY_ZONE = 3085, VERSION_LINE = 1281;
    static final int HISTORY_SLOTS = 10;

    /** one message for the phone, and the lane it goes on */
    static final class Out {
        final int lane;
        final byte[] message;
        // Authenticated local click attached only to its own writeResponse, never encoded on the wire.
        long viewClick = -1;
        boolean mediaVolume;
        // The 2317 percentage in this message, -1 without one.
        long mediaLevel = -1;
        final String seatValues;
        final int seatPairs;
        final int[] seatNumbers;

        Out(int lane, byte[] message) {
            this(lane, message, "", 0, null);
        }

        Out(int lane, byte[] message, String seatValues, int seatPairs, int[] seatNumbers) {
            this.lane = lane;
            this.message = message;
            this.seatValues = seatValues;
            this.seatPairs = seatPairs;
            this.seatNumbers = seatNumbers;
        }
    }

    /** the real car, when one is attached (DCoreClimateClient): it gets what the phone writes */
    interface Car {
        void phoneWrote(VehicleState session,Map<Long, Object> written, Map<Long, Object> now);
    }

    // S0 스냅샷이 소유하는 CAF 값. 알 수 없는 값은 초기 데모값이나 이전 연결 값으로 응답하지 않는다.
    // Slots 0..21 match CpClimateCatalog.GROUPS. MAX AC has no independent
    // OEM readback and uses fan and compressor observations. Remaining
    // values are related properties cleaned on each update, never buttons.
    private static final List<Long> DCORE_VALUES = Arrays.asList(
            COMPRESSOR, FAN_ON, ClimateMap.MAX_DEFROST, DRIVER_TARGET, PASSENGER_TARGET,
            ClimateMap.DRIVER_ZONE_ON, ClimateMap.PASSENGER_ZONE_ON, FAN_LEVEL, RECIRCULATION, AUTO_CLIMATE,
            ZONES_SYNCED, ClimateMap.FRONT_WINDOW_HEATING, ClimateMap.REAR_WINDOW_HEATING,
            ClimateMap.UPPER_ON, ClimateMap.LOWER_ON, ClimateMap.DRIVER_SEAT_LEVEL, ClimateMap.PASSENGER_SEAT_LEVEL,
            ClimateMap.STEERING_LEVEL, ClimateMap.REAR_LEFT_LEVEL, ClimateMap.REAR_RIGHT_LEVEL,
            ClimateMap.DRIVER_VENT_LEVEL, ClimateMap.PASSENGER_VENT_LEVEL,
            HVAC_ON, FAN_AUTO, ClimateMap.DRIVER_ON, ClimateMap.PASSENGER_ON,
            ClimateMap.UPPER_AUTO, ClimateMap.LOWER_AUTO, 1027L, 1031L, 1035L, 1039L, 1043L, 1047L);
    private int firstReadings = -1;

    /** how long a value the phone wrote wins over the car's old one, while the car catches up */
    static final long HOLD_MS = 2500;

    /** Single monotonic millisecond clock for hold writes and expiry checks (package-private hook for host tests). */
    interface Clock {
        long nowMs();
    }
    static volatile Clock clock = new Clock() {
        @Override
        public long nowMs() {
            return System.nanoTime() / 1000000L;
        }
    };
    static long monoMs() {
        Clock c = clock;
        return c != null ? c.nowMs() : System.nanoTime() / 1000000L;
    }

    final VsChannel.Log out;
    final boolean live;
    final boolean themeOnly;
    final int climateMask;
    final int climateSteps;
    private final Set<Long> hiddenClimate = new HashSet<Long>();
    volatile Car car;
    /** session generation and lane membership bitmask (bit 0 = lane 0, bit 1 = lane 1) for stream pairing */
    volatile int sessionGen;
    int boundLanes;
    /** diagnostic message counters for danpung-cpc.vs (session-scoped) */
    int rxMsgs, txMsgs, regCount, readCount, writeCount, ctrlCount;
    private int vsLaneSequence;
    /** when the session that made this state started (monotonic ms) */
    volatile long startedAt;
    private final Map<Long, Long> heldSince = new HashMap<Long, Long>();
    private int pendingSeatReports;
    SeatSnapshot seatSnapshot;
    private static final long SEAT_CONFIRM_MS = 1000;
    private final Object[] requestedSeat = new Object[LEVELLED.length - 1];
    private final long[] seatDeadline = new long[LEVELLED.length - 1];
    final TreeMap<Long, Object> values = new TreeMap<Long, Object>();
    final TreeSet<Long> followed = new TreeSet<Long>();
    // 2317 is the Vehicle media-volume characteristic. A request with
    // NO_VALUE, a system volume (2306) or a read is not a delivered value.
    private static final long MEDIA_LEVEL = 2317L;
    volatile int mediaLane = -1;
    // What the phone was last told. A read request can replace the stored
    // value without a notification, so values alone cannot show a gap.
    volatile long toldLevel = -1;
    private int levelsOpen;
    private boolean levelsCrossed;
    final int nativeSession;

    // Same lane and another measured volume value need no owner or Binder query.
    synchronized void mediaDelivered(int lane) {
        if (mediaLane == lane) return;
        mediaLane = lane;
        DanpungClimate.panelChanged();
    }

    synchronized void mediaClosed(int lane) {
        if (mediaLane == lane) mediaDelivered(-1);
    }

    private static boolean mediaLevel(Map<?, ?> values) {
        Object value = values.get(MEDIA_LEVEL);
        return value instanceof Long && (Long) value >= 0 && (Long) value <= 100;
    }

    private static long levelIn(Map<?, ?> values) {
        return mediaLevel(values) ? (Long) values.get(MEDIA_LEVEL) : -1;
    }

    /** TD-069: the car's current music level, for a phone that shows its gauge.
     * Both volume items and mute come from one level, as in the regular sample. */
    synchronized List<Out> musicLevel(int percent) {
        if (percent == toldLevel || !mediaReady()) return Collections.emptyList();
        Map<Long, Object> level = new LinkedHashMap<Long, Object>(8);
        level.put(VOLUME, Long.valueOf(percent));
        level.put(MUTE, percent == 0);
        level.put(MEDIA_LEVEL, Long.valueOf(percent));
        List<Out> news = fromCar(level);
        // Already stored: a read request got there first. Held: the phone's own value still wins.
        if (!news.isEmpty() || !same(values.get(MEDIA_LEVEL), level.get(MEDIA_LEVEL))) return news;
        Map<Object, Object> again = new LinkedHashMap<Object, Object>(level);
        again.keySet().retainAll(followed);
        return Collections.singletonList(updateNotify(again));
    }

    /** A reading of the car that started at this volumeTurn. The phone's own value wins while it is on its way. */
    synchronized List<Out> musicLevel(int percent, int turn) {
        return volumeBusy() || turn != volumeTurn ? Collections.<Out>emptyList() : musicLevel(percent);
    }

    /** After a regular sample: tell the level again if the phone may hold another one, whatever screen is in front. */
    synchronized List<Out> levelAgain() {
        if (!live || themeOnly || volumeBusy() || heldSince.containsKey(MEDIA_LEVEL) || !followed.contains(MEDIA_LEVEL)
                || !mediaLevel(values) || (mediaLane >= 0 && toldLevel == levelIn(values))) return Collections.emptyList();
        Map<Object, Object> level = new LinkedHashMap<Object, Object>(8);
        for (Long iid : new Long[] { VOLUME, MUTE, MEDIA_LEVEL })
            if (followed.contains(iid) && values.containsKey(iid)) level.put(iid, values.get(iid));
        return Collections.singletonList(updateNotify(level));
    }

    /** Called before a level is sent, and levelSent after it. Two threads can send at the same time. */
    synchronized void levelSending() { levelsCrossed = levelsOpen++ > 0; }

    /** Nobody knows which of the sends that overlapped arrived last. When the last of them ends, tell the level again. */
    synchronized void levelSent(long level, boolean sent) {
        if (--levelsOpen == 0 && levelsCrossed) toldLevel = -1;
        else if (sent) toldLevel = level;
    }

    synchronized boolean mediaReady() {
        return live && !themeOnly && mediaLane >= 0 && mediaLane <= 1
                && followed.contains(MEDIA_LEVEL) && mediaLevel(values);
    }

    // TD-067. The phone's music slider. CpVolumeLink sets the car on its own thread and reports back here.
    /** Changes with every value from the phone and when the car has answered the last one. */
    volatile int volumeTurn;
    private boolean volumePending, volumeRefused;
    private long volumeAt, volumeRefusedAt, volumeStoodAt;

    /** A value from the phone waits for the car. Ends with the hold, so a stock call that hangs cannot freeze the gauge. */
    synchronized boolean volumeBusy() { return volumePending && monoMs() - volumeAt < HOLD_MS; }

    /** True: the value is stored, told to the phone's other volume item and on its way to the car. */
    private boolean setMusic(Long iid, Object v, boolean allowed, Map<Object, Object> changed) {
        if (allowed && CpVolumeLink.slider(iid) && v instanceof Long && (Long) v >= 0 && (Long) v <= 100
                && car instanceof DCoreClimateClient && mediaReady()
                && CpVolumeLink.offer(this, iid, ((Long) v).intValue(), volumeTurn + 1)) {
            volumeTurn++;
            volumePending = true;
            volumeAt = monoMs();
            // The car just refused. This value is still tried, but finger and car do not alternate on the screen.
            if (volumeRefused && volumeAt - volumeRefusedAt < 1000) return false;
            carSets(VOLUME, v, changed);
            carSets(MUTE, (Long) v == 0, changed);
            carSets(MEDIA_LEVEL, v, changed);
            toldLevel = (Long) v;
            return true;
        }
        // The car keeps its value. Tell the phone at once, at most once a second. The next sample repeats the level.
        if (CpVolumeLink.slider(iid) || iid == MUTE) toldLevel = -1;
        long now = monoMs();
        if (now - volumeStoodAt >= 1000) {
            volumeStoodAt = now;
            out.log("VS phone may not write value " + iid);
            if (followed.contains(iid) && values.containsKey(iid)) changed.put(iid, values.get(iid));
        }
        return false;
    }

    /** The car has answered the value of this turn. percent: what the car has now, -1 if that is unknown. */
    synchronized List<Out> volumeSettled(int turn, int percent, boolean refused) {
        volumeRefused = refused;
        if (refused) volumeRefusedAt = monoMs();
        if (turn != volumeTurn) return Collections.emptyList(); // A newer value gets its own answer.
        volumeTurn++;
        volumePending = false;
        if (percent < 0) toldLevel = -1;
        return percent < 0 ? Collections.<Out>emptyList() : musicLevel(percent);
    }

    /** The finger is up. again: the phone may have ignored a correction. */
    synchronized List<Out> volumeEnd(int percent, boolean again) {
        if (volumePending) return Collections.emptyList();
        if (again) toldLevel = -1;
        return percent < 0 ? Collections.<Out>emptyList() : musicLevel(percent);
    }
    private final Map<Long, Object> resume = new HashMap<Long, Object>();
    private List<Object[]> beforeMaxAc;
    private final Set<Long> writable = new HashSet<Long>(), shared = new HashSet<Long>();
    private final Map<Long, Long> notifiers = new HashMap<Long, Long>();
    private final Map<Long, String> names = new HashMap<Long, String>();
    private final Map<Long, String> controls = new HashMap<Long, String>();
    private final OpackCodec.Raw accessories;
    final CpDemoPage demo;
    final int demoGeneration;

    /** the vehicle variant the phone resolves a CarPlay theme's assets by (setting vehicle_variant), "" for LIVI's stock description */
    static volatile String variant = "";
    static final long VARIANT_SERVICE = 769, INTERIOR_STYLE = 770, EXTERIOR_STYLE = 771, VEHICLE_LAYOUT = 772;
    static final long THEMED_ACCESSORY = 768;
    static final String THEMED_ACCESSORY_VERSION = "1.1";

    /**
     * LIVI vehicle_state.rs with_variant: the service holding interiorStyle gets the exterior style, interior style
     * and vehicle layout, each a fixed string naming the model (a theme's variant, e.g. DB12Coupe); null if the
     * accessory list has no such service.
     */
    @SuppressWarnings("unchecked")
    static byte[] withVariant(byte[] accessories, String model, Map<Long, Object> values) {
        Object list = OpackCodec.decode(accessories);
        if (!(list instanceof List)) return null;
        for (Object a : (List<Object>) list) {
            Object services = a instanceof Map ? ((Map<Object, Object>) a).get("services") : null;
            if (!(services instanceof List)) continue;
            for (Object s : (List<Object>) services) {
                if (!(s instanceof Map) || !(((Map<Object, Object>) s).get("characteristics") instanceof List)) continue;
                List<Object> chars = (List<Object>) ((Map<Object, Object>) s).get("characteristics");
                Map<Object, Object> style = null;
                for (Object c : chars)
                    if (c instanceof Map && Long.valueOf(INTERIOR_STYLE).equals(OpackCodec.asLong(((Map<Object, Object>) c).get("iid"))))
                        style = (Map<Object, Object>) c;
                if (style == null) continue;
                List<Object> three = new ArrayList<Object>();
                long[][] kinds = {{EXTERIOR_STYLE, 0x48000003L}, {INTERIOR_STYLE, 0x48000004L}, {VEHICLE_LAYOUT, 0x48000005L}};
                for (long[] k : kinds) {
                    Map<Object, Object> c = new java.util.LinkedHashMap<Object, Object>(style);
                    c.put("iid", k[0]);
                    c.put("type", k[1]);
                    c.put("mutable", Boolean.FALSE);
                    c.put("initialValue", model);
                    three.add(c);
                    values.put(k[0], model);
                }
                ((Map<Object, Object>) s).put("characteristics", three);
                // The themed accessory 768 carries the catalog's ultra version (cp_catalog.ultra_catalog: "1.1").
                Map<Object, Object> accessory = (Map<Object, Object>) a;
                if (Long.valueOf(THEMED_ACCESSORY).equals(OpackCodec.asLong(accessory.get("iid"))))
                    accessory.put("version", THEMED_ACCESSORY_VERSION);
                return OpackCodec.encode(list);
            }
        }
        return null;
    }

    VehicleState(VsChannel.Log out) {
        this(out, false, false);
    }

    VehicleState(VsChannel.Log out, boolean live, boolean themeOnly) {
        this(out, live, themeOnly, CpClimateCatalog.DEFAULT,127);
    }

    VehicleState(VsChannel.Log out, boolean live, boolean themeOnly, int mask) {
        this(out,live,themeOnly,mask,127);
    }

    VehicleState(VsChannel.Log out, boolean live, boolean themeOnly, int mask, int steps) {
        this(out, live, themeOnly, mask, steps, 0);
    }

    @SuppressWarnings("unchecked")
    VehicleState(VsChannel.Log out, boolean live, boolean themeOnly, int mask, int steps, int demoGeneration) {
        this(out, live, themeOnly, mask, steps, demoGeneration, 0);
    }

    VehicleState(VsChannel.Log out, boolean live, boolean themeOnly, int mask, int steps, int demoGeneration, int nativeSession) {
        this.nativeSession = nativeSession;
        this.demoGeneration = demoGeneration;
        this.out = out;
        this.live = live;
        this.themeOnly = themeOnly;
        this.climateMask = mask;
        this.climateSteps = steps;
        Map<Object, Object> initial = (Map<Object, Object>) OpackCodec.decode(VsData.values());
        for (Map.Entry<Object, Object> e : initial.entrySet()) values.put(OpackCodec.asLong(e.getKey()), e.getValue());
        for (int iid : VsData.WRITABLE) writable.add((long) iid);
        for (int iid : VsData.SHARED) shared.add((long) iid);
        for (int i = 0; i < VsData.NOTIFIERS.length; i += 2) notifiers.put((long) VsData.NOTIFIERS[i], (long) VsData.NOTIFIERS[i + 1]);
        for (int i = 0; i < VsData.NAME_IIDS.length; i++) names.put((long) VsData.NAME_IIDS[i], VsData.NAMES[i]);
        for (int i = 0; i < VsData.CONTROL_IIDS.length; i++) controls.put((long) VsData.CONTROL_IIDS[i], VsData.CONTROL_NAMES[i]);
        byte[] acc = VsData.accessories();
        String model = variant;
        if (model != null && !model.isEmpty()) {
            Map<Long, Object> styles = new HashMap<Long, Object>();
            byte[] varied = withVariant(acc, model, styles);
            if (varied != null) {
                acc = varied;
                values.putAll(styles);
                names.put(EXTERIOR_STYLE, "exteriorStyle");
                names.put(VEHICLE_LAYOUT, "vehicleLayout");
                out.log("VS vehicle variant " + model + " (exteriorStyle, interiorStyle, vehicleLayout)");
            } else {
                out.log("VS vehicle variant " + model + " not set: no interiorStyle service");
            }
        }
        demo = demoGeneration != 0 && live && !themeOnly && "DBX".equals(model) && CpDemoPage.requested()
                ? new CpDemoPage(this) : null;
        if (demo != null) {
            acc = CpDemoPage.install(this, acc);
            names.put(CpDemoPage.SYMBOL, "carView");
            names.put(CpDemoPage.LABEL, "carViewAngle");
            out.log("VS demo catalogue S2");
        }
        if (!themeOnly) {
            // Front fans expose their single physical 0..N state, including OFF.
            // Suppress the derived on IIDs at every entry point, including stale clients.
            hiddenClimate.add(ClimateMap.DRIVER_VENT_LEVEL + 1);
            hiddenClimate.add(ClimateMap.PASSENGER_VENT_LEVEL + 1);
            acc = CpClimateCatalog.filter(acc,mask,steps,hiddenClimate,values,writable,shared,names);
            int packed = ((steps & 511) << 22) | (mask & CpClimateCatalog.ALL);
            acc = stampAccessoryVersions(acc, packed);
            values.keySet().removeAll(hiddenClimate);
            writable.removeAll(hiddenClimate);
            shared.removeAll(hiddenClimate);
            names.keySet().removeAll(hiddenClimate);
            notifiers.keySet().removeAll(hiddenClimate);
            if (live || CpVehicleTelemetry.testSource != null) {
                CpVehicleTelemetry.sync(this);
            }
        } else {
            acc = variantOnly(acc);
            values.keySet().retainAll(Arrays.asList(INTERIOR_STYLE, EXTERIOR_STYLE, VEHICLE_LAYOUT));
            writable.clear();
            shared.clear();
            notifiers.clear();
            names.keySet().retainAll(values.keySet());
            controls.clear();
        }
        accessories = new OpackCodec.Raw(acc);
    }

    private static int revision(int iid, int caps) {
        int v = kr.danpung.dnative.DCarPlayBridge.vehicle(8, iid, caps, 0, null, 0, 0);
        if (v < 0) throw new IllegalStateException("climate catalog revision");
        return v;
    }

    static int accessoryVersionCode(int iid, int caps) { return revision(iid, caps) & 65535; }

    static String accessoryVersion(int iid, int caps) {
        int v = revision(iid, caps);
        return (v >>> 16) + "." + (v & 65535);
    }

    @SuppressWarnings("unchecked")
    private static byte[] stampAccessoryVersions(byte[] accessories, int packedMaskAndSteps) {
        Object decoded = OpackCodec.decode(accessories);
        if (!(decoded instanceof List)) return accessories;
        List<Object> list = (List<Object>) decoded;
        for (int i = 0; i < list.size(); i++) {
            Object entry = list.get(i);
            if (!(entry instanceof Map)) continue;
            Map<Object, Object> accessory = (Map<Object, Object>) entry;
            Long aid = OpackCodec.asLong(accessory.get("iid"));
            if (aid != null && (aid.longValue() == 512L || aid.longValue() == 1024L)) {
                accessory.put("version", accessoryVersion(aid.intValue(), packedMaskAndSteps));
            }
        }
        return OpackCodec.encode(list);
    }

    synchronized void noteRx() {
        if (rxMsgs < 99999999) rxMsgs++;
    }

    synchronized void noteTx() {
        if (txMsgs < 99999999) txMsgs++;
    }

    /** Only the public theme asset's style service, with no simulated HVAC state or controls. */
    @SuppressWarnings("unchecked")
    static byte[] variantOnly(byte[] accessories) {
        List<Object> kept = new ArrayList<Object>();
        Object decoded = OpackCodec.decode(accessories);
        if (decoded instanceof List) for (Object value : (List<Object>)decoded) {
            if (!(value instanceof Map)) continue;
            Map<Object,Object> accessory = (Map<Object,Object>)value;
            Object raw = accessory.get("services");
            if (!(raw instanceof List)) continue;
            List<Object> services = new ArrayList<Object>();
            for (Object entry : (List<Object>)raw) {
                if (!(entry instanceof Map)) continue;
                Map<Object,Object> service = (Map<Object,Object>)entry;
                Object chars = service.get("characteristics");
                if (!(chars instanceof List)) continue;
                for (Object ch : (List<Object>)chars) {
                    if (ch instanceof Map && Long.valueOf(INTERIOR_STYLE).equals(OpackCodec.asLong(((Map<Object,Object>)ch).get("iid")))) {
                        services.add(service);
                        break;
                    }
                }
            }
            if (!services.isEmpty()) {
                Map<Object,Object> copy = new LinkedHashMap<Object,Object>(accessory);
                copy.put("services",services);
                kept.add(copy);
            }
        }
        return OpackCodec.encode(kept);
    }

    synchronized List<Out> handle(int lane, byte[] message) {
        List<Out> answers = new ArrayList<Out>();
        Object outer;
        try {
            outer = OpackCodec.decode(message);
        } catch (IllegalArgumentException e) {
            out.log("VS a " + message.length + " B message is not OPACK");
            return answers;
        }
        Long plugin = OpackCodec.asLong(get(outer, "pluginID"));
        Object request = null;
        if (get(outer, "pluginData") instanceof byte[]) {
            try {
                request = OpackCodec.decode((byte[]) get(outer, "pluginData"));
            } catch (IllegalArgumentException e) {
                // dropped below
            }
        }
        if (request == null || plugin == null || plugin != PLUGIN_ID) {
            out.log("VS message for plugin " + plugin + " without readable data, dropped");
            return answers;
        }
        Object transaction = get(request, "transactionID");
        Object given = get(request, "values");
        Object command = get(request, "command");
        if (demo != null) demo.observe(lane, outer, request, command);
        if (car instanceof DCoreClimateClient && !((DCoreClimateClient)car).stateFresh())
            values.keySet().removeAll(DCORE_VALUES);
        if ("configRequest".equals(command)) {
            out.log("VS phone reads the vehicle description");
            Out reply = new Out(lane, wrap(dict("command", "configResponse", "transactionID", transaction,
                    "values", dict("accessories", accessories))));
            answers.add(reply);
            VsChannel.logCpDispStage4(lane, 1, 0, 1, 0, reply.message.length);
        } else if ("registerRequest".equals(command)) {
            if (regCount < 99999999) regCount++;
            if ((live || CpVehicleTelemetry.testSource != null) && !themeOnly) CpVehicleTelemetry.sync(this);
            List<Object> iids = list(given);
            int[] stats = new int[2];
            Map<Object, Object> registration = follow(lane, iids, transaction, stats);
            Out reply = new Out(lane, wrap(registration));
            reply.mediaVolume = mediaLevel(map(registration.get("values")));
            reply.mediaLevel = levelIn(map(registration.get("values")));
            answers.add(reply);
            if (demo != null && followed.contains(CpDemoPage.SYMBOL) && hasIid(iids, CpDemoPage.SYMBOL))
                demo.note(lane, 2, 2, 0);
            // Some phones request the symbol archive before the subscription.
            if (demo != null && hasIid(iids, CpDemoPage.SYMBOL) && demo.hasArchive()) {
                answers.add(updateNotify(dict(CpDemoPage.SYMBOL, values.get(CpDemoPage.SYMBOL))));
            }
            if (!themeOnly && hasIid(iids, historySlot(0) + 1)) answers.addAll(historyUpdate());
            if (hasIid(iids, TEMPORARY_ZONE + 1)) out.log("VS phone is ready for notifications (not shown by M3)");
            VsChannel.logCpDispStage4(lane, 2, iids.size(), stats[0], stats[1], totalBytes(answers));
        } else if ("readRequest".equals(command)) {
            if (readCount < 99999999) readCount++;
            if ((live || CpVehicleTelemetry.testSource != null) && !themeOnly) CpVehicleTelemetry.sync(this);
            List<Object> iids = list(given);
            int[] stats = new int[2];
            Map<Object, Object> held = read(iids, transaction, stats);
            Out reply = new Out(lane, wrap(held));
            reply.mediaLevel = levelIn(map(held.get("values")));
            answers.add(reply);
            VsChannel.logCpDispStage4(lane, 3, iids.size(), stats[0], stats[1], reply.message.length);
        } else if ("writeRequest".equals(command)) {
            if (writeCount < 99999999) writeCount++;
            Map<Object, Object> writtenMap = map(given);
            int[] stats = new int[2];
            answers.addAll(write(lane, writtenMap, transaction, stats));
            VsChannel.logCpDispStage4(lane, 4, writtenMap.size(), stats[0], stats[1], totalBytes(answers));
        } else if ("controlRequest".equals(command)) {
            if (ctrlCount < 99999999) ctrlCount++;
            Map<Object, Object> commandsMap = map(given);
            int[] stats = new int[2];
            Map<Object, Object> response = control(commandsMap, transaction, stats);
            Out reply = new Out(lane, wrap(response));
            answers.add(reply);
            if (demo != null && map(response.get("values")).containsKey(CpDemoPage.IMAGE)) {
                demo.note(lane, 3, 5, 0);
                if (followed.contains(CpDemoPage.SYMBOL))
                    answers.add(updateNotify(dict(CpDemoPage.SYMBOL, values.get(CpDemoPage.SYMBOL))));
            }
            VsChannel.logCpDispStage4(lane, 5, commandsMap.size(), stats[0], stats[1], reply.message.length);
        } else {
            if (demo == null) out.log("VS phone sent " + (command == null ? "no command" : "\"" + command + "\"") + ", not handled");
        }
        return answers;
    }

    private static int totalBytes(List<Out> outs) {
        int sum = 0;
        for (int i = 0; i < outs.size(); i++) {
            Out o = outs.get(i);
            if (o != null && o.message != null) sum += o.message.length;
        }
        return sum;
    }

    private static final Long[] TARGETS = { DRIVER_TARGET, PASSENGER_TARGET };

    synchronized List<Out> fromDcore(Map<Long, Object> reported) {
        int range = (climateSteps >>> 7) & 3;
        if (range != 0) {
            // Clamp only this session's presentation. Both lanes may share
            // a read-only measurement even after new limits become available.
            Map<Long,Object> adjusted = null;
            for (Long iid : TARGETS) {
                Object raw = reported.get(iid);
                if (raw instanceof Double && !CpClimateCatalog.inRange(range, raw)) {
                    if (adjusted == null) adjusted = new TreeMap<Long,Object>(reported);
                    double c = ((Double)raw).doubleValue();
                    adjusted.put(iid, Math.max(CpClimateCatalog.minHalf(range) / 2.0,
                            Math.min(CpClimateCatalog.maxHalf(range) / 2.0, c)));
                }
            }
            if (adjusted != null) reported = adjusted;
        }
        int known = 0;
        for (int i = 0; i < DCORE_VALUES.size(); i++) {
            Long iid = DCORE_VALUES.get(i);
            if (!reported.containsKey(iid)) values.remove(iid);
            else if (i < 22) known |= 1 << i;
        }
        if ((known & 1) == 0) known &= ~2;
        known &= climateMask & CpClimateCatalog.ALL;
        if (live && !themeOnly && car instanceof DCoreClimateClient) {
            if (firstReadings < 0) firstReadings = known;
            try {
                kr.danpung.usbexisting.WirelessPolicy.buttons(14, climateMask & CpClimateCatalog.ALL,
                        firstReadings, known);
            } catch (Throwable unavailable) { /* diagnostics only */ }
        }
        return fromCar(reported);
    }

    /**
     * Values the car reports (DCore), told to the phone. The car is right about its own
     * state, so LIVI's rules don't run: each value is simply set, as LIVI's car_sets does.
     */
    synchronized List<Out> fromCar(Map<Long, Object> reported) {
        if (themeOnly || reported.isEmpty()) return Collections.emptyList();
        Map<Object, Object> changed = new LinkedHashMap<Object, Object>();
        long now = monoMs();
        // TD-070. 이어 누른 값을 다 보내기 전에 우연히 맞는 중간 값은 확인이 아니다. 보류를 끝내지 않는다.
        boolean commanding = car instanceof DCoreClimateClient && ((DCoreClimateClient)car).commanding();
        boolean seats = false;
        for (Map.Entry<Long, Object> e : reported.entrySet()) {
            if (live && seatPair(e.getKey()) >= 0) {
                seats = true;
                continue;
            }
            Long since = heldSince.get(e.getKey());
            if (since != null) {
                if (vehicle(50, commanding ? 1 : 0, same(values.get(e.getKey()), e.getValue()) ? 1 : 0,
                        0, null, now - since, 0) != 1) continue;
                heldSince.remove(e.getKey());
            }
            carSets(e.getKey(), e.getValue(), changed);
        }
        if (seats) {
            for (int i = 0; i < LEVELLED.length - 1; i++) {
                Long level = LEVELLED[i][0], on = LEVELLED[i][1];
                Object n = reported.get(level), active = reported.get(on);
                if (hiddenClimate.contains(level) || !(n instanceof Long) || !(active instanceof Boolean)) continue;
                Object request = requestedSeat[i];
                int facts = ((Boolean)active ? 1 : 0)
                        | (request != null && !same(request, request instanceof Boolean ? active : n) ? 2 : 0)
                        | (commanding ? 4 : 0) | ((pendingSeatReports & (1 << i)) != 0 ? 8 : 0)
                        | (same(values.get(level), n) && (hiddenClimate.contains(on) || same(values.get(on), active)) ? 16 : 0);
                int next = vehicle(49, climateSteps, level.intValue(), facts, null, (Long)n, seatDeadline[i] - now);
                if (next <= 0) continue;
                if ((next & 1) != 0) requestedSeat[i] = null;
                if ((next & 2) == 0) continue;
                pendingSeatReports &= ~(1 << i);
                carSets(level, n, changed);
                carSets(on, active, changed);
                if (followed.contains(level)) changed.put(level, n);
                if (followed.contains(on)) changed.put(on, active);
            }
        }
        Out notify = updateNotify(changed);
        return notify == null ? Collections.<Out>emptyList() : Collections.singletonList(notify);
    }

    private Map<Object, Object> follow(int lane, List<Object> iids, Object transaction, int[] stats) {
        Map<Object, Object> held = new LinkedHashMap<Object, Object>();
        Map<Object, Object> missing = new LinkedHashMap<Object, Object>();
        List<String> named = new ArrayList<String>();
        List<String> seatSubscriptions = new ArrayList<String>();
        int registered = 0;
        for (Object o : iids) {
            Long iid = OpackCodec.asLong(o);
            if (iid == null) continue;
            int index = SeatSnapshot.index(iid);
            if (!hiddenClimate.contains(iid) && values.containsKey(iid) && index >= 0) registered |= 1 << index;
            if (!hiddenClimate.contains(iid) && followed.add(iid) && seatDiagnostic(iid))
                seatSubscriptions.add(Long.toString(iid));
            if (values.containsKey(iid)) held.put(iid, values.get(iid));
            else missing.put(iid, NO_VALUE);
            if (names.containsKey(iid)) named.add(names.get(iid));
        }
        if (stats != null) {
            stats[0] = held.size();
            stats[1] = missing.size();
        }
        out.log("VS phone follows " + iids.size() + " values (" + join(named) + "), " + held.size() + " of them set");
        out.log(followSummary(iids));
        if (!seatSubscriptions.isEmpty()) out.log("VS register lane=" + lane + " iids=" + join(seatSubscriptions));
        if (registered != 0 && seatSnapshot != null) seatSnapshot.register(lane, registered);
        Map<Object, Object> answer = dict("command", "registerResponse", "transactionID", transaction, "values", held);
        if (!missing.isEmpty()) answer.put("errors", missing);
        return answer;
    }

    /**
     * vsfollow v=1: numbers only and at most 120 bytes, so the detail log's 512-character cut never hides it. c512,
     * c768 and c1024 count the requested identifiers in [512,768), [768,1024) and [1024,1280).
     */
    static String followSummary(List<Object> iids) {
        int total = 0, c512 = 0, c768 = 0, c1024 = 0;
        for (Object o : iids) {
            if (total < 99999) total++;
            Long iid = OpackCodec.asLong(o);
            if (iid == null || iid < 512 || iid >= 1280) continue;
            if (iid < 768) {
                if (c512 < 99999) c512++;
            } else if (iid < 1024) {
                if (c768 < 99999) c768++;
            } else if (c1024 < 99999) {
                c1024++;
            }
        }
        return "vsfollow v=1 total=" + total + " c512=" + c512 + " c1024=" + c1024 + " c768=" + c768;
    }

    private Map<Object, Object> read(List<Object> iids, Object transaction, int[] stats) {
        Map<Object, Object> held = new LinkedHashMap<Object, Object>();
        Map<Object, Object> missing = new LinkedHashMap<Object, Object>();
        List<String> named = new ArrayList<String>();
        for (Object o : iids) {
            Long iid = OpackCodec.asLong(o);
            if (iid == null) continue;
            if (names.containsKey(iid)) named.add(names.get(iid));
            if (values.containsKey(iid)) held.put(iid, values.get(iid));
            else missing.put(iid, NO_VALUE);
        }
        if (stats != null) {
            stats[0] = held.size();
            stats[1] = missing.size();
        }
        out.log("VS phone reads " + join(named));
        Map<Object, Object> answer = dict("command", "readResponse", "transactionID", transaction);
        if (!held.isEmpty()) answer.put("values", held);
        if (!missing.isEmpty()) answer.put("errors", missing);
        return answer;
    }

    // IID 260 is already decoded. Only inspect the named CPRouteSegment fields.
    // Public CarPlay names are a probe, not a guarantee about the VS wire schema.
    private void observeLegs(Object value) {
        try {
            if (!"1".equals(Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, "persist.danpung.log", ""))) return;
            int shape = 0, lanes = 0, off = 0, good = 0, pref = 0;
            if (value instanceof List) {
                List<?> legs = (List<?>) value;
                shape = 1;
                // Multiple legs have no unambiguous current binding in this write.
                if (legs.size() == 1) {
                    Object leg = legs.get(0);
                    if (get(leg, "laneGuidances") instanceof List) shape = 2;
                    Object current = get(get(leg, "currentLaneGuidance"), "lanes");
                    if (current instanceof List) {
                        shape = 3;
                        List<?> rows = (List<?>) current;
                        if (rows.size() >= 1 && rows.size() <= 8) {
                            lanes = rows.size();
                            for (int i = 0; i < lanes; i++) {
                                Object s = get(rows.get(i), "status");
                                if (!(s instanceof Long) || (Long) s < 0 || (Long) s > 2) {
                                    off = good = pref = 0;
                                    break;
                                }
                                if ((Long) s == 0) off |= 1 << i;
                                else if ((Long) s == 1) good |= 1 << i;
                                else pref |= 1 << i;
                            }
                            if ((off | good | pref) == (1 << lanes) - 1) shape = 4;
                        }
                    }
                }
            }
            vsLaneSequence = vsLaneSequence >= 99999999 ? 1 : vsLaneSequence + 1;
            String row = "cpdiag v=1 seq=" + vsLaneSequence + " stage=17 shape=" + shape
                    + " lanes=" + lanes + " off=" + off + " good=" + good + " pref=" + pref;
            if (live) android.util.Log.i("DanpungCpLanes", row);
            else out.log(row);
        } catch (Throwable ignored) { } // Diagnostics must not change VS acknowledgments.
    }

    private List<Out> write(int lane, Map<Object, Object> written, Object transaction, int[] stats) {
        Map<Object, Object> results = new LinkedHashMap<Object, Object>();
        Map<Object, Object> changed = new LinkedHashMap<Object, Object>();
        Map<Object, Object> permitted = new LinkedHashMap<Object, Object>();
        boolean enabled = !live || DanpungClimate.controlsOn(), volume = enabled;
        Car c = car;
        if (c instanceof DCoreClimateClient && !((DCoreClimateClient)c).stateFresh()) enabled = false;
        int actions = 0;
        long viewClick = -1;
        boolean mixedView = demo != null && written.size() != 1 && written.containsKey(CpDemoPage.VIEW);
        for (Map.Entry<Object, Object> e : written.entrySet()) {
            Long iid = OpackCodec.asLong(e.getKey());
            if (iid == null) continue;
            Object v = e.getValue();
            if (mixedView) {
                results.put(iid, NO_VALUE);
                continue;
            }
            if (demo != null && iid == CpDemoPage.VIEW) {
                if (Long.valueOf(1L).equals(v)) demo.note(lane, 4, 4, 0);
                if (enabled && CpDemoPage.requested()) viewClick = demo.acceptView(transaction, v);
                results.put(iid, viewClick >= 0 ? WRITTEN : NO_VALUE);
                if (viewClick >= 0) {
                    changed.put(iid, 0L);
                    actions++;
                }
                continue;
            }
            if (demo != null && demo.button(iid)) {
                // This local, momentary UI action never enters the DCore command map.
                boolean ok = enabled && written.size() == 1 && CpDemoPage.requested()
                        && demo.press(iid, v, changed);
                if (ok) demo.note(lane, 4, iid == CpDemoPage.TURN ? 1 : iid == CpDemoPage.NEXT ? 2 : 3, 0);
                results.put(iid, ok ? WRITTEN : NO_VALUE);
                if (ok) actions++;
                continue;
            }
            if (live && CpVolumeLink.item(iid)) {
                // Only the music slider is connected. A stale climate connection says nothing about the volume.
                boolean ok = setMusic(iid, v, volume, changed);
                results.put(iid, ok ? WRITTEN : NO_VALUE);
                if (ok) actions++;
                continue;
            }
            if (seatSnapshot != null && SeatSnapshot.index(iid) >= 0) seatSnapshot.write(iid,v);
            if (!writable.contains(iid) || !enabled || !DCoreCpMap.acceptable(climateSteps, iid, v)
                    || (live && c instanceof DCoreClimateClient && !((DCoreClimateClient)c).canWrite(iid, v))) {
                out.log("VS phone may not write value " + iid);
                results.put(iid, NO_VALUE);
                continue;
            }
            if (shared.contains(iid)) out.log("VS phone set " + names.get(iid) + " to " + shown(v));
            else out.log("VS phone wrote " + names.get(iid));
            results.put(iid, WRITTEN);
            permitted.put(iid,v);
            if (iid.longValue() == 260L) observeLegs(v);
            // The phone has requested a physical seat level. Its next complete OEM reading
            // supplies both characteristics, including when the actuator declines the request.
            int seat = seatPair(iid);
            if (live && seat >= 0) {
                pendingSeatReports |= 1 << seat;
                // A level and its on switch can occur in one transaction. Prefer
                // the more specific level regardless of dictionary order.
                if (iid == LEVELLED[seat][0] || !written.containsKey(LEVELLED[seat][0])) {
                    requestedSeat[seat] = v;
                    seatDeadline[seat] = monoMs() + SEAT_CONFIRM_MS;
                }
                continue;
            }
            // LIVI hides a notification history entry here; M3 keeps no history, so nothing to hide
            Object before = values.put(iid, v);
            if (!same(before, v) && followed.contains(iid)) changed.put(iid, v);
        }
        if (c == null && !live && !themeOnly) {
            settle(permitted, changed);
        } else if (c != null && enabled) {
            // a real car: it does what LIVI's rules do itself, and the reader shows the result
            Map<Long, Object> sent = new LinkedHashMap<Long, Object>();
            long now = monoMs();
            for (Map.Entry<Object, Object> e : permitted.entrySet()) {
                Long iid = OpackCodec.asLong(e.getKey());
                sent.put(iid, e.getValue());
                if (!live || seatPair(iid) < 0) heldSince.put(iid, now);
            }
            if (!sent.isEmpty()) c.phoneWrote(this, sent, new TreeMap<Long, Object>(values));
        }
        if (stats != null) {
            stats[0] = permitted.size() + actions;
            stats[1] = results.size() - stats[0];
        }
        List<Out> answers = new ArrayList<Out>();
        Out reply = new Out(lane, wrap(dict("command", "writeResponse", "transactionID", transaction, "errors", results)));
        reply.viewClick = viewClick;
        answers.add(reply);
        Out notify = updateNotify(changed);
        if (notify != null) answers.add(notify);
        return answers;
    }

    private Map<Object, Object> control(Map<Object, Object> commands, Object transaction, int[] stats) {
        Map<Object, Object> answered = new LinkedHashMap<Object, Object>();
        Map<Object, Object> refused = new LinkedHashMap<Object, Object>();
        for (Map.Entry<Object, Object> e : commands.entrySet()) {
            Long iid = OpackCodec.asLong(e.getKey());
            if (demo != null && Long.valueOf(CpDemoPage.IMAGE).equals(iid)) {
                Object args = e.getValue();
                boolean empty = args == null || (args instanceof Map && ((Map<?, ?>)args).isEmpty());
                byte[] data = commands.size() == 1 && empty && CpDemoPage.requested()
                        ? demo.archive(monoMs()) : null;
                if (data == null) refused.put(iid, NO_VALUE);
                else answered.put(iid, dict("imageArchive", data));
                continue;
            }
            String name = iid == null ? null : controls.get(iid);
            if (name == null || (live && !DanpungClimate.controlsOn())) {
                out.log("VS phone sent command " + shown(e.getKey()) + ", the car has none such");
                refused.put(e.getKey(), NO_SUCH_COMMAND);
                continue;
            }
            // LIVI's radio controls; the car has no radio hooked up, so they are only logged
            out.log("VS phone pressed " + name + " " + shown(e.getValue()));
            answered.put(e.getKey(), null);
        }
        if (stats != null) {
            stats[0] = answered.size();
            stats[1] = refused.size();
        }
        Map<Object, Object> answer = dict("command", "controlResponse", "transactionID", transaction);
        if (!answered.isEmpty()) answer.put("values", answered);
        if (!refused.isEmpty()) answer.put("errors", refused);
        return answer;
    }

    /** the empty notification history LIVI sends when the phone follows it */
    private List<Out> historyUpdate() {
        List<Out> answers = new ArrayList<Out>();
        for (int n = 0; n < HISTORY_SLOTS; n++) {
            long iid = historySlot(n);
            Object[] group = { iid + 1, "", iid + 2, "", iid + 3, 0L, iid + 4, "", iid + 5, 0L, iid + 6, true, iid + 7, true };
            Map<Object, Object> pairs = new LinkedHashMap<Object, Object>();
            for (int i = 0; i < group.length; i += 2) {
                values.put((Long) group[i], group[i + 1]);
                pairs.put(group[i], group[i + 1]);
            }
            answers.add(updateNotify(pairs));
        }
        return answers;
    }

    static long historySlot(int n) {
        return HISTORY + 1 + 8 * n;
    }

    // ---- LIVI rules.rs ----

    private void settle(Map<Object, Object> written, Map<Object, Object> changed) {
        keepZonesSynced(written, changed);
        switchByLevel(written, changed);
        followAuto(written, changed);
        runMaxAc(written, changed);
        muteByVolume(written, changed);
    }

    /** the value written for iid, or NONE */
    private static Object find(Map<Object, Object> written, long iid) {
        for (Map.Entry<Object, Object> e : written.entrySet()) {
            Long k = OpackCodec.asLong(e.getKey());
            if (k != null && k == iid) return e.getValue();
        }
        return NONE;
    }

    private static final Object NONE = new Object();

    private void muteByVolume(Map<Object, Object> written, Map<Object, Object> changed) {
        Long volume = OpackCodec.asLong(values.get(VOLUME));
        long level = volume == null ? 0 : volume;
        Object mute = find(written, MUTE), loud = find(written, VOLUME);
        if (Boolean.TRUE.equals(mute) && level > 0) {
            resume.put(VOLUME, level);
            carSets(VOLUME, 0L, changed);
        } else if (Boolean.FALSE.equals(mute) && level == 0) {
            Object back = resume.containsKey(VOLUME) ? resume.get(VOLUME) : (Object) 50L;
            carSets(VOLUME, back, changed);
        } else if (mute == NONE && loud instanceof Long && (Long) loud > 0) {
            carSets(MUTE, false, changed);
        }
    }

    private void keepZonesSynced(Map<Object, Object> written, Map<Object, Object> changed) {
        if (!Boolean.TRUE.equals(values.get(ZONES_SYNCED))) return;
        if (find(written, PASSENGER_TARGET) != NONE && find(written, ZONES_SYNCED) == NONE) {
            carSets(ZONES_SYNCED, false, changed);
        } else if (values.containsKey(DRIVER_TARGET)) {
            carSets(PASSENGER_TARGET, values.get(DRIVER_TARGET), changed);
        }
    }

    private void switchByLevel(Map<Object, Object> written, Map<Object, Object> changed) {
        for (long[] pair : LEVELLED) {
            long levelIid = pair[0], onIid = pair[1];
            Object level = find(written, levelIid), on = find(written, onIid);
            if (level instanceof Long) {
                carSets(onIid, (Long) level > 0, changed);
            } else if (on instanceof Boolean) {
                boolean isOn = (Boolean) on;
                boolean held = values.containsKey(levelIid);
                Object now = values.get(levelIid);
                boolean zero = held && Long.valueOf(0).equals(now);
                if (!isOn && !zero) {
                    if (held) resume.put(levelIid, now);
                    carSets(levelIid, 0L, changed);
                } else if (isOn && zero) {
                    Object back = resume.containsKey(levelIid) ? resume.get(levelIid) : (Object) 1L;
                    carSets(levelIid, back, changed);
                }
            }
        }
    }

    private void followAuto(Map<Object, Object> written, Map<Object, Object> changed) {
        Object auto = find(written, AUTO_CLIMATE);
        if (auto instanceof Boolean) {
            carSets(FAN_AUTO, auto, changed);
            for (long vent : VENTS) carSets(vent + 2, auto, changed);
            return;
        }
        boolean fanByHand = find(written, FAN_LEVEL) != NONE || find(written, FAN_ON) != NONE;
        boolean ventsByHand = false;
        for (long vent : VENTS) ventsByHand |= find(written, vent + 1) != NONE;
        if (fanByHand) carSets(FAN_AUTO, false, changed);
        if (ventsByHand) for (long vent : VENTS) carSets(vent + 2, false, changed);
        if (fanByHand || ventsByHand) carSets(AUTO_CLIMATE, false, changed);
    }

    private void runMaxAc(Map<Object, Object> written, Map<Object, Object> changed) {
        Object[][] takes = { { DRIVER_TARGET, TEMPERATURE_LO }, { PASSENGER_TARGET, TEMPERATURE_LO },
                { COMPRESSOR, true }, { RECIRCULATION, true }, { FAN_LEVEL, 7L }, { FAN_ON, true },
                { FAN_AUTO, false }, { AUTO_CLIMATE, false } };
        Object max = find(written, MAX_AC);
        boolean tookWritten = false;
        for (Object[] t : takes) tookWritten |= find(written, (Long) t[0]) != NONE;
        if (Boolean.TRUE.equals(max) && beforeMaxAc == null) {
            beforeMaxAc = new ArrayList<Object[]>();
            for (Object[] t : takes) if (values.containsKey(t[0])) beforeMaxAc.add(new Object[] { t[0], values.get(t[0]) });
            for (Object[] t : takes) carSets((Long) t[0], t[1], changed);
        } else if (Boolean.FALSE.equals(max)) {
            List<Object[]> before = beforeMaxAc;
            beforeMaxAc = null;
            if (before != null) for (Object[] t : before) carSets((Long) t[0], t[1], changed);
        } else if (beforeMaxAc != null && tookWritten) {
            beforeMaxAc = null;
            carSets(MAX_AC, false, changed);
        }
    }

    private void carSets(Long iid, Object v, Map<Object, Object> changed) {
        if (hiddenClimate.contains(iid)) return;
        Object prior = values.get(iid);
        if ((prior != null || values.containsKey(iid)) && same(prior, v)) return;
        // Volumes can change ten times a second. cpvoltx records when they were sent, not the level.
        if (names.containsKey(iid) && iid != VOLUME && iid != MUTE && iid != MEDIA_LEVEL)
            out.log("VS car set " + names.get(iid) + " to " + shown(v));
        values.put(iid, v);
        if (followed.contains(iid)) changed.put(iid, v);
        Long notifier = notifiers.get(iid);
        if (notifier != null && names.containsKey(iid)) {
            Long count = OpackCodec.asLong(values.get(notifier));
            long next = ((count == null ? 0 : count) + 1) % 256;
            values.put(notifier, next);
            if (followed.contains(notifier)) changed.put(notifier, next);
        }
    }

    // ---- LIVI wire.rs ----

    private static int seatPair(long iid) {
        return vehicle(51, 0, 0, 0, null, iid, 0);
    }

    private static boolean seatDiagnostic(long iid) {
        return iid == 571 || seatPair(iid) >= 0;
    }

    synchronized void retrySeatReports(int pairs) {
        pendingSeatReports |= pairs;
    }

    private static Out updateNotify(Map<Object, Object> changed) {
        if (changed.isEmpty()) return null;
        List<String> seats = new ArrayList<String>();
        int pairs = 0;
        for (Map.Entry<Object,Object> entry : changed.entrySet()) {
            Long iid = OpackCodec.asLong(entry.getKey());
            Object value = entry.getValue();
            if (iid == null || !seatDiagnostic(iid) || !(value instanceof Boolean || value instanceof Long)) continue;
            seats.add(iid + "=" + value);
            int pair = seatPair(iid);
            if (pair >= 0) pairs |= 1 << pair;
        }
        Out reply = new Out(HIGH, wrap(dict("command", "updateNotify", "values", changed)), join(seats), pairs,
                seats.isEmpty() ? null : SeatSnapshot.sentValues(changed));
        reply.mediaVolume = mediaLevel(changed);
        reply.mediaLevel = levelIn(changed);
        return reply;
    }

    static byte[] wrap(Object inner) {
        return OpackCodec.encode(dict("pluginID", PLUGIN_ID, "pluginData", OpackCodec.encode(inner)));
    }

    static String shown(Object v) {
        if (v instanceof byte[]) return ((byte[]) v).length + " B";
        if (v instanceof List && ((List<?>) v).size() > 4) return ((List<?>) v).size() + " items";
        if (v == null) return "null";
        if (v instanceof Map || v instanceof List) return Opack.show(v);
        return String.valueOf(v);
    }

    // ---- small helpers ----

    static Map<Object, Object> dict(Object... kv) {
        Map<Object, Object> m = new LinkedHashMap<Object, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static Object get(Object dict, String key) {
        return dict instanceof Map ? ((Map<?, ?>) dict).get(key) : null;
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Object v) {
        return v instanceof List ? (List<Object>) v : new ArrayList<Object>();
    }

    @SuppressWarnings("unchecked")
    static Map<Object, Object> map(Object v) {
        return v instanceof Map ? (Map<Object, Object>) v : new LinkedHashMap<Object, Object>();
    }

    static boolean hasIid(List<Object> iids, long iid) {
        for (Object o : iids) {
            Long n = OpackCodec.asLong(o);
            if (n != null && n == iid) return true;
        }
        return false;
    }

    /** OPACK value equality, as LIVI's Value compares (data by content) */
    static boolean same(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof byte[] && b instanceof byte[]) return Arrays.equals((byte[]) a, (byte[]) b);
        if (a instanceof List && b instanceof List) {
            List<?> x = (List<?>) a, y = (List<?>) b;
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) if (!same(x.get(i), y.get(i))) return false;
            return true;
        }
        if (a instanceof Map && b instanceof Map) {
            List<?> x = new ArrayList<Object>(((Map<?, ?>) a).entrySet()), y = new ArrayList<Object>(((Map<?, ?>) b).entrySet());
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) {
                Map.Entry<?, ?> p = (Map.Entry<?, ?>) x.get(i), q = (Map.Entry<?, ?>) y.get(i);
                if (!same(p.getKey(), q.getKey()) || !same(p.getValue(), q.getValue())) return false;
            }
            return true;
        }
        return a.equals(b);
    }

    static String join(List<String> parts) {
        StringBuilder s = new StringBuilder();
        for (String p : parts) s.append(s.length() == 0 ? "" : " ").append(p);
        return s.toString();
    }
}
