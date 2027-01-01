package kr.danpung.usbexisting;

import static kr.danpung.usbexisting.WirelessPolicy.property;
import static kr.danpung.usbexisting.WirelessPolicy.putProperty;

import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.os.Binder;
import android.os.Handler;
import android.os.Message;
import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

public final class DanpungPendingSwitch {
    static final int MARKER = 0x4c535704;
    static final int SPP_RETRY_MARKER = 0x4c535705;
    static final String WIRED_CP_SERIAL = "danpung-wired-cp";
    private static final String TAG = "DanpungPPSwitch";
    // Native delay window, copy identifier and number of retired slots.
    private static final int[] cpDeferral = new int[3];
    private static volatile boolean powerStopped;
    private static WeakReference<Object> owner;
    private static SwitchCore core;
    private static Runtime runtime;
    private static int sequence;
    private static ArrayList<WeakReference<Object>> retired;
    private static Probe probe;
    private static int probeSequence;
     
    private static HolderTable table;
    private static WeakReference<Object> tableOwner;

    // PP owns all commands. Observations are complete copies, never queued actions or peer objects.
    private static volatile StateFeed stateFeed;
    // Reuse the existing diagnostic setting reads. No extra polling or work on the handler while disabled.
    private static volatile boolean stateLogging;
    private static int stateSource;

    private static void refreshLogging(boolean immediate) {
        Runtime r=rt();
        if(r instanceof ReflectRuntime)((ReflectRuntime)r).logEnabled(immediate);
    }

    static class StateFeed implements Runnable {
        private final WeakReference<Object> service;
        private final Handler handler;
        // Five cursor words and three numeric rows: scratch, initial and
        // latest. Only a dequeued row leaves the service monitor.
        private final int[] cursor = new int[5 + 3 * 19];
        private volatile boolean paused;

        StateFeed(Object owner, Handler queue) {
            service=new WeakReference<Object>(owner);
            handler=queue;
        }

        private int transition(int op, int value, int arg, long x) {
            return (int)WirelessPolicy.evaluate(646,op,value,arg,cursor,x,0);
        }

        private boolean capture(Object service, int op, int event) {
            SwitchCore c=owns(service)?core:null;
            HolderTable h=tableOwner!=null&&tableOwner.get()==service?table:null;
            HolderTable.Entry cp=h==null?null:h.get(1), aa=h==null?null:h.get(2);
            cursor[5]=c==null?0:selectionEpoch;
            cursor[6]=c==null?0:c.generation;
            cursor[7]=c==null?0:c.targetType();
            cursor[8]=c==null?0:c.flags;
            cursor[9]=c==null?0:c.otherEpoch;
            cursor[10]=h==null?-1:cp==null?0:cp.epoch;
            cursor[11]=h==null?-1:cp==null?0:cp.status;
            cursor[12]=h==null?-1:aa==null?0:aa.epoch;
            cursor[13]=h==null?-1:aa==null?0:aa.status;
            HolderTable.Entry held=cursor[7]==1?cp:cursor[7]==2?aa:null;
            cursor[14]=held==null||c==null||c.target==null||held.peer.user!=c.target.user
                    ?-1:held.peer.same(c.target)?1:0;
            int action=transition(op,event,stateSource,System.nanoTime());
            if(action<=0)return false;
            paused=cursor[4]!=0;
            if((action&4)!=0)stateSource=cursor[0];
            return (action&1)!=0;
        }

        void start() {
            refreshLogging(true);
            Object s=service.get();
            synchronized (DanpungPendingSwitch.class) {
                if(s==null||retired(s)||stateFeed==this||cursor[1]!=0)return;
                if(stateFeed!=null&&stateFeed.service.get()==s)return;
                if(!capture(s,0,0))return;
                stateFeed=this;
            }
            schedule();
        }

        void power(int stop) {
            synchronized (DanpungPendingSwitch.class) {
                Object s=service.get();
                if(s==null||stateFeed!=this||!capture(s,1,stop))return;
            }
            schedule();
        }

        boolean post() { return handler.post(this); }
        boolean enabled() { return rt().logEnabled(); }
        boolean deliver(String line) { Log.i(TAG,line); return true; }
        private void schedule() {
            try { if(post())return; } catch(Throwable ignored) { }
            // No retry loop. A subsequent event can wake this subscriber.
            synchronized (DanpungPendingSwitch.class) { transition(3,0,0,0); }
        }
        @Override public void run() {
            int[] snapshot;
            synchronized (DanpungPendingSwitch.class) {
                if(stateFeed!=this||paused||service.get()==null) { transition(3,0,0,0);return; }
                if(transition(4,0,0,0)!=1)return;
                snapshot=java.util.Arrays.copyOfRange(cursor,5,24);
            }
            boolean sent=false;
            try {
                String line=enabled()?WirelessPolicy.line(11,snapshot):null;
                synchronized (DanpungPendingSwitch.class) {
                    if(stateFeed!=this||paused||cursor[0]!=snapshot[0])line=null;
                }
                if(line!=null)sent=deliver(line);
            } catch(Throwable ignored) { }
            synchronized (DanpungPendingSwitch.class) {
                if(stateFeed!=this||transition(5,snapshot[0],snapshot[1],sent?1:0)!=1)return;
            }
            schedule();
        }
    }

    // Keep the latest PP snapshot ordered without holding its state monitor during publication.
    private static final Object PUBLISH_LOCK=new Object();
    private static void publish(Object service,boolean teardown) {
        if(service==null)return;
        try {
            synchronized (PUBLISH_LOCK) {
                int epoch,flags=0;
                synchronized (DanpungPendingSwitch.class) {
                    StateFeed f=stateFeed;
                    epoch=selectionEpoch;
                    boolean active=owns(service);
                    HolderTable h=teardown?null:tableFor(service,false);
                    boolean live=!teardown&&active&&core.alive(rt().now());
                    int ownerBits=WirelessPolicy.bits(f!=null&&f.service.get()!=service,teardown,
                            owner!=null&&owner.get()!=null,tableOwner!=null&&tableOwner.get()!=null,
                            retired(service),f!=null&&f.paused,active,h!=null,live);
                    int observed=WirelessPolicy.bits(h!=null&&h.get(1)!=null,h!=null&&h.get(2)!=null,
                            live&&core.has(SwitchCore.CONFIRMED),live&&core.has(SwitchCore.SPP_WAIT),
                            live&&watch!=null&&watch.target==core.target&&watch.seen(AttachWatch.BT_RF));
                    flags=WirelessPolicy.decide(838,ownerBits,observed,live?core.targetType():0);
                    if(flags<0)return;
                }
                WirelessPolicy.publish(1,epoch,flags);
                int selected = ppObservation;
                if (!teardown && selected != 0 && WirelessPolicy.needsResync(10))
                    WirelessPolicy.publish(10, 0L, selected);
            }
        } catch(Throwable unavailable) { }
    }

    private static void observe(Object service,int event) {
        publish(service,false);
        try {
            StateFeed f=stateFeed;
            if(f==null||service==null||f.service.get()!=service)return;
            if(!stateLogging)refreshLogging(false);
            if(!stateLogging)return;
            synchronized (DanpungPendingSwitch.class) {
                if(stateFeed!=f||!f.capture(service,2,event))return;
            }
            f.schedule();
        } catch(Throwable ignored) { }
    }

    static synchronized void stopState(Object service) {
        if(stateFeed!=null&&stateFeed.service.get()==service)stateFeed=null;
    }
     
    private static int supersededCp;
     
    private static int supersededLive;
     
    private static AttachWatch watch;
     
    private static WeakReference<Object> sppOwner;
    private static SwitchCore.Peer sppArmedTarget, sppRetryTarget;
    private static long sppArmedAt, sppStartedAt;
    private static int sppGeneration, sppSelfCall;
    private static final int[] sppBudget=new int[3];
    private static Object sppQueuedObject;

    private static int selectionEpoch;
    private static final ArrayList<CpDefer> CP_DEFERS = new ArrayList<CpDefer>();

    private static WeakReference<Object> timeoutOwner;
    // Bound after Message.copyFrom and removal of the preceding message.
    // No Handler message, device address or service is kept alive by this map.
    private static final java.util.WeakHashMap<Message,WeakReference<Object>> TIMERS =
            new java.util.WeakHashMap<Message,WeakReference<Object>>();
    // A further OEM copy may preserve only obj. Keep the previous weak tokens.
    private static WeakReference<Object> replacedTimeout, priorTimeout;
    private static String timeoutAddr;
    private static final int[] timer = new int[4]; // revision, selection, user, protocol
    private static final int ARM=0, PROMOTE=1, FINAL=2, CONNECTED=3, DROPPED=4, EXPIRED=5, REMOVED=6;

    private static WeakReference<Object> apWaitOwner;
    private static String apWaitAddr;
    private static int[] apWait;

    private static final class CpDefer {
        final WeakReference<Object> service;
        final Object obj;
        final int deferId;
        final int origArg1, origArg2;
        final int selEpoch;
        final int ticketGen;
        final SwitchCore.Peer target;
        boolean cancelled;
        CpDefer(Object svc, Message msg, Object obj, int deferId, int origArg2, int selEpoch, int ticketGen, SwitchCore.Peer target) {
            this.service = new WeakReference<Object>(svc);
            this.origArg1 = msg.arg1;
            this.obj = obj;
            this.deferId = deferId;
            this.origArg2 = origArg2;
            this.selEpoch = selEpoch;
            this.ticketGen = ticketGen;
            this.target = target;
        }
    }
     
    private static final Object DEVICE_LOCK = new Object();
    private static final String[] deviceKeys = new String[8];
    private static int deviceCount;

    /** Numeric observation only. Kept apart from Runtime: nothing here reaches a switch decision. */
    interface Probe {
        int holders(Object service) throws Exception;
        int gpmStatus(Object service) throws Exception;
        int gpmMode(Object service) throws Exception;
        int caller() throws Exception;
         
        int reason(Object service) throws Exception;
         
        int btcmSppAction(Object service, String address) throws Exception;
         
        int wiredCp(Object service) throws Exception;
    }

    interface Runtime {
        long now();
        int user(Object service) throws Exception;
        SwitchCore.Peer current(Object service) throws Exception;
        int currentStatus(Object service) throws Exception;
        SwitchCore.Peer requested(Object service) throws Exception;
        SwitchCore.Peer device(Object value) throws Exception;
        SwitchCore.Peer lookup(Object service, SwitchCore.Peer target) throws Exception;
        boolean paired(Object service, SwitchCore.Peer target) throws Exception;
        Object callbackOwner(Object callback) throws Exception;
        Object handlerOwner(Object handler) throws Exception;
        boolean enqueue(Object service, Message message, long delay) throws Exception;
        void remove(Object service, Object token) throws Exception;
        boolean logEnabled();
         
        boolean endProtocol(Object service, SwitchCore.Peer peer) throws Exception;
         
        int[] oemRecord(Object service, SwitchCore.Peer peer) throws Exception;
         
        boolean dropTimeout(Object service, String address) throws Exception;
        void showActiveAa(Object service) throws Exception;
         
        int switchKeep() throws Exception;
         
        void showActiveCp(Object service) throws Exception;
         
        void requestSpp(Object service, SwitchCore.Peer peer) throws Exception;
         
        boolean cpStopping();
    }

    static final class AttachWatch {
        /** A watch older than this is closed at the next event it sees (result 7); stock's own timers are far shorter. */
        static final long MAX_MS = SwitchCore.SPP_WAIT_MS;
        static final int MS_MAX = 9999999;
        /** op: 1 the marked connect passed stock's busy guard (stock now connects or asks Bluetooth), 2 closed. */
        static final int GO = 1, CLOSED = 2;
        /** result of a close: 1 the target reached status 3; 2 the target left the phone list or stock's connection timer
         * ran out; 3 a new selection; 4 a CarPlay session reported again after the dispatch; 5 the tap ended before any
         * dispatch (why = its switchdiag result); 6 the service went away or every phone was deleted; 7 older than MAX_MS;
         * 8 the target ended after its own status 2. */
        static final int ATTACHED = 1, REMOVED = 2, SUPERSEDED = 3, CP_BACK = 4, NO_DISPATCH = 5, GONE = 6, OLD = 7, ENDED = 8;

        /** connbt steps of the target phone, first seen each: ACL up, SDP UUIDs, HFP connecting, HFP connected, BTCM SPP (RFCOMM) up. */
        static final int BT_ACL = 0, BT_UUID = 1, BT_HFP1 = 2, BT_HFP2 = 3, BT_RF = 4, BT_STEPS = 5;

        final SwitchCore.Peer target;
        final long tapAt;
        final int[] samples=new int[14];

        AttachWatch(SwitchCore.Peer target,int generation,long now) {
            this.target=target;
            tapAt=now;
            event(0,generation,0,now);
        }
        private int event(int event,int a,int b,long now) {
            return (int)WirelessPolicy.evaluate(54,event,a,b,samples,tapAt,now);
        }
        int[] line(int op,int result,int why,long now) {
            if(!stateLogging)return null;
            int length=event(op,result,why,now);
            return length<=0?null:java.util.Arrays.copyOf(samples,length);
        }
        boolean seen(int step) { return event(6,step,0,0)==1; }
        void bt(int step,long now) { if(step>=0&&step<BT_STEPS)event(3,9+step,0,now); }
        boolean sent() { return event(7,0,0,0)==1; }
        void ended(long now) { event(3,5,0,now); }
        void reactivated() { event(5,0,0,0); }
        boolean dispatched(long now) { return event(3,6,0,now)==1; }
        void sppRequested(long now) { event(3,7,0,now); }
        int status(SwitchCore.Peer peer,int status,long now) {
            int relation=target.same(peer)?1:peer.type==1&&peer.wirelessPhone()?2:0;
            return Math.max(0,event(4,relation,status,now));
        }
    }

    private DanpungPendingSwitch() { }
    private static Runtime rt() {
        synchronized (DanpungPendingSwitch.class) { if (runtime == null) runtime = new ReflectRuntime(); return runtime; }
    }
    private static boolean owns(Object service) { return service != null && owner != null && owner.get() == service && core != null; }
    private static boolean retired(Object service) {
        if(retired==null)return false;
        boolean found=false;
        for(int i=retired.size()-1;i>=0;i--){Object value=retired.get(i).get();if(value==null)retired.remove(i);else if(value==service)found=true;}
        return found;
    }
    private static final class Ticket {
        final Object service; final Runtime runtime; final SwitchCore state;
        final int generation; final SwitchCore.Peer target,previous;
        final long selectedAt,otherAskedAt;
        final int flags;
        final int[] times;
        final boolean dual;
        boolean has(int mask) { return (flags & mask) != 0; }
        final Object object; final SwitchCore.Peer other; final int otherEpoch;
        final int resumeAaEpoch; final String resumeAaTimer;
        final int tapEpoch=selectionEpoch;
        WeakReference<Object> timer=timeoutOwner;
        HolderTable.Entry tapped;
        final boolean wiredCp,notReadyHold;
        Ticket(Object service,Runtime runtime,SwitchCore c) {
            this.service=service;this.runtime=runtime;state=c;generation=c.generation;target=c.target;previous=c.previous;
            selectedAt=c.selectedAt;object=c.queuedObject;flags=c.flags;times=c.times.clone();
            dual=c.dual;other=c.other;otherEpoch=c.otherEpoch;otherAskedAt=c.time(2);
            resumeAaEpoch=c.resumeAaEpoch;resumeAaTimer=c.resumeAaTimer;
            wiredCp=c.wiredCp;notReadyHold=c.notReadyHold;
        }
        boolean alive(long now) { return SwitchCore.alive(target!=null,flags,times,selectedAt,now); }
    }
    private static HolderTable tableFor(Object service,boolean create) {
        if(service==null||retired(service))return null;
        if(tableOwner!=null&&tableOwner.get()==service&&table!=null)return table;
        if(!create)return null;
        tableOwner=new WeakReference<Object>(service);table=new HolderTable();return table;
    }
    static final class Live { HolderTable.Entry entry; int why=1,mask=-1,oem=-1,gpm=-1; }
    private static Live live(Object service,Runtime r,int type,int user) {
        Live l=new Live();
        synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(service,false);l.entry=h==null?null:h.get(type); }
        if(l.entry==null)return l;
        try {
            if(l.entry.peer.user!=user) { l.why=2;return l; }
            try { l.mask=WirelessPolicy.decide(647,probe().holders(service),-1,15); } catch(Throwable ignored) { l.mask=-1; }
            l.why=WirelessPolicy.decide(107,type,l.mask);
            if(l.why==4) {
                boolean dropped;
                synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(service,false);dropped=h!=null&&h.stale(type,l.entry); }
                if(dropped)tableLine(5,type,-1,0,l.mask,-1,-1,4,-1);
            }
            if(l.why!=-2)return l;
            int[] record=r.oemRecord(service,l.entry.peer);
            int observed=record==null?-1:record[0];
            l.oem=WirelessPolicy.decide(647,observed,-1,15);
            l.why=WirelessPolicy.decide(107,type,l.mask,record==null?1:2,observed);
            if(l.why==-3) {
                int status=probe().gpmStatus(service), mode=probe().gpmMode(service);
                l.gpm=WirelessPolicy.decide(647,status,-1,255);
                l.why=WirelessPolicy.decide(107,type,l.mask,3,observed,status,mode);
            }
        } catch(Throwable ignored) { l.why=11; }
        return l;
    }
    private static Ticket snapshot(Object service) {
        Runtime r=rt();
        synchronized (DanpungPendingSwitch.class) { return owns(service)?new Ticket(service,r,core):null; }
    }
    /** Call only while holding the local state monitor; performs no external work. */
    private static boolean same(Ticket t) { return t!=null&&owns(t.service)&&core==t.state&&core.generation==t.generation&&core.target==t.target; }
    private static boolean sameQueued(Ticket t,Object object) { return same(t)&&core.has(SwitchCore.QUEUED)&&core.queuedObject==object; }
    private static void remove(Ticket t,Object object) {
        if(t!=null&&object!=null)try { t.runtime.remove(t.service,object); } catch(Throwable ignored) { }
    }
    private static int nextSelectionEpochLocked() {
        selectionEpoch = SwitchCore.nextEpoch(selectionEpoch);
        return selectionEpoch;
    }
    private static void cancelCpDefersLocked(Object service, String address, String serial) {
        for (int i = CP_DEFERS.size() - 1; i >= 0; i--) {
            CpDefer d = CP_DEFERS.get(i);
            Object svc = d.service.get();
            if (svc == null) { CP_DEFERS.remove(i); continue; }
            if (service != null && svc != service) continue;
            if (address == null && serial == null) {
                d.cancelled = true;
            } else {
                boolean hit = d.target != null && d.target.identity(address, serial);
                if (!hit && d.obj instanceof String) {
                    hit = textMatchesIdentity((String) d.obj, address, serial);
                }
                if (hit) d.cancelled = true;
            }
        }
    }
    private static boolean textMatchesIdentity(String text, String address, String serial) {
        String a = SwitchCore.Peer.clean(address), s = SwitchCore.Peer.clean(serial);
        String[] parts = text.split(" ");
        String ta = parts.length >= 1 ? SwitchCore.Peer.clean(parts[0]) : "";
        String ts = parts.length >= 2 ? SwitchCore.Peer.clean(parts[1]) : "";
        return SwitchCore.Peer.identity(a, s, ta, ts);
    }

    private static boolean activeTap(Ticket t,SwitchCore.Peer peer) throws Exception {
        int user=t.runtime.user(t.service);
        synchronized (DanpungPendingSwitch.class) {
            HolderTable h=tableFor(t.service,false);
            HolderTable.Entry row=h==null?null:h.get(peer.type);
            int facts=WirelessPolicy.bits(owns(t.service),core==t.state,
                    core!=null&&core.generation==t.generation,!powerStopped,t.timer==timeoutOwner,
                    row!=null && t.tapped!=null && row.epoch==t.tapped.epoch,
                    row!=null && row.peer.same(peer));
            return WirelessPolicy.decide(528,facts,peer.user,user,row==null?-1:row.status,
                    t.tapEpoch,selectionEpoch)==1;
        }
    }

    private static boolean dropTimeoutTracked(Ticket t,SwitchCore.Peer peer,Live live,String address) throws Exception {
        t.tapped=live.entry;
        if (!activeTap(t,peer)) return false;
        if (!t.runtime.dropTimeout(t.service,address)) return false;
        synchronized (DanpungPendingSwitch.class) {
            if(timerLocked(DROPPED,t.service,address,peer.type,peer.user,
                    t.timer==timeoutOwner && t.tapEpoch==selectionEpoch)) {
                clearTimerLocked();
                t.timer=null;
            }
        }
        return true;
    }
    private static boolean isSameOther(SwitchCore c, SwitchCore.Peer peer) {
        return c != null && c.other != null && peer != null
                && WirelessPolicy.decide(517,WirelessPolicy.bits(c.other.same(peer),c.wiredCp),
                        peer.type,peer.transfer)==1;
    }
    private static boolean cancel(Ticket t,int result,Object requiredObject) { return cancel(t,result,requiredObject,0,-1); }
    private static boolean cancel(Ticket t,int result,Object requiredObject,int cause,int value) {
        Object token;int[] record,attach=null;boolean asking;long now=-1L;
        if(t!=null&&t.has(SwitchCore.END_FIRST))try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||(requiredObject!=null&&!sameQueued(t,requiredObject)))return false;

            int action=WirelessPolicy.decide(839,result,WirelessPolicy.bits(watch!=null&&watch.target==t.target,
                    watch!=null&&watch.sent(),core.dual,core.has(SwitchCore.ASKED_OTHER),
                    core.has(SwitchCore.ENDED_OTHER)));
            if(action<=0)return false;
            asking=(action&64)!=0;
            token=core.queuedObject;core.cancel();
            if((action&16)!=0)cancelCpDefersLocked(t.service,null,null);
            record=traceState(action&15,-1,result);
            if((action&32)!=0) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.NO_DISPATCH,result,now);watch=null; }
        }
        remove(t,token);if(cause!=0)connCancel(record,cause,value);emit(record);
        if(asking)otherLine(record,4,t.other,-1,result==13?0:result);
        attachLine(attach);
        return true;
    }
    private static void replaceOriginal(Ticket t,Object originalObject) {
        Object token;
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t))return;token=core.queuedObject;
            if(!core.change(SwitchCore.ORIGINAL,true))return;
            core.advance();core.originalObject=originalObject;
        }
        remove(t,token);
    }
    /** New selection, including an invalid replacement, supersedes our old work first. */
    public static void selectionStart(Object service) {
        try {
            refreshLogging(true);
            Runtime r=rt();Ticket old=null;int[] record,attach=null;long now=-1L;Object sppToken=null;boolean asking=false;
            try { now=r.now(); } catch(Throwable ignored) { now=-1L; }
            synchronized (DanpungPendingSwitch.class) {
                if(powerStopped||retired(service))return;
                nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                revokeWaitLocked(service);
                cpDeferral[0]=0;
                supersededCp=0;supersededLive=0;
                if(watch!=null) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.SUPERSEDED,0,now);watch=null; }
                if(owner!=null&&owner.get()!=null&&core!=null)old=new Ticket(owner.get(),r,core);
                if(core!=null)core.cancel();
                if(!owns(service)) { owner=service==null?null:new WeakReference<Object>(service);core=service==null?null:new SwitchCore();if(core!=null)core.cancel(); }

                int prior=WirelessPolicy.decide(840,WirelessPolicy.bits(core!=null,old!=null&&old.target!=null,
                        old!=null&&now>=0&&old.alive(now),old!=null&&old.previous!=null&&old.previous.type==1,
                        old!=null&&old.dual,old!=null&&old.has(SwitchCore.ASKED_OTHER),
                        old!=null&&old.has(SwitchCore.ENDED_OTHER)),0,0,0,now,0);
                if(prior>0) {
                    if((prior&1)!=0)supersededLive=core.generation;
                    if((prior&2)!=0)supersededCp=core.generation;
                    asking=(prior&4)!=0;
                }
                if(sppOwner!=null&&sppOwner.get()==service)sppToken=clearSppLocked();
                record=traceState(6,-1,4);
            }
            if(sppToken!=null)try { r.remove(service,sppToken); } catch(Throwable ignored) { }
            noteSwitchActivity(now,false);
            if(old!=null)remove(old,old.object);emit(record);
            if(asking)otherLine(record,4,old.other,-1,4);
            attachLine(attach);
        } catch(Throwable ignored) { }
        observe(service,1);
    }
     
    /** Stock carries this pick out: it may store the phone as requested and end the live session. */
    private static int handoverLocked(Ticket t) {
        return WirelessPolicy.decide(649,2,WirelessPolicy.bits(owns(t.service),core==t.state),
                0,0,t.tapEpoch,selectionEpoch);
    }
    private static void handed(Ticket t) {
        if(t==null)return;
        long at=Long.MAX_VALUE;
        try { at=t.runtime.now(); } catch(Throwable ignored) { }
        synchronized (DanpungPendingSwitch.class) {
            if(handoverLocked(t)==1)core.handedAt=at;
        }
    }
    private static boolean inFlight(Ticket t, int kind, int phone, long now, int keep) {
        HolderTable h=tableFor(t.service,false);
        int flags=WirelessPolicy.bits(h!=null,h!=null&&h.mayAsk(1,now),h!=null&&h.mayAsk(2,now),keep==1);
        return WirelessPolicy.decide(690,kind,phone,flags,t.generation,supersededCp,supersededLive)!=0;
    }

    // Only the requested OEM observations are taken. No Binder calls while
    // the holder table is locked. This record belongs to a single tap.
    private static final int READ_SLOTS=1, READ_OTHER=2, READ_WIRED=3, READ_KEEP=4,
            SOLE_TAP=5, SELF_TAP=6, DUAL_TAP=7;
    private static final int CLEAR_MATE=1, MARK_BUSY=2, WATCH=4, RESUME_AA=8, EMPTY_SLOT=16, END_FIRST=32;
    private static int probeTap(int[] plan,int step,int a,int b,int c) {
        return (int)WirelessPolicy.evaluate(355,step,a,b,plan,c,0);
    }

    public static boolean selected(Object service,Object device,String address) {
        if(powerStopped) { handed(snapshot(service));return false; }
        Ticket t=null;boolean committed=false;
        try {
            t=snapshot(service);if(t==null)return false;
            Runtime r=t.runtime;SwitchCore.Peer target=r.device(device),previous=r.current(service);
            int user=r.user(service),status=r.currentStatus(service);long now=r.now();boolean tracked=false;int[] record;
            String selAddr=address!=null&&address.length()!=0?address:(target!=null&&target.address.length()!=0?target.address:null);
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return handoverLocked(t)==2;
                if(target!=null)timerLocked(PROMOTE,service,selAddr,target.type,user,
                        t.timer==timeoutOwner && user==target.user && target.address.equalsIgnoreCase(selAddr));
            }
            if(!WirelessPolicy.available())return false;
            Live other=null,own=null,mate=null;
            int[] plan={0,0,0,0,0,target==null?0:target.type,previous==null?0:previous.type,
                    previous==null?0:previous.transfer,status,0,0,0};
            boolean users=probeTap(plan,8,WirelessPolicy.bits(target!=null,previous!=null,
                    target!=null&&target.user==user,previous!=null&&previous.user==user),0,0)==1;
            if(users)plan[0]=SwitchCore.reason(target,previous,status,now);
            int next=users?probeTap(plan,0,target.address.equalsIgnoreCase(address)?1:0,0,target.wirelessPhone()?1:0):0;
            int otherType=plan[1],why=-1,keep=-2;
            if(next==READ_SLOTS) {
                int mask;
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(service,false);
                    mask=WirelessPolicy.bits(h!=null&&h.get(1)!=null,h!=null&&h.get(2)!=null);
                }
                next=probeTap(plan,next,mask,0,0);
            }
            if(next==READ_OTHER) {
                other=live(service,r,otherType,user);
                next=probeTap(plan,next,other.why,other.mask,other.gpm);
                if((plan[2]&MARK_BUSY)!=0)other.why=13;
            }
            if(next==READ_WIRED)next=probeTap(plan,next,wiredOnly(service)?1:0,0,0);
            if(next==READ_KEEP) {
                try { keep=r.switchKeep(); } catch(Throwable ignored) { keep=-1; }
                next=probeTap(plan,next,keep,0,0);
            }
            if(next<0)return false;
            int reason=plan[0],effects=plan[2],route=plan[3];
            if((effects&CLEAR_MATE)!=0)other=null;
            if(next>=SOLE_TAP) {
                own=live(service,r,target.type,user);
                if(next==DUAL_TAP)mate=other!=null?other:live(service,r,otherType,user);
                boolean flight,later;
                synchronized (DanpungPendingSwitch.class) {
                    if(!same(t))return handoverLocked(t)==2;
                    flight=inFlight(t,next-4,target.type,now,keep);
                    later=next==SELF_TAP&&own.entry!=null&&core.outdatedRequest(own.entry.since);
                }
                int request=requested(r,service,mate==null?target:own.entry==null?null:own.entry.peer,
                        mate==null||mate.entry==null?null:mate.entry.peer,later);
                why=foreground(own,mate,target,mate==null?null:previous,flight,request,address);
                if(next==SOLE_TAP) {
                    int result=dropTap(t,target,own,address,plan,next,why,-1);
                    if(result>0) { committed=true;reason=result; }
                    else if(result<0)why=-result;
                }
            }
            boolean empty=false;
            synchronized (DanpungPendingSwitch.class) {
                // A re-entrant tap, reset or destroyed service can replace this
                // ticket inside dropTimeout. Never restart OEM g() after
                // removing its timer. Do not touch the replacement session.
                if(!same(t))return committed||handoverLocked(t)==2;
                if(users) {
                    core.remember(target,previous,now);
                    HolderTable.Entry held=(route==1||route==2)?other.entry:null;
                    SwitchCore.Peer ownerPeer=route==3?new SwitchCore.Peer("",WIRED_CP_SERIAL,1,0,user)
                            :held==null?null:held.peer;
                    tracked=core.select(route,target,previous,status,ownerPeer,held==null?0:held.epoch,now);
                    empty=tracked&&(effects&EMPTY_SLOT)!=0;
                    if(tracked&&(effects&END_FIRST)!=0)core.change(SwitchCore.FIRST,true,now,0);
                    if(tracked&&(effects&WATCH)!=0)watch=new AttachWatch(target,core.generation,now);
                    if(tracked&&(effects&RESUME_AA)!=0) {
                        HolderTable h=tableFor(service,false);
                        HolderTable.Entry aa=h==null?null:h.get(2);
                        if(aa!=null&&aa.status==3&&aa.peer.same(target)) {
                            core.resumeAaEpoch=aa.epoch;core.resumeAaTimer=address;
                        }
                    }
                }
                record=traceState(1,status,tracked?1:9);
            }
            if(own!=null) {
                if(next!=SOLE_TAP) {
                    int result=dropTap(t,target,own,address,plan,next,why,tracked?1:0);
                    if(result>0) { committed=true;reason=result; }
                    else if(result<0)why=-result;
                }
                int verdict=next==SELF_TAP?own.why:why;
                tableLine(4,target.type,-1,verdict==0?1:0,own.mask,own.oem,own.gpm,why,-1);
            }
            if(other!=null)tableLine(4,otherType,-1,other.why==0?1:0,other.mask,other.oem,other.gpm,other.why,-1);
            else if(mate!=null)tableLine(4,otherType,-1,mate.why==0?1:0,mate.mask,mate.oem,mate.gpm,mate.why,-1);
            noteSwitchActivity(now,false,target == null ? 0 : target.type);
            connSelect(record,reason,target,previous,status);emit(record);
            
            // right after stock g() returns (same thread), and the busy pass of stock f() ends the CarPlay holder.
            if(empty) { Ticket q=snapshot(service);if(q!=null&&q.generation==t.generation&&q.target==target)queue(q,q.has(SwitchCore.END_FIRST)||reason==24?0L:SwitchCore.delay(0,0,0)); }
            if(committed)finishLive(t,target,mate,reason,now);
        } catch(Throwable ignored) {
            noteSwitchActivity(-1L,false);
            if(!committed) { connSelect(null,16,null,null,-1);if(t!=null)failed(t); }
        } finally { if(!committed)handed(t);observe(service,2); }
        return committed;
    }
     
    private static int dropTap(Ticket tap,SwitchCore.Peer peer,Live live,String address,
                               int[] plan,int path,int why,int tracked) {
        int reason=probeTap(plan,9,path,why,tracked);
        if(reason<=0)return 0;
        try { return dropTimeoutTracked(tap,peer,live,address)?reason:-10; }
        catch(Throwable unavailable) { return -15; }
    }

    private static boolean wiredOnly(Object service) {
        try { return WirelessPolicy.decide(522,probe().holders(service),probe().wiredCp(service))==1; }
        catch (Throwable ignored) { return false; }
    }

    private static int requested(Runtime r,Object service,SwitchCore.Peer first,SwitchCore.Peer second,boolean later) {
        try {
            SwitchCore.Peer q=r.requested(service);
            return q==null?-1:WirelessPolicy.decide(516,WirelessPolicy.bits(q.address.isEmpty()&&q.serial.isEmpty(),
                    q.same(first),q.same(second),later));
        } catch(Throwable ignored) { return -1; }
    }

    static int dualWhy(Live own,Live mate,SwitchCore.Peer target,SwitchCore.Peer slot,boolean flight,int lq,String address) {
        if(own==null||mate==null||target==null||slot==null)return 11;
        return foreground(own,mate,target,slot,flight,lq,address);
    }

    private static int foreground(Live own,Live mate,SwitchCore.Peer target,SwitchCore.Peer slot,
                                  boolean flight,int lq,String address) {
        if(own==null||target==null)return 11;
        HolderTable.Entry current=own.entry, other=mate==null?null:mate.entry;
        int same=WirelessPolicy.bits(current!=null&&current.peer.same(target),
                slot!=null&&current!=null&&slot.same(current.peer),slot!=null&&other!=null&&slot.same(other.peer),
                flight,address!=null&&address.length()!=0,mate!=null);
        int[] row={current==null?-1:current.status,own.why,own.mask,own.oem,own.gpm,
                other==null?-1:other.peer.type,other==null?-1:other.status,
                mate==null?-1:mate.why,mate==null?-1:mate.mask,mate==null?-1:mate.oem,mate==null?-1:mate.gpm};
        int verdict=(int)WirelessPolicy.evaluate(69,target.type,lq,same,row,0,0);
        return verdict<0?11:verdict;
    }

    private static void finishLive(Ticket tap,SwitchCore.Peer target,Live mate,int reason,long now) {
        Object service=tap.service;
        Runtime r=tap.runtime;
        int result=11;
        try {
            if(!activeTap(tap,target)) return;
            if(reason==23) {
                boolean ask;int[] asked=null;
                int askEpoch=mate.entry.epoch;
                long prevAt=-1L;int prevEp=0;
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(service,false);
                    HolderTable.Entry cur=h==null?null:h.get(1);
                    int facts=WirelessPolicy.bits(h!=null,cur!=null&&cur.peer.same(mate.entry.peer),
                            h!=null&&h.mayAsk(1,askEpoch,now));
                    ask=WirelessPolicy.decide(694,facts,cur==null?-1:cur.status,0,0,cur==null?-1:cur.epoch,askEpoch)==1;
                    if(ask) {
                        prevAt=h.askedAt(1);prevEp=h.askedEpoch(1);
                        h.asked(1,askEpoch,now);asked=traceState(4,-1,1);
                    }
                }
                otherLine(asked,ask?1:5,mate.entry.peer,mate.mask,0);
                if(ask)sendEnd(tap,mate.entry.peer,askEpoch,now,asked,prevAt,prevEp,-1);
            }
            if(reason==23 && !activeTap(tap,target))return;
            int screen=WirelessPolicy.decide(108,reason);
            if(screen==1)r.showActiveCp(service);else if(screen==0)r.showActiveAa(service);
            result=15;
        } catch(Throwable ignored) { result=11; }
        finally {
            try {
                Ticket q=snapshot(service);
                if(q!=null && q.tapEpoch==tap.tapEpoch && q.generation==tap.generation && q.target==target)
                    cancel(q,result,null);
                else trace(result==15?5:8,-1,result);
            } catch(Throwable ignored) { }
        }
    }

    static int selfWhy(Live self,SwitchCore.Peer target,boolean superseded,int lq,String address) {
        return foreground(self,null,target,null,superseded,lq,address);
    }
    /** Only the two original terminal-callback scheduling sites call this hook. */
    public static void endScheduled(Object callback,Object device,int status,Message message) {
        Ticket t=null;
        try {
            Runtime r=rt();Object service=r.callbackOwner(callback);t=snapshot(service);
            if(t==null||message==null||message.what!=0||status!=4||t.target==null) { trace(2,status,2);return; }
            SwitchCore.Peer ended=r.device(device);
            boolean matched=message.obj instanceof String&&messageMatches(t.target,(String)message.obj)
                    &&endEvidence(t,ended,r.now());
            SwitchCore.Peer requested=r.requested(service);
            int user=r.user(service);long now=r.now();
            int[] record;
            boolean confirmedSwitch;Object replaced=null;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;
                Object queued=core.queuedObject;
                boolean confirmed=matched&&core.reserveEnd(ended,status,requested,user,now,message.obj,true);
                confirmedSwitch=confirmed;
                if(confirmed)replaced=queued;
                record=traceState(2,status,confirmed?1:2);
            }
            remove(t,replaced);
            if(confirmedSwitch)noteSwitchActivity(now,false);
            emit(record);
        } catch(Throwable ignored) { if(t!=null)failed(t); }
        finally { if(t!=null)observe(t.service,3); }
    }

    public static boolean endNotReady(Object callback,Object device,int status) {
        Ticket t=null;
        try {
            if(status!=4||callback==null||device==null)return false;
            Runtime r=rt();Object service=r.callbackOwner(callback);t=snapshot(service);
            if(t==null||t.target==null||t.target.type!=2||t.previous==null||t.previous.type!=1||t.dual)return false;
            SwitchCore.Peer ended=r.device(device),requested=r.requested(service);
            if(ended==null||ended.type!=1||requested==null||requested.type!=2||!requested.wirelessPhone())return false;
            if(!t.target.same(r.lookup(service,t.target))||!r.paired(service,t.target)
                    ||!endEvidence(t,ended,r.now()))return false;
            requested=r.requested(service);
            int user=r.user(service);long now=r.now();
            Message message=retryMessage(t);
            Ticket queued;int[] record;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t)||!core.reserveEnd(ended,status,requested,user,now,message.obj,false))return false;
                if(watch==null||watch.target!=core.target)watch=new AttachWatch(core.target,core.generation,core.selectedAt);
                watch.ended(now);
                queued=new Ticket(service,r,core);
                record=traceState(2,status,1);
            }
            return submit(queued,message,SwitchCore.handover(2),record,now,true);
        } catch(Throwable ignored) { if(t!=null)failed(t);return false; }
        finally { if(t!=null)observe(t.service,3); }
    }
     
    /** Status callbacks have no tap token. Validate only ambiguous reports using independent OEM
     * state, without holding the PP monitor over a Binder, Bluetooth or property read.
     * {@code entry}: asked inside the stock status method, which has not stored slot and record yet. */
    private static boolean corroborate(Runtime r,Object service,SwitchCore.Peer peer,int status,boolean entry) {
        try {
            if(peer==null||!peer.wirelessPhone()||r.user(service)!=peer.user)return false;
            SwitchCore.Peer slot=r.current(service);
            int slotStatus=r.currentStatus(service);
            int[] row=r.oemRecord(service,peer);
            int mask=probe().holders(service);
            if(slot==null||slot.user!=peer.user||slotStatus<0||mask<0||row==null||row.length<2)return false;
            int needs=WirelessPolicy.decide(917,peer.type,status);
            if(needs<0)return false;
            int[] proof={slot.type,row[0],row[1],-1,-1,-1};
            if((needs&1)!=0) {
                proof[3]=probe().gpmMode(service);
                if(proof[3]==2)proof[4]=probe().gpmStatus(service);
            }
            if((needs&2)!=0 && peer.same(r.requested(service)))
                proof[5]=probe().btcmSppAction(service,peer.address);
            return WirelessPolicy.evaluate(917,peer.type,status,
                    WirelessPolicy.bits(peer.same(slot),entry),proof,mask,slotStatus)==1;
        } catch(Throwable unavailable) { return false; }
    }

    // The same callback can also reach either stock scheduling site after status().
    private static boolean endEvidence(Ticket t,SwitchCore.Peer ended,long now) {
        boolean need;
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||ended==null)return false;
            need=core.requireEvidence(ended,false,now);
        }
        return !need||corroborate(t.runtime,t.service,ended,4,true);
    }

    private static boolean sppMatches(Object service,SwitchCore.Peer peer) {
        return sppOwner!=null&&sppOwner.get()==service
                &&(sppRetryTarget!=null&&sppRetryTarget.same(peer)||sppArmedTarget!=null&&sppArmedTarget.same(peer));
    }

    public static void ready(Object callback,Object device,int readyStatus) {
        try {
            if(readyStatus!=1||callback==null||device==null)return;
            Runtime r=rt();Object service=r.callbackOwner(callback);
            int epoch,gen;SwitchCore.Peer armed,retry;
            synchronized (DanpungPendingSwitch.class) {
                if(service==null||sppOwner==null||sppOwner.get()!=service)return;
                epoch=selectionEpoch;gen=sppGeneration;armed=sppArmedTarget;retry=sppRetryTarget;
            }
            SwitchCore.Peer peer=r.device(device);
            if(peer==null||!corroborate(r,service,peer,5,false))return;
            Object token;
            synchronized (DanpungPendingSwitch.class) {
                if(epoch!=selectionEpoch||gen!=sppGeneration||armed!=sppArmedTarget||retry!=sppRetryTarget
                        ||!sppMatches(service,peer))return;
                token=clearSppLocked();
            }
            if(token!=null)r.remove(service,token);
        } catch(Throwable ignored) { }
    }
    public static void status(Object callback,Object device,int status) {
        Ticket t=null;
        Object service=null;
        try {
            Runtime r=rt();service=r.callbackOwner(callback);
            int epoch,gen;SwitchCore state;
            synchronized (DanpungPendingSwitch.class) {
                if(service==null||retired(service))return;
                epoch=selectionEpoch;state=core;gen=state==null?0:state.generation;
            }
            SwitchCore.Peer peer=r.device(device);
            int line=connStatus(peer,status);
            if(peer==null)return;
            connEnd(service,line,peer,status);
            long now=r.now();
            HolderTable h;HolderTable.Entry entry;boolean need,spp,entered;int sppGen;
            synchronized (DanpungPendingSwitch.class) {
                if(epoch!=selectionEpoch||core!=state||state!=null&&state.generation!=gen||retired(service))return;
                h=tableFor(service,false);entry=h==null?null:h.get(peer.type);
                spp=sppMatches(service,peer);sppGen=sppGeneration;
                if(owns(service)&&core.target!=null&&peer.wirelessPhone()&&peer.user!=core.target.user)return;
                need=peer.wirelessPhone()&&(owns(service)?core.requireEvidence(peer,spp,now):spp);
                entered=!owns(service)||!core.replaced(peer,now);
            }
            if(need&&!corroborate(r,service,peer,status,entered))return;
            Object sppToken=null;int op;
            synchronized (DanpungPendingSwitch.class) {
                if(epoch!=selectionEpoch||core!=state||state!=null&&state.generation!=gen||retired(service)
                        ||tableFor(service,false)!=h||h!=null&&h.get(peer.type)!=entry||spp!=sppMatches(service,peer)
                        ||spp&&sppGen!=sppGeneration)return;
                if(h==null)h=tableFor(service,true);
                op=h.report(peer,status,now);
                if(WirelessPolicy.decide(692,status,spp?1:0)==1)sppToken=clearSppLocked();
                // The OEM checks the device after this callback. Commit only at removeMessages(4).
                if(owns(service)&&core.target!=null)t=new Ticket(service,r,core);
            }
            if(sppToken!=null)try { r.remove(service,sppToken); } catch(Throwable ignored) { }
            if(stateLogging&&op!=HolderTable.NONE)tableLine(op,peer.type,status,-1,-1,-1,-1,0,op==HolderTable.MISMATCH?0:1);
            freshTakeover(service,r,peer,status);
            attachStatus(peer,status,now);
            if(t==null) { trace(7,status,2);return; }
            int user=r.user(service);now=r.now();
            if(!t.alive(now)||user!=t.target.user) { cancel(t,6,null);return; }
            int[] record,attach=null;
            Object obsolete;
            int action,delay;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;
                Object before=core.queuedObject;
                int result=core.report(peer,status,isSameOther(core,peer),now);
                if(result<0)return;
                action=result&15;
                delay=result>>>4;
                obsolete=before==core.queuedObject?null:before;
                if(watch!=null&&watch.target==t.target) {
                    if(action==6)watch.ended(now);
                    if(action==4)watch.reactivated();
                    if(action==7&&!watch.sent()) {
                        attach=watch.line(AttachWatch.CLOSED,AttachWatch.NO_DISPATCH,action,now);
                        watch=null;
                    }
                }
                record=action>=7?traceState(6,status,action):traceState(7,status,1);
            }
            remove(t,obsolete);
            emit(record);attachLine(attach);
            if(action==3||action==6)otherLine(record,3,t.other,-1,0);
            if(delay>0) {
                Ticket q=snapshot(service);
                if(q!=null&&q.generation==t.generation&&q.target==t.target)queue(q,delay);
            }
        } catch(Throwable ignored) { /* A callback without a token cannot revoke a selection on read failure. */ }
        finally { observe(service,4); }
    }
    public static void busy(Object service,String address,String serial) {
        Ticket t=null;
        try {
            t=snapshot(service);if(t==null)return;
            long now=t.runtime.now();
            int facts=WirelessPolicy.bits(t.alive(now),t.target!=null&&t.target.identity(address,serial));
            if(WirelessPolicy.decide(854,facts,t.flags)!=1) { trace(3,-1,2);return; }
            int[] record;
            synchronized (DanpungPendingSwitch.class) { if(!same(t))return;record=traceState(3,-1,1); }
            emit(record);if(resumeActiveAa(t))return;endOther(t);
            Ticket q=snapshot(service);
            if(q==null||q.target!=t.target||q.generation!=t.generation)return;
            int wait=WirelessPolicy.bits(q.has(SwitchCore.END_FIRST),q.has(SwitchCore.ASKED_OTHER),
                    q.has(SwitchCore.ENDED_OTHER),q.wiredCp);
            queue(q,WirelessPolicy.decide(852,wait,0,0,0,q.runtime.now(),q.otherAskedAt));
        } catch(Throwable ignored) { if(t!=null)failed(t); }
        finally { observe(service,5); }
    }
    /** CP already ended. If the selected AA was projecting throughout the switch, the OEM busy guard is
     * correct: a second connection would be wrong. Open the same launch activity as the installed app icon. */
    private static boolean resumeActiveAa(Ticket t) {
        if(WirelessPolicy.decide(847,WirelessPolicy.bits(t.resumeAaTimer!=null,!t.dual),t.flags,0,0,t.resumeAaEpoch,0)!=1)return false;
        try {
            Runtime r=t.runtime;
            if(invalid(t)!=0||r.currentStatus(t.service)!=0)return false;
            SwitchCore.Peer slot=r.current(t.service);
            if(slot==null||slot.type!=0)return false;
            Live aa=live(t.service,r,2,t.target.user);
            if(aa.entry==null||!aa.entry.peer.same(t.target)||WirelessPolicy.decide(848,aa.why,aa.mask,aa.gpm,
                    aa.oem==aa.entry.status?aa.oem:-1,aa.entry.epoch,t.resumeAaEpoch)!=1)return false;
            if(!dropTimeoutTracked(t,t.target,aa,t.resumeAaTimer)||!activeTap(t,t.target))return false;
            long at=r.now();
            synchronized(DanpungPendingSwitch.class) {
                HolderTable h=tableFor(t.service,false);
                if(!same(t)||!t.alive(at)||h==null||h.get(1)!=null||h.get(2)!=aa.entry)return false;
            }
            r.showActiveAa(t.service);
            cancel(t,15,null);
            return true;
        } catch(Exception unavailable) { return false; }
    }

    private static boolean matchesHolder(Ticket t,HolderTable.Entry entry) {
        return entry!=null && WirelessPolicy.decide(693,WirelessPolicy.bits(t.other!=null,entry.peer.same(t.other)),
                entry.status,0,0,entry.epoch,t.otherEpoch)==1;
    }
    private static int holderReason(Ticket t,Live live,int order,boolean ready) {
        return WirelessPolicy.decide(644,live.why,WirelessPolicy.bits(matchesHolder(t,live.entry),ready),
                order,live.mask,live.gpm,0);
    }
    private static void endOther(Ticket t) throws Exception {
        if(!t.dual||t.has(SwitchCore.ASKED_OTHER)||t.other==null)return;
        Runtime r=t.runtime;
        int order=WirelessPolicy.decide(642,t.wiredCp?1:0,t.has(SwitchCore.END_FIRST)?1:0,t.target.type,t.other.type);
        int why=10,wiredMask=-1,user=r.user(t.service);
        Live l=null;
        // Bracket pairing with two observations: the first may revoke the
        // target, the second may revoke the original holder or its status.
        boolean bonded=false;
        for(int sample=0;order>0&&sample<2;sample++) {
            if(order==1) {
                int wired=0;
                try { wiredMask=probe().holders(t.service);wired=probe().wiredCp(t.service); }
                catch(Throwable ignored) { wiredMask=-1; }
                why=WirelessPolicy.decide(643,wiredMask,wired);
                if(why==-2)return;
            } else {
                l=live(t.service,r,t.other.type,user);
                int[] row=order==4&&l.why==0?r.oemRecord(t.service,t.target):null;
                boolean ready=WirelessPolicy.decide(853,order,row==null?0:row.length,
                        row!=null&&row.length>1?row[1]:-1)==1;
                why=holderReason(t,l,order,ready);
            }
            if(why!=0)break;
            if(sample==0)bonded=r.paired(t.service,t.target);
            boolean selected=t.target.same(r.lookup(t.service,t.target));
            user=r.user(t.service);
            if(WirelessPolicy.decide(698,WirelessPolicy.bits(bonded,selected,user==t.target.user))!=1) {
                why=7;break;
            }
        }
        long now=r.now();
        int askEpoch=t.wiredCp?0:t.otherEpoch;
        long prevAskedAt=-1L,prevDeadline=0L;int prevAskedEpoch=0;
        int op;int[] record=null;
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||core.has(SwitchCore.ASKED_OTHER))return;
            HolderTable h=tableFor(t.service,t.wiredCp);
            boolean holder=t.wiredCp || matchesHolder(t,h==null?null:h.get(t.other.type));
            why=WirelessPolicy.decide(645,why,WirelessPolicy.bits(core.alive(now),user==t.target.user,holder));
            op=WirelessPolicy.decide(695,why,h!=null&&h.mayAsk(t.other.type,askEpoch,now)?1:0);
            if(op<0)return;
            if(op==1) {
                prevAskedAt=h.askedAt(t.other.type);prevAskedEpoch=h.askedEpoch(t.other.type);
                prevDeadline=core.time(0);
                if(!core.change(SwitchCore.ASK,true,now,0))return;
                h.asked(t.other.type,askEpoch,now);
                record=traceState(4,-1,1);
            }
            int key=WirelessPolicy.decide(696,op,why);
            if(op!=1) { if(core.times[10]==key)return;core.times[10]=key; }
        }
        otherLine(record,op,t.other,t.wiredCp?wiredMask:(l==null?-1:l.mask),why);
        if(op!=1)return;
        sendEnd(t,t.other,askEpoch,now,record,prevAskedAt,prevAskedEpoch,prevDeadline);
    }
    private static void sendEnd(Ticket tap,SwitchCore.Peer held,int epoch,long now,int[] record,
                                long previous,int previousEpoch,long deadline) {
        emit(record);
        // A rejected call did not reach PP. An exception may already have
        // stopped the peer, so its cooldown must remain in force.
        boolean uncertain=false;
        try {
            int user=tap.runtime.user(tap.service);
            boolean live;
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(tap.service,false);
                int proof=WirelessPolicy.bits(handoverLocked(tap)==1,core!=null&&core.generation==tap.generation,
                        user==held.user,h!=null&&h.askedAt(held.type)==now,
                        h!=null&&h.askedEpoch(held.type)==epoch,powerStopped);
                live=WirelessPolicy.decide(855,proof)==1;
            }
            if(live&&tap.runtime.endProtocol(tap.service,held))return;
        } catch(Throwable unknown) { uncertain=true; }
        if(!uncertain)synchronized (DanpungPendingSwitch.class) {
            HolderTable h=tableFor(tap.service,false);
            if(h!=null)h.rollbackAsked(held.type,now,epoch,previous,previousEpoch);
            if(deadline>=0&&same(tap)&&core.time(2)==now&&core.has(SwitchCore.ASKED_OTHER)
                    &&!core.has(SwitchCore.ENDED_OTHER))core.change(SwitchCore.ROLLBACK,true,now,deadline);
        }
        otherLine(record,2,held,-1,12);
    }
    public static void idleDispatch(Object service,String address,String serial) {
        dispatch(service,address,serial,0,0,true);
        observe(service,14);
    }
    // A stock dispatch and a confirmed delegation share one retirement.
    private static void dispatch(Object service,String address,String serial,int type,int transfer,boolean idle) {
        try {
            Ticket t=snapshot(service);
            if(t==null||t.target==null)return;
            int user=-1;
            if(!idle)try { user=t.runtime.user(service); } catch(Throwable ignored) { }
            long now=-1L;
            try { now=t.runtime.now(); } catch(Throwable ignored) { }
            int facts=WirelessPolicy.bits(idle,t.target.identity(address,serial),type==t.target.type,
                    transfer==t.target.transfer,user<0||user==t.target.user,t.target.type==2,
                    t.target.wirelessPhone(),t.notReadyHold);
            int action=WirelessPolicy.decide(845,facts,t.flags);
            if(action<=0)return;
            Object stale=null;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;
                if((action&4)!=0) {
                    sppOwner=new WeakReference<Object>(service);
                    sppArmedTarget=t.target;sppArmedAt=now;sppGeneration=t.generation;
                }
                if((action&8)!=0&&sppMatches(service,t.target))stale=clearSppLocked();
            }
            remove(t,stale);
            if((action&1)==0||!cancel(t,12,null)||(action&2)==0)return;
            int[] attach=null;
            synchronized (DanpungPendingSwitch.class) {
                if(watch!=null&&watch.target==t.target&&watch.dispatched(now))attach=watch.line(AttachWatch.GO,0,0,now);
            }
            attachLine(attach);
        } catch(Throwable ignored) { }
    }
    // Only primitives are stamped on the Android copy. A replacement message
    // instance still carries the same ticket; an expired ticket cannot become
    // an ordinary stock request when its local record has been evicted.
    private static boolean acceptLocked(Object service, Message message) {
        if (WirelessPolicy.decide(513, message.arg2, cpDeferral[1]) != 1) return true;
        for (int i = CP_DEFERS.size() - 1; i >= 0; i--) {
            CpDefer d = CP_DEFERS.get(i);
            if (message.arg2 != d.deferId) continue;
            int flags = WirelessPolicy.bits(d.cancelled, service != null && d.service.get() == service,
                    d.selEpoch == selectionEpoch, owns(service), d.obj == message.obj, d.origArg1 == message.arg1);
            int gen = core == null ? 0 : core.generation;
            if (WirelessPolicy.decide(514, flags, d.ticketGen, gen) != 1) return false;
            CP_DEFERS.remove(i);
            message.arg2 = d.origArg2;
            return true;
        }
        return false;
    }

    private static boolean deferStop(Runtime r, Object service, Message message, Ticket t) {
        int epoch;
        synchronized (DanpungPendingSwitch.class) { epoch=selectionEpoch; }
        boolean stopping = !powerStopped && r.cpStopping();
        Message copy;
        CpDefer rec;
        int delay;
        synchronized (DanpungPendingSwitch.class) {
            if (epoch!=selectionEpoch || t != null && !sameQueued(t, message.obj)) return true;
            for (int i=CP_DEFERS.size()-1; i>=0; --i)
                if (CP_DEFERS.get(i).service.get()==null) CP_DEFERS.remove(i);
            delay=(int)WirelessPolicy.evaluate(918,stopping&&!powerStopped?1:0,CP_DEFERS.size(),0,cpDeferral,0,0);
            if (delay<=0) return false;
            int id=cpDeferral[1];
            copy=Message.obtain();
            copy.what=message.what; copy.arg1=message.arg1; copy.arg2=id; copy.obj=message.obj;
            SwitchCore.Peer target = owns(service) ? core.target : null;
            int gen = target == null ? 0 : core.generation;
            rec=new CpDefer(service,copy,copy.obj,id,message.arg2,selectionEpoch,gen,target);
            for (int i=cpDeferral[2]; i>0; --i) CP_DEFERS.remove(0);
            CP_DEFERS.add(rec);
        }
        boolean sent=false;
        try { sent=r.enqueue(service,copy,delay); }
        catch(Throwable ignored) { }
        boolean stale;
        synchronized (DanpungPendingSwitch.class) {
            stale=rec.cancelled || (t!=null && !sameQueued(t,message.obj))
                    || WirelessPolicy.decide(519,rec.ticketGen,owns(service)?1:0,core==null?0:core.generation,
                        0,selectionEpoch,rec.selEpoch)!=1;
            if(stale)rec.cancelled=true;
            if(!sent) { CP_DEFERS.remove(rec); cpDeferral[0]=0; }
        }
        if(stale && sent && t!=null)remove(t,copy.obj);
        return sent||stale;
    }

    private static void clearTimerLocked() {
        timeoutOwner=null; timeoutAddr=null;
    }

    private static boolean supersededTimeout(Object handler,Message message) {
        Object token = message.obj;
        if(!(token instanceof String))return false;
        try {
            Object service=rt().handlerOwner(handler);
            synchronized (DanpungPendingSwitch.class) {
                boolean ownerMatch=service!=null&&timeoutOwner!=null&&timeoutOwner.get()==service&&timeoutAddr!=null;
                boolean replaced=(replacedTimeout!=null&&replacedTimeout.get()==token)
                        ||(priorTimeout!=null&&priorTimeout.get()==token);
                WeakReference<Object> seen = TIMERS.get(message);
                return WirelessPolicy.decide(795,WirelessPolicy.bits(ownerMatch,seen!=null && seen.get()==service,
                        seen==timeoutOwner,replaced,timeoutAddr==token))==1;
            }
        } catch(Throwable ignored) { return false; }
    }
    private static final int COPY=1, SPP=2, ORIGINAL=3, STOP=4, TIMEOUT=5;
    private static int role(Message m) {
        return m==null?0:WirelessPolicy.decide(896,0,m.what,m.arg1);
    }

    /** Unknown OEM messages pass through. A proven replaced timeout cannot expire a newer selection. */
    public static boolean beforeMessage(Object handler,Message message) {
        int role=role(message);
        if(role==TIMEOUT)return !supersededTimeout(handler,message);
        if(role<0)return message.what!=0||message.arg1!=SPP_RETRY_MARKER&&message.arg1!=MARKER;
        if(role==0||role==STOP)return true;
        if(role==SPP) {
            handleSppRetry(handler,message);
            return false;
        }
        Ticket t=null;
        try {
            Runtime r=rt();Object service=r.handlerOwner(handler);
            synchronized (DanpungPendingSwitch.class) {
                if(!acceptLocked(service,message))return false;
            }
            if(role==ORIGINAL) {
                if(deferStop(r,service,message,null))return false;
                synchronized (DanpungPendingSwitch.class) {
                    if(owns(service)&&WirelessPolicy.decide(896,1,core.flags,
                            WirelessPolicy.bits(owns(service),core.originalObject==message.obj))==1)
                        core.change(SwitchCore.CONSUME,true);
                }
                return true;
            }
            t=snapshot(service);
            if(t==null)return false;
            int queued=WirelessPolicy.decide(896,2,t.flags,t.object==message.obj?1:0,0,t.generation,message.arg2);
            if(queued<=0)return false;
            int invalid=invalid(t);if(invalid!=0) { cancel(t,invalid,message.obj);return false; }
            if(queued==2) {

                // while its END callback has not reached us, stock f() would connect at once: hold this message once.
                int mask=-1;
                int otherBit=t.other!=null&&t.other.type==2?2:1;
                try { mask=probe().holders(service); } catch(Throwable ignored) { mask=-1; }
                if(WirelessPolicy.decide(850,t.flags,mask,otherBit)==1) { hold(t,message.obj);return false; }
            }
            if(deferStop(r,service,message,t))return false;
            // An earlier proof cannot authorize delivery after the CP stop Binder returned.
            invalid=invalid(t);if(invalid!=0) { cancel(t,invalid,message.obj);return false; }
            long now=r.now();
            synchronized (DanpungPendingSwitch.class) { return sameQueued(t,message.obj)&&core.takeQueued(message.arg2,message.obj,now); }
        } catch(Throwable ignored) {
            if(t!=null)cancel(t,11,message.obj);
            return role!=COPY&&WirelessPolicy.decide(513,message.arg2,cpDeferral[1])!=1;
        }
        finally { if(t!=null)observe(t.service,6); }
    }

    private static void hold(Ticket t,Object object) throws Exception {
        int[] record;boolean wiredEnded=false;long now=-1L;
        if(t.wiredCp)try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
        synchronized (DanpungPendingSwitch.class) {
            if(!sameQueued(t,object))return;
            if(!core.change(SwitchCore.HOLD,true))return;
            if(WirelessPolicy.decide(896,3,core.flags,core.wiredCp?1:0,0,now,0)==1) {
                if(!core.otherEnd(now))return;
                wiredEnded=true;
                core.grantHandover(now,SwitchCore.handover(2));
                if(watch!=null&&watch.target==core.target)watch.ended(now);
            }
            record=traceState(4,-1,2);
        }
        emit(record);
        if(wiredEnded)otherLine(record,3,t.other,0,0);
        Ticket q=snapshot(t.service);
        if(q!=null&&q.target==t.target)queue(q,SwitchCore.handover(t.target.type));
    }
    public static void queued(Object service,Message message) {
        if(message==null)return;
        int role=role(message);
        try {
            // Keep the raw timeout identity even if a native decision is unavailable.
            if(message.what==4) {
                int epoch;Object prior;
                WeakReference<Object> registration = new WeakReference<Object>(service);
                synchronized (DanpungPendingSwitch.class) {
                    epoch=selectionEpoch; prior=timeoutOwner;
                    TIMERS.put(message,registration);
                }
                int u=-1;
                try { u=rt().user(service); } catch(Throwable ignored) { u=-1; }
                synchronized (DanpungPendingSwitch.class) {
                    if(service==null||retired(service)||epoch!=selectionEpoch||prior!=timeoutOwner)return;
                    if(timeoutOwner==null||timeoutOwner.get()!=service) {
                        replacedTimeout=priorTimeout=null;
                    } else if(timeoutAddr!=null&&timeoutAddr!=message.obj) {
                        priorTimeout=replacedTimeout;
                        replacedTimeout=new WeakReference<Object>(timeoutAddr);
                    }
                    timeoutOwner=registration;
                    timeoutAddr=message.obj instanceof String?(String)message.obj:null;
                    if(!timerLocked(ARM,service,timeoutAddr,message.arg1,u,true))timer[0]=0;
                }
                return;
            }
            if(role==STOP) {
                cancelSppRetry(service);
                Ticket t=snapshot(service);if(t!=null)cancel(t,5,null,1,message.what);
                return;
            }
            if(role!=ORIGINAL)return;
            String text=message.obj instanceof String?(String)message.obj:null;
            Ticket t;
            int plan;
            Object removed=null;
            synchronized (DanpungPendingSwitch.class) {
                t=snapshot(service);
                boolean stale=sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget!=null
                        &&(text==null||!messageMatches(sppRetryTarget,text));
                boolean target=t!=null&&t.target!=null;
                int match=WirelessPolicy.bits(target,target&&text!=null&&messageMatches(t.target,text));
                plan=WirelessPolicy.decide(896,4,stale?1:0,match);
                if(plan<=0)return;
                if((plan&3)!=0 && sppOwner!=null&&sppOwner.get()==service)removed=clearSppLocked();
            }
            if(removed!=null)try { rt().remove(service,removed); } catch(Throwable ignored) { }
            if((plan&2)!=0)cancel(t,4,null);
            if((plan&4)!=0)replaceOriginal(t,message.obj);
        } catch(Throwable ignored) { }
        finally { if(role>0)observe(service,6); }
    }

    private static boolean timerLocked(int event,Object service,String address,int type,int user,boolean proof) {
        int facts=WirelessPolicy.bits(timeoutOwner!=null && timeoutOwner.get()==service,
                timeoutAddr!=null && timeoutAddr.equalsIgnoreCase(address),proof,timeoutAddr==null,address==null);
        return WirelessPolicy.evaluate(923,event,facts,type,timer,user,selectionEpoch)==1;
    }
    public static synchronized int timeoutRevision() { return timer[0]; }

    public static boolean allowFinalTimeoutCancel(Object service,String address,int ppType) {
        return finishTimer(service,null,address,ppType,timeoutRevision());
    }
    public static boolean allowConnectedTimeoutCancel(Object service,Object device,int revision) {
        return device!=null && finishTimer(service,device,null,0,revision);
    }
    private static boolean finishTimer(Object service,Object device,String address,int type,int revision) {
        try {
            synchronized (DanpungPendingSwitch.class) {
                if(service==null||timeoutOwner==null||timeoutOwner.get()!=service||timeoutAddr==null)return true;
            }
            Runtime r=rt();
            SwitchCore.Peer peer=device==null?null:r.device(device);
            int user=r.user(service);
            synchronized (DanpungPendingSwitch.class) {
                boolean current=revision==timer[0] && !retired(service);
                if(!timerLocked(device==null?FINAL:CONNECTED,service,peer==null?address:peer.address,
                        peer==null?type:peer.type,user,current && (device==null ||
                        peer!=null && peer.transfer==1 && peer.user==user)))return false;
                clearTimerLocked();
                return true;
            }
        } catch(Throwable ignored) { return false; }
    }

    public static void connectionTimedOut(Object service,String address,int ppType) {
        try {
            synchronized (DanpungPendingSwitch.class) {
                if(timerLocked(EXPIRED,service,address,ppType,-1,true))clearTimerLocked();
                cancelCpDefersLocked(service,address,"");
            }
        } catch(Throwable ignored) { }
        retirePeer(service,address,"",false);
        observe(service,12);
    }
    /** #61: consume the +1s reservation only at confirmed PPManager.connectPP delegation for the matching attempt. */
    public static void connectDelegated(Object service,int ppType,String address,String serial,int transferType) {
        dispatch(service,address,serial,ppType,transferType,false);
        if(transferType==1&&(ppType==1||ppType==2))observe(service,7+ppType);
    }
    private static void revokeWaitLocked(Object service) {
        if(service==null||apWaitOwner!=null&&apWaitOwner.get()==service) {
            apWait=null;apWaitAddr=null;
        }
    }
    /** Bind the OEM AP wait before user() can re-enter us. */
    public static void apWaitSet(Object service,String address,boolean fromBt,boolean popup) {
        int[] ticket;
        synchronized (DanpungPendingSwitch.class) {
            if(service==null||retired(service))return;
            if(address==null||address.length()==0) { revokeWaitLocked(service);return; }
            apWaitOwner=new WeakReference<Object>(service);
            apWaitAddr=address;
            apWait=ticket=new int[]{selectionEpoch,-1,0};
            if(powerStopped)return;
        }
        int user;
        try { user=rt().user(service); } catch(Throwable unavailable) { return; }
        synchronized (DanpungPendingSwitch.class) {
            if(ticket==apWait)WirelessPolicy.evaluate(646,6,user,WirelessPolicy.bits(powerStopped,retired(service)),
                    ticket,selectionEpoch,0);
        }
    }
    /** Only a native grant lets the owner thread continue a tracked wait. */
    public static boolean apReadyConnect(int status, boolean occupied) {
        return WirelessPolicy.decide(35,status,occupied ? 1 : 0)==1;
    }

    public static synchronized boolean apWaitConsume(Object service,String addr,int curUser) {
        if(service==null||addr==null||addr.length()==0||retired(service))return false;
        if(apWaitOwner==null)return WirelessPolicy.decide(836,powerStopped?1:0,curUser)==1;
        if(apWaitOwner.get()!=service||apWait==null||!addr.equalsIgnoreCase(apWaitAddr))return false;
        int[] ticket=apWait;
        revokeWaitLocked(service);
        return WirelessPolicy.evaluate(646,7,curUser,powerStopped?1:0,ticket,selectionEpoch,0)==1;
    }
    public static void disconnected(Object service,int reason) {
        try {
            if(reason==1)noteSwitchActivity(rt().now(),false);
            else { cancelSppRetry(service);cancel(snapshot(service),5,null,2,reason); }
        } catch(Throwable ignored) { }
        observe(service,13);
    }
    public static void targetRemoved(Object service,String address,String serial) {
        try {
            boolean dropped;
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(service,false);dropped=h!=null&&h.removed(address,serial);
                if(owns(service))core.forget(address,serial);
                cancelCpDefersLocked(service,address,serial);
                if(apWaitOwner!=null&&apWaitOwner.get()==service&&apWaitAddr!=null
                        &&address!=null&&apWaitAddr.equalsIgnoreCase(address))revokeWaitLocked(service);
                if(timerLocked(REMOVED,service,address,0,-1,true))clearTimerLocked();
            }
            if(dropped)tableLine(2,-1,-1,-1,-1,-1,-1,0,1);
        } catch(Throwable ignored) { }
        retirePeer(service,address,serial,true);
        observe(service,11);
    }
    private static void retirePeer(Object service,String address,String serial,boolean deleted) {
        cancelSpp(service,address,serial,false);
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&WirelessPolicy.decide(846,WirelessPolicy.bits(t.target.identity(address,serial),
                    t.previous!=null&&t.previous.identity(address,serial),deleted))==1)cancel(t,7,null);
            long now=rt().now();int[] attach=null;
            synchronized (DanpungPendingSwitch.class) {
                if(owns(service)&&watch!=null&&watch.target.identity(address,serial)) {
                    attach=watch.line(AttachWatch.CLOSED,AttachWatch.REMOVED,0,now);
                    watch=null;
                }
            }
            attachLine(attach);
        } catch(Throwable ignored) { }
    }
    public static void reset(Object service) {
        try {
            Ticket t=snapshot(service);
            // That end is the one this tap asked for, or stock is waiting on the target's SPP: the target is still wanted.

            if(t!=null&&WirelessPolicy.decide(837,WirelessPolicy.bits(t.dual,t.has(SwitchCore.ASKED_OTHER),
                    t.has(SwitchCore.END_FIRST),t.notReadyHold,t.has(SwitchCore.SPP_WAIT)))==1)return;
            synchronized (DanpungPendingSwitch.class) { cancelCpDefersLocked(service,null,null); }
            cancel(t,5,null,3,-1);
        } catch(Throwable ignored) { }
        finally { observe(service,10); }
    }
    public static void resetAll(Object service) {
        boolean local=false;
        try {
            synchronized (DanpungPendingSwitch.class) {
                if(service==null)return;
                local=WirelessPolicy.decide(835,WirelessPolicy.bits(retired(service),owner!=null&&owner.get()!=null,
                        owns(service),apWaitOwner!=null&&apWaitOwner.get()==service,
                        tableOwner!=null&&tableOwner.get()==service))==1;
                if(local)nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(timeoutOwner!=null&&timeoutOwner.get()==service) { clearTimerLocked(); }
                revokeWaitLocked(service);
                HolderTable h=tableFor(service,false);if(h!=null)h.clear();
                if(owns(service))core.forget();
            }
        } catch(Throwable ignored) { }
        cancelSppRetry(service);
        try { cancel(snapshot(service),5,null,4,-1); } catch(Throwable ignored) { }
        if(local)attachClose(AttachWatch.GONE);
        observe(service,10);
    }

    public static void sppRequest(Object service,String address,int userType) {
        int epoch;
        synchronized (DanpungPendingSwitch.class) { if(powerStopped)return;epoch=selectionEpoch; }
        try {
            if(address!=null) {
                long at=rt().now();
                synchronized (DanpungPendingSwitch.class) {
                    if(selectionEpoch!=epoch)return;
                    if(watch!=null&&watch.target.identity(address,""))watch.sppRequested(at);
                }
            }
        } catch(Throwable ignored) { }
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&address!=null) {
                long now=t.runtime.now();
                if(t.alive(now)&&!t.has(SwitchCore.SPP_WAIT)&&t.target.user==userType&&t.target.identity(address,"")) {
                    Object token=null;int[] record=null;boolean entered=false;
                    synchronized (DanpungPendingSwitch.class) {
                        if(epoch==selectionEpoch&&same(t)&&!core.has(SwitchCore.SPP_WAIT)) {
                            token=core.queuedObject;
                            if(!core.change(SwitchCore.SPP,true,now,0))return;
                            record=traceState(2,-1,1);entered=true;
                        }
                    }
                    if(entered) { remove(t,token);emit(record); }
                }
            }
        } catch(Throwable ignored) { }
        armSppRetry(service,address,userType,epoch);
        observe(service,7);
    }
    private static void armSppRetry(Object service,String address,int userType,int epoch) {
        try {
            if(service==null||address==null)return;
            Runtime r=rt();long now=r.now();
            SwitchCore.Peer target=null;int gen=0;Object oldToken=null,token;
            synchronized (DanpungPendingSwitch.class) {
                SwitchCore.Peer armed=sppArmedTarget, selected=owns(service)?core.target:null;
                int proof=WirelessPolicy.bits(sppSelfCall==0,selectionEpoch==epoch,!retired(service),
                        armed!=null&&armed.user==userType,sppOwner!=null&&sppOwner.get()==service,
                        armed!=null&&armed.identity(address,""),selected!=null,selected!=null&&selected.type==2,
                        selected!=null&&selected.wirelessPhone(),selected!=null&&selected.user==userType,
                        selected!=null&&selected.identity(address,""),selected!=null&&core.alive(now));
                int source=WirelessPolicy.decide(594,proof,userType,sppGeneration,0,now-sppArmedAt,0);
                if(source==1) { target=armed;gen=sppGeneration;sppArmedTarget=null; }
                else if(source==2) { target=selected;gen=core.generation; }
                else return;
                // Never restart a sealed arm or steal a different phone's Handler message.
                if(gen<=0 || sppOwner!=null && sppOwner.get()==service && sppRetryTarget!=null
                        && sppRetryTarget.same(target) && sppGeneration==gen) return;
                oldToken=sppQueuedObject;
                sppOwner=new WeakReference<Object>(service);
                sppRetryTarget=target;sppStartedAt=now;sppGeneration=gen;
                java.util.Arrays.fill(sppBudget,0);
                token=sppQueuedObject=new String(target.messageText());
            }
            if(oldToken!=null)try { r.remove(service,oldToken); } catch(Throwable ignored) { }
            submitSppRetry(service,r,gen,target,WirelessPolicy.decide(50,0,0,0,0,0,0),token);
        } catch(Throwable ignored) { }
    }
    private static void submitSppRetry(Object service,Runtime r,int gen,SwitchCore.Peer target,int plan,Object token) {
        synchronized (DanpungPendingSwitch.class) {
            if(!sppLiveLocked(service,target,gen)||token==null||sppQueuedObject!=token)return;
        }
        Message msg=Message.obtain();
        msg.what=0;msg.arg1=SPP_RETRY_MARKER;msg.arg2=gen;msg.obj=token;
        boolean sent=false;
        if(plan>=0)try { sent=r.enqueue(service,msg,plan>>>8); } catch(Throwable ignored) { }
        synchronized (DanpungPendingSwitch.class) {
            if(sppLiveLocked(service,target,gen)&&sppQueuedObject==token) {
                if(sent)return;
                clearSppLocked();
            }
        }
        try { r.remove(service,token); } catch(Throwable ignored) { }
    }
    private static boolean sppLiveLocked(Object service,SwitchCore.Peer target,int gen) {
        return sppOwner!=null && sppOwner.get()==service && sppRetryTarget==target && sppGeneration==gen;
    }
    private static void handleSppRetry(Object handler,Message message) {
        try {
            Runtime r=rt(); Object service=r.handlerOwner(handler);
            SwitchCore.Peer target;
            int gen=message.arg2;
            long started;
            synchronized (DanpungPendingSwitch.class) {
                target=sppRetryTarget;
                if(target==null || !sppLiveLocked(service,target,gen) ||
                        message.obj==null || sppQueuedObject!=message.obj) return;
                started=sppStartedAt;
                sppQueuedObject=null;
            }
            if(WirelessPolicy.decide(57,0,0,0,0,r.now()-started,0)!=1) return;
            int action=-1,ownership=2,proof=0;
            try {
                boolean user=r.user(service)==target.user;
                boolean found=user&&target.same(r.lookup(service,target));
                boolean paired=found&&r.paired(service,target);
                int[] rec=paired?r.oemRecord(service,target):null;
                int row=WirelessPolicy.decide(527,rec==null?-1:rec.length,
                        rec!=null&&rec.length>1?rec[1]:-1,rec!=null&&rec.length>0?rec[0]:-1);
                int mask=paired?probe().holders(service):-1;
                if(mask>=0) action=probe().btcmSppAction(service,target.address);
                ownership=WirelessPolicy.decide(526,WirelessPolicy.bits(user,found,paired,row==1),
                        mask,action,target.type);
                if(ownership==3) ownership=corroborate(r,service,target,3,false)?0:2;
                if(ownership==1) {
                    SwitchCore.Peer lookup=r.lookup(service,target), request=r.requested(service);
                    boolean absent=request!=null && request.address.isEmpty() && request.serial.isEmpty();
                    proof=WirelessPolicy.bits(target.same(lookup),absent,target.same(request),
                            r.user(service)==target.user);
                    if (request==null) ownership=2;
                }
            } catch(Throwable uncertain) { ownership=2; }
            long now=r.now();
            int plan;
            Object next;
            synchronized (DanpungPendingSwitch.class) {
                if(!sppLiveLocked(service,target,gen) || powerStopped || retired(service)) return;
                plan=(int)WirelessPolicy.evaluate(595,ownership,action,proof,sppBudget,now,started);
                if(plan<0) { clearSppLocked(); return; }
                if(plan==0) return;
                next=(plan>>>8)>0?new String(target.messageText()):null;
                sppQueuedObject=next;
                if((plan&255)==1) sppSelfCall=1;
            }
            if((plan&255)==1) {
                boolean issued=false;
                try {
                    r.requestSpp(service,target);
                    issued=true;
                } finally {
                    synchronized (DanpungPendingSwitch.class) {
                        sppSelfCall=0;
                        if(!issued && sppLiveLocked(service,target,gen) && sppQueuedObject==next)
                            sppQueuedObject=null;
                    }
                }
            }
            if(next!=null)submitSppRetry(service,r,gen,target,plan,next);
        } catch(Throwable ignored) { }
    }
    private static Object clearSppLocked() {
        Object token=sppQueuedObject;
        sppArmedTarget=null;sppRetryTarget=null;sppQueuedObject=null;java.util.Arrays.fill(sppBudget,0);
        if(sppOwner!=null) { sppOwner.clear();sppOwner=null; }
        return token;
    }
    private static void cancelSppRetry(Object service) {
        cancelSpp(service,null,null,true);
    }
    private static void cancelSpp(Object service,String address,String serial,boolean all) {
        Object token;
        synchronized (DanpungPendingSwitch.class) {
            int facts=WirelessPolicy.bits(service==null,sppOwner!=null&&sppOwner.get()==service,
                    all,sppRetryTarget!=null&&sppRetryTarget.identity(address,serial),
                    sppArmedTarget!=null&&sppArmedTarget.identity(address,serial));
            if(WirelessPolicy.decide(856,facts)!=1)return;
            token=clearSppLocked();
        }
        if(token!=null&&service!=null)try { rt().remove(service,token); } catch(Throwable ignored) { }
    }
    public static void destroyed(Object service) {
        cancelSppRetry(service);
        try {
            Runtime r=rt();Ticket t=null;Object token=null;int[] record;boolean wasOwner;
            synchronized (DanpungPendingSwitch.class) {
                if(service==null)return;
                boolean currentOwner=owns(service);
                wasOwner=currentOwner||tableOwner!=null&&tableOwner.get()==service;
                if(wasOwner)nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(timeoutOwner!=null&&timeoutOwner.get()==service) { clearTimerLocked(); }
                revokeWaitLocked(service);
                if(currentOwner)cpDeferral[0]=0;
                if(retired==null)retired=new ArrayList<WeakReference<Object>>();
                if(!retired(service))retired.add(new WeakReference<Object>(service));
                if(owns(service)){t=new Ticket(service,r,core);token=core.queuedObject;core.cancel();owner.clear();owner=null;core=null;}
                if(tableOwner!=null&&tableOwner.get()==service){tableOwner.clear();tableOwner=null;table=null;}
                record=traceState(6,-1,5);
            }
            if(wasOwner)publish(service,true);
            remove(t,token);emit(record);
            if(t!=null)attachClose(AttachWatch.GONE);
        } catch(Throwable ignored) { }
        finally { detachDevices(service); }
    }
    private static void failed(Ticket t) { try { cancel(t,11,null); } catch(Throwable ignored) { } }
    private static int timeReason(Ticket t,long now) {
        boolean returned=false;
        if (t.dual && t.has(SwitchCore.ENDED_OTHER)) {
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(t.service,false);
                returned=h!=null && h.get(t.other.type)!=null;
            }
        }
        return WirelessPolicy.decide(640,WirelessPolicy.bits(t.alive(now),t.dual,t.has(SwitchCore.ASKED_OTHER),
                t.has(SwitchCore.ENDED_OTHER),returned),0,0,0,now,t.otherAskedAt);
    }

    /** No Android lookup is made under the switch monitor. Observe the active
     * profile last. Bond and CP-stop probes can re-enter the OEM service. */
    private static int invalid(Ticket t) throws Exception {
        Runtime r=t.runtime;
        int expiry=timeReason(t,r.now());
        if (expiry!=0) return expiry;
        Object svc=t.service;
        if (r.user(svc)!=t.target.user) return 7;
        boolean bonded=r.paired(svc,t.target);
        int status=t.dual ? 0 : r.currentStatus(svc);
        boolean active=(status==2||status==3) && t.target.same(r.current(svc));
        // A dual or not-ready handoff can legitimately clear the requested slot.
        boolean requested=t.dual || t.notReadyHold || t.target.same(r.requested(svc));
        boolean found=t.target.same(r.lookup(svc,t.target));
        int result=WirelessPolicy.decide(641,WirelessPolicy.bits(r.user(svc)==t.target.user,requested,
                found,bonded,active),WirelessPolicy.bits(t.dual,t.notReadyHold),status);
        return result==0 ? timeReason(t,r.now()) : result;
    }

    private static void queue(Ticket t,long delay) throws Exception {
        if(WirelessPolicy.decide(849,t.flags,t.target==null?0:1,0,0,delay,0)!=1)return;
        int invalid=invalid(t);if(invalid!=0) { cancel(t,invalid,null);return; }
        Message message=retryMessage(t);
        long now=t.runtime.now();
        Ticket queued;
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||!core.has(SwitchCore.CONFIRMED)||!core.markQueued(message.obj,now))return;
            queued=new Ticket(t.service,t.runtime,core);
        }
        submit(queued,message,delay,null,now,false);
    }
    private static Message retryMessage(Ticket t) {
        Message m=Message.obtain();
        m.what=0;m.arg1=MARKER;m.arg2=t.generation;
        m.obj=new String(t.target.messageText());
        return m;
    }
    private static boolean submit(Ticket queued,Message message,long delay,int[] report,long now,
                                  boolean handover) throws Exception {
        Object token=message.obj;
        boolean sent=false,current;
        try { sent=queued.runtime.enqueue(queued.service,message,delay); }
        finally {
            synchronized (DanpungPendingSwitch.class) { current=sameQueued(queued,token); }
            if(!current)remove(queued,token);
            else if(!sent)cancel(queued,10,token);
        }
        if(!sent||!current)return sent;
        if(handover) { noteSwitchActivity(now,false);emit(report); }
        int[] record=null;
        synchronized (DanpungPendingSwitch.class) { if(sameQueued(queued,token))record=traceState(4,-1,3); }
        if(record!=null)emit(record);
        return true;
    }
    private static boolean messageMatches(SwitchCore.Peer target,String text) {
        String[] parts=text.split(" ");
        return parts.length==1&&target.identity(parts[0],"")||parts.length==2&&target.identity(parts[0],parts[1]);
    }
    /** Capture numeric state at commit; formatting and logging never hold the monitor. */
    private static int[] traceState(int event,int status,int result) {
        if(!stateLogging)return null;
        try { return traceStateRecord(event,status,result); } catch(Throwable ignored) { return null; }
    }
    private static int[] traceStateRecord(int event,int status,int result) {
        synchronized (DanpungPendingSwitch.class) {
            int[] row={sequence,event,core==null?0:core.generation,core==null?0:core.targetType(),
                    core==null?0:core.phase(),status,0,0,0,result};
            if(WirelessPolicy.evaluate(646,8,core==null?0:core.flags,0,row,0,0)<=0)return null;
            sequence=row[0];
            return row;
        }
    }
    private static void trace(int event,int status,int result) { try { emit(traceState(event,status,result)); } catch(Throwable ignored) { } }
    private static void emit(int[] v) { if(v!=null)record(1,v); }
    private static void record(int topic,int... fields) {
        try {
            if(!rt().logEnabled())return;
            String line=WirelessPolicy.line(topic,fields);
            if(line!=null)Log.i(TAG,line);
        } catch(Throwable ignored) { }
    }
    private static Probe probe() {
        synchronized (DanpungPendingSwitch.class) { if(probe==null)probe=new ReflectProbe();return probe; }
    }
    private static synchronized int nextProbe() { return probeSequence=SwitchCore.nextEpoch(probeSequence); }

    /** C4: who reported which peer. */
    private static int connStatus(SwitchCore.Peer peer,int status) {
        try {
            Runtime r=rt();if(!r.logEnabled())return 0;
            int caller=0;
            try { caller=probe().caller(); } catch(Throwable ignored) { }
            int seq=nextProbe();
            record(5,seq,status,peer==null?-1:peer.type,peer==null?-1:peer.transfer,caller);
            record(7,seq,2,deviceNumber(peer),0);
            return seq;
        } catch(Throwable ignored) { return 0; }
    }
     
    private static void connEnd(Object service,int seq,SwitchCore.Peer peer,int status) {
        try {
            Runtime r=rt();
            if(seq<=0||peer==null||status!=0&&status!=1&&status!=4||!peer.wirelessPhone()||!r.logEnabled())return;
            long now=r.now(),asked;HolderTable.Entry entry;int eu=-1;
            try { eu=probe().reason(service); } catch(Throwable ignored) { }
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(service,false);entry=h==null?null:h.get(peer.type);asked=h==null?-1L:h.askedAt(peer.type);
            }
            int held=entry==null?-1:entry.peer.same(peer)?1:0;
            record(2,seq,peer.type,status,held,eu,WirelessPolicy.decide(646,0,0,0,0,asked,now),0,
                    WirelessPolicy.decide(646,0,0,0,0,held==1?entry.since:-1L,now));
        } catch(Throwable ignored) { }
    }
    private static void attachStatus(SwitchCore.Peer peer,int status,long now) {
        int[] line=null;
        try {
            synchronized (DanpungPendingSwitch.class) {
                if(watch==null||peer==null)return;
                int result=watch.status(peer,status,now);
                if(result!=0) { line=watch.line(AttachWatch.CLOSED,result,0,now);watch=null; }
            }
        } catch(Throwable ignored) { }
        attachLine(line);
    }
    private static void attachClose(int result) {
        try {
            long now=rt().now();int[] line=null;
            synchronized (DanpungPendingSwitch.class) { if(watch!=null) { line=watch.line(AttachWatch.CLOSED,result,0,now);watch=null; } }
            attachLine(line);
        } catch(Throwable ignored) { }
    }
    /** connattach: {gen, op, result, why, ms, end, go, spp, s2} from AttachWatch.line(). Integers only. A close also carries
     * {acl, uuid, hfp1, hfp2, rf}: the connbt line right after it, joined by the same seq and gen. */
    private static void attachLine(int[] v) {
        try {
            if(v==null||(v.length!=9&&v.length!=14)||!rt().logEnabled())return;
            int seq=nextProbe(),gen=v[0];
            record(4,seq,gen,v[1],v[2],v[3],v[4],v[5],v[6],v[7],v[8]);
            if(v.length==14)record(3,seq,gen,v[9],v[10],v[11],v[12],v[13]);
        } catch(Throwable ignored) { }
    }
    /** C5: why a selection was or was not tracked, joined to its switchdiag record. */
    private static int connSelect(int[] record,int reason,SwitchCore.Peer target,SwitchCore.Peer previous,int status) {
        try {
            if(!rt().logEnabled())return 0;
            int seq=nextProbe();
            record(6,seq,record==null?0:record[0],reason,target==null?-1:target.type,target==null?-1:target.transfer,
                    previous==null?-1:previous.type,previous==null?-1:previous.transfer,status);
            record(7,seq,1,deviceNumber(target),deviceNumber(previous));
            return seq;
        } catch(Throwable ignored) { return 0; }
    }
    /** C5: the source behind a switchdiag result=5 record. */
    private static void connCancel(int[] record,int cause,int value) {
        try {
            if(!rt().logEnabled())return;
            record(8,nextProbe(),record==null?0:record[0],cause,value);
        } catch(Throwable ignored) { }
    }
    static int deviceNumber(String address) {
        String key=deviceKey(address);if(key==null)return 0;
        synchronized (DEVICE_LOCK) {
            for(int i=0;i<deviceCount;i++)if(key.equals(deviceKeys[i]))return i+1;
            if(deviceCount>=deviceKeys.length)return 9;
            deviceKeys[deviceCount]=key;deviceCount++;return deviceCount;
        }
    }
    private static String deviceKey(String address) {
        String digits=WirelessPolicy.peerKey(address==null ? null : address.trim(),2);
        return digits==null ? null : digits.toUpperCase(java.util.Locale.US);
    }

    private static int deviceNumber(SwitchCore.Peer peer) {
        try { return peer==null?0:deviceNumber(peer.address); } catch(Throwable ignored) { return 0; }
    }

    static void traceMap(int... values) {
        String line=WirelessPolicy.line(39,values);
        if(line!=null)Log.i("DanpungTheme",line);
    }

    private static final Object SWITCH_PROP_LOCK = new Object();
    private static final int[] switchChoice=new int[6];
    private static SwitchPropWorker switchPropThread;
    static final String PROP_SWITCH = "sys.danpung.ppswitch";

    // This Android property describes the latest complete choice, not a queue
    // of connection commands. Never block an OEM callback on property I/O.
    private static final class SwitchPropWorker extends Thread {
        final java.util.concurrent.ArrayBlockingQueue<String> pending =
                new java.util.concurrent.ArrayBlockingQueue<String>(1);
        SwitchPropWorker() { super("danpung-ppswitch"); }

        private boolean publish(String next) {
            try {
                putProperty(PROP_SWITCH, next);
                return next.equals(property(PROP_SWITCH, ""));
            } catch (Throwable unavailable) { return false; }
        }

        @Override public void run() {
            try {
                for (;;) {
                    String next = pending.take();
                    int failures = 0;
                    while (!publish(next)) {
                        int delay=WirelessPolicy.decide(132,failures);
                        if(delay<0)break;
                        String newer=pending.poll(delay,java.util.concurrent.TimeUnit.MILLISECONDS);
                        if (newer != null) { next = newer; failures = 0; }
                        else failures++;
                    }
                    synchronized (SWITCH_PROP_LOCK) {
                        if (powerStopped && pending.isEmpty()) {
                            switchPropThread = null;
                            return;
                        }
                    }
                }
            } catch (InterruptedException shutdown) { }
        }
    }

    private static void enqueueSwitchLocked(String value) {
        SwitchPropWorker writer = switchPropThread;
        if (writer == null || !writer.isAlive()) {
            writer = new SwitchPropWorker();
            writer.setDaemon(true);
            writer.start();
            switchPropThread = writer;
        }
        // Producers are serialized on SWITCH_PROP_LOCK, only the writer consumes.
        writer.pending.poll();
        writer.pending.offer(value);
    }

    /** Sequence and uptime only. The directed choice survives ordinary teardown. */
    private static void clearSwitchActivity() { switchActivity(2,0,0); }
    static void noteSwitchActivity(long nowMs,boolean initOnly) { noteSwitchActivity(nowMs,initOnly,0); }
    private static void noteSwitchActivity(long nowMs,boolean initOnly,int type) {
        switchActivity(initOnly?0:1,type,nowMs);
    }
    private static void switchActivity(int op,int selectedType,long now) {
        try {
            synchronized (SWITCH_PROP_LOCK) {
                if(powerStopped&&op!=2)return;
                long seq=WirelessPolicy.evaluate(63,op,selectedType,0,switchChoice,now,0);
                if(seq<0)return;
                String row=WirelessPolicy.line(34,(int)seq,(int)(now>>>32),(int)now,switchChoice[2],
                        switchChoice[3],switchChoice[4],switchChoice[5]);
                if(row!=null)enqueueSwitchLocked(row);
            }
        } catch(Throwable ignored) { }
    }
    static final String DEVICE_ASK = "kr.danpung.ppdev.NUMBER";
    static final String DEVICE_ASK_PERMISSION = "android.permission.INTERACT_ACROSS_USERS_FULL";
    static final int DEVICE_ANSWER_BASE = 100;
    private static Object deviceReceiver;
    private static Object mapRelay;
    private static WeakReference<Object> deviceReceiverOwner;
    private static boolean registering;
    /** The handler is process-wide. Each service owns its receivers. */
    private static Handler deviceHandler;
    private static void unregister(Object context,Object receiver) {
        if(context==null||receiver==null)return;
        try { ((Context)context).unregisterReceiver((android.content.BroadcastReceiver)receiver); }
        catch(Throwable ignored) { }
    }
    public static void attachDevices(Object owner) {
        if(!(owner instanceof Context))return;
        Handler handler;
        WeakReference<Object> token;
        Object previous,oldAsk=null,oldSteps=null,oldMap=null;
        int need;
        try {
            synchronized (DEVICE_LOCK) {
                if(deviceHandler==null) {
                    android.os.HandlerThread thread=new android.os.HandlerThread("DanpungPPDev");
                    thread.start();deviceHandler=new Handler(thread.getLooper());
                }
                handler=deviceHandler;
            }
            synchronized (DanpungPendingSwitch.class) {
                synchronized (DEVICE_LOCK) {
                    previous=deviceReceiverOwner==null?null:deviceReceiverOwner.get();
                    int have=WirelessPolicy.bits(deviceReceiver!=null,btReceiver!=null,mapRelay!=null);
                    need=WirelessPolicy.decide(899,have,previous==owner?1:0,registering?1:0,retired(owner)?1:0);
                    if(need<=0)return;
                    if((need&8)!=0) {
                        oldAsk=deviceReceiver;oldSteps=btReceiver;oldMap=mapRelay;
                        deviceReceiver=btReceiver=mapRelay=null;
                        deviceReceiverOwner=new WeakReference<Object>(owner);
                    }
                    token=deviceReceiverOwner;
                    registering=true;
                }
            }
        } catch(Throwable unavailable) { return; }
        // Registration can re-enter with a newer service. Publish only the reservations
        // still owned by this exact token, and release stale receivers on their own Context.
        unregister(previous,oldAsk);
        unregister(previous,oldSteps);
        unregister(previous,oldMap);
        synchronized(DEVICE_LOCK) { if(token!=deviceReceiverOwner)return; }
        try { new StateFeed(owner,handler).start(); } catch(Throwable ignored) { }
        DeviceAsk ask=null;
        if((need&1)!=0 && reserved(token))try {
            DeviceAsk next=new DeviceAsk();
            ((Context)owner).registerReceiver(next,new android.content.IntentFilter(DEVICE_ASK),DEVICE_ASK_PERMISSION,handler);
            ask=next;
        } catch(Throwable ignored) { }
        BtSteps steps=(need&2)!=0 && reserved(token)?registerBtSteps((Context)owner):null;
        MapRelay relay=null;
        if((need&4)!=0 && reserved(token))try {
            MapRelay next=new MapRelay();
            ((Context)owner).registerReceiver(next,new android.content.IntentFilter(MapRelay.ACTION),
                    "android.permission.WRITE_SECURE_SETTINGS",handler);
            relay=next;
        } catch(Throwable unavailable) { }
        boolean current;
        synchronized (DEVICE_LOCK) {
            current=deviceReceiverOwner==token;
            if(current) {
                if(ask!=null)deviceReceiver=ask;
                if(steps!=null)btReceiver=steps;
                if(relay!=null)mapRelay=relay;
                registering=false;
            }
        }
        if(!current) {
            unregister(owner,ask);
            unregister(owner,steps);
            unregister(owner,relay);
            return;
        }
        if(steps!=null)try { handler.post(steps); } catch(Throwable ignored) { }
        if(relay!=null && reserved(token))try {
            Intent ready=new Intent("kr.danpung.action.MAP_THEME_READY");
            ready.setPackage("com.mnsoft.navi");
            ready.addFlags(0x40000000);
            ((Context)owner).sendBroadcast(ready);
        } catch(Throwable ignored) { }
        if(previous==null && reserved(token))noteSwitchActivity(0L,true);
    }
    private static boolean reserved(Object token) {
        synchronized(DEVICE_LOCK) { return token==deviceReceiverOwner; }
    }

    /** Only the protected stock-map report can reach this receiver. PP can
     * publish the first and latest fixed numeric snapshots if Navi cannot. */
    private static final class MapRelay extends android.content.BroadcastReceiver {
        static final String ACTION="kr.danpung.action.MAP_THEME";
        static final String KEY="sys.danpung.maptheme";
        static final String FIRST="sys.danpung.mtfirst";
        private static int field(Intent intent,String name) {
            int n=intent.getIntExtra(name,0);
            if(n!=intent.getIntExtra(name,1))throw new IllegalArgumentException();
            return n;
        }
        private static boolean active(int gen) throws Exception {
            return "0".equals(property("sys.danpung.accstop","0"))
                    && Integer.toString(gen).equals(property("sys.danpung.accgen","0"));
        }

        private static String update(int[] input,int slot,String old,int gen,int seq,int mode,long ms) {
            int[] row=new int[100];
            System.arraycopy(input,0,row,0,input.length);
            row[5]=slot;
            row[6]=old.length();
            if(row[6]>row.length-7)return null;
            for(int i=0;i<old.length();i++)row[7+i]=old.charAt(i);
            int n=(int)WirelessPolicy.evaluate(719,gen,seq,mode,row,SystemClock.elapsedRealtime(),ms);
            return n>0 && n<=row.length?new String(row,0,n):null;
        }

        @Override public void onReceive(Context owner,Intent msg) {
            try {
                if(msg==null||!ACTION.equals(msg.getAction()))return;
                synchronized(DEVICE_LOCK) { if(mapRelay!=this)return; }
                int gen=field(msg,"gen"),seq=field(msg,"seq"),mode=field(msg,"mode");
                int[] input={field(msg,"reg"),field(msg,"dim"),field(msg,"illum"),field(msg,"ui"),
                        msg.getIntExtra("firstOnly",0)};
                long ms=((long)field(msg,"hi")<<32)|(field(msg,"lo")&0xffffffffL);
                if(!verifiedPowerSource()||!active(gen))return;
                if(seq==1)try {
                    String first=update(input,1,property(FIRST,""),gen,seq,mode,ms);
                    synchronized(DEVICE_LOCK) { if(mapRelay!=this)return; }
                    if(first!=null && active(gen))putProperty(FIRST,first);
                } catch(Throwable denied) { /* independent of the live slot */ }
                String row=update(input,0,property(KEY,""),gen,seq,mode,ms);
                if(row==null||!active(gen))return;
                synchronized(DEVICE_LOCK) { if(mapRelay!=this)return; }
                int rc=7;
                try {
                    putProperty(KEY,row);
                    if(row.equals(property(KEY,"")))rc=0;
                } catch(Throwable denied) { }
                long now=SystemClock.elapsedRealtime();
                traceMap(gen,seq,mode,(int)(now>>>32),(int)now,(int)(ms>>>32),(int)ms,rc);
            } catch(Throwable ignored) { /* never affect the phone connection */ }
        }
    }
    static final String ACTION_BOND_STATE = "android.bluetooth.device.action.BOND_STATE_CHANGED";
    static final String EXTRA_BOND_STATE = "android.bluetooth.device.extra.BOND_STATE";
    static final String EXTRA_PREVIOUS_BOND_STATE = "android.bluetooth.device.extra.PREVIOUS_BOND_STATE";
    static final int BOND_NONE = 10, BOND_BONDING = 11, BOND_BONDED = 12;
    /** 0.9.7-r5: the phone the user paired just now (BONDING -> BONDED) and when; one at a time, process memory only. */
    private static String freshBondAddr;
    private static long freshBondAt = -1L;
    static final String FRESH_TAKEOVER_LINE = "cp fresh bond ends live aa";
    /** R2 P1-1B: the latest wireless CarPlay status 3 that arrived before its phone's bond broadcast (SwitchCore.parkEarlyCp). */
    private static SwitchCore.Peer earlyCp;
    private static long earlyCpAt = -1L;
    private static WeakReference<Object> earlyCpService;
    private static void clearEarlyCpLocked() { earlyCp=null;earlyCpAt=-1L;earlyCpService=null; }
    /** Only a pairing completed now arms the takeover. An already bonded phone's reconnect never passes BONDING. */
    static void bondChanged(String address,int state,int previous,long now) {
        if(address==null||address.length()==0)return;
        SwitchCore.Peer late=null;Object lateService=null;
        synchronized (DanpungPendingSwitch.class) {
            if(powerStopped)return;
            int action=WirelessPolicy.decide(842,state,previous,WirelessPolicy.bits(address.equalsIgnoreCase(freshBondAddr),
                    SwitchCore.freshLateBond(earlyCp,earlyCpAt,address,now),false,
                    earlyCp!=null&&earlyCp.address.equalsIgnoreCase(address)));
            if(action<=0)return;
            if((action&1)!=0) { freshBondAddr=new String(address);freshBondAt=now; }
            if((action&2)!=0) { late=earlyCp;lateService=earlyCpService==null?null:earlyCpService.get(); }
            if((action&4)!=0) { freshBondAddr=null;freshBondAt=-1L; }
            if((action&10)!=0)clearEarlyCpLocked();
        }
        if(late!=null&&lateService!=null)freshTakeover(lateService,rt(),late,3);
    }
    /** A fresh-bonded CarPlay phone at status 3 ends another phone's live wireless AA once (SwitchCore.freshTakeover). */
    static void freshTakeover(Object service,Runtime r,SwitchCore.Peer cp,int status) {
        try {
            if(cp==null||cp.type!=1)return;
            String addr;long at;int epoch;
            synchronized (DanpungPendingSwitch.class) {
                if(powerStopped)return;
                epoch=selectionEpoch;
                // Any later status of the parked phone replaces it; a new status 3 is judged (or parked) right here.
                if(earlyCp!=null&&earlyCp.address.equalsIgnoreCase(cp.address))clearEarlyCpLocked();
                addr=freshBondAddr;at=freshBondAt;
                if(SwitchCore.parkEarlyCp(cp,status,addr)) {
                    earlyCp=cp;earlyCpAt=r.now();earlyCpService=new WeakReference<Object>(service);
                }
            }
            if(status!=3||addr==null)return;
            Ticket t=snapshot(service);
            int user=r.user(service);
            Live aa=live(service,r,2,user);
            int after=r.user(service);
            long now=r.now();
            boolean switching=t!=null&&t.target!=null&&t.alive(now);
            SwitchCore.Peer aaPeer=aa.entry==null?null:aa.entry.peer;
            int why=SwitchCore.freshTakeover(cp,status,addr,at,now,switching,aaPeer,aa.why,aa.mask,aa.gpm);
            if(why!=0) {
                if(why>=3&&r.logEnabled())Log.i(TAG,FRESH_TAKEOVER_LINE+" skipped why="+why);
                if(SwitchCore.freshArmSpent(why,aa.why))synchronized (DanpungPendingSwitch.class) {
                    if(addr==freshBondAddr) { freshBondAddr=null;freshBondAt=-1L; }
                }
                return;
            }
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(service,false);
                HolderTable.Entry active=h==null?null:h.get(1);
                int proof=WirelessPolicy.bits(addr==freshBondAddr,!retired(service),t==null||same(t),
                        h!=null&&aa.entry!=null&&h.get(2)==aa.entry,
                        h!=null&&aa.entry!=null&&h.mayAsk(2,aa.entry.epoch,now),active!=null&&active.status==3,
                        active!=null&&active.peer.same(cp),!powerStopped);
                if(WirelessPolicy.decide(841,proof,user,after,cp.user,epoch,selectionEpoch)!=1)return;
                h.asked(2,aa.entry.epoch,now);
                freshBondAddr=null;freshBondAt=-1L;
            }
            boolean ended=r.endProtocol(service,aaPeer);
            if(r.logEnabled())Log.i(TAG,FRESH_TAKEOVER_LINE+" ok="+(ended?1:0));
        } catch(Throwable ignored) { }
    }
    static final String ACTION_ACL_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED";
    static final String ACTION_UUID = "android.bluetooth.device.action.UUID";
    static final String ACTION_HFP_STATE = "com.broadcom.bt.hfdevice.profile.action.CONNECTION_STATE_CHANGED";
    static final String ACTION_BTCM_STATE = "com.broadcom.bt.hfdevice.hfbtcm.action.BTCM_CONNECTION_STATE_CHANGED";
    static final String EXTRA_DEVICE = "android.bluetooth.device.extra.DEVICE";
    static final String EXTRA_PROFILE_STATE = "android.bluetooth.profile.extra.STATE";
    /** Bluetooth progress of the tapped phone for connbt, on the same thread and process lifetime as DeviceAsk. */
    private static Object btReceiver;
    private static BtSteps registerBtSteps(Context owner) {
        try {
            android.content.IntentFilter filter=new android.content.IntentFilter(ACTION_ACL_CONNECTED);
            filter.addAction(ACTION_UUID);
            filter.addAction(ACTION_HFP_STATE);
            filter.addAction(ACTION_BTCM_STATE);
            filter.addAction(ACTION_BOND_STATE);
            filter.addAction(ACTION_ACC);
            filter.addAction("android.intent.action.SCREEN_ON");
            BtSteps receiver=new BtSteps();
            owner.registerReceiver(receiver,filter,null,deviceHandler);
            return receiver;
        } catch(Throwable ignored) { return null; }
    }
    /** step 0..4 (AttachWatch.BT_*) for one broadcast, or -1. RFCOMM comes from BTCM's own SPP answer for the target. */
    static int btStep(String action,int hfpState) {
        int event=ACTION_ACL_CONNECTED.equals(action)?1:ACTION_UUID.equals(action)?2:
                ACTION_HFP_STATE.equals(action)?3:ACTION_BTCM_STATE.equals(action)?4:0;
        return WirelessPolicy.decide(518,event,hfpState);
    }

    /** Stamps a step on the live watch when the broadcast names its target (RFCOMM: when BTCM reports the target's SPP). */
    static void btSeen(int step,String address) {
        try {
            if(step<0||step>=AttachWatch.BT_STEPS)return;
            long now=rt().now();String target;AttachWatch expected;
            synchronized (DanpungPendingSwitch.class) {
                if(watch==null||watch.seen(step))return;
                if(step!=AttachWatch.BT_RF) {
                    if(address!=null&&watch.target.identity(address,""))watch.bt(step,now);
                    return;
                }
                expected=watch;target=watch.target.address;
            }
            Object owner;
            synchronized (DEVICE_LOCK) { owner=deviceReceiverOwner==null?null:deviceReceiverOwner.get(); }
            if(owner==null||target==null||target.length()==0||probe().btcmSppAction(owner,target)!=2)return;
            synchronized (DanpungPendingSwitch.class) {
                if(watch!=expected)return;
                watch.bt(AttachWatch.BT_RF,now);
            }
            publish(owner,false);
        } catch(Throwable ignored) { }
    }
    // Sample the OEM cache on a power event. Neither the intent extras nor the display state
    // are proof of vehicle power. Do not register a shutdown responder or schedule alarms.
    static final String ACTION_ACC="com.hkmc.intent.action.ACTION_ACC_STATUS_CHANGED";
    static int accStop(int state) {
        return WirelessPolicy.decide(105,state);
    }
    /** Revoke Danpung's pending work without disconnecting an OEM holder or clearing a stock queue. */
    static void powerBoundary(int stop) {
        if(stop!=0&&stop!=1)return;
        Object service=null,connect=null,sppService=null,spp=null;
        synchronized(DanpungPendingSwitch.class) {
            if(powerStopped==(stop==1))return;
            powerStopped=stop==1;
            if(!powerStopped)return;
            clearSwitchActivity();
            nextSelectionEpochLocked();
            revokeWaitLocked(null);
            cancelCpDefersLocked(null,null,null);
            cpDeferral[0]=supersededCp=supersededLive=0;
            freshBondAddr=null;freshBondAt=-1L;clearEarlyCpLocked();
            watch=null;
            if(core!=null) {
                service=owner==null?null:owner.get();
                connect=core.queuedObject;
                core.cancel();core.forget();
            }
            if(sppOwner!=null)sppService=sppOwner.get();
            spp=clearSppLocked();
        }
        // Each token belongs to one helper message. In particular, null would remove all what=0.
        if(service!=null&&connect!=null)try { rt().remove(service,connect); } catch(Throwable ignored) { }
        if(sppService!=null&&spp!=null)try { rt().remove(sppService,spp); } catch(Throwable ignored) { }
    }
    // PhoneProjection is built independently of the AA/CP helpers. Only sample
    // checked builds with the same MicomPowerService state table. A shared
    // image must identify its active model, and both properties must agree.
    private static boolean verifiedPowerSource() throws Exception {
        String product=property("ro.build.product","");
        String target=property("ro.mobis.targetdir","");
        String onebin=property("ro.mobis.onebindir","");
        String text=product+target+onebin;
        int[] sample=new int[text.length()+2];
        sample[0]=product.length();
        sample[1]=target.length();
        for(int i=0;i<text.length();i++)sample[i+2]=text.charAt(i);
        return WirelessPolicy.evaluate(718,0,0,0,sample,0,0)>0;
    }

    private static final class BtSteps extends android.content.BroadcastReceiver implements Runnable {
        BtSteps() { }
        @Override public void run() {
            try {
                synchronized(DEVICE_LOCK) { if(btReceiver!=this)return; }
                StateFeed feed=stateFeed;
                if(!verifiedPowerSource())return;
                Object binder=Class.forName("android.os.ServiceManager").getMethod("getService",String.class)
                        .invoke(null,"com.hkmc.micom.power");
                if(binder==null)return;
                String api="com.hkmc.power.IMicomPowerService";
                Object service=Class.forName(api+"$Stub").getMethod("asInterface",Class.forName("android.os.IBinder"))
                        .invoke(null,binder);
                Object status=Class.forName(api).getMethod("getPowerStatus").invoke(service);
                if(!(status instanceof Integer))return;
                int state=((Integer)status).intValue(),stop=accStop(state);
                synchronized(DEVICE_LOCK) { if(btReceiver!=this)return; }
                powerBoundary(stop);
                if(feed!=null)try { feed.power(stop); } catch(Throwable ignored) { }
                String key="sys.danpung.accstop",value=Integer.toString(stop);
                boolean same=stop>=0&&value.equals(property(key,""));
                int action=WirelessPolicy.decide(844,state,stop,same?1:0);
                synchronized(DEVICE_LOCK) { if(btReceiver!=this||action<=0)return; }
                if((action&2)!=0) {
                    if((action&4)!=0) {
                        putProperty(key,value);
                        if((action&8)!=0)try {
                            String cycle="sys.danpung.accgen";
                            int last=Integer.parseInt(property(cycle,"0"));
                            int next=SwitchCore.nextEpoch(last);
                            if(next>0) {
                                putProperty(cycle,Integer.toString(next));
                                // The generation is the validity fence even if a property cannot be cleared.
                                int rc=0;
                                for(String slot:new String[]{"sys.danpung.maptheme","sys.danpung.mtfirst","sys.danpung.mtaa","sys.danpung.mtcp"}) {
                                    try {
                                        if(!"".equals(property(slot,"")))putProperty(slot,"");
                                        if(!"".equals(property(slot,"")))rc=7;
                                    } catch(Throwable denied) { rc=7; }
                                }
                                traceMap(next,rc);
                            }
                        } catch(Throwable unavailable) { /* ACC stop still applies. */ }
                    }
                    WirelessPolicy.publish(8,SystemClock.elapsedRealtime(),stop);
                    if((action&8)!=0&&!"".equals(property("sys.danpung.lighttest","")))
                        putProperty("sys.danpung.lighttest","");
                }
                if((action&1)!=0) {
                    long at=SystemClock.elapsedRealtime();
                    String row=WirelessPolicy.line(35,state,(int)(at>>>32),(int)at);
                    if(row!=null)putProperty("sys.danpung.accobs",row);
                }
            } catch(Throwable unavailable) { /* retain the last confirmed state */ }
        }
        @Override public void onReceive(Context context,Intent intent) {
            try {
                if(intent==null)return;
                synchronized(DEVICE_LOCK) { if(btReceiver!=this)return; }
                String action=intent.getAction();
                if(ACTION_ACC.equals(action)||"android.intent.action.SCREEN_ON".equals(action)) {
                    run();
                    return;
                }
                if(ACTION_BOND_STATE.equals(action)) {
                    Object bonded=intent.getParcelableExtra(EXTRA_DEVICE);
                    if(bonded instanceof BluetoothDevice)bondChanged(((BluetoothDevice)bonded).getAddress(),
                            intent.getIntExtra(EXTRA_BOND_STATE,-1),intent.getIntExtra(EXTRA_PREVIOUS_BOND_STATE,-1),rt().now());
                    return;
                }
                int step=btStep(action,ACTION_HFP_STATE.equals(action)?intent.getIntExtra(EXTRA_PROFILE_STATE,-1):-1);
                if(step<0)return;
                Object device=intent.getParcelableExtra(EXTRA_DEVICE);
                btSeen(step,device instanceof BluetoothDevice?((BluetoothDevice)device).getAddress():null);
            } catch(Throwable ignored) { }
        }
    }
    public static void detachDevices(Object owner) {
        stopState(owner);
        Object ask,steps,relay;
        synchronized (DEVICE_LOCK) {
            if(owner==null||deviceReceiverOwner==null||deviceReceiverOwner.get()!=owner)return;
            ask=deviceReceiver;steps=btReceiver;relay=mapRelay;
            deviceReceiver=btReceiver=mapRelay=null;deviceReceiverOwner=null;registering=false;
        }
        unregister(owner,ask);
        unregister(owner,steps);
        unregister(owner,relay);
    }
    /** The result code for one question: 100+n (n 1..9), 0 when logging is off or the address is not whole. */
    static int deviceAnswer(String address) {
        try {
            if(deviceKey(address)==null||!rt().logEnabled())return 0;
            int n=deviceNumber(address);
            return n<1||n>9?0:DEVICE_ANSWER_BASE+n;
        } catch(Throwable ignored) { return 0; }
    }
    private static final class DeviceAsk extends android.content.BroadcastReceiver {
        DeviceAsk() { }
        @Override public void onReceive(Context context,android.content.Intent intent) {
            try {
                synchronized(DEVICE_LOCK) { if(deviceReceiver!=this)return; }
                android.content.BroadcastReceiver self=this;
                if(intent==null||!self.isOrderedBroadcast()||!DEVICE_ASK.equals(intent.getAction()))return;
                self.setResultCode(deviceAnswer(intent.getStringExtra("a")));
            } catch(Throwable ignored) { }
        }
    }
     
    private static void tableLine(int op,int type,int status,int live,int mask,int oem,int gpm,int why,int match) {
        try {
            if(!rt().logEnabled())return;
            record(9,nextProbe(),op,type,status,live,mask,oem,gpm,why,match);
        } catch(Throwable ignored) { }
    }
    private static void otherLine(int[] record,int op,SwitchCore.Peer other,int mask,int why) {
        try {
            if(!rt().logEnabled())return;
            record(10,nextProbe(),record==null?0:record[0],op,other==null?-1:other.type,mask,why);
        } catch(Throwable ignored) { }
    }
    static final String PP = "com.daudio.app.phoneprojection.";
    static final String PP_SERVICE = PP + "wireless.service.WirelessPhoneProjectionService";
    static final String PP_STATUS = PP + "wireless.info.WPPDeviceStatusInfo";
    static final String PP_HANDLER = PP + "wireless.service.l";
    static final String PP_BTCM = PP + "c.b";
    static final int PP_V039 = 39, PP_V040 = 40, PP_AX1_NX4_V040 = 140, PP_CEEV_V039 = 139, PP_CVEV_V040 = 240, PP_NATIVE = 255;
    /**
     * PhoneProjection V039 -> V040 for every stock member read by name: {kind (F field, M method), declaring class,
     * V039 name, NEEV V040 name, declared/return type, AX1/NX4/CEEV V040 name, CEEV V039 name, CVEV V040 name}.
     * The names collide across firmwares (V039 lN is V040 lL while
     * V040 lN is V039 lP; V039 jN is V040 jP while V040 jP is V039 jN; V040 also has an unrelated jO()V), so a layout is
     * decided once and only that firmware's exact name is used, never one name and then the other.
     * Column 8 holds one complete Native binding or eleven untouched markers.
     * Keep column 2 unchanged: it identifies the role even when its name is reused by another reader.
     */
    static final String[][] PP_V040_MEMBERS = {
        {"M", PP_SERVICE, "dg", "dd", "void", "dd", "dd", "dg", "@apReady"},
        {"F", PP_BTCM, "xy", "xz", "com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager", "xx", "xw", "xz", "@btManager"},
        {"F", PP_HANDLER, "Gv", "Gw", PP_SERVICE, "Gw", "Gv", "Gw", "@handlerOwner"},
        {"F", PP_SERVICE, "lN", "lL", "java.util.List", "lL", "lL", "lN", "@devices"},
        {"F", PP_SERVICE, "lO", "lM", PP_HANDLER, "lM", "lM", "lO", "@queue"},
        {"F", PP_SERVICE, "lP", "lN", PP_STATUS, "lN", "lN", "lP", "@current"},
        {"F", PP_SERVICE, "lQ", "lO", PP_STATUS, "lO", "lO", "lQ", "@requested"},
        {"M", PP_STATUS, "iU", "iW", "int", "iW", "iU", "iW", "@mTransferType"},
        {"M", PP_STATUS, "jN", "jP", "int", "jP", "jN", "jP", "@mPPType"},
        {"M", PP_STATUS, "jO", "jQ", "int", "jQ", "jO", "jQ", "@mDeviceStatus"},
        {"M", PP_STATUS, "jP", "jR", "int", "jR", "jP", "jR", "@mReadyStatus"},
    };
    /** Selected from the complete table for this PhoneProjection process. */
    private static volatile int ppLayout, ppObservation;

    // The selector above the transport is authoritative. Audit the result once
    // without invoking a vehicle method or changing its fallback on any error.
    // 1 = unique, 2 = competing tables, 3 = incomplete, 4 = legacy reader binding, 5 = complete Native binding, 0 = no reflection.
    static int ppEvidence(ClassLoader loader, int selected) {
        try {
            int plan=ppPlan(loader);
            return (plan&255)==selected?plan>>>8:0;
        } catch (Throwable unavailable) { return 0; }
    }

    private static void ppReport(int selected, int proof) {
        ppObservation = selected | proof << 8;
        try { WirelessPolicy.publish(10, 0L, ppObservation); }
        catch (Throwable unavailable) { /* diagnostic sink is optional */ }
    }

    private static boolean boundReader(String[] row) {
        return row.length == 9 && row[8].charAt(0) != '@';
    }

    private static String ppMember(String[] row, int column) {
        return boundReader(row) ? row[8] : row[column];
    }

    private static boolean ppMatches(ClassLoader loader, int column) {
        try {
            for (String[] row : PP_V040_MEMBERS) {
                Class<?> owner = Class.forName(row[1], false, loader);
                Class<?> type;
                int modifiers;
                if ("M".equals(row[0])) {
                    Method method = owner.getDeclaredMethod(ppMember(row, column));
                    modifiers = method.getModifiers();
                    if (!java.lang.reflect.Modifier.isPublic(modifiers)) return false;
                    type = method.getReturnType();
                } else {
                    Field field = owner.getDeclaredField(ppMember(row, column));
                    modifiers = field.getModifiers();
                    type = field.getType();
                }
                if (java.lang.reflect.Modifier.isStatic(modifiers)) return false;
                if (!row[4].equals(type.getName())) return false;
            }
        } catch (ClassNotFoundException missing) {
            return false;
        } catch (NoSuchMethodException missing) {
            return false;
        } catch (NoSuchFieldException missing) {
            return false;
        }
        return true;
    }

    private static int ppPlan(ClassLoader loader) throws ClassNotFoundException {
        int bound=0, matches=0;
        for(String[] row:PP_V040_MEMBERS)if(boundReader(row))bound++;
        boolean resume=false;
        if(bound!=0) {
            if(bound==PP_V040_MEMBERS.length&&ppMatches(loader,8))matches=1<<8;
        } else {
            Class<?> service=Class.forName(PP_SERVICE,false,loader);
            try {
                Method m=service.getDeclaredMethod("dg");
                resume=m.getReturnType()==Void.TYPE&&java.lang.reflect.Modifier.isPublic(m.getModifiers())
                        &&!java.lang.reflect.Modifier.isStatic(m.getModifiers());
            } catch(NoSuchMethodException v040) { }
            // Separate probes make all five declarations verifiable in the installed DEX.
            if(ppMatches(loader,2))matches|=1<<2;
            if(ppMatches(loader,3))matches|=1<<3;
            if(ppMatches(loader,5))matches|=1<<5;
            if(ppMatches(loader,6))matches|=1<<6;
            if(ppMatches(loader,7))matches|=1<<7;
        }
        int plan=WirelessPolicy.decide(636,bound,PP_V040_MEMBERS.length,matches,resume?1:0,0,0);
        if(plan<0)throw new ClassNotFoundException("invalid PhoneProjection role table");
        return plan;
    }

    static int ppLayoutOf(ClassLoader loader) throws ClassNotFoundException {
        return ppPlan(loader)&255;
    }

    static int ppLayout(Object context) {
        int layout = ppLayout;
        if (layout != 0) return layout;
        try {
            ClassLoader loader = context == null ? null : context.getClass().getClassLoader();
            if (loader == null) return PP_V039;
            int plan=ppPlan(loader);
            layout=plan&255;
            ppReport(layout,plan>>>8);
        } catch (Throwable notPhoneProjection) {
            ppReport(PP_V039, 0);
            return PP_V039;
        }
        ppLayout = layout;
        return layout;
    }

    /** A stock member's name on this PhoneProjection: the V039 name as written, or its V040 replacement. */
    static String ppName(Object context, String v039) {
        int layout = ppLayout(context);
        int selected=column(layout);
        if(selected<0)throw new IllegalStateException();
        for (String[] row : PP_V040_MEMBERS) if (row[2].equals(v039)) {
            if (boundReader(row) != (layout == PP_NATIVE)) throw new IllegalStateException();
            return ppMember(row, selected);
        }
        throw new IllegalArgumentException();
    }

    // Only immutable descriptors are cached. Each access reads the live
    // Dalvik field. Never cache a service, device, peer or prior field value.
    private static final int BTCM = 1, OWNER = 2, DEVICES = 3, QUEUE = 4, CURRENT = 5, REQUESTED = 6;
    private static final int TRANSFER = 7, TYPE = 8, STATE = 9, READY = 10;
    private static final String[] STATUS_FIELDS = {
        "mTransferType", "mPPType", "mDeviceStatus", "mReadyStatus"
    };
    private static volatile Field[] ppFields;

    private static int column(int layout) {
        return WirelessPolicy.decide(637,layout,ppObservation,0,0,0,0);
    }

    private static Field[] bindFields(Object context) throws Exception {
        int layout = ppLayout(context);
        int selected=column(layout);
        if(selected<0)throw new NoSuchMethodException("unverified PhoneProjection");
        ClassLoader loader = context.getClass().getClassLoader();
        Field[] fields = new Field[PP_V040_MEMBERS.length];
        for (int i = BTCM; i < fields.length; i++) {
            String[] row = PP_V040_MEMBERS[i];
            Class<?> owner = Class.forName(row[1], false, loader);
            String name = i < TRANSFER ? ppMember(row, selected) : STATUS_FIELDS[i - TRANSFER];
            Field f = owner.getDeclaredField(name);
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || !row[4].equals(f.getType().getName()))
                throw new NoSuchFieldException(name);
            f.setAccessible(true);
            fields[i] = f;
        }
        // Concurrent first reads may resolve the same table. Publish only
        // complete tables and never hold a switch lock during class loading.
        ppFields = fields;
        return fields;
    }

    static Field ppField(Object object, int role) throws Exception {
        Field[] fields = ppFields;
        if (fields == null) fields = bindFields(object);
        Field f = fields[role];
        if (object.getClass() != f.getDeclaringClass()) throw new IllegalArgumentException();
        return f;
    }

    static int statusValue(Object info, int role) throws Exception {
        return ppField(info, role).getInt(info);
    }

    static Object member(Object instance, int role) throws Exception {
        return ppField(instance, role).get(instance);
    }

    /** A mismatched status name can name a void reset. Reject it before the first invocation. */
    static int ppInt(Object value, String name) throws Exception {
        Method getter = value.getClass().getDeclaredMethod(name);
        int modifiers = getter.getModifiers();
        if (getter.getReturnType() != Integer.TYPE || !java.lang.reflect.Modifier.isPublic(modifiers)
                || java.lang.reflect.Modifier.isStatic(modifiers)) throw new NoSuchMethodException(name);
        return ((Integer) getter.invoke(value)).intValue();
    }

    private static final class ReflectProbe implements Probe {
        // 타입은 private으로 유지하고 Java 7 대상 빌드의 생성자 접근용 합성 클래스를 피한다.
        ReflectProbe() { }

        private static final String SHARED = "com.daudio.app.phoneprojection.d";
        private boolean held(Object service,String name) throws Exception {
            Method method=Class.forName(SHARED,false,service.getClass().getClassLoader()).getMethod(name);
            return ((Boolean)method.invoke(null)).booleanValue();
        }
        private int readCp(Class<?> api, Object manager) throws Exception {
            Method reader;
            try { reader=api.getMethod("getDiPOConnectStatus"); }
            catch (NoSuchMethodException alternate) { reader=api.getMethod("getCurrentDiPOStat"); }
            return WirelessPolicy.decide(755,((Integer)reader.invoke(manager)).intValue());
        }

        /** #53: Distinguish active(1), inactive(0), and Binder/service failure(-1) via DiPOManager/IDiPOManager.getDiPOConnectStatus() (with getCurrentDiPOStat host fallback). */
        private int cpStatus(Object service) throws Exception {
            ClassLoader loader=service.getClass().getClassLoader();
            if(service instanceof Context) {
                try {
                    Object dm=((Context)service).getSystemService("dipo");
                    if(dm!=null)return readCp(dm.getClass(),dm);
                } catch(NoSuchMethodException ignored) {
                    // Fall through to ServiceManager/IDiPOManager lookup.
                } catch(Throwable binderFailure) {
                    return -1;
                }
            }
            try {
                Class<?> sm=Class.forName("android.os.ServiceManager",true,loader);
                Object binder=sm.getMethod("getService",String.class).invoke(null,"dipo");
                if(binder==null)return -1;
                Class<?> stub=Class.forName("android.dipo.IDiPOManager$Stub",true,loader);
                Object dm=stub.getMethod("asInterface",Class.forName("android.os.IBinder",true,loader)).invoke(null,binder);
                if(dm==null)return -1;
                Class<?> iface=Class.forName("android.dipo.IDiPOManager",true,loader);
                return readCp(iface,dm);
            } catch(ClassNotFoundException | NoSuchMethodException hostFallback) {
                return held(service,"dQ")?1:0;
            } catch(Throwable binderFailure) {
                return -1;
            }
        }
        public int holders(Object service) throws Exception {
            int cp=cpStatus(service);
            if(cp<0)return -1;
            return (cp!=0?1:0)|(held(service,"dT")?2:0)|(held(service,"isMirrorLinkConnected")?4:0)|(held(service,"dU")?8:0);
        }
        public int gpmStatus(Object service) throws Exception { return DanpungExistingAp.gpmValue(service,"getGpmStatus"); }
        public int gpmMode(Object service) throws Exception { return DanpungExistingAp.gpmValue(service,"getGPMConnectedMode"); }
        public int caller() throws Exception {
            return WirelessPolicy.decide(727,Binder.getCallingPid()==android.os.Process.myPid()?1:0,
                    Binder.getCallingUid());
        }
        /** Stock wireless/a/f.eu(), the public static getter the stock status callback itself reads. */
        public int reason(Object service) throws Exception {
            Method method=Class.forName("com.daudio.app.phoneprojection.wireless.a.f",false,service.getClass().getClassLoader()).getMethod("eu");
            return ((Integer)method.invoke(null)).intValue();
        }
        public int btcmSppAction(Object service,String address) throws Exception {
            if(address==null||"".equals(address))return 0;
            Class<?> helper=Class.forName("com.daudio.app.phoneprojection.c.b",false,service.getClass().getClassLoader());
            Object holder=helper.getMethod("gu").invoke(null);
            if(holder==null)throw new IllegalArgumentException();
            Object manager=member(holder, BTCM);
            if(manager==null)throw new IllegalArgumentException();
            Class<?> mc=manager.getClass();
            if(((Boolean)mc.getMethod("IbtcmIsSppConnectedDevice",String.class).invoke(manager,address)).booleanValue())return 2;
            int st=((Integer)mc.getMethod("IbtcmGetCurrentState").invoke(manager)).intValue();
            int plan=WirelessPolicy.decide(757,st);
            if(plan<0)throw new IllegalStateException();
            if(plan==1)return 1;
            if(((Boolean)mc.getMethod("IbtcmIsBusy").invoke(manager)).booleanValue())return 1;
            if(((Integer)mc.getMethod("IbtcmGetSppConnectStatus",String.class).invoke(manager,address)).intValue()==1)return 1;
            Object hfpDev=mc.getMethod("IbtcmGetHfpConnectedDevice").invoke(manager);
            if(hfpDev instanceof BluetoothDevice) {
                String hfpAddr=((BluetoothDevice)hfpDev).getAddress();
                if(hfpAddr!=null&&hfpAddr.equalsIgnoreCase(address))return 3;
            }
            return 0;
        }
        private boolean wirelessCpActive(Object info) throws Exception {
            if(info==null)return false;
            int type=statusValue(info, TYPE);
            int transfer=statusValue(info, TRANSFER);
            int status=statusValue(info, STATE);
            int plan=WirelessPolicy.decide(756,type,transfer,status);
            if(plan<0)throw new IllegalStateException();
            return plan==1;
        }
        public int wiredCp(Object service) throws Exception {
            int cp=cpStatus(service);
            if(cp<=0)return cp;
            if(wirelessCpActive(member(service, CURRENT)))return 0;
            Object raw=member(service, DEVICES);
            if(raw instanceof List) {
                List<?> list=(List<?>)raw;
                synchronized (list) {
                    for(int i=0;i<list.size();i++)if(wirelessCpActive(list.get(i)))return 0;
                }
            }
            return 1;
        }
    }

    private static final class ReflectRuntime implements Runtime {
        // Cache only the platform method. Always read the live setting for each logging decision.
        private volatile long lastDisabled;
        ReflectRuntime() { }

        private static final String SERVICE = "com.daudio.app.phoneprojection.wireless.service.WirelessPhoneProjectionService";
        private static final String STATUS = "com.daudio.app.phoneprojection.wireless.info.WPPDeviceStatusInfo";
        private static final String DEVICE = "android.phoneprojection.WLDeviceInfo";
        public long now() { return SystemClock.elapsedRealtime(); }
        private Object field(Object value, String name) throws Exception {
            Field field = value.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(value);
        }
        private Object call(Object value, String name, Class<?>[] types, Object... args) throws Exception {
            Method method = value.getClass().getDeclaredMethod(name, types); method.setAccessible(true); return method.invoke(value, args);
        }
        private Object stat(Object service, String type, String name, Class<?>[] types, Object... args) throws Exception {
            Class<?> c = Class.forName(type, false, service.getClass().getClassLoader());
            Method method = c.getDeclaredMethod(name, types); method.setAccessible(true); return method.invoke(null, args);
        }
        private void service(Object value) throws Exception {
            if (value == null || !SERVICE.equals(value.getClass().getName())) throw new IllegalArgumentException();
        }
        private String string(Object value, String name) throws Exception { return (String) call(value, name, new Class<?>[0]); }
        public int user(Object value) throws Exception {
            service(value); return ((Integer) stat(value, "com.daudio.app.phoneprojection.d", "ea", new Class<?>[0])).intValue();
        }
        private SwitchCore.Peer statusPeer(Object value, int user) throws Exception {
            if (value == null || !STATUS.equals(value.getClass().getName())) throw new IllegalArgumentException();
            return new SwitchCore.Peer(string(value, "hp"), string(value, "hq"), statusValue(value, TYPE),
                    statusValue(value, TRANSFER), user);
        }
        public SwitchCore.Peer current(Object value) throws Exception { service(value); return statusPeer(member(value, CURRENT), user(value)); }
        public int currentStatus(Object value) throws Exception {
            service(value); return statusValue(member(value, CURRENT), STATE);
        }
        public SwitchCore.Peer requested(Object value) throws Exception { service(value); return statusPeer(member(value, REQUESTED), user(value)); }
        public SwitchCore.Peer device(Object value) throws Exception {
            if (value == null || !DEVICE.equals(value.getClass().getName())) throw new IllegalArgumentException();
            return new SwitchCore.Peer(string(value, "getWLDevBtAddr"), string(value, "getWLDevSerialNum"), ppInt(value, "getWLDType"),
                    ppInt(value, "getWLTransferType"), ppInt(value, "getWLDevUserType"));
        }
        public SwitchCore.Peer lookup(Object value, SwitchCore.Peer target) throws Exception {
            service(value);
            Object result = stat(value, "com.daudio.app.phoneprojection.wireless.a.f", "a",
                    new Class<?>[] { Context.class, String.class, String.class, Integer.TYPE },
                    value, target.address, target.serial, Integer.valueOf(target.user));
            return result == null ? null : device(result);
        }
        public boolean paired(Object value, SwitchCore.Peer target) throws Exception {
            service(value); return ((Boolean) call(value, "j", new Class<?>[] { String.class }, target.address)).booleanValue();
        }
        public Object callbackOwner(Object value) throws Exception { Object result = field(value, "cZ"); service(result); return result; }
        public Object handlerOwner(Object value) throws Exception { Object result = member(value, OWNER); service(result); return result; }
        private Handler handler(Object value) throws Exception { service(value); return (Handler) member(value, QUEUE); }
        public boolean enqueue(Object value, Message message, long delay) throws Exception {
            Handler handler = handler(value); if (handler == null) return false;
            // Direct same-handler send preserves ordinary what=0 cancellation while
            // never deleting a newer unmarked request via the wrapper's ah(0).
            return handler.sendMessageDelayed(message, delay);
        }
        public void remove(Object value, Object token) throws Exception { Handler handler = handler(value); if (handler != null) handler.removeMessages(0, token); }
        public boolean dropTimeout(Object value, String address) throws Exception {
            Handler handler = handler(value);
            // selected() never asks with an empty string (conntable why 15); a null obj would match every what=4.
            if (handler == null || address == null) throw new IllegalArgumentException();
            // Only another phone's or another connect's timer: leave it, and stock with it.
            if (handler.hasMessages(4) && !handler.hasMessages(4, address)) return false;
            handler.removeMessages(4, address);
            if (handler.hasMessages(4)) return false;
            return true;
        }
        public boolean endProtocol(Object value, SwitchCore.Peer peer) throws Exception {
            service(value);
            int epoch;
            synchronized(DanpungPendingSwitch.class) { epoch=selectionEpoch; }
            boolean ready=((Boolean)stat(value,"com.daudio.app.phoneprojection.d","dV",new Class<?>[0])).booleanValue();
            int plan=WirelessPolicy.decide(851,0,ready?1:0,peer.type,peer.transfer);
            if(plan<=0)return false;
            if(plan==2) {
                int[] rec=oemRecord(value,peer);
                int action=WirelessPolicy.decide(851,1,rec==null?-1:rec[0],currentStatus(value));
                if(action<=0)return false;
                SwitchCore.Peer cur=action==2?current(value):null;
                if(WirelessPolicy.decide(851,2,cur==null?0:cur.type,peer.same(cur)?1:0,probe().holders(value))!=1)
                    return false;
            }
            int profile=user(value);
            synchronized(DanpungPendingSwitch.class) {
                int proof=WirelessPolicy.bits(profile==peer.user,!powerStopped,retired(value));
                if(WirelessPolicy.decide(851,3,proof,0,0,epoch,selectionEpoch)!=1)return false;
            }
            call(value, "disconnectPP", new Class<?>[] { Integer.TYPE, String.class, String.class, Integer.TYPE },
                    Integer.valueOf(peer.type), peer.address, peer.serial, Integer.valueOf(peer.transfer));
            return true;
        }
        public void showActiveAa(Object value) throws Exception {
            service(value);
            Context context=(Context)value;
            Intent launch=context.getPackageManager().getLaunchIntentForPackage("com.google.android.projection.sink");
            if(launch==null)throw new IllegalArgumentException();
            context.startActivity(launch);
        }
        public int switchKeep() { return WirelessPolicy.decide(916,0,0,0,0,0,0); }
        public void showActiveCp(Object value) throws Exception {
            service(value);
            Intent intent=new Intent();
            intent.setClassName("com.daudio.app.dipo","com.daudio.app.dipo.ui.DipoActivity");
            intent.addFlags(0x34000000);
            intent.putExtra("CarPlayMode",0);
            intent.putExtra("UVO_URL",(String)null);
            ((Context)value).startActivity(intent);
        }
        public void requestSpp(Object value, SwitchCore.Peer peer) throws Exception {
            service(value);
            call(value, "a", new Class<?>[] { String.class, Integer.TYPE }, peer.address, Integer.valueOf(peer.user));
        }
        public int[] oemRecord(Object value, SwitchCore.Peer peer) throws Exception {
            service(value);
            Object record = call(value, "j", new Class<?>[] { String.class, String.class }, peer.address, peer.serial);
            if (record == null) return null;
            if (!STATUS.equals(record.getClass().getName())) throw new IllegalArgumentException();
            return new int[] { statusValue(record, STATE), statusValue(record, READY) };
        }
        public boolean logEnabled() { return logEnabled(false); }
        boolean logEnabled(boolean immediate) {
            // Only cache OFF. Never extend logging across a user disabling it.
            long now=System.nanoTime(),off=lastDisabled;
            if(WirelessPolicy.decide(843,immediate?1:0,0,0,0,now,off)!=1)return false;
            boolean enabled=WirelessPolicy.decide(916,2)==1;
            lastDisabled=enabled?0:now;
            stateLogging=enabled;
            return enabled;
        }
        public boolean cpStopping() { return WirelessPolicy.decide(916,1)==1; }
    }
}
