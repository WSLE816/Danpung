// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S2-only settings in the phone's Vehicle app. The iPhone chooses the size,
 * position and refresh rate of symbols. Only an explicit VIEW write can request
 * the head unit's 3D screen. No actuator writes.
 * All mutable state is local to one VehicleState and guarded by its monitor.
 */
final class CpDemoPage implements Runnable {
    static final long IMAGE = 778, LABEL = 1284, SYMBOL = 1286;
    static final long TURN = 1316, NEXT = 1324, RESET = 1332, VIEW = 1356;
    private static final long VIEW_DEBOUNCE_MS = 5000;
    private Long viewTransaction;
    private long lastView = -1;
    private static final int INTERVAL_MS = 250;
    private final VehicleState vehicle;
    private boolean fetched, running;
    private long previousFetch = -1, action, requestedAt;
    private int frame, remaining;
    private VsChannel sender;

    CpDemoPage(VehicleState vehicle) {
        this.vehicle = vehicle;
    }

    static boolean requested() {
        return "1".equals(DanpungClimate.prop("persist.danpung.cp.demo"))
                && DanpungClimate.themeOn() && DanpungClimate.controlsOn();
    }

    /** Replace exactly the two accessories also changed in the native /info VSPI. */
    static byte[] install(VehicleState vehicle, byte[] standard) {
        List<Object> all = VehicleState.list(OpackCodec.decode(standard));
        List<Object> replacements = VehicleState.list(OpackCodec.decode(CpDemoData.accessories()));
        for (Object item : replacements) {
            Map<Object, Object> row = VehicleState.map(item);
            Object aid = row.get("iid");
            int at = -1;
            for (int i = 0; i < all.size(); ++i) {
                if (aid.equals(VehicleState.map(all.get(i)).get("iid"))) at = i;
            }
            if (at < 0) throw new IllegalArgumentException("Vehicle demo catalogue");
            all.set(at, item);
            for (Object service : VehicleState.list(row.get("services"))) {
                for (Object field : VehicleState.list(VehicleState.map(service).get("characteristics"))) {
                    Map<Object, Object> c = VehicleState.map(field);
                    Long id = OpackCodec.asLong(c.get("iid"));
                    if (c.containsKey("initialValue")) vehicle.values.put(id, c.get("initialValue"));
                }
            }
        }
        return OpackCodec.encode(all);
    }

    /** Session-scoped only. No per-phone cache and no large unsolicited messages. */
    byte[] archive(long now) {
        if (previousFetch >= 0 && now - previousFetch < 2000) return null;
        previousFetch = now;
        byte[] bytes = CpDemoData.archive(vehicle.demoGeneration);
        if (bytes == null) return null;
        fetched = true;
        vehicle.values.put(SYMBOL, CpDemoData.SYMBOL + frame);
        vehicle.out.log("VS demo image archive bytes=" + bytes.length);
        return bytes;
    }

    // Only structural OPACK names on this Vehicle session. A spelling match
    // is a clue, never proof of a negotiated Apple compositing capability.
    private int observations;
    private int hintsSeen;
    private int missing;
    // Snapshot under the VehicleState lock. Only finite masks, never a command
    // string, a URL, an identifier or a button value. Same lifetime as cpvs.
    String summary() {
        return " " + observations + " " + hintsSeen + " " + missing;
    }
    private int budget;

    void note(int lane, int event, int kind, int flags) {
        if (lane < 0 || lane > 1) return;
        int bit = 1 << (lane * 12 + (event == 4 ? 7 + kind : event - 1));
        int hints = flags << (lane * 8);
        if ((observations & bit) != 0 && (hints & ~hintsSeen) == 0) return;
        observations |= bit;
        hintsSeen |= hints;
        vehicle.out.log("cpvehicle v=1 ev=" + event + " lane=" + lane
                + " kind=" + kind + " flags=" + flags);
    }

    private static int token(Object candidate) {
        if (!(candidate instanceof String)) return 0;
        String s = (String) candidate;
        if (s.length() > 32) return 0;
        if ("punchThrough".equalsIgnoreCase(s)) return 1;
        if ("punchThroughUI".equalsIgnoreCase(s)) return 2;
        if ("punchThroughIdentifier".equalsIgnoreCase(s)) return 4;
        if ("requestUI".equalsIgnoreCase(s)) return 8;
        if ("requestHostUI".equalsIgnoreCase(s)) return 16;
        if ("deepLink".equalsIgnoreCase(s)) return 32;
        if ("url".equalsIgnoreCase(s)) return 64;
        if ("punchThroughRequest".equalsIgnoreCase(s)) return 128;
        return 0;
    }

    // Skip blobs and user-facing strings. Scan only decoded dictionary keys
    // and command names. The budget bounds work across nested collections.
    private int inspect(Object node, int depth) {
        int flags = 0;
        if (depth > 4) return 0;
        if (node instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>)node).entrySet()) {
                if (--budget < 0) break;
                flags |= token(e.getKey());
                if ("command".equals(e.getKey())) flags |= token(e.getValue());
                flags |= inspect(e.getValue(), depth + 1);
            }
        } else if (node instanceof List) {
            for (Object child : (List<?>)node) {
                if (--budget < 0) break;
                flags |= inspect(child, depth + 1);
            }
        }
        return flags;
    }

    void observe(int lane, Object outer, Object request, Object command) {
        int kind = "configRequest".equals(command) ? 1 : "registerRequest".equals(command) ? 2
                : "readRequest".equals(command) ? 3 : "writeRequest".equals(command) ? 4
                : "controlRequest".equals(command) ? 5 : 0;
        if (kind == 1) note(lane, 1, kind, 0);
        budget = 8;
        int flags = inspect(outer, 0);
        budget = 64;
        flags |= inspect(request, 0) | token(command);
        if ((flags & 135) != 0) note(lane, 5, kind, flags);
        else if ((flags & 24) != 0) note(lane, 6, kind, flags);
        else if (flags != 0) note(lane, 7, kind, flags);
        else if (kind == 0) note(lane, 8, 0, 0);
    }

    boolean hasArchive() { return fetched; }

    boolean button(long id) {
        return id == TURN || id == NEXT || id == RESET;
    }

    boolean press(long id, Object value, Map<Object, Object> changed) {
        if (!button(id) || !Long.valueOf(1L).equals(value)) return false;
        // ButtonSetting is momentary. Do not let it become an HVAC operation.
        changed.put(id, 0L);
        if (!fetched || !vehicle.followed.contains(SYMBOL)) {
            if (!fetched) missing |= 1;
            if (!vehicle.followed.contains(SYMBOL)) missing |= 2;
            vehicle.values.put(LABEL, "회전은 3D 보기에서 · Use 3D View");
            changed.put(LABEL, vehicle.values.get(LABEL));
            return true;
        }
        // Repeated presses never extend the budget. A second press stops a running turn.
        if (running || remaining > 0) {
            remaining = 0;
            return true;
        }
        requestedAt = VehicleState.monoMs();
        action = id;
        remaining = id == TURN ? CpDemoData.VIEWS : 1;
        return true;
    }

    /** A write acknowledgement does not grant screen access. Never enqueue from a
     * read, registration, hint, transport callback, release (0), or a repeated transaction. */
    long acceptView(Object transaction, Object value) {
        Long token = OpackCodec.asLong(transaction);
        if (token == null || token.equals(viewTransaction) || !Long.valueOf(1L).equals(value)
                || vehicle.demoGeneration == 0 || vehicle.sessionGen != VsChannel.sessionGen) return -1;
        viewTransaction = token;
        long now = VehicleState.monoMs();
        if (running || remaining > 0 || now < 0 || (lastView >= 0 && now - lastView < VIEW_DEBOUNCE_MS)) return -1;
        lastView = now;
        return now;
    }

    void viewSent(VsChannel channel, VehicleState.Out reply, boolean sentOnRequester) {
        synchronized (vehicle) {
            long click = reply.viewClick;
            reply.viewClick = -1;
            if (click < 0 || click != lastView || !sentOnRequester || channel == null
                    || running || remaining > 0 || !channel.demoPeer(vehicle)) return;
            action = VIEW;
            requestedAt = click;
            start(channel);
        }
    }

    private void openView() {
        // The desktop diagnostics stub has no Android Activity layer. Failure is final.
        try {
            if (!sender.demoPeer(vehicle) || !requested()) return;
            DanpungClimate.class.getDeclaredMethod("openVehicleDemo", VsChannel.class,
                    VehicleState.class, Long.TYPE).invoke(null, sender, vehicle, requestedAt);
        } catch (Exception unavailable) {
            vehicle.out.log("VS 3D view unavailable");
        } catch (LinkageError unavailable) {
            vehicle.out.log("VS 3D view unavailable");
        }
    }

    /** A single bounded worker is started only after sending the write response.
     * It does not block the VS control lane or the DCore climate socket. */
    void dispatch(VsChannel channel) {
        synchronized (vehicle) {
            if (remaining == 0 || running || action == VIEW) return;
            start(channel);
        }
    }

    private void start(VsChannel channel) {
        running = true;
        sender = channel;
        try {
            Thread thread = new Thread(this, "Danpung-CP-Demo");
            thread.setDaemon(true);
            thread.start();
        } catch (RuntimeException unavailable) {
            clear();
        } catch (OutOfMemoryError unavailable) {
            clear();
        }
    }

    private void clear() {
        running = false;
        sender = null;
        remaining = 0;
    }

    /** A fresh OEM P and 0 km/h response are mandatory before every frame. */
    static boolean parked() {
        try {
            Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                    .invoke(null, "com.hkmc.micom.system");
            if (b == null) return false;
            Class<?> api = Class.forName("com.hkmc.micom.ISystemService");
            Object car = Class.forName("com.hkmc.micom.ISystemService$Stub")
                    .getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, b);
            return car != null && Integer.valueOf(1).equals(api.getMethod("getGearPStatus").invoke(car))
                    && Integer.valueOf(0).equals(api.getMethod("getVehicleSpeed").invoke(car));
        } catch (Exception unavailable) {
            return false;
        } catch (LinkageError unavailable) {
            return false;
        }
    }

    /** Caller owns vehicle's monitor. A failed sample cancels the whole turn. */
    List<VehicleState.Out> advance(boolean permit) {
        Map<Long, Object> next = new LinkedHashMap<Long, Object>();
        if (remaining > 0) {
            if (!permit || !fetched) {
                remaining = 0;
                next.put(LABEL, "P · 0 km/h");
            } else {
                frame = action == RESET ? 0 : (frame + 1) % CpDemoData.VIEWS;
                remaining--;
                next.put(SYMBOL, CpDemoData.SYMBOL + frame);
                next.put(LABEL, "3D · " + (frame + 1) + "/" + CpDemoData.VIEWS);
            }
        }
        return vehicle.fromCar(next);
    }

    public void run() {
        try {
            if (action == VIEW) {
                openView();
                return;
            }
            for (int i = 0; i < CpDemoData.VIEWS; i++) {
                long start = VehicleState.monoMs();
                synchronized (vehicle) {
                    long age = start - requestedAt;
                    if (remaining == 0 || age < 0 || age > (i * INTERVAL_MS + 750L)
                            || vehicle.sessionGen != VsChannel.sessionGen || !requested()) return;
                }
                boolean permit = parked();
                long elapsed = VehicleState.monoMs() - start;
                List<VehicleState.Out> changes;
                boolean last;
                synchronized (vehicle) {
                    if (remaining == 0 || vehicle.sessionGen != VsChannel.sessionGen || !requested()) return;
                    changes = advance(permit && elapsed >= 0 && elapsed < INTERVAL_MS);
                    last = remaining == 0;
                }
                sender.deliver(vehicle, changes);
                if (last) break;
                Thread.sleep(INTERVAL_MS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (vehicle) { clear(); }
        }
    }
}
