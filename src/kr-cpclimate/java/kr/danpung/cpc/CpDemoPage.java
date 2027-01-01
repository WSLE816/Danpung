// SPDX-License-Identifier: GPL-3.0-or-later
// Based on LIVI by Lasse Heitgres (https://github.com/f-io/LIVI).
package kr.danpung.cpc;

import static kr.danpung.dnative.DCarPlayBridge.vehicle;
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
    private final VehicleState vehicle;
    private final int[] state = new int[15];
    private VsChannel sender;
    private long click;

    private int step(int event, int flags, long now, long value) {
        return vehicle(147,event,flags,CpDemoData.VIEWS,state,now,value);
    }

    CpDemoPage(VehicleState vehicle) {
        this.vehicle = vehicle;
    }

    static boolean requested() {
        return "1".equals(DanpungClimate.prop("persist.danpung.cp.demo"))
                && DanpungClimate.themeOn() && DanpungClimate.controlsOn();
    }

    /** Session-scoped only. No per-phone cache and no large unsolicited messages. */
    byte[] archive(long now) {
        if (step(0,0,now,0)!=1) return null;
        byte[] bytes = CpDemoData.archive(vehicle.demoGeneration);
        if (bytes == null || step(1,0,0,0)!=1) return null;
        vehicle.values.put(SYMBOL, CpDemoData.SYMBOL + state[0]);
        vehicle.out.log("VS demo image archive bytes=" + bytes.length);
        return bytes;
    }

    // Only structural OPACK names on this Vehicle session. A spelling match
    // is a clue, never proof of a negotiated Apple compositing capability.
    private int observations;
    private int hintsSeen;
    // Snapshot under the VehicleState lock. Only finite masks, never a command
    // string, a URL, an identifier or a button value. Same lifetime as cpvs.
    int[] summary() {
        return new int[]{observations,hintsSeen,state[4]};
    }
    void note(int lane, int event, int kind, int flags) {
        int[] row={observations,hintsSeen,flags};
        if (vehicle(69,lane,event,kind,row,0,0)!=1) return;
        observations=row[0];hintsSeen=row[1];
        vehicle.out.log("cpvehicle v=1 ev=" + event + " lane=" + lane + " kind=" + kind + " flags=" + flags);
    }

    // Key hints come from the bounded native pass over the wire. No second
    // walk of the object tree or text from the phone reaches the log.
    void observe(int lane, int outer, int inner) {
        int kind=inner>>>24;
        if (kind==1) note(lane,1,kind,0);
        int line=vehicle(68,outer,inner,0,null,0,0);
        if (line>0) note(lane,line>>>8,kind,line&255);
    }

    boolean hasArchive() { return state[2] != 0; }

    boolean press(long id, Object value, Map<Object, Object> changed) {
        int plan = step(2, (Long.valueOf(1L).equals(value) ? 1 : 0)
                | (vehicle.followed.contains(SYMBOL) ? 2 : 0), VehicleState.monoMs(), id);
        if (plan <= 0) return false;
        changed.put(id, 0L);
        if (plan == 2) {
            vehicle.values.put(LABEL, "회전은 3D 보기에서 · Use 3D View");
            changed.put(LABEL, vehicle.values.get(LABEL));
        }
        return true;
    }

    long acceptView(Object transaction, Object value) {
        Long token = OpackCodec.asLong(transaction);
        int flags = (token != null ? 1 : 0) | (Long.valueOf(1L).equals(value) ? 2 : 0)
                | (vehicle.demoGeneration != 0 ? 4 : 0) | (vehicle.sessionGen == VsChannel.sessionGen ? 8 : 0);
        long now = VehicleState.monoMs();
        return step(3,flags,now,token != null ? token : 0L) == 2 ? now : -1;
    }

    void viewSent(VsChannel channel, VehicleState.Out reply, boolean sentOnRequester) {
        synchronized (vehicle) {
            long at = reply.viewClick;
            reply.viewClick = -1;
            int flags = (sentOnRequester ? 1 : 0) | (channel != null && channel.demoPeer(vehicle) ? 2 : 0);
            if (step(4,flags,at,0) != 1) return;
            click = at;
            start(channel);
        }
    }

    private void openView() {
        try {
            if (sender.demoPeer(vehicle) && requested()) DanpungClimate.openVehicleDemo(sender, vehicle, click);
        } catch (Exception | LinkageError unavailable) {
            vehicle.out.log("VS 3D view unavailable");
        }
    }

    void dispatch(VsChannel channel) {
        synchronized (vehicle) {
            if (step(5,0,0,0) == 1) start(channel);
        }
    }

    private void start(VsChannel channel) {
        sender = channel;
        try {
            Thread thread = new Thread(this, "Danpung-CP-Demo");
            thread.setDaemon(true);
            thread.start();
        } catch (RuntimeException | OutOfMemoryError unavailable) {
            clear();
        }
    }

    private void clear() {
        sender = null;
        step(6,0,0,0);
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
        return next(step(8, permit ? 7 : 3, 0, 0));
    }

    private List<VehicleState.Out> next(int plan) {
        Map<Long, Object> next = new LinkedHashMap<Long, Object>();
        if (plan==1) {
            next.put(LABEL,"P · 0 km/h");
        } else if (plan>1) {
            int frame = state[0];
            next.put(SYMBOL,CpDemoData.SYMBOL+frame);
            next.put(LABEL,"3D · " + (frame + 1) + "/" + CpDemoData.VIEWS);
        }
        return vehicle.fromCar(next);
    }

    private int active() {
        return (vehicle.sessionGen == VsChannel.sessionGen ? 1 : 0) | (requested() ? 2 : 0);
    }

    public void run() {
        try {
            int period;
            synchronized (vehicle) { period = step(9,0,0,0); }
            if (period == 1) { openView(); return; }
            if (period <= 0) return;
            for (int i = 0; i < CpDemoData.VIEWS; i++) {
                long start = VehicleState.monoMs();
                synchronized (vehicle) {
                    if (step(7,active(),start,i) != 1) return;
                }
                boolean permit = parked();
                List<VehicleState.Out> changes;
                boolean last;
                synchronized (vehicle) {
                    int plan = step(8,active() | (permit ? 4 : 0),VehicleState.monoMs(),start);
                    if (plan <= 0) return;
                    changes = next(plan);
                    last = state[1] == 0;
                }
                sender.deliver(vehicle, changes);
                if (last) break;
                Thread.sleep(period);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            synchronized (vehicle) { clear(); }
        }
    }
}
