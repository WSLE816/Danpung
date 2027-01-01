// SPDX-License-Identifier: GPL-3.0-or-later
package kr.danpung;

import android.os.SystemProperties;
import kr.danpung.dnative.DLanesBridge;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;

/**
 * Small output-only adapter shared by GPM and DiPO. One instance per process,
 * serialized on that app's own primary output lock. No synthetic navigation
 * messages, step changes, trip updates, lane recommendations or new leases.
 */
abstract class DanpungTunnelDrive implements DanpungTunnel.Listener, Runnable {
    private final int role;
    private final Object lock;
    private final DanpungTunnelDistance motion = new DanpungTunnelDistance();
    private WeakReference<Object> manager, service;
    private String owner;
    // One frame per receiver, shared by the formatter and its Handler.
    // The only references retained here are the owner's handles and timer.
    private static final int RAW=0, SENT=1, UNKNOWN=2, RUN=3, PREPARING=4, APPROACH=5,
            SPENT=6, REV=8, ENDED=9, MEASURED=10, PAINT=12;
    private final int[] state=new int[29];
    private int cycle;
    private long source,cleared;
    private boolean scheduled,clearedNear;

    private int update(int op,int a,int b,int c,long now,long at) {
        state[22]=a; state[23]=b; state[24]=c;
        return DLanesBridge.guidance(op,state,now,at);
    }

    private long time(int field) {
        return (state[field]&0xffffffffL) | ((long)state[field+1]<<32);
    }
    int pending = -1;
    int error;

    DanpungTunnelDrive(int path, Object gate) { role = path; lock = gate; }

    // Implemented in the app holding the actual successful output receipt.
    abstract boolean owns(Object receiver, Object cluster) throws Exception;
    abstract int[] format(int meters);
    abstract int submit(Object cluster, int[] turn, float distance, int unit, int error);
    /** Clears the passed turn. done: HUD list, HUD distance, main; -1 failed or unconfirmed, 0 not sent, 1 sent. */
    abstract void passage(Object receiver, Object cluster, int[] done) throws Exception;
    abstract void forget();
    void hudPainted(Object cluster) { }
    /** {metres, arrival time} of the phone's newest distance, even when the display does not follow it. */
    long[] phone(Object receiver, long now) { return new long[]{state[RAW],time(MEASURED)}; }

    // AA alone can reuse this output path for the final ordinary turn.
    // This never sets a tunnel pulse, holds a lease or extends parser age.
    boolean allowApproach(int meters, long now) { return false; }
    /** The phone's next distance waits and replaces the passed turn within two seconds. Do not blank it before. */
    boolean replaced() { return false; }
    int nearTarget(int meters, int moved, int elapsed, int speed, int gear) { return -2; }

    static boolean enabled() {
        try { return SystemProperties.getInt("persist.danpung.tunnel", 0) == 1; }
        catch (Throwable denied) { return false; }
    }

    final boolean matches(Object receiver) {
        return receiver != null && manager != null && manager.get() == receiver;
    }

    private boolean valid(Object receiver, Object cluster, long now) throws Exception {
        return receiver != null && cluster != null && cycle >= 0 && cycle == DanpungMapTheme.generation()
                && DanpungMainOwner.current(role, owner, now) && owns(receiver, cluster);
    }

    final boolean overdue(long now,int speed) {
        return update(136,1,speed,0,now,0)==1;
    }

    final boolean holding(long now) {
        return update(209,3,motion.inside()?1:0,0,now,0)==1 && current(now);
    }

    private boolean current(long now) {
        return cycle==DanpungMapTheme.generation()
                && DanpungMainOwner.current(role,owner,now);
    }

    // Only sent() can seed the timer. A redraw with the same phone timestamp
    // reuses its measured displacement without advancing the position clock.
    final int preview(Object receiver,boolean same,int meters,long at,int code,long now) throws Exception {
        boolean current=same && matches(receiver) && valid(receiver,service.get(),now);
        int flags=(role==1 ? 1 : 0) | (enabled() ? 2 : 0) | (current ? 4 : 0);
        int plan=update(130,meters,flags,0,now,at);
        if (plan<=0) { cancel();return -1; }
        if (plan==3 && !allowApproach(meters,now)) plan=1;
        if (plan==1) cancel();
        int repeat=update(131,plan,0,0,now,at);
        if (repeat<0) {cancel();return -1;}
        error=code;
        pending=repeat>0 ? repeat : -1;
        if (plan==2 && state[RUN]!=0) {
            advance(now);
            if (state[RUN]!=0) {
                pending=motion.fix(meters,at,now);
                int mode=motion.mode(now);
                if (motion.terminal()) finish(mode,now);
                else trace(mode,now);
            }
        }
        return pending;
    }

    final void sent(Object receiver,Object cluster,int meters,long at,long now) throws Exception {
        if (receiver==null || cluster==null) {cancel();return;}
        cycle=DanpungMapTheme.generation();
        owner=DanpungMainOwner.activeToken(role);
        boolean use=cycle>=0 && owner!=null && (enabled() || allowApproach(meters,now));
        int plan=update(132,meters,pending,use?1:0,now,at);
        if (plan<=0) {cancel();return;}
        if (!matches(receiver)) manager=new WeakReference<Object>(receiver);
        if (service==null || service.get()!=cluster) service=new WeakReference<Object>(cluster);
        pending=-1;
        DanpungTunnel.listener=this;
        if (plan==2) pulse(now);
        else arm(now);
    }

    /** OEM receiver calls this after releasing DanpungTunnel.class. */
    public final void changed(int side) {
        if (side!=role) return;
        synchronized(lock) {
            try {
                if (manager==null || state[PREPARING]!=0) return;
                long now=DanpungGuide.now();
                if (state[APPROACH]!=0) {
                    if (DanpungTunnel.projectionState(now)!=1) return;
                    if (!enabled() || update(134,0,0,0,now,0)!=1) {cancel();return;}
                    source=DanpungTunnel.sourceEpoch();
                }
                if (state[RUN]==0) {
                    arm(now);
                    if (state[RUN]==0 && update(209,1,(manager!=null?1:0)|(enabled()?2:0)
                            |(DanpungTunnel.projectionState(now)==1?4:0),0,now,0)==1)
                        completed(manager.get(),service.get(),DanpungTunnelDistance.MISSING,now);
                    return;
                }
                Object receiver=manager.get(),cluster=service.get();
                if (!enabled() || !valid(receiver,cluster,now)) {cancel();return;}
                int mode=advance(now);
                if (state[RUN]==0) completed(receiver,cluster,mode,now);
            } catch (Throwable unavailable) {cancel();}
        }
    }

    private void arm(long now) throws Exception {
        if (update(133,0,0,0,now,0)!=1) return;
        boolean outside;
        synchronized(DanpungTunnel.class) {
            outside=DanpungTunnel.projectionState(now)!=1;
            source=DanpungTunnel.sourceEpoch();
        }
        if (outside && !allowApproach(state[RAW],now)) return;
        if (!outside && !enabled() || !valid(manager.get(),service.get(),now)) {cancel();return;}
        motion.start(state[RAW],time(MEASURED));
        if (motion.terminal() || update(134,outside?1:0,0,0,now,0)!=1) {cancel();return;}
        int mode=advance(now);
        if (state[RUN]!=0) {trace(mode,now);pulse(now);}
    }

    private int advance(long now) {
        int mode;
        if (state[APPROACH]!=0) {
            long measured=time(MEASURED);
            int gear=DanpungStandard.nearSamples(motion,measured,now);
            int meters=state[RAW];
            int target=allowApproach(meters,now)
                    ? nearTarget(meters,motion.moved(),(int)(now-measured),motion.kmh(),gear) : -2;
            mode=motion.approach(target,measured,now);
        } else {
            long exit;
            int status;
            boolean same;
            synchronized(DanpungTunnel.class) {
                status=DanpungTunnel.projectionState(now);
                exit=status==0 ? DanpungTunnel.exitedAt(now) : -1;
                same=source==DanpungTunnel.sourceEpoch();
            }
            if (update(143,status,same?1:0,0,now,exit)!=1) {
                finish(DanpungTunnelDistance.CANCEL,now);
                return DanpungTunnelDistance.CANCEL;
            }
            motion.edge(exit);
            if (!motion.inside()) DanpungTunnel.pulse(role,0);
            DanpungStandard.tunnelSamples(motion,now);
            mode=motion.mode(now);
        }
        // The wheel estimator may report a missing speed before its grace
        // window expires. Only its terminal bit ends a real tunnel sample.
        if (update(209,2,mode,motion.terminal()?1:0,now,0)==1) finish(mode,now);
        return mode;
    }

    private void pulse(long now) {
        int delay=update(137,0,0,0,now,0);
        if (state[APPROACH]==0 && motion.inside()) DanpungTunnel.pulse(role,now);
        if (!scheduled && delay>0) scheduled=DanpungGuide.post(this,delay);
        if (delay<=0 || !scheduled) cancel();
    }

    public final void run() {
        synchronized(lock) {
            if (!scheduled) return;
            scheduled=false;
            int rev=state[REV];
            try {
                long now=DanpungGuide.now();
                int task = update(209,0,(manager==null?0:1)|(enabled()?2:0),0,now,0);
                if (task==0) return;
                if (task==1) {completed(manager.get(),service.get(),state[ENDED],now);return;}
                if (task!=3) {cancel();return;}
                Object receiver=manager.get(),cluster=service.get();
                if (!valid(receiver,cluster,now)) {cancel();return;}
                int mode=advance(now);
                if (state[RUN]==0) {completed(receiver,cluster,mode,now);return;}
                trace(mode,now);
                int action=motion.display(mode,state[SENT],time(PAINT),now);
                if (action<0) {cancel();return;}
                int d=motion.left();
                if ((action & DanpungTunnelDistance.PAINT)!=0) {
                    boolean ok=paint(receiver,cluster,d,now,rev);
                    if (rev!=state[REV]) return;
                    if (!ok) {cancel();return;}
                }
                if (update(140,action,d,0,now,0)!=1) {cancel();return;}
                pulse(now);
            } catch (Throwable unavailable) {
                if (rev==state[REV]) cancel();
            }
        }
    }

    private void completed(Object receiver,Object cluster,int mode,long now) throws Exception {
        if (!valid(receiver,cluster,now)) return;
        int plan=update(138,mode,replaced()?1:0,0,now,0);
        if (plan>1) {
            DanpungStandard.tunnelSamples(motion,now);
            if (!scheduled) scheduled=DanpungGuide.post(this,plan);
            if (!scheduled) cancel();
            return;
        }
        if (plan!=1) return;
        boolean near=state[SPENT]==0;
        int[] row=phoneFields(receiver,2,near,0,now);
        long since=time(MEASURED);
        int[] done=new int[3];
        try { passage(receiver,cluster,done); }
        finally {
            cleared=done[0]==1 ? now : 0;
            clearedNear=near;
            hudLine(row,now,since,done[0],done[1],done[2]);
        }
    }

    final void shownAgain(Object receiver,boolean same,boolean list,int d,long now) {
        if (cleared==0) return;
        if (same) hudLine(phoneFields(receiver,3,clearedNear,d,now),now,cleared,list?1:0,0,1);
        cleared=0;
    }

    private int[] phoneFields(Object receiver,int event,boolean near,int d,long now) {
        try {
            if (!DanpungLog.metrics()) return null;
            long[] last=phone(receiver,now);
            int[] row=new int[128];
            row[0]=role;row[1]=event;row[2]=near?1:0;row[3]=d;
            row[4]=(int)last[0];row[5]=(int)last[1];row[6]=(int)(last[1]>>>32);
            return row;
        } catch (Throwable unavailable) {return null;}
    }

    private void hudLine(int[] row,long now,long since,int list,int dist,int main) {
        if (row==null) return;
        row[7]=list;row[8]=dist;row[9]=main;
        log(144,row,now,since);
    }

    private static void log(int op,int[] row,long now,long since) {
        try {
            String line = DLanesBridge.line(op,row,now,since);
            if (line != null) android.util.Log.i("DanpungTheme", line);
        } catch (Throwable ignored) { }
    }

    private boolean ownsRevision(Object receiver, Object cluster, int rev) throws Exception {
        return rev == state[REV] && valid(receiver,cluster,DanpungGuide.now()) && rev == state[REV];
    }

    private boolean paint(Object receiver,Object cluster,int meters,long now,int rev) throws Exception {
        int[] turn = format(meters);
        if (rev!=state[REV]) return false;
        if (turn == null || turn.length != 4) return false;
        int display = update(208,meters,turn[0],DanpungStandard.rounding()?1:0,now,0);
        if (display <= 0) return false;
        int unit = state[22], wireMeters = state[24];
        float distance = Float.intBitsToFloat(state[23]);
        int hudUnit = state[25], fraction = state[26], whole = state[27], hudMeters = state[28];
        if (!valid(receiver,cluster,now) || rev!=state[REV]) return false;
        if (display==1) return true;
        int result=submit(cluster,turn,distance,unit,error);
        if (!ownsRevision(receiver,cluster,rev)) return false;
        int plan=update(139,wireMeters,result,0,now,0);
        if (plan<=0) return false;
        if (plan==1) {trace(motion.mode(now),now);return true;}
        if (plan==3) {
            Method local = DanpungStandard.localClearTarget(cluster);
            if (!ownsRevision(receiver,cluster,rev)) return false;
            DanpungStandard.writeTurn(local, cluster, turn[0], turn[3], turn[1], distance, unit, turn[2], error);
        }
        if (!ownsRevision(receiver,cluster,rev)) return false;
        DanpungStandard.tunnelTurn(role, turn, distance, unit, error);
        if (!ownsRevision(receiver,cluster,rev)) return false;
        int sent = -1;
        try {
            DanpungStandard.hudRange(cluster, hudUnit, fraction, whole);
            sent = 1;
        } finally {
            // Every failure, but at most one ordinary line per second.
            if (rev==state[REV] && update(142,sent,0,0,now,0)==1)
                hudLine(phoneFields(receiver,1,state[APPROACH]!=0,hudMeters,now),now,time(MEASURED),0,sent,1);
        }
        if (ownsRevision(receiver,cluster,rev)) hudPainted(cluster);
        return true;
    }

    final int override(long now) {
        int distance = update(209,4,0,0,now,0);
        return distance>0 && current(now) ? distance : -1;
    }

    static int metres(int[] hud) { return DLanesBridge.guidance(149,hud,0,0); }

    static int[] hud(int meters) {
        int[] value = {meters,0,0};
        return DLanesBridge.guidance(211,value,0,0)==1 ? value : null;
    }

    private void trace(int mode, long now) {
        if (update(141,mode,0,0,now,0)!=1 || !DanpungLog.metrics()) return;
        int[] row=new int[128];
        row[0]=role;row[1]=mode;row[2]=state[APPROACH];row[3]=motion.kmh();
        row[4]=motion.raw();row[5]=motion.left();row[6]=motion.moved();
        row[7]=motion.inside()?1:0;row[8]=state[UNKNOWN];
        log(145,row,now,0);
    }

    private void finish(int reason,long now) {
        if (state[RUN]!=0) trace(reason,now);
        if (scheduled) {
            scheduled = false;
            try {
                if (DanpungGuide.handler != null) DanpungGuide.handler.removeCallbacks(this);
            } catch (Throwable ignored) { }
        }
        DanpungTunnel.pulse(role, 0);
        update(135,0,0,0,now,0);
        pending=-1;
    }

    final void cancel() {
        if (DanpungTunnel.listener==this) DanpungTunnel.listener=null;
        finish(DanpungTunnelDistance.CANCEL,DanpungGuide.now());
        update(210,0,0,0,0,0);
        manager = service = null;
        owner = null;
        forget();
    }
}
