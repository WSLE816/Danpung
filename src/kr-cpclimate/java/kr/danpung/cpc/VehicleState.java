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
    static final long VOLUME = 2306, MUTE = 2309, GUIDANCE = 2311;
    static final long TEMPORARY_ZONE = 3085, VERSION_LINE = 1281;
    private static final int SEAT_LOG=16, OEM_CHECK=32, OBSERVE_LEGS=64, NOTE_VIEW=128, SEAT_PAIR=256;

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
    // Protected by VsChannel.VS_FILE_LOCK. Retry a failed rotation on the next update.
    int recordedGen = -1;
    /** diagnostic message counters for danpung-cpc.vs (session-scoped) */
    // RX, TX, register, read, write, control and lane diagnostics. Guarded by this.
    final int[] traffic = new int[7];
    /** when the session that made this state started (monotonic ms) */
    volatile long startedAt;
    private final Map<Long, Long> heldSince = new HashMap<Long, Long>();
    SeatSnapshot seatSnapshot;
    // Rust holds a retry mask and six independent {target, time lo, time hi} entries.
    private final int[] seatJournal = new int[19];
    private final int[] observations = new int[19 + 7 * DCoreCpMap.SLOTS];
    private final int[] snapshot = new int[DCoreCpMap.SLOTS];
    final TreeMap<Long, Object> values = new TreeMap<Long, Object>();
    final TreeSet<Long> followed = new TreeSet<Long>();
    // 2317 is the Vehicle media-volume characteristic. A request with
    // NO_VALUE, a system volume (2306) or a read is not a delivered value.
    private static final long MEDIA_LEVEL = 2317L;
    volatile int mediaLane = -1;
    // What the phone was last told. A read request can replace the stored
    // value without a notification, so values alone cannot show a gap.
    volatile long toldLevel = -1;
    final int nativeSession;
    // One numeric snapshot per channel owner. Keep only the three volatile
    // mirrors needed by the telemetry reader, panel and Binder worker.
    volatile int volumeTurn;
    private final int[] volume = {0,0,0,-1,-1,0,0,0,0,0,0};

    private int levelEvent(int event, int a, int b, long now, long value) {
        int action = vehicle(103,event,a,b,volume,now,value);
        if (action >= 0) {
            toldLevel = volume[3];
            mediaLane = volume[4];
            volumeTurn = volume[0];
        }
        return action;
    }

    synchronized void mediaDelivered(int lane) {
        if (levelEvent(1,lane,0,0,0)==1) DanpungClimate.panelChanged();
    }

    synchronized void mediaClosed(int lane) {
        if (levelEvent(2,lane,0,0,0)==1) DanpungClimate.panelChanged();
    }

    private static int levelIn(Map<?, ?> map) {
        Object v = map.get(MEDIA_LEVEL);
        return vehicle(104,v instanceof Long ? 1 : 0,0,0,null,v instanceof Long ? (Long)v : 0L,0);
    }

    /** TD-069: the car's current music level, for a phone that shows its gauge.
     * Both volume items and mute come from one level, as in the regular sample. */
    synchronized List<Out> musicLevel(int percent) {
        if (levelEvent(13,levelFacts(),percent,0,levelIn(values)) != 1) return Collections.emptyList();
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
        return levelEvent(12,turn,0,monoMs(),0)==1 ? musicLevel(percent) : Collections.<Out>emptyList();
    }

    /** After a regular sample: tell the level again if the phone may hold another one, whatever screen is in front. */
    synchronized List<Out> levelAgain() {
        if (levelEvent(7,levelFacts(),0,monoMs(),levelIn(values))!=1) return Collections.emptyList();
        Map<Object, Object> level = new LinkedHashMap<Object, Object>(8);
        for (Long iid : new Long[] { VOLUME, MUTE, MEDIA_LEVEL })
            if (followed.contains(iid) && values.containsKey(iid)) level.put(iid, values.get(iid));
        return Collections.singletonList(updateNotify(level));
    }

    synchronized void levelSending() { levelEvent(3,0,0,0,0); }

    synchronized void levelSent(long level, boolean sent) {
        levelEvent(4,sent ? 1 : 0,0,0,level);
    }

    private int levelFacts() {
        return (live?1:0) | (themeOnly?0:2) | (followed.contains(MEDIA_LEVEL)?4:0)
                | (heldSince.containsKey(MEDIA_LEVEL)?8:0);
    }

    synchronized boolean mediaReady() {
        return levelEvent(6,levelFacts(),0,0,levelIn(values))==1;
    }

    synchronized boolean volumeBusy() { return levelEvent(5,0,0,monoMs(),0)!=0; }

    private final int[] gainLog = new int[3];
    private void logGuidance(boolean write, int level) {
        int event = vehicle(141, write?1:0, level, nativeSession, gainLog, monoMs(), 0);
        if (event >= 0) DanpungClimate.log("cpnavgain v=1 ev=" + (event & 3) + " level=" + level
                + " store=" + (event >>> 2));
    }

    private int guidance(boolean write, Object value) {
        Car client = car;
        boolean active = client instanceof DCoreClimateClient && ((DCoreClimateClient)client).audioActive(this);
        int facts = kr.danpung.usbexisting.WirelessPolicy.bits(live, !themeOnly,
                sessionGen == VsChannel.sessionGen, active && client == car,
                followed.contains(GUIDANCE), writable.contains(GUIDANCE), value instanceof Long);
        return vehicle(138, nativeSession, facts, write?1:0, null, value instanceof Long ? (Long)value : 0L, GUIDANCE);
    }

    /** True: the value is stored, told to the phone's other volume item and on its way to the car. */
    private boolean setMusic(Long iid, Object v, boolean allowed, Map<Object, Object> changed) {
        int permit = (allowed ? 1:0) | (CpVolumeLink.slider(iid)?2:0)
                | (car instanceof DCoreClimateClient?4:0) | (mediaReady()?8:0);
        if (v instanceof Long && vehicle(80,permit,0,0,null,(Long)v,0)==1
                && CpVolumeLink.offer(this, iid, ((Long) v).intValue(), volumeTurn + 1)) {
            if (levelEvent(8,0,0,monoMs(),(Long)v)!=1) return false;
            carSets(VOLUME, v, changed);
            carSets(MUTE, (Long) v == 0, changed);
            carSets(MEDIA_LEVEL, v, changed);
            return true;
        }
        // The car keeps its value. Tell the phone at once, at most once a second. The next sample repeats the level.
        if (levelEvent(9,CpVolumeLink.slider(iid)?1:0,0,monoMs(),iid)==1) {
            out.log("VS phone may not write value " + iid);
            if (followed.contains(iid) && values.containsKey(iid)) changed.put(iid, values.get(iid));
        }
        return false;
    }

    /** The car has answered the value of this turn. percent: what the car has now, -1 if that is unknown. */
    synchronized List<Out> volumeSettled(int turn, int percent, boolean refused) {
        return levelEvent(10,turn,refused?1:0,monoMs(),percent)==1
                ? musicLevel(percent) : Collections.<Out>emptyList();
    }

    synchronized List<Out> volumeEnd(int percent, boolean again) {
        return levelEvent(11,again?1:0,0,0,percent)==1 ? musicLevel(percent) : Collections.<Out>emptyList();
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
    private static final long INTERIOR_STYLE = 770, EXTERIOR_STYLE = 771, VEHICLE_LAYOUT = 772;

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

    @SuppressWarnings("unchecked")
    VehicleState(VsChannel.Log out, boolean live, boolean themeOnly, int mask, int steps, int demoGeneration, int nativeSession) {
        this.nativeSession = nativeSession;
        this.demoGeneration = demoGeneration;
        this.out = out;
        this.live = live;
        this.themeOnly = themeOnly;
        this.climateMask = mask;
        this.climateSteps = steps;
        String model = variant;
        int style = model == null || model.isEmpty() ? 0 : "DBX".equals(model) ? 2 : 1;
        int plan = vehicle(126, style, themeOnly ? 1 : 0, live ? 1 : 0, null, demoGeneration, 0);
        if (themeOnly ? (plan != 4 && plan != 5) : (plan != 0 && plan != 1 && plan != 3))
            throw new IllegalStateException("vehicle catalogue");
        demo = plan == 3 && CpDemoPage.requested() ? new CpDemoPage(this) : null;
        String variantName = (plan & 1) == 0 ? null : model;
        if (variantName != null) {
            names.put(EXTERIOR_STYLE, "exteriorStyle");
            names.put(VEHICLE_LAYOUT, "vehicleLayout");
            out.log("VS vehicle variant " + variantName + " (exteriorStyle, interiorStyle, vehicleLayout)");
        }
        if (themeOnly) {
            names.put(INTERIOR_STYLE, "interiorStyle");
        } else {
            // Neither the HVAC base nor its write permissions may enter the S1 session.
            values.putAll((Map<Long,Object>) OpackCodec.decode(VsData.values()));
            List<?> index = (List<?>) OpackCodec.decode(VsData.catalog(2));
            writable.addAll((List<Long>) index.get(0));
            shared.addAll((List<Long>) index.get(1));
            notifiers.putAll((Map<Long, Long>) index.get(2));
            names.putAll((Map<Long, String>) index.get(3));
            controls.putAll((Map<Long, String>) index.get(4));
            if (demo != null) {
                names.put(CpDemoPage.SYMBOL, "carView");
                names.put(CpDemoPage.LABEL, "carViewAngle");
                out.log("VS demo catalogue S2");
            }
        }
        accessories = new OpackCodec.Raw(CpClimateCatalog.filter(
                demo == null ? plan & ~2 : plan, style == 1 ? model : null, mask, steps,
                hiddenClimate,values,writable,shared,names));
        if (themeOnly) return;
        values.keySet().removeAll(hiddenClimate);
        writable.removeAll(hiddenClimate);
        shared.removeAll(hiddenClimate);
        names.keySet().removeAll(hiddenClimate);
        notifiers.keySet().removeAll(hiddenClimate);
        if (live || CpVehicleTelemetry.testSource != null) CpVehicleTelemetry.sync(this);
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

    synchronized int noteRx(int type, int prior) {
        int plan = vehicle(129, 0, type, prior, traffic, 0, 0);
        return plan < 0 ? 0 : plan;
    }

    synchronized void noteTx() {
        vehicle(129, 1, 0, 0, traffic, 0, 0);
    }

    List<Out> handle(int lane, byte[] message) {
        return handle(lane, message, 0, message.length);
    }

    synchronized List<Out> handle(int lane, byte[] message, int offset, int length) {
        List<Out> answers = new ArrayList<Out>();
        Object request;
        int[] meta = {offset, length};
        try {
            request = OpackCodec.decode(message, meta);
        } catch (IllegalArgumentException malformed) {
            out.log("VS invalid envelope or plugin data, dropped");
            return answers;
        }
        int facts = 1 | (live || CpVehicleTelemetry.testSource != null ? 2 : 0)
                | (themeOnly ? 4 : 0);
        int action = vehicle(129, 2, meta[1], facts, traffic, 0, 0);
        if (action < 0) return answers;
        Object transaction = get(request, "transactionID");
        Object given = get(request, "values");
        int kind = action & 255;
        if (demo != null) demo.observe(lane, meta[0], meta[1]);
        if (car instanceof DCoreClimateClient && !((DCoreClimateClient)car).stateFresh())
            expire(Collections.<Long,Object>emptyMap(), snapshot);
        if (kind == 1) {
            out.log("VS phone reads the vehicle description");
            Out reply = new Out(lane, OpackCodec.reply(kind, transaction, accessories, null));
            answers.add(reply);
            CpLayoutDiag.cpDispStage4(lane, 1, 0, 1, 0, reply.message.length);
        } else if (kind == 2 || kind == 3) {
            boolean register = kind == 2;
            if ((action & 256) != 0) CpVehicleTelemetry.sync(this);
            List<Object> iids = list(given);
            int[] stats = new int[3];
            Out reply = query(lane, iids, transaction, stats, register);
            answers.add(reply);
            if (register) {
                if (demo != null && (stats[2]&1)!=0) {
                    if (followed.contains(CpDemoPage.SYMBOL)) demo.note(lane,2,2,0);
                    if (demo.hasArchive()) answers.add(updateNotify(dict(CpDemoPage.SYMBOL,values.get(CpDemoPage.SYMBOL))));
                }
                if (!themeOnly && (stats[2]&2)!=0) answers.addAll(historyUpdate());
                if ((stats[2]&4)!=0) out.log("VS phone is ready for notifications (not shown by M3)");
            }
            CpLayoutDiag.cpDispStage4(lane,kind,iids.size(),stats[0],stats[1],totalBytes(answers));
        } else if (kind == 4) {
            Map<Object, Object> writtenMap = map(given);
            int[] stats = new int[2];
            answers.addAll(write(lane, writtenMap, transaction, stats));
            CpLayoutDiag.cpDispStage4(lane, 4, writtenMap.size(), stats[0], stats[1], totalBytes(answers));
        } else if (kind == 5) {
            Map<Object, Object> commandsMap = map(given);
            int[] stats = new int[3];
            Out reply = control(lane, commandsMap, transaction, stats);
            answers.add(reply);
            if (demo != null && stats[2] != 0) {
                demo.note(lane, 3, 5, 0);
                if (followed.contains(CpDemoPage.SYMBOL))
                    answers.add(updateNotify(dict(CpDemoPage.SYMBOL, values.get(CpDemoPage.SYMBOL))));
            }
            CpLayoutDiag.cpDispStage4(lane, 5, commandsMap.size(), stats[0], stats[1], reply.message.length);
        } else {
            if (demo == null) out.log("VS unrecognized command");
        }
        return answers;
    }

    private static int totalBytes(List<Out> outs) {
        int[] lengths = new int[outs.size()];
        for (int i = 0; i < lengths.length; i++) {
            Out out = outs.get(i);
            if (out != null && out.message != null) lengths[i] = out.message.length;
        }
        return vehicle(105,0,0,0,lengths,0,0);
    }

    private static final Long[] TARGETS = { DRIVER_TARGET, PASSENGER_TARGET };

    private static long target(Object value) {
        return Double.doubleToRawLongBits(value instanceof Double ? (Double)value : Double.NaN);
    }

    private int expire(Map<Long,Object> reported, int[] row) {
        if (reported.size() > row.length) throw new IllegalStateException("VS snapshot");
        int n = 0;
        for (long id : reported.keySet()) if (id == (int)id) row[n++] = (int)id;
        int known = vehicle(107,climateMask,climateSteps,n,row,
                target(reported.get(DRIVER_TARGET)),target(reported.get(PASSENGER_TARGET)));
        if (known < 0) throw new IllegalStateException("VS snapshot");
        for (int i=0; i<row[2]; i++) values.remove((long)row[3+i]);
        return known;
    }

    synchronized List<Out> fromDcore(Map<Long, Object> reported) {
        int[] row = snapshot;
        int known = expire(reported,row);
        // The lanes may share one immutable observation with different display limits.
        if (row[0] != 0 || row[1] != 0) {
            reported = new TreeMap<Long,Object>(reported);
            for (int i=0; i<TARGETS.length; i++)
                if (row[i] != 0) reported.put(TARGETS[i],row[i]/2.0);
        }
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
        if (reported.size() > DCoreCpMap.SLOTS) throw new IllegalStateException("VS observation");
        long now = monoMs();
        boolean commanding = car instanceof DCoreClimateClient && ((DCoreClimateClient)car).commanding();
        // The monitor protects this reusable numeric frame. Copy only accepted
        // actions before calling log / notification code that may re-enter.
        int[] row = observations;
        int at = seatJournal.length;
        System.arraycopy(seatJournal, 0, row, 0, at);
        for (Map.Entry<Long,Object> e : reported.entrySet()) {
            Long id = e.getKey(), since = heldSince.get(id);
            Object v = e.getValue(), prior = values.get(id);
            long bits = DCoreCpMap.raw(v), age = since == null ? 0 : now - since;
            row[at++] = id.intValue();
            row[at++] = (int)(id >>> 32);
            row[at++] = (hiddenClimate.contains(id) ? 1 : 0) | (same(prior,v) ? 2 : 0)
                    | (prior != null || values.containsKey(id) ? 4 : 0)
                    | (since == null ? 0 : 8) | (DCoreCpMap.type(v) << 4);
            row[at++] = (int)bits;
            row[at++] = (int)(bits >>> 32);
            row[at++] = (int)age;
            row[at++] = (int)(age >>> 32);
        }
        int n = vehicle(151,climateSteps,(live ? 1 : 0) | (commanding ? 2 : 0),reported.size(),row,now,0);
        if (n < 0) throw new IllegalStateException("VS observation");
        System.arraycopy(row, 0, seatJournal, 0, seatJournal.length);
        if (n == 0) return Collections.emptyList();
        int[] plan = Arrays.copyOfRange(row, seatJournal.length, seatJournal.length + 3*n);
        Map<Object,Object> changed = new LinkedHashMap<Object,Object>();
        for (int i=0; i<plan.length; i+=3) {
            Long id = (plan[i] & 0xffffffffL) | ((long)plan[i+1] << 32);
            int action = plan[i+2];
            if ((action & 1) != 0) heldSince.remove(id);
            if ((action & 2) != 0) carSets(id, reported.get(id), changed);
            if ((action & 4) != 0 && followed.contains(id)) changed.put(id, reported.get(id));
        }
        Out notify = updateNotify(changed);
        return notify == null ? Collections.<Out>emptyList() : Collections.singletonList(notify);
    }

    // Bound the JNI call count even on a large registration. The first six
    // words are cumulative counters, seat mask and special subscriptions.
    private static final int CHUNK = 128;
    private static void inspectIids(int[] row, List<Object> ids, int at, int n,
            VehicleState owner, boolean register) {
        for (int i=0; i<n; i++) {
            Long id = OpackCodec.asLong(ids.get(at+i));
            int p = 6+3*i;
            row[p] = id==null ? 0 : id.intValue();
            row[p+1] = id==null ? 0 : (int)(id >>> 32);
            row[p+2] = id==null ? -1 : owner==null ? 0 : (owner.values.containsKey(id)?1:0)
                    | (owner.hiddenClimate.contains(id)?2:0);
        }
        if (vehicle(66,register?1:0,n,0,row,0,0)!=0) throw new IllegalStateException("VS query");
    }

    private Out query(int lane, List<Object> ids, Object ticket, int[] stats, boolean register) {
        Map<Object,Object> held = new LinkedHashMap<Object,Object>();
        Map<Object,Object> missing = new LinkedHashMap<Object,Object>();
        List<String> named = new ArrayList<String>();
        List<String> seats = new ArrayList<String>();
        if (live && ids.contains(GUIDANCE)) {
            int level = guidance(false, null);
            if (register) logGuidance(false, level);
            if (level >= 0) values.put(GUIDANCE, (long)level);
            else values.remove(GUIDANCE);
        }
        int[] row = new int[6+3*Math.min(CHUNK,ids.size())];
        for (int at=0; at<ids.size(); at+=CHUNK) {
            int n=Math.min(CHUNK,ids.size()-at);
            inspectIids(row,ids,at,n,this,register);
            for (int i=0;i<n;i++) {
                int flags=row[8+3*i];
                if (flags==0) continue;
                Long iid=OpackCodec.asLong(ids.get(at+i));
                if ((flags&4)!=0 && followed.add(iid) && (flags&8)!=0) seats.add(Long.toString(iid));
                if ((flags&1)!=0) held.put(iid,values.get(iid));
                if ((flags&2)!=0) missing.put(iid,NO_VALUE);
                if (names.containsKey(iid)) named.add(names.get(iid));
            }
        }
        stats[0]=held.size();stats[1]=missing.size();stats[2]=row[5];
        if (register) {
            out.log("VS phone follows " + ids.size() + " values (" + join(named) + "), " + held.size() + " of them set");
            out.log(summary(row));
            if (!seats.isEmpty()) out.log("VS register lane=" + lane + " iids=" + join(seats));
            if (row[4]!=0 && seatSnapshot!=null) seatSnapshot.register(lane,row[4]);
        } else out.log("VS phone reads " + join(named));
        Out out = new Out(lane, OpackCodec.reply(register ? 2 : 3, ticket, held, missing));
        out.mediaLevel = levelIn(held);
        out.mediaVolume = register && out.mediaLevel >= 0;
        return out;
    }

    private static String summary(int[] row) {
        return kr.danpung.dnative.DCarPlayBridge.vehicleReport(8, Arrays.copyOf(row, 4));
    }

    static String followSummary(List<Object> ids) {
        int[] row = new int[6+3*CHUNK];
        for (int at=0;at<ids.size();at+=CHUNK) inspectIids(row,ids,at,Math.min(CHUNK,ids.size()-at),null,false);
        return summary(row);
    }

    // IID 260 is already decoded. Only inspect the named CPRouteSegment fields.
    // Public CarPlay names are a probe, not a guarantee about the VS wire schema.
    private void observeLegs(Object value) {
        try {
            if (!"1".equals(DanpungClimate.prop("persist.danpung.log"))) return;
            List<Object> legs = list(value);
            Object leg = legs.size()==1 ? legs.get(0) : null;
            Object current = get(get(leg,"currentLaneGuidance"),"lanes");
            List<Object> rows = list(current);
            int[] view = new int[11];
            view[0] = vehicle(129, 3, 0, 0, traffic, 0, 0);
            view[1] = kr.danpung.usbexisting.WirelessPolicy.bits(value instanceof List,
                    get(leg,"laneGuidances") instanceof List, current instanceof List);
            view[2] = rows.size();
            for (int i=0; i<rows.size() && i<8; i++) {
                Object status = get(rows.get(i),"status");
                view[3+i] = status instanceof Long && ((Long)status).intValue()==(Long)status
                        ? ((Long)status).intValue() : -1;
            }
            String row = kr.danpung.dnative.DCarPlayBridge.vehicleReport(10, view);
            if (row == null) return;
            if (live) android.util.Log.i("DanpungCpLanes", row);
            else out.log(row);
        } catch (Throwable ignored) { } // Diagnostics must not change VS acknowledgments.
    }

    private List<Out> write(int lane, Map<Object, Object> written, Object transaction, int[] stats) {
        Map<Object, Object> results = new LinkedHashMap<Object, Object>();
        Map<Object, Object> changed = new LinkedHashMap<Object, Object>();
        Map<Long, Object> permitted = new LinkedHashMap<Long, Object>();
        Car c = car;
        int facts = (live ? 1 : 0) | (live && DanpungClimate.controlsOn() ? 2 : 0)
                | (c instanceof DCoreClimateClient ? 4 : 0)
                | (c instanceof DCoreClimateClient && ((DCoreClimateClient)c).stateFresh() ? 8 : 0)
                | (themeOnly ? 16 : 0) | (c != null ? 32 : 0);
        int plan = vehicle(112,facts,0,0,null,0,0);
        if (plan < 0) throw new IllegalStateException("VS write");
        boolean enabled = (plan & 1) != 0;
        int actions = 0;
        long viewClick = -1;
        int controls = (demo!=null?1:0)|(written.containsKey(CpDemoPage.VIEW)?2:0)|(live?4:0)
                | (enabled ? 8 : 0) | (c instanceof DCoreClimateClient ? 32 : 0);
        for (Map.Entry<Object, Object> e : written.entrySet()) {
            Long iid = OpackCodec.asLong(e.getKey());
            if (iid == null) continue;
            Object v = e.getValue();
            int action = DCoreCpMap.writePlan(controls | (writable.contains(iid) ? 16 : 0),
                    written.size(), climateSteps, iid, v);
            if (action < 0) throw new IllegalStateException("VS write plan");
            if ((action & SEAT_LOG) != 0 && seatSnapshot != null) seatSnapshot.write(iid,v);
            int route = action & 15;
            if ((route >= 1 && route <= 5) || route == 7) {
                boolean ok;
                if (route == 7) {
                    int level = (plan & 2) != 0 ? guidance(true, v) : -1;
                    logGuidance(true, level);
                    ok = level >= 0;
                    if (ok) {
                        carSets(iid, (long)level, changed);
                        if (!Long.valueOf(level).equals(v)) changed.put(iid, (long)level);
                    }
                } else if (route == 5) {
                    ok = setMusic(iid, v, (plan & 2) != 0, changed);
                } else if (route == 1) {
                    if ((action & NOTE_VIEW) != 0) demo.note(lane, 4, 4, 0);
                    if (enabled && CpDemoPage.requested()) viewClick = demo.acceptView(transaction, v);
                    ok = viewClick >= 0;
                    if (ok) changed.put(iid, 0L);
                } else {
                    ok = enabled && CpDemoPage.requested() && demo.press(iid, v, changed);
                    if (ok) demo.note(lane, 4, route-1, 0);
                }
                results.put(iid, ok ? WRITTEN : NO_VALUE);
                if (ok) actions++;
                continue;
            }
            if (route != 6 || ((action & OEM_CHECK) != 0 && !((DCoreClimateClient)c).canWrite(iid,v))) {
                out.log("VS phone may not write value " + iid);
                results.put(iid, NO_VALUE);
                continue;
            }
            if (shared.contains(iid)) out.log("VS phone set " + names.get(iid) + " to " + shown(v));
            else out.log("VS phone wrote " + names.get(iid));
            results.put(iid, WRITTEN);
            permitted.put(iid,v);
            if ((action & OBSERVE_LEGS) != 0) observeLegs(v);
            // The phone has requested a physical seat level. Its next complete OEM reading
            // supplies both characteristics, including when the actuator declines the request.
            if ((action & SEAT_PAIR) != 0) {
                int seat = action >>> 9;
                int withLevel = written.containsKey(LEVELLED[seat][0]) ? 1 : 0;
                long value = DCoreCpMap.raw(v);
                if (vehicle(108,climateSteps,iid.intValue(),withLevel,seatJournal,value,monoMs()) != 0)
                    throw new IllegalStateException("VS seat");
                continue;
            }
            // LIVI hides a notification history entry here; M3 keeps no history, so nothing to hide
            Object before = values.put(iid, v);
            if (!same(before, v) && followed.contains(iid)) changed.put(iid, v);
        }
        if ((plan & 4) != 0) {
            settle(permitted, changed);
        } else if ((plan & 8) != 0) {
            // a real car: it does what LIVI's rules do itself, and the reader shows the result
            long now = monoMs();
            for (Long iid : permitted.keySet())
                if (!live || seatPair(iid) < 0) heldSince.put(iid, now);
            if (!permitted.isEmpty()) c.phoneWrote(this, permitted, new TreeMap<Long, Object>(values));
        }
        if (stats != null) {
            stats[0] = permitted.size() + actions;
            stats[1] = results.size() - stats[0];
        }
        List<Out> answers = new ArrayList<Out>();
        Out reply = new Out(lane, OpackCodec.reply(4, transaction, null, results));
        reply.viewClick = viewClick;
        answers.add(reply);
        Out notify = updateNotify(changed);
        if (notify != null) answers.add(notify);
        return answers;
    }

    private Out control(int lane, Map<Object, Object> commands, Object transaction, int[] stats) {
        Map<Object, Object> answered = new LinkedHashMap<Object, Object>();
        Map<Object, Object> refused = new LinkedHashMap<Object, Object>();
        for (Map.Entry<Object, Object> e : commands.entrySet()) {
            Long iid = OpackCodec.asLong(e.getKey());
            String name = iid == null ? null : controls.get(iid);
            Object args = e.getValue();
            int facts = kr.danpung.usbexisting.WirelessPolicy.bits(demo != null,
                    args == null || (args instanceof Map && ((Map<?,?>)args).isEmpty()),
                    demo != null && CpDemoPage.requested(), name != null, live,
                    name != null && live && DanpungClimate.controlsOn());
            int route = vehicle(140, facts, commands.size(), 0, null, iid == null ? -1 : iid, 0);
            if (route == 2 || route == 3) {
                byte[] data = route == 2 ? demo.archive(monoMs()) : null;
                if (data == null) refused.put(iid, NO_VALUE);
                else answered.put(iid, dict("imageArchive", data));
                continue;
            }
            if (route != 1) {
                out.log("VS unknown control");
                refused.put(e.getKey(), NO_SUCH_COMMAND);
                continue;
            }
            // LIVI's radio controls; the car has no radio hooked up, so they are only logged
            out.log("VS phone pressed " + name);
            answered.put(e.getKey(), null);
        }
        stats[0] = answered.size();
        stats[1] = refused.size();
        stats[2] = answered.containsKey(CpDemoPage.IMAGE) ? 1 : 0;
        return new Out(lane, OpackCodec.reply(5, transaction, answered, refused));
    }

    private List<Out> historyUpdate() {
        List<Out> answers = new ArrayList<Out>();
        int[] rows = new int[140];
        int count = vehicle(136,0,0,0,rows,0,0);
        Object[] types = { "", 0L, true };
        for (int start = 0; start < count * 14; start += 14) {
            Map<Object, Object> pairs = new LinkedHashMap<Object, Object>();
            for (int i = start; i < start + 14; i += 2) {
                Long id = (long)rows[i];
                Object value = types[rows[i+1]];
                values.put(id, value);
                pairs.put(id, value);
            }
            answers.add(updateNotify(pairs));
        }
        return answers;
    }

    // ---- LIVI rules.rs ----

    // Only the detached preview uses the LIVI rules. Apply the native plan
    // in order so all retained snapshots hold the original OPACK values.
    private void settle(Map<Long, Object> written, Map<Object, Object> changed) {
        int[] row = new int[26 * 7];
        int size = vehicle(63, 0, 0, 0, row, 0, 0);
        if (size <= 0 || size > row.length / 7) return;
        for (int i = 0; i < size; i++) {
            Long id = (long)row[i];
            DCoreCpMap.capture(written, id, row, size + 6*i);
            DCoreCpMap.capture(values, id, row, size + 6*i + 3);
        }
        int count = vehicle(106, beforeMaxAc != null ? 1 : 0, 0, 0, row, 0, 0);
        for (int i = 0; i < count * 3; i += 3) {
            Long id = (long)row[i + 1];
            long value = row[i + 2];
            switch (row[i]) {
                case 1: carSets(id, value != 0, changed); break;
                case 2: carSets(id, value, changed); break;
                case 3: carSets(id, (double)value, changed); break;
                case 4: carSets(id, values.get(value), changed); break;
                case 5: resume.put(id, values.get(id)); break;
                case 6: carSets(id, resume.containsKey(id) ? resume.get(id) : (Object)value, changed); break;
                case 7: beforeMaxAc = new ArrayList<Object[]>(); break;
                case 8: if (values.containsKey(id)) beforeMaxAc.add(new Object[]{id, values.get(id)}); break;
                case 9:
                    if (beforeMaxAc != null)
                        for (Object[] pair : beforeMaxAc) carSets((Long)pair[0], pair[1], changed);
                    beforeMaxAc = null;
                    break;
                case 10: beforeMaxAc = null; break;
                default: throw new IllegalStateException("preview operation");
            }
        }
    }

    private void carSets(Long iid, Object v, Map<Object, Object> changed) {
        Object prior = values.get(iid);
        Long notifier = notifiers.get(iid);
        Long count = notifier == null ? null : OpackCodec.asLong(values.get(notifier));
        int facts = (hiddenClimate.contains(iid) ? 1 : 0)
                | ((prior != null || values.containsKey(iid)) && same(prior,v) ? 2 : 0)
                | (followed.contains(iid) ? 4 : 0) | (names.containsKey(iid) ? 8 : 0)
                | (notifier == null ? 0 : 16 | (followed.contains(notifier) ? 32 : 0));
        int action = vehicle(111,facts,0,0,null,iid,count == null ? 0 : count);
        if (action <= 0) return;
        if ((action & 2) != 0) out.log("VS car set " + names.get(iid) + " to " + shown(v));
        values.put(iid, v);
        if ((action & 4) != 0) changed.put(iid, v);
        if ((action & 8) != 0) {
            long next = action >>> 8;
            values.put(notifier, next);
            if ((action & 16) != 0) changed.put(notifier, next);
        }
    }

    private static int seatPair(long iid) {
        return vehicle(51, 0, 0, 0, null, iid, 0);
    }

    synchronized void retrySeatReports(int pairs) {
        vehicle(110,0,0,pairs,seatJournal,0,0);
    }

    private static Out updateNotify(Map<Object, Object> changed) {
        if (changed.isEmpty()) return null;
        int[] row = new int[52];
        String summary = SeatSnapshot.report(changed, row);
        Out reply = new Out(HIGH, OpackCodec.reply(6, null, changed, null),
                summary == null ? "" : summary, summary == null ? 0 : row[13],
                summary == null ? null : Arrays.copyOf(row,13));
        reply.mediaLevel = levelIn(changed);
        reply.mediaVolume = reply.mediaLevel >= 0;
        return reply;
    }

    static byte[] wrap(Object inner) {
        return OpackCodec.encode(inner, true);
    }

    static String shown(Object v) {
        if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean)
            return String.valueOf(v);
        return Opack.text(OpackCodec.describe(v, true));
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

    /** OPACK value equality, as LIVI's Value compares (data by content) */
    static boolean same(Object a, Object b) { return OpackCodec.same(a, b); }

    static String join(List<String> parts) {
        StringBuilder s = new StringBuilder();
        for (String p : parts) s.append(s.length() == 0 ? "" : " ").append(p);
        return s.toString();
    }
}
