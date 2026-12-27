package kr.danpung.usbexisting;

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
    private static int cpStopDefers;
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

    static final class State {
        final int src, seq, event, selection, generation, target, phase, other;
        final int cp, cpStatus, aa, aaStatus, same;
        final boolean confirmed, queued, spp;
        final long nanos;

        // Called with the PP state monitor held. No runtime query, posting or formatting here.
        State(Object service, int source, int revision, int site) {
            src=source; seq=revision; event=site; nanos=System.nanoTime();
            SwitchCore c=owns(service)?core:null;
            selection=c==null?0:selectionEpoch;
            generation=c==null?0:c.generation;
            target=c==null?0:c.targetType();
            phase=c==null?0:c.phase();
            confirmed=c!=null&&c.confirmed;
            queued=c!=null&&c.queued;
            other=c==null?0:c.otherEpoch;
            spp=c!=null&&c.sppWait;
            HolderTable h=tableOwner!=null&&tableOwner.get()==service?table:null;
            HolderTable.Entry p=h==null?null:h.get(1), a=h==null?null:h.get(2);
            cp=h==null?-1:p==null?0:p.epoch;
            cpStatus=h==null?-1:p==null?0:p.status;
            aa=h==null?-1:a==null?0:a.epoch;
            aaStatus=h==null?-1:a==null?0:a.status;
            HolderTable.Entry held=target==1?p:target==2?a:null;
            same=held==null||c==null||c.target==null||held.peer.user!=c.target.user
                    ?-1:held.peer.same(c.target)?1:0;
        }

        String line(int lost) {
            long ms=Math.max(0L,nanos/1000000L);
            return "ppstate v=1 src="+src+" seq="+seq+" lost="+lost+" sec="+(ms/1000L)+" ms="+(ms%1000L)
                    +" ev="+event+" sel="+selection+" gen="+generation+" target="+target+" phase="+phase
                    +" confirmed="+(confirmed?1:0)+" queued="+(queued?1:0)+" other="+other+" spp="+(spp?1:0)
                    +" cp="+cp+" cps="+cpStatus+" aa="+aa+" aas="+aaStatus+" same="+same;
        }
    }

    /** One process-local diagnostic subscriber on PP's existing background handler. Keep the registration
     * snapshot and at most one newer state. Replacing a token makes already posted work harmless. */
    static class StateFeed implements Runnable {
        private final WeakReference<Object> service;
        private final Handler handler;
        private State initial, latest;
        private int source, revision, delivered;
        private boolean posted;
        private volatile boolean paused;

        StateFeed(Object owner, Handler queue) {
            service=new WeakReference<Object>(owner);
            handler=queue;
        }

        void start() {
            refreshLogging(true);
            Object s=service.get();
            synchronized (DanpungPendingSwitch.class) {
                if(s==null||retired(s)||stateFeed==this||revision!=0)return;
                if(stateFeed!=null&&stateFeed.service.get()==s)return;
                stateFeed=this;
                capture(s,0);
                posted=true;
            }
            schedule();
        }

        void power(int stop) {
            synchronized (DanpungPendingSwitch.class) {
                Object s=service.get();
                if(s==null||stateFeed!=this||stop<0||paused==(stop==1))return;
                paused=stop==1;
                initial=latest=null;
                revision=0;
                if(paused)return;
                capture(s,0);
                if(posted)return;
                posted=true;
            }
            schedule();
        }

        private void capture(Object s,int event) {
            if(revision==0||revision==SwitchCore.MAX_GENERATION) {
                source=stateSource=stateSource>=SwitchCore.MAX_GENERATION?1:stateSource+1;
                revision=1;delivered=0;latest=null;
                initial=new State(s,source,revision,0);
            } else latest=new State(s,source,++revision,event);
        }

        boolean post() { return handler.post(this); }
        boolean deliver(State snapshot,int lost) {
            if(!rt().logEnabled()||stateFeed!=this||paused)return false;
            Log.i(TAG,snapshot.line(lost));
            return true;
        }
        private void schedule() {
            try { if(post())return; } catch(Throwable ignored) { }
            // No retry loop. A subsequent event can wake this subscriber.
            synchronized (DanpungPendingSwitch.class) { posted=false; }
        }
        @Override public void run() {
            State snapshot;
            int lost;
            synchronized (DanpungPendingSwitch.class) {
                if(stateFeed!=this||paused||service.get()==null) { posted=false;return; }
                snapshot=initial!=null?initial:latest;
                if(snapshot==null)return;
                if(initial!=null)initial=null;else latest=null;
                lost=snapshot.seq-delivered-1;
            }
            boolean sent=false;
            try { sent=deliver(snapshot,lost); } catch(Throwable ignored) { }
            synchronized (DanpungPendingSwitch.class) {
                if(stateFeed!=this||paused) { posted=false;return; }
                if(sent&&snapshot.src==source)delivered=snapshot.seq;
                posted=initial!=null||latest!=null;
                if(!posted)return;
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
                    if(f!=null&&f.service.get()!=service)return;
                    epoch=selectionEpoch;
                    if(teardown) {
                        if(owner!=null&&owner.get()!=null||tableOwner!=null&&tableOwner.get()!=null)return;
                    } else {
                        if(retired(service)||f!=null&&f.paused)return;
                        HolderTable h=tableFor(service,false);
                        boolean active=owns(service);
                        if(!active&&h==null)return;
                        if(h!=null)flags=(h.get(1)!=null?4:0)|(h.get(2)!=null?8:0);
                        // Take the local Android clock with this choice. A callback delayed
                        // behind a newer publication must not expire or revive its target.
                        if(active&&core.alive(rt().now())) {
                            flags|=core.targetType()|(core.confirmed?16:0)|(core.sppWait?32:0);
                            if(watch!=null&&watch.target==core.target&&watch.btAt[AttachWatch.BT_RF]>=0)flags|=64;
                        }
                    }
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
                if(stateFeed!=f||f.paused)return;
                f.capture(service,event);
                if(f.posted)return;
                f.posted=true;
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
    private static int sppGeneration, sppRetries, sppDeferrals, sppHfpGrace, sppSelfCall;
    private static boolean sppRetryExhausted;
    private static Object sppQueuedObject;

    private static int selectionEpoch;
    private static int cpDeferSeq;
    private static final ArrayList<CpDefer> CP_DEFERS = new ArrayList<CpDefer>();
    private static final int MAX_CP_DEFERS = 8;

    private static WeakReference<Object> timeoutOwner;
    private static Object timeoutObj;
    // Android Message.copyFrom retains obj. Keep only weak identities of the two previous taps.
    private static WeakReference<Object> replacedTimeout, priorTimeout;
    private static String timeoutAddr;
    private static int timeoutUser = -1;
    private static int timeoutSelEpoch;

    private static WeakReference<Object> apWaitOwner;
    private static String apWaitAddr;
    private static boolean apWaitValid;
    private static int apWaitRevision;
    private static int apWaitUser = -1;
    private static int apWaitSelEpoch;

    private static final class CpDefer {
        final WeakReference<Object> service;
        final WeakReference<Message> message;
        final Object obj;
        final int deferId;
        final int origArg2;
        final int selEpoch;
        final int ticketGen;
        final SwitchCore.Peer target;
        boolean cancelled;
        CpDefer(Object svc, Message msg, Object obj, int deferId, int origArg2, int selEpoch, int ticketGen, SwitchCore.Peer target) {
            this.service = new WeakReference<Object>(svc);
            this.message = new WeakReference<Message>(msg);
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

        SwitchCore.Peer target;
        int generation;
        long tapAt, endAt = -1L, goAt = -1L, sppAt = -1L, s2At = -1L;
        final long[] btAt = { -1L, -1L, -1L, -1L, -1L };

        AttachWatch(SwitchCore.Peer target, int generation, long now) { this.target = target; this.generation = generation; tapAt = now; }

        private static int span(long from, long to) {
            if (from < 0 || to < from) return -1;
            long d = to - from; return d > MS_MAX ? MS_MAX : (int) d;
        }
        /** {gen, op, result, why, ms, end, go, spp, s2}, plus {acl, uuid, hfp1, hfp2, rf} on a close; the caller adds the line number. */
        int[] line(int op, int result, int why, long now) {
            if (!stateLogging) return null;
            if (op != CLOSED) {
                return new int[] { generation, op, result, why, span(tapAt, now), span(tapAt, endAt), span(tapAt, goAt), span(tapAt, sppAt),
                        span(tapAt, s2At) };
            }
            return new int[] { generation, op, result, why, span(tapAt, now), span(tapAt, endAt), span(tapAt, goAt), span(tapAt, sppAt),
                    span(tapAt, s2At), span(tapAt, btAt[BT_ACL]), span(tapAt, btAt[BT_UUID]), span(tapAt, btAt[BT_HFP1]),
                    span(tapAt, btAt[BT_HFP2]), span(tapAt, btAt[BT_RF]) };
        }
        /** A Bluetooth step of the target; the first one after the tap counts. */
        void bt(int step, long now) {
            if (step < 0 || step >= BT_STEPS || btAt[step] >= 0 || now < tapAt) return;
            btAt[step] = now;
        }
        boolean old(long now) { return now < tapAt || now - tapAt > MAX_MS; }
        /** The real END of the captured CarPlay holder; the first one counts. */
        void ended(long now) { if (endAt < 0) endAt = now; }
        /** Stock f() passed its busy guard for the target. The first one counts. */
        boolean dispatched(long now) {
            if (goAt >= 0) return false;
            goAt = now; return true;
        }
        void sppRequested(long now) { if (sppAt < 0) sppAt = now; }
         
        int targetStatus(int status, long now) {
            if (status == 3) return ATTACHED;
            if (status == 2) { if (s2At < 0) s2At = now; return 0; }
            return (status == 0 || status == 1 || status == 4) && s2At >= 0 ? ENDED : 0;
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
        final long selectedAt,deadline,otherAskedAt,sppWaitAt,handoverDeadline; final boolean hadSchedule,confirmed,queued,originalPending,dual,otherAsked,otherEnded,sppWait;
        final Object object; final SwitchCore.Peer other; final int otherEpoch;
        final int resumeAaEpoch; final String resumeAaTimer;
        final boolean endFirst,held,wiredCp,notReadyHold;
        Ticket(Object service,Runtime runtime,SwitchCore c) {
            this.service=service;this.runtime=runtime;state=c;generation=c.generation;target=c.target;previous=c.previous;
            selectedAt=c.selectedAt;deadline=c.deadline;hadSchedule=c.hadSchedule;confirmed=c.confirmed;queued=c.queued;object=c.queuedObject;
            originalPending=c.originalPending;dual=c.dual;other=c.other;otherEpoch=c.otherEpoch;otherAsked=c.otherAsked;otherEnded=c.otherEnded;
            otherAskedAt=c.otherAskedAt;sppWait=c.sppWait;sppWaitAt=c.sppWaitAt;handoverDeadline=c.handoverDeadline;
            resumeAaEpoch=c.resumeAaEpoch;resumeAaTimer=c.resumeAaTimer;
            endFirst=c.endFirst;held=c.held;wiredCp=c.wiredCp;notReadyHold=c.notReadyHold;
        }
        boolean alive(long now) { return SwitchCore.alive(target!=null,selectedAt,hadSchedule,deadline,sppWait,sppWaitAt,handoverDeadline,now); }
    }
    /** Call only while holding the local state monitor. */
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
            try { l.mask=bound(probe().holders(service),-1,15); } catch(Throwable ignored) { l.mask=-1; }
            if(l.mask<0) { l.why=3;return l; }
            if((l.mask&(type==1?1:2))==0) {
                boolean dropped;
                synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(service,false);dropped=h!=null&&h.stale(type,l.entry); }
                if(dropped)tableLine(5,type,-1,0,l.mask,-1,-1,4,-1);
                l.why=4;return l;
            }
            int[] record=r.oemRecord(service,l.entry.peer);
            if(record==null) { l.why=5;return l; }
            l.oem=bound(record[0],-1,15);
            if(record[0]!=2&&record[0]!=3) { l.why=6;return l; }
            if(type==2) {
                int status=-1,mode=-1;boolean read=true;
                try { status=probe().gpmStatus(service);mode=probe().gpmMode(service); } catch(Throwable ignored) { read=false; }
                if(read) { l.gpm=bound(status,-1,255);if(status==0||mode!=2) { l.why=7;return l; } }
            }
            l.why=0;
        } catch(Throwable ignored) { l.why=11; }
        return l;
    }
    private static Ticket snapshot(Object service) {
        Runtime r=rt();
        synchronized (DanpungPendingSwitch.class) { return owns(service)?new Ticket(service,r,core):null; }
    }
    /** Call only while holding the local state monitor; performs no external work. */
    private static boolean same(Ticket t) { return t!=null&&owns(t.service)&&core==t.state&&core.generation==t.generation&&core.target==t.target; }
    private static boolean sameQueued(Ticket t,Object object) { return same(t)&&core.queued&&core.queuedObject==object; }
    private static void remove(Ticket t,Object object) {
        if(t!=null&&object!=null)try { t.runtime.remove(t.service,object); } catch(Throwable ignored) { }
    }
    private static int nextSelectionEpochLocked() {
        selectionEpoch = SwitchCore.nextEpoch(selectionEpoch);
        return selectionEpoch;
    }
    private static int nextCpDeferIdLocked() {
        cpDeferSeq = (cpDeferSeq + 1) & 0x0fffffff;
        if (cpDeferSeq == 0) cpDeferSeq = 1;
        return 0x50000000 | cpDeferSeq;
    }
    private static void cancelCpDefersLocked(Object service, String address, String serial) {
        for (int i = CP_DEFERS.size() - 1; i >= 0; i--) {
            CpDefer d = CP_DEFERS.get(i);
            Object svc = d.service.get();
            if (svc == null || (d.deferId == 0 && d.message.get() == null)) { CP_DEFERS.remove(i); continue; }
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
        if (a.length() != 0 && ta.length() != 0 && !a.equalsIgnoreCase(ta)) return false;
        if (s.length() != 0 && ts.length() != 0 && !s.equals(ts)) return false;
        return a.length() != 0 && ta.length() != 0 && a.equalsIgnoreCase(ta)
                || s.length() != 0 && ts.length() != 0 && s.equals(ts);
    }
    private static boolean dropTimeoutTracked(Runtime r, Object service, String address) throws Exception {
        if (!r.dropTimeout(service, address)) return false;
        synchronized (DanpungPendingSwitch.class) {
            if (timeoutOwner != null && timeoutOwner.get() == service
                    && (timeoutAddr == null || address == null || timeoutAddr.equalsIgnoreCase(address))) {
                timeoutOwner = null; timeoutObj = null; timeoutAddr = null; timeoutUser = -1;
            }
        }
        return true;
    }
    private static boolean isSameOther(SwitchCore c, SwitchCore.Peer peer) {
        return c != null && c.other != null && peer != null
                && (c.other.same(peer) || c.wiredCp && peer.type == 1 && peer.transfer == 0);
    }
    private static boolean cancel(Ticket t,int result,Object requiredObject) { return cancel(t,result,requiredObject,0,-1); }
    private static boolean cancel(Ticket t,int result,Object requiredObject,int cause,int value) {
        Object token;int[] record,attach=null;boolean asking;long now=-1L;
        if(t!=null&&t.endFirst)try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||(requiredObject!=null&&!sameQueued(t,requiredObject)))return false;

            asking=core.dual&&core.otherAsked&&!core.otherEnded;
            token=core.queuedObject;core.cancel();
            if(result!=12&&result!=15)cancelCpDefersLocked(t.service,null,null);
            record=traceState(result==12||result==15?5:result==11?8:6,-1,result);

            if(result!=12&&watch!=null&&watch.target==t.target&&watch.goAt<0) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.NO_DISPATCH,result,now);watch=null; }
        }
        remove(t,token);if(cause!=0)connCancel(record,cause,value);emit(record);
        if(result==13)otherLine(record,4,t.other,-1,0);
        else if(asking)otherLine(record,4,t.other,-1,result);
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
            Runtime r=rt();Ticket old=null;int[] record,attach=null;long now=-1L;Object sppToken=null;
            try { now=r.now(); } catch(Throwable ignored) { now=-1L; }
            synchronized (DanpungPendingSwitch.class) {
                if(powerStopped||retired(service))return;
                nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(apWaitOwner!=null&&apWaitOwner.get()==service)apWaitValid=false;
                cpStopDefers=0;
                supersededCp=0;supersededLive=0;
                if(watch!=null) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.SUPERSEDED,0,now);watch=null; }
                if(owner!=null&&owner.get()!=null&&core!=null)old=new Ticket(owner.get(),r,core);
                if(core!=null)core.cancel();
                if(!owns(service)) { owner=service==null?null:new WeakReference<Object>(service);core=service==null?null:new SwitchCore();if(core!=null)core.cancel(); }

                // CarPlay slot phone to end (a(lP, 1)). A re-tap of that CP phone keeps the stock path: stock may be ending
                // the session, and stock's own lQ must name the phone that comes back. An unreadable clock counts as inside.
                if(core!=null&&old!=null&&old.target!=null&&old.previous!=null&&old.previous.type==1
                        &&(now<0||old.alive(now)))supersededCp=core.generation;
                if(core!=null&&old!=null&&old.target!=null&&(now<0||old.alive(now)))supersededLive=core.generation;
                if(sppOwner!=null&&sppOwner.get()==service)sppToken=clearSppLocked();
                record=traceState(6,-1,4);
            }
            if(sppToken!=null)try { r.remove(service,sppToken); } catch(Throwable ignored) { }
            noteSwitchActivity(now,false);
            if(old!=null)remove(old,old.object);emit(record);
            if(old!=null&&old.target!=null&&old.dual&&old.otherAsked&&!old.otherEnded)otherLine(record,4,old.other,-1,4);
            attachLine(attach);
        } catch(Throwable ignored) { }
        observe(service,1);
    }
     
    /** Stock carries this pick out: it may store the phone as requested and end the live session. */
    private static void handed(Object service) {
        long at=Long.MAX_VALUE; // unreadable clock: no session counts as newer
        try { at=rt().now(); } catch(Throwable ignored) { }
        synchronized (DanpungPendingSwitch.class) { if(owns(service))core.handedAt=at; }
    }
    public static boolean selected(Object service,Object device,String address) {
        if(powerStopped) { handed(service);return false; }
        Ticket t=null;boolean skip=false,committed=false;
        try {
            t=snapshot(service);if(t==null)return false;
            Runtime r=t.runtime;SwitchCore.Peer target=r.device(device),previous=r.current(service);
            int user=r.user(service),status=r.currentStatus(service);long now=r.now();boolean tracked=false;int[] record;
            String selAddr=address!=null&&address.length()!=0?address:(target!=null&&target.address.length()!=0?target.address:null);
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return false;
                if(timeoutOwner!=null&&timeoutOwner.get()==service
                        &&timeoutAddr!=null&&selAddr!=null&&timeoutAddr.equalsIgnoreCase(selAddr)
                        &&(timeoutUser<0||timeoutUser==user)) {
                    timeoutSelEpoch=selectionEpoch;
                }
            }
            if(!WirelessPolicy.available())return false;
            boolean users=target!=null&&target.user==user&&previous!=null&&previous.user==user;
            int reason=target==null?1:previous==null?2:users?SwitchCore.reason(target,previous,status,now):3;
            Live other=null,self=null;int otherType=target!=null&&(target.type==1||target.type==2)?3-target.type:0,selfWhy=-1;
            if(users&&otherType!=0&&reason==13) {
                
                other=live(service,r,otherType,user);if(other.why==0)reason=17;
            } else if(users&&otherType!=0&&reason==8&&previous.type==0&&target.wirelessPhone()) {

                boolean targetHeld,cpHeld,aaHeld;
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(service,false);
                    targetHeld=h!=null&&h.get(target.type)!=null;cpHeld=h!=null&&h.get(1)!=null;aaHeld=h!=null&&h.get(2)!=null;
                }
                if(!targetHeld) {
                    other=live(service,r,otherType,user);
                    if(other.why==0) { if(otherType==2)reason=18;else if(other.mask==1)reason=20;else other.why=13; }
                    else if(target.type==2&&!cpHeld) {
                        int mask=-1,wcp=0;
                        try { mask=probe().holders(service);wcp=probe().wiredCp(service); } catch(Throwable ignored) { mask=-1;wcp=0; }
                        if(mask==1&&wcp==1) { reason=24;other=null; }
                    }
                } else if(target.type==2&&!cpHeld) {

                    // sole live (mask==2). Re-tapping that sole live AA drops the 65 s timer and opens the AA screen.
                    Live sole=live(service,r,2,user);boolean flight;int lq=-1;
                    synchronized (DanpungPendingSwitch.class) {
                        HolderTable h=tableFor(service,false);
                        flight=supersededLive!=0&&supersededLive==t.generation||h==null||!h.mayAsk(2,now);
                    }
                    try {
                        SwitchCore.Peer q=r.requested(service);
                        lq=q==null?-1:"".equals(q.address)&&"".equals(q.serial)||q.same(target)?0:1;
                    } catch(Throwable ignored) { lq=-1; }
                    int soleWhy=selfWhy(sole,target,flight,lq,address);
                    if(soleWhy==0) {
                        try { if(dropTimeoutTracked(r,t.service,address)) { skip=true;committed=true;reason=21; } else soleWhy=10; }
                        catch(Throwable ignored) { soleWhy=15; }
                    }
                    tableLine(4,2,-1,soleWhy==0?1:0,sole.mask,sole.oem,sole.gpm,soleWhy,-1);
                } else if(target.type==1&&!aaHeld) {
                    // Symmetric sole live CP with empty slot (mask==1, #59): drop 65 s timer and open CP screen with 0 self-termination.
                    Live sole=live(service,r,1,user);boolean flight;int lq=-1;
                    synchronized (DanpungPendingSwitch.class) {
                        HolderTable h=tableFor(service,false);
                        flight=supersededCp!=0&&supersededCp==t.generation||supersededLive!=0&&supersededLive==t.generation||h==null||!h.mayAsk(1,now);
                    }
                    try {
                        SwitchCore.Peer q=r.requested(service);
                        lq=q==null?-1:"".equals(q.address)&&"".equals(q.serial)||q.same(target)?0:1;
                    } catch(Throwable ignored) { lq=-1; }
                    int soleWhy=selfWhy(sole,target,flight,lq,address);
                    if(soleWhy==0) {
                        try { if(dropTimeoutTracked(r,t.service,address)) { skip=true;committed=true;reason=25; } else soleWhy=10; }
                        catch(Throwable ignored) { soleWhy=15; }
                    }
                    tableLine(4,1,-1,soleWhy==0?1:0,sole.mask,sole.oem,sole.gpm,soleWhy,-1);
                }
            } else if(users&&target.type==2&&target.wirelessPhone()&&reason==9&&previous.type==1&&previous.transfer==0&&(status==2||status==3)) {
                boolean anyHeld;
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(service,false);
                    anyHeld=h!=null&&(h.get(1)!=null||h.get(2)!=null);
                }
                if(!anyHeld) {
                    int mask=-1,wcp=0;
                    try { mask=probe().holders(service);wcp=probe().wiredCp(service); } catch(Throwable ignored) { mask=-1;wcp=0; }
                    if(mask==1&&wcp==1)reason=24;
                }
            }
            if(users&&reason==13&&(target.type==1||target.type==2)&&status==3) {

                self=live(service,r,target.type,user);boolean superseded,later;int lq=-1;
                synchronized (DanpungPendingSwitch.class) {
                    later=same(t)&&self.entry!=null&&core.outdatedRequest(self.entry.since);
                    HolderTable h=tableFor(service,false);
                    if(target.type==1) {
                        superseded=supersededCp!=0&&supersededCp==t.generation;
                    } else {
                        superseded=supersededLive!=0&&supersededLive==t.generation||h==null||!h.mayAsk(2,now);
                    }
                }
                // Stock lQ (the phone stock connects after the next END) must be empty or this phone: an earlier tap, tracked
                // or not, may have asked stock for another phone and ended this session already. A session that began after
                // that tap was not ended for it: the switch failed and stock left its lQ behind.
                try { SwitchCore.Peer q=r.requested(service);lq=q==null?-1:"".equals(q.address)&&"".equals(q.serial)||q.same(target)||later?0:1; } catch(Throwable ignored) { lq=-1; }
                if(target.type==1) {
                    selfWhy=selfWhy(self,target,superseded,lq,address);
                } else {
                    selfWhy=selfWhy(self,target,superseded,lq,address);
                }
            }
            
            // two live projections. Every read is done here, before the point of no return (the timer removal below).
            int keep=-2,dualWhy=-1;Live own=null,mate=null;
            if(users&&(reason==0||reason==17)&&status==3&&otherType!=0) {
                try { keep=r.switchKeep(); } catch(Throwable ignored) { keep=-1; }
                if(keep==1||keep==0&&target.type==2) {
                    own=live(service,r,target.type,user);mate=other!=null?other:live(service,r,otherType,user);
                    boolean flight;int lq=-1;
                    synchronized (DanpungPendingSwitch.class) {
                        HolderTable h=tableFor(service,false);
                        
                        // asynchronously (reason 23) and AA is shown at once; repeated AA taps inside OTHER_END_MS
                        // still skip stock g() and ask no second end (op 5). Only a keep-mode CP tap rejects a live CP end.
                        flight=supersededLive!=0&&supersededLive==t.generation||h==null||!h.mayAsk(2,now)||keep==1&&target.type==1&&!h.mayAsk(1,now);
                    }
                    try {
                        SwitchCore.Peer q=r.requested(service);
                        lq=q==null?-1:"".equals(q.address)&&"".equals(q.serial)||own.entry!=null&&q.same(own.entry.peer)
                                ||mate.entry!=null&&q.same(mate.entry.peer)?0:1;
                    } catch(Throwable ignored) { lq=-1; }
                    dualWhy=dualWhy(own,mate,target,previous,flight,lq,address);
                }
            }
            boolean empty=false;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return false;
                if(users) {
                    core.remember(target,previous,now);
                    if(reason==18||reason==20) {
                        tracked=empty=core.selectEmpty(target,previous,other.entry.peer,other.entry.epoch,now);
                        if(tracked&&(reason==20||(reason==18&&other!=null&&other.mask==2&&other.gpm==6))) {
                            core.change(SwitchCore.FIRST,true);watch=new AttachWatch(target,core.generation,now);
                        }
                    }
                    else if(reason==24) {
                        SwitchCore.Peer wiredPeer=new SwitchCore.Peer("",WIRED_CP_SERIAL,1,0,user);
                        tracked=empty=core.selectWiredCp(target,previous,wiredPeer,now);
                        if(tracked)watch=new AttachWatch(target,core.generation,now);
                    }
                    else if(reason==17)tracked=core.selectDual(target,previous,status,other.entry.peer,other.entry.epoch,now);
                    else tracked=core.select(target,previous,status,now);
                    if(tracked&&reason==0&&target.type==2&&previous.type==1&&target.address.equalsIgnoreCase(address)) {
                        HolderTable h=tableFor(service,false);
                        HolderTable.Entry aa=h==null?null:h.get(2);
                        if(aa!=null&&aa.status==3&&aa.peer.same(target)) {
                            core.resumeAaEpoch=aa.epoch;core.resumeAaTimer=address;
                        }
                    }
                }
                record=traceState(1,status,tracked?1:9);
            }
            if(selfWhy==0&&!tracked) {
                // The tap path armed stock's 65 s connection timer (c(), what=4) with this very string; on a live slot phone
                // it would later clear lP (dn()). Remove only that message; a failure keeps the stock path.
                // A what=4 that is still there after ours is another stock connect's timer: keep the stock path for it.
                try {
                    if(dropTimeoutTracked(r,t.service,address)) {
                        skip=true;committed=true;reason=target.type==2?21:19;
                    } else selfWhy=10;
                } catch(Throwable ignored) { selfWhy=15; }
            }
            if(dualWhy==0) {

                // g(): that would run without its 65 s timer.
                try {
                    if(dropTimeoutTracked(r,t.service,address)) { skip=true;committed=true;reason=target.type==2?23:22; } else dualWhy=10;
                } catch(Throwable ignored) { dualWhy=15; }
            }
            if(self!=null)tableLine(4,target.type,-1,self.why==0?1:0,self.mask,self.oem,self.gpm,selfWhy,-1);
            if(own!=null)tableLine(4,target.type,-1,dualWhy==0?1:0,own.mask,own.oem,own.gpm,dualWhy,-1);
            if(other!=null)tableLine(4,otherType,-1,other.why==0?1:0,other.mask,other.oem,other.gpm,other.why,-1);
            else if(mate!=null)tableLine(4,otherType,-1,mate.why==0?1:0,mate.mask,mate.oem,mate.gpm,mate.why,-1);
            noteSwitchActivity(now,false,target == null ? 0 : target.type);
            connSelect(record,reason,target,previous,status);emit(record);
            
            // right after stock g() returns (same thread), and the busy pass of stock f() ends the CarPlay holder.
            if(empty) { Ticket q=snapshot(service);if(q!=null&&q.generation==t.generation&&q.target==target)queue(q,q.endFirst||reason==24?0L:SwitchCore.delay(0,0,0)); }
            if(committed)finishLive(service,r,target,mate,reason,now);
        } catch(Throwable ignored) {
            noteSwitchActivity(-1L,false);
            if(!committed) { skip=false;connSelect(null,16,null,null,-1);if(t!=null)failed(t); }
        } finally { if(!skip)handed(service);observe(service,2); }
        return skip;
    }
     
    static int dualWhy(Live own,Live mate,SwitchCore.Peer target,SwitchCore.Peer slot,boolean flight,int lq,String address) {
        if(own==null||mate==null||target==null||slot==null)return 11;
        return foreground(own,mate,target,slot,flight,lq,address);
    }

    private static int foreground(Live own,Live mate,SwitchCore.Peer target,SwitchCore.Peer slot,
                                  boolean flight,int lq,String address) {
        if(own==null||target==null)return 11;
        HolderTable.Entry current=own.entry, other=mate==null?null:mate.entry;
        int facts=(current!=null&&current.peer.same(target)?1:0)
                |(current!=null&&current.status==3&&own.oem==3?2:0)
                |(target.type!=2||own.gpm==6?4:0)
                |(other!=null&&mate.why==0&&other.status==3&&mate.oem==3
                  &&(other.peer.type!=2||mate.gpm==6)&&other.peer.type!=target.type?8:0)
                |((mate==null?own.mask==target.type:own.mask==3&&mate.mask==3)?16:0)
                |(slot!=null&&(current!=null&&slot.same(current.peer)||other!=null&&slot.same(other.peer))?32:0)
                |(flight?64:0)|(address!=null&&address.length()!=0?128:0);
        int verdict=WirelessPolicy.decide(40,facts,own.why,lq,mate!=null?1:0,0,0);
        return verdict<0?11:verdict;
    }

    private static void finishLive(Object service,Runtime r,SwitchCore.Peer target,Live mate,int reason,long now) {
        int result=11;
        try {
            if(reason==23) {
                boolean ask;int[] asked=null;
                int askEpoch=mate.entry.epoch;
                long prevAt=-1L;int prevEp=0;
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(service,false);
                    HolderTable.Entry cur=h==null?null:h.get(1);
                    ask=h!=null&&cur!=null&&cur.status>=2&&cur.peer.same(mate.entry.peer)&&cur.epoch==askEpoch
                            &&h.mayAsk(1,askEpoch,now);
                    if(ask) {
                        prevAt=h.askedAt(1);prevEp=h.askedEpoch(1);
                        h.asked(1,askEpoch,now);asked=traceState(4,-1,1);
                    }
                }
                otherLine(asked,ask?1:5,mate.entry.peer,mate.mask,0);
                if(ask) {
                    emit(asked);boolean issued=false,threw=false;
                    try { issued=r.endProtocol(service,mate.entry.peer); } catch(Throwable ignored) { threw=true;issued=false; }
                    if(!issued) {
                        if(!threw) {
                            synchronized (DanpungPendingSwitch.class) {
                                HolderTable h=tableFor(service,false);
                                if(h!=null)h.rollbackAsked(1,now,askEpoch,prevAt,prevEp);
                            }
                        }
                        otherLine(asked,2,mate.entry.peer,-1,12);
                    }
                }
            }
            if(reason==22||reason==19||reason==25)r.showActiveCp(service);else r.showActiveAa(service);
            result=15;
        } catch(Throwable ignored) { result=11; }
        try {
            Ticket q=snapshot(service);
            if(q!=null&&q.target!=null&&q.target==target)cancel(q,result,null);else trace(result==15?5:8,-1,result);
        } catch(Throwable ignored) { }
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
            SwitchCore.Peer ended=r.device(device),requested=r.requested(service);int user=r.user(service);long now=r.now();
            boolean matched=message.obj instanceof String&&messageMatches(t.target,(String)message.obj)&&user==t.target.user
                    &&endEvidence(t,ended,now);
            int[] record;
            boolean confirmedSwitch;Object replaced=null;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;boolean confirmed=matched&&core.confirmScheduled(ended,status,requested,now);
                confirmedSwitch=confirmed;
                if(confirmed){
                    replaced=core.queuedObject;
                    if(!core.change(SwitchCore.ORIGINAL,true))return;
                    core.originalObject=message.obj;
                    if(core.previous!=null&&core.previous.type==1&&core.target.type==2)core.grantHandover(now,SwitchCore.handover(2));
                }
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
            int user=r.user(service);long now=r.now();
            if(user!=t.target.user||!t.target.same(r.lookup(service,t.target))||!r.paired(service,t.target)||!endEvidence(t,ended,now))return false;
            Message message=Message.obtain();message.what=0;message.arg1=MARKER;message.arg2=t.generation;
            message.obj=new String(t.target.messageText());
            Ticket queued=null;int[] record=null;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t)||!core.confirmScheduled(ended,status,requested,now)||!core.markQueued(message.obj,now))return false;
                core.notReadyHold=true;
                core.grantHandover(now,SwitchCore.handover(2));
                if(watch==null||watch.target!=core.target)watch=new AttachWatch(core.target,core.generation,core.selectedAt);
                watch.ended(now);
                queued=new Ticket(service,r,core);
                record=traceState(2,status,1);
            }
            boolean sent=false;
            try { sent=r.enqueue(service,message,SwitchCore.handover(2)); }
            finally {
                boolean current;
                synchronized (DanpungPendingSwitch.class) { current=sameQueued(queued,message.obj); }
                if(!current)remove(queued,message.obj);
                else if(!sent)cancel(queued,10,message.obj);
            }
            if(!sent)return false;
            noteSwitchActivity(now,false);
            emit(record);
            int[] qRec=null;
            synchronized (DanpungPendingSwitch.class) { if(sameQueued(queued,message.obj))qRec=traceState(4,-1,3); }
            if(qRec!=null)emit(qRec);
            return true;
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
            boolean gpm=peer.type!=2||((status==2||status==3||status==5)
                    &&probe().gpmMode(service)==2&&probe().gpmStatus(service)>0);
            boolean requested=status==5&&peer.same(r.requested(service));
            boolean spp=requested&&probe().btcmSppAction(service,peer.address)==2;
            int facts=(peer.same(slot)?1:0)|((mask&peer.type)!=0?2:0)|(gpm?4:0)|(row[1]==1?8:0)
                    |(requested?16:0)|(spp?32:0)
                    |(entry&&(slot.type!=peer.type||slotStatus!=2&&slotStatus!=3||peer.same(slot))?64:0);
            return WirelessPolicy.decide(53,status,facts,row[0],slotStatus,0,0)==1;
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
                if(spp&&(status==2||status==3))sppToken=clearSppLocked();
                if(status==3&&peer.address.length()!=0&&timeoutOwner!=null&&timeoutOwner.get()==service
                        &&timeoutAddr!=null&&timeoutAddr.equalsIgnoreCase(peer.address)) {
                    timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1;
                }
                if(owns(service)&&core.target!=null)t=new Ticket(service,r,core);
            }
            if(sppToken!=null)try { r.remove(service,sppToken); } catch(Throwable ignored) { }
            if(stateLogging&&op!=HolderTable.NONE)tableLine(op,type(peer),status,-1,-1,-1,-1,0,op==HolderTable.MISMATCH?0:1);
            freshTakeover(service,r,peer,status);
            attachStatus(peer,status,now);
            if(t==null) { trace(7,status,2);return; }
            int user=r.user(service);now=r.now();
            if(!t.alive(now)||user!=t.target.user) { cancel(t,6,null);return; }
            int reason=0;Object token=null,stale=null;int[] record,attach=null;boolean otherEnd=false,retime=false,wiredReactivated=false;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;

                int action=core.transition(peer,status,isSameOther(core,peer));
                if(action<0)return;
                if(action==3) {
                    if(core.endFirst)stale=core.queuedObject;
                    if(!core.otherEnd(now))return;
                    otherEnd=true;
                    if(core.endFirst) {
                        core.grantHandover(now,SwitchCore.handover(core.target.type));
                        // The connect is timed from this END: whatever marked message is pending is withdrawn first.
                        retime=true;
                        if(watch!=null&&watch.target==core.target)watch.ended(now);
                    }
                }
                if(action==4) {
                    stale=core.queued?core.queuedObject:null;
                    core.reactivateOther();
                    wiredReactivated=core.wiredCp;
                    if(watch!=null&&watch.target==core.target)watch.endAt=-1L;
                } else if(action==5) {
                    core.advance();
                } else if(action==7||action==8) {
                    reason=action;token=core.queuedObject;core.cancel();
                    if(reason==7&&watch!=null&&watch.target==t.target&&watch.goAt<0) {
                        attach=watch.line(AttachWatch.CLOSED,AttachWatch.NO_DISPATCH,reason,now);
                        watch=null;
                    }
                }
                record=traceState(reason==0?7:6,status,reason==0?1:reason);
            }
            if(reason!=0)remove(t,token);if(stale!=null)remove(t,stale);emit(record);attachLine(attach);
            if(otherEnd) {
                otherLine(record,3,t.other,-1,0);

                Ticket q=snapshot(service);
                if(q!=null&&q.generation==t.generation&&q.target==t.target)queue(q,retime?(SwitchCore.handover(t.target.type)):SwitchCore.delay(0,0,0));
            } else if(wiredReactivated) {
                Ticket q=snapshot(service);
                if(q!=null&&q.generation==t.generation&&q.target==t.target)queue(q,SwitchCore.delay(0,0,0));
            }
        } catch(Throwable ignored) { /* A callback without a token cannot revoke a selection on read failure. */ }
        finally { observe(service,4); }
    }
    public static void busy(Object service,String address,String serial) {
        Ticket t=null;
        try {
            t=snapshot(service);if(t==null)return;
            long now=t.runtime.now();
            if(!t.alive(now)||!t.hadSchedule||!t.confirmed||!t.target.identity(address,serial)) { trace(3,-1,2);return; }
            int[] record;
            synchronized (DanpungPendingSwitch.class) { if(!same(t))return;record=traceState(3,-1,1); }
            emit(record);if(resumeActiveAa(t))return;endOther(t);
            if(!t.endFirst) { queue(t);return; }

            // does (the next pass may ask); after the END stock was still busy, so the plain retry goes on.
            Ticket q=snapshot(service);
            if(q==null||q.target!=t.target)return;
            long delay=SwitchCore.delay(0,0,0);
            if(q.otherAsked&&!q.otherEnded&&!q.wiredCp) {
                delay=SwitchCore.delay(4,0,q.runtime.now()-q.otherAskedAt);
            }
            queue(q,delay);
        } catch(Throwable ignored) { if(t!=null)failed(t); }
        finally { observe(service,5); }
    }
    /** CP already ended. If the selected AA was projecting throughout the switch, the OEM busy guard is
     * correct: a second connection would be wrong. Open the same launch activity as the installed app icon. */
    private static boolean resumeActiveAa(Ticket t) {
        if(t.resumeAaEpoch==0||t.resumeAaTimer==null||t.dual||!t.confirmed||!t.hadSchedule)return false;
        try {
            Runtime r=t.runtime;
            if(invalid(t)!=0||r.currentStatus(t.service)!=0)return false;
            SwitchCore.Peer slot=r.current(t.service);
            if(slot==null||slot.type!=0)return false;
            Live aa=live(t.service,r,2,t.target.user);
            if(aa.why!=0||aa.mask!=2||aa.gpm!=6||aa.oem!=3||aa.entry==null
                    ||aa.entry.status!=3||aa.entry.epoch!=t.resumeAaEpoch||!aa.entry.peer.same(t.target))return false;
            if(!dropTimeoutTracked(r,t.service,t.resumeAaTimer))return false;
            if(!t.alive(r.now()))return false;
            synchronized(DanpungPendingSwitch.class) {
                HolderTable h=tableFor(t.service,false);
                if(!same(t)||h==null||h.get(1)!=null||h.get(2)!=aa.entry)return false;
            }
            r.showActiveAa(t.service);
            cancel(t,15,null);
            return true;
        } catch(Exception unavailable) { return false; }
    }

    private static void endOther(Ticket t) throws Exception {
        if(!t.dual||t.otherAsked||t.other==null)return;
        Runtime r=t.runtime;int user=r.user(t.service);long now=r.now();int why;Live l=null;

        // the AA phone was not ready while CarPlay lived, and its one Bluetooth attach in that state failed.
        // Symmetric aaFirst: live wireless AA (mask==2, gpm==6) with an empty OEM slot (reason==18) blocks CarPlay
        // SPP (ready[1]==0) until AA disconnects, so end AA first after verifying the target is still valid and paired.
        boolean cpFirst=t.endFirst&&t.target.type==2&&t.other.type==1;
        boolean aaFirst=t.endFirst&&t.target.type==1&&t.other.type==2;
        boolean first=cpFirst||aaFirst;
        int wiredMask=-1;
        if(t.wiredCp) {
            int wcp=0;
            try { wiredMask=probe().holders(t.service);wcp=probe().wiredCp(t.service); } catch(Throwable ignored) { wiredMask=-1;wcp=0; }
            if(wiredMask<0)why=3;
            else if((wiredMask&1)==0)return;
            else if(wiredMask!=1||wcp!=1)why=13;
            else {
                now=r.now();
                why=t.alive(now)?0:6;
            }
        } else if(!first&&(t.target.type!=1||t.other.type!=2))why=10;
        else {
            l=live(t.service,r,t.other.type,user);why=l.why;
            if(why==0&&(l.entry==null||l.entry.status<2||!l.entry.peer.same(t.other)||l.entry.epoch!=t.otherEpoch))why=8;
            if(why==0&&aaFirst) {
                if(l.mask!=2||l.gpm!=6)why=13;
                else if(user!=t.target.user||!t.target.same(r.lookup(t.service,t.target))||!r.paired(t.service,t.target))why=7;
            }
            if(why==0&&!first) { int[] ready=r.oemRecord(t.service,t.target);if(ready==null||ready[1]!=1)why=9; }
            if(why==0&&(aaFirst||!first)) {
                user=r.user(t.service);
                now=r.now();
                if(!t.alive(now))why=6;
                else if(user!=t.target.user)why=7;
                else {
                    l=live(t.service,r,t.other.type,user);why=l.why;
                    if(why==0&&(l.entry==null||l.entry.status<2||!l.entry.peer.same(t.other)||l.entry.epoch!=t.otherEpoch))why=8;
                    if(why==0&&aaFirst&&(l.mask!=2||l.gpm!=6))why=13;
                }
            }
        }
        int askEpoch=t.wiredCp?0:t.otherEpoch;
        long prevAskedAt=-1L,prevDeadline=0L;int prevAskedEpoch=0;
        int op;int[] record=null;
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||core.otherAsked)return;
            HolderTable h=tableFor(t.service,t.wiredCp);
            if(why==0&&!core.alive(now))why=6;
            if(why==0&&!t.wiredCp) {
                HolderTable.Entry cur=h==null?null:h.get(t.other.type);
                if(cur==null||cur.status<2||!cur.peer.same(t.other)||cur.epoch!=askEpoch)why=8;
            }
            if(why!=0)op=2;
            else if(h==null||!h.mayAsk(t.other.type,askEpoch,now))op=5;
            else {
                op=1;
                prevAskedAt=h.askedAt(t.other.type);prevAskedEpoch=h.askedEpoch(t.other.type);
                prevDeadline=core.deadline;
                if(!core.change(SwitchCore.ASK,true))return;
                core.otherAskedAt=now;h.asked(t.other.type,askEpoch,now);

                long lease=now+SwitchCore.delay(3,0,0);
                if(core.deadline<lease)core.deadline=lease;
                record=traceState(4,-1,1);
            }
            int key=op*100+why;
            if(op!=1) { if(core.otherWhy==key)return;core.otherWhy=key; }
        }
        otherLine(record,op,t.other,t.wiredCp?wiredMask:(l==null?-1:l.mask),why);
        if(op!=1)return;
        emit(record);
        boolean issued=false,threw=false;
        try { issued=r.endProtocol(t.service,t.other); } catch(Throwable ignored) { threw=true;issued=false; }
        if(!issued) {
            if(!threw) {
                // Pre-call failure before OEM stop delegation (#3): roll back cooldown/asked state so retry within deadline can proceed.
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(t.service,false);
                    if(h!=null)h.rollbackAsked(t.other.type,now,askEpoch,prevAskedAt,prevAskedEpoch);
                    if(same(t)&&core.otherAsked&&core.otherAskedAt==now&&!core.otherEnded) {
                        core.change(SwitchCore.ROLLBACK,true);core.otherAskedAt=0;core.deadline=prevDeadline;core.otherWhy=-1;
                    }
                }
            }
            otherLine(record,2,t.other,-1,12);
        }
    }
    public static void idleDispatch(Object service,String address,String serial) {
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&t.target.identity(address,serial)) {
                long now=-1L;
                try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
                if(t.target.type==2&&t.target.wirelessPhone()) {
                    synchronized (DanpungPendingSwitch.class) {
                        if(!same(t))return;
                        sppOwner=new WeakReference<Object>(service);
                        sppArmedTarget=t.target;sppArmedAt=now;sppGeneration=t.generation;
                    }
                }
                if(cancel(t,12,null)&&(t.endFirst||t.notReadyHold)) {
                    // Which stock branch f() takes next is stock's to say: 6.10 (ready) or 6.11 and 6.22 (Not Ready).
                    int[] attach=null;
                    synchronized (DanpungPendingSwitch.class) {
                        if(watch!=null&&watch.target==t.target&&watch.dispatched(now))attach=watch.line(AttachWatch.GO,0,0,now);
                    }
                    attachLine(attach);
                }
            }
        } catch(Throwable ignored) { }
        observe(service,14);
    }
    private static void trackCpDeferLocked(CpDefer entry) {
        for (int i = CP_DEFERS.size() - 1; i >= 0; i--) {
            CpDefer d = CP_DEFERS.get(i);
            if (d.service.get() == null || (d.deferId == 0 && d.message.get() == null)) CP_DEFERS.remove(i);
        }
        while (CP_DEFERS.size() >= MAX_CP_DEFERS) CP_DEFERS.remove(0);
        CP_DEFERS.add(entry);
    }
    private static CpDefer takeCpDeferLocked(Message message) {
        CpDefer found = null;
        for (int i = CP_DEFERS.size() - 1; i >= 0; i--) {
            CpDefer d = CP_DEFERS.get(i);
            Object svc = d.service.get();
            Message m = d.message.get();
            if (svc == null || (d.deferId == 0 && m == null)) { CP_DEFERS.remove(i); continue; }
            if (m == message || (message.arg1 != MARKER && d.deferId != 0
                    && message.arg2 == d.deferId && d.obj == message.obj)) {
                found = CP_DEFERS.remove(i);
                break;
            }
        }
        return found;
    }
    private static boolean supersededTimeout(Object handler,Object token) {
        if(!(token instanceof String))return false;
        try {
            Object service=rt().handlerOwner(handler);
            synchronized (DanpungPendingSwitch.class) {
                boolean ownerMatch=service!=null&&timeoutOwner!=null&&timeoutOwner.get()==service&&timeoutAddr!=null;
                boolean replaced=(replacedTimeout!=null&&replacedTimeout.get()==token)
                        ||(priorTimeout!=null&&priorTimeout.get()==token);
                return WirelessPolicy.decide(47,ownerMatch?1:0,replaced?1:0,timeoutObj==token?1:0,0,0,0)==1;
            }
        } catch(Throwable ignored) { return false; }
    }
    /** Unknown OEM messages pass through. A proven replaced timeout cannot expire a newer selection. */
    public static boolean beforeMessage(Object handler,Message message) {
        if(message!=null&&message.what==4)return !supersededTimeout(handler,message.obj);
        if(message==null||message.what!=0)return true;
        if(message.arg1==SPP_RETRY_MARKER) {
            handleSppRetry(handler,message);
            return false;
        }
        if(message.arg1!=MARKER) {
            try {
                Runtime r=rt();Object service=r.handlerOwner(handler);
                // Validate Danpung's own cpStopping delayed copy (#44) without disturbing unrelated stock messages.
                synchronized (DanpungPendingSwitch.class) {
                    CpDefer deferred=takeCpDeferLocked(message);
                    if(deferred!=null) {
                        if(deferred.cancelled||deferred.service.get()!=service||deferred.selEpoch!=selectionEpoch
                                ||(deferred.ticketGen!=0&&(!owns(service)||core.generation!=deferred.ticketGen))) {
                            return false;
                        }
                        if(deferred.deferId!=0)message.arg2=deferred.origArg2;
                    }
                }
                if(!powerStopped&&r.cpStopping()) {
                    boolean defer=false;
                    int curSelEpoch=0,curTicketGen=0,deferId=0;
                    SwitchCore.Peer curTarget=null;
                    boolean stampArg2=message.arg1==0&&message.arg2==0;
                    synchronized (DanpungPendingSwitch.class) {
                        if(powerStopped)return true;
                        cpStopDefers=WirelessPolicy.decide(52,cpStopDefers,0,0,0,0,0);
                        if(cpStopDefers>0) {
                            defer=true;
                            curSelEpoch=selectionEpoch;
                            if(stampArg2)deferId=nextCpDeferIdLocked();
                            if(owns(service)&&core.target!=null) { curTicketGen=core.generation;curTarget=core.target; }
                        }
                        else cpStopDefers=0;
                    }
                    if(defer) {
                        Message copy=Message.obtain();
                        copy.what=message.what;copy.arg1=message.arg1;copy.arg2=stampArg2?deferId:message.arg2;copy.obj=message.obj;
                        CpDefer rec=new CpDefer(service,copy,copy.obj,deferId,message.arg2,curSelEpoch,curTicketGen,curTarget);
                        synchronized (DanpungPendingSwitch.class) {
                            if(selectionEpoch!=curSelEpoch||(curTicketGen!=0&&(!owns(service)||core.generation!=curTicketGen))) {
                                rec.cancelled=true;
                            }
                            trackCpDeferLocked(rec);
                        }
                        boolean enqueued=false;
                        try { int delay=SwitchCore.delay(6,0,0);enqueued=delay>=0&&r.enqueue(service,copy,delay); } catch(Throwable ignored) { enqueued=false; }
                        if(enqueued)return false;
                        synchronized (DanpungPendingSwitch.class) { CP_DEFERS.remove(rec);cpStopDefers=0; }
                    }
                } else {
                    synchronized (DanpungPendingSwitch.class) { cpStopDefers=0; }
                }
                synchronized (DanpungPendingSwitch.class) {
                    if(owns(service)&&core.originalPending&&core.originalObject==message.obj){core.change(SwitchCore.CONSUME,true);}
                }
            } catch(Throwable ignored) { }
            return true;
        }
        Ticket t=null;
        try {
            Runtime r=rt();Object service=r.handlerOwner(handler);
            synchronized (DanpungPendingSwitch.class) {
                CpDefer deferred=takeCpDeferLocked(message);
                if(deferred!=null&&(deferred.cancelled||deferred.service.get()!=service||deferred.selEpoch!=selectionEpoch)) {
                    return false;
                }
            }
            t=snapshot(service);
            if(t==null||!t.queued||t.generation!=message.arg2||t.object!=message.obj)return false;
            int invalid=invalid(t);if(invalid!=0) { cancel(t,invalid,message.obj);return false; }
            if(t.endFirst&&!t.otherEnded&&!t.held) {

                // while its END callback has not reached us, stock f() would connect at once: hold this message once.
                int mask=-1;
                int otherBit=t.other!=null&&t.other.type==2?2:1;
                try { mask=probe().holders(service); } catch(Throwable ignored) { mask=-1; }
                if(mask>=0&&(mask&otherBit)==0) { hold(t,message.obj);return false; }
            }
            if(r.cpStopping()) {
                boolean defer=false;
                int curSelEpoch=0;
                synchronized (DanpungPendingSwitch.class) {
                    if(!sameQueued(t,message.obj))return false;
                    cpStopDefers=WirelessPolicy.decide(52,cpStopDefers,0,0,0,0,0);
                    if(cpStopDefers>0) {
                        defer=true;curSelEpoch=selectionEpoch;
                    }
                    else cpStopDefers=0;
                }
                if(defer) {
                    Message copy=Message.obtain();
                    copy.what=message.what;copy.arg1=message.arg1;copy.arg2=message.arg2;copy.obj=message.obj;
                    CpDefer rec=new CpDefer(service,copy,copy.obj,0,message.arg2,curSelEpoch,t.generation,t.target);
                    synchronized (DanpungPendingSwitch.class) {
                        if(!sameQueued(t,message.obj)||selectionEpoch!=curSelEpoch)rec.cancelled=true;
                        trackCpDeferLocked(rec);
                    }
                    boolean enqueued=false;
                    try { int delay=SwitchCore.delay(6,0,0);enqueued=delay>=0&&r.enqueue(service,copy,delay); } catch(Throwable ignored) { enqueued=false; }
                    if(enqueued) {
                        boolean stillSame;
                        synchronized (DanpungPendingSwitch.class) { stillSame=sameQueued(t,message.obj);if(!stillSame)rec.cancelled=true; }
                        if(!stillSame) { remove(t,copy.obj); }
                        return false;
                    }
                    synchronized (DanpungPendingSwitch.class) { CP_DEFERS.remove(rec);cpStopDefers=0; }
                }
            } else {
                synchronized (DanpungPendingSwitch.class) { cpStopDefers=0; }
            }
            long now=r.now();
            synchronized (DanpungPendingSwitch.class) { return sameQueued(t,message.obj)&&core.takeQueued(message.arg2,message.obj,now); }
        } catch(Throwable ignored) { if(t!=null)cancel(t,11,message.obj);return false; }
        finally { if(t!=null)observe(t.service,6); }
    }

    private static void hold(Ticket t,Object object) throws Exception {
        int[] record;boolean wiredEnded=false;long now=-1L;
        if(t.wiredCp)try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
        synchronized (DanpungPendingSwitch.class) {
            if(!sameQueued(t,object))return;
            if(!core.change(SwitchCore.HOLD,true))return;
            if(core.wiredCp&&!core.otherEnded&&now>=0) {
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
        try {
            if(message==null)return;
            if(message.what==4) {
                int epoch;Object prior;
                synchronized (DanpungPendingSwitch.class) { epoch=selectionEpoch;prior=timeoutObj; }
                int u=-1;
                try { u=rt().user(service); } catch(Throwable ignored) { u=-1; }
                synchronized (DanpungPendingSwitch.class) {
                    if(service==null||retired(service)||epoch!=selectionEpoch||prior!=timeoutObj)return;
                    if(timeoutOwner==null||timeoutOwner.get()!=service) {
                        replacedTimeout=priorTimeout=null;
                    } else if(timeoutObj instanceof String&&timeoutObj!=message.obj) {
                        priorTimeout=replacedTimeout;
                        replacedTimeout=new WeakReference<Object>(timeoutObj);
                    }
                    timeoutOwner=new WeakReference<Object>(service);
                    timeoutObj=message.obj;
                    timeoutAddr=message.obj instanceof String?(String)message.obj:null;
                    timeoutUser=u;
                    timeoutSelEpoch=selectionEpoch;
                }
                return;
            }
            if(message.what==1||message.what==2||message.what==3) {
                cancelSppRetry(service);
                Ticket t=snapshot(service);if(t!=null)cancel(t,5,null,1,message.what);
                return;
            }
            if(message.what==0&&message.arg1!=MARKER&&message.arg1!=SPP_RETRY_MARKER) {
                boolean staleSpp=false;
                synchronized (DanpungPendingSwitch.class) {
                    if(sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget!=null) {
                        staleSpp=!(message.obj instanceof String)||!messageMatches(sppRetryTarget,(String)message.obj);
                    }
                }
                if(staleSpp)cancelSppRetry(service);
                Ticket t=snapshot(service);
                if(t!=null&&t.target!=null) {
                    if(!(message.obj instanceof String)||!messageMatches(t.target,(String)message.obj)) { cancelSppRetry(service);cancel(t,4,null); }
                    else replaceOriginal(t,message.obj); // Preserve its new original delay; invalidate in-flight old queue work.
                }
            }
        } catch(Throwable ignored) { }
        finally { if(message!=null&&message.what>=0&&message.what<=4)observe(service,6); }
    }
    /** #52: protect live what=4 connection timeout and popup of another phone/user/selection from a late final status. */
    public static boolean allowFinalTimeoutCancel(Object service,String address,int ppType) {
        try {
            if(service==null)return true;
            Object expected;int epoch;
            synchronized (DanpungPendingSwitch.class) {
                if(timeoutOwner==null||timeoutOwner.get()!=service||timeoutAddr==null)return true;
                expected=timeoutObj;epoch=selectionEpoch;
            }
            int curUser=-1;
            try { curUser=rt().user(service); } catch(Throwable ignored) { curUser=-1; }
            synchronized (DanpungPendingSwitch.class) {
                if(timeoutOwner==null||timeoutOwner.get()!=service||timeoutAddr==null)return true;
                if(expected!=timeoutObj||epoch!=selectionEpoch)return false;
                boolean addrMatch=address!=null&&timeoutAddr.equalsIgnoreCase(address);
                boolean userMatch=timeoutUser<0||curUser<0||timeoutUser==curUser;
                boolean epochMatch=timeoutSelEpoch==selectionEpoch;
                boolean gone=retired(service);
                int cancel=WirelessPolicy.decide(45,addrMatch?1:0,userMatch?1:0,epochMatch?1:0,gone?1:0,0,0);
                // No policy engine: allow only the matching stock cleanup, never initiate a connection.
                if(cancel==1||(cancel<0&&addrMatch&&userMatch&&epochMatch&&!gone)) {
                    timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1;
                    return true;
                }
                return false;
            }
        } catch(Throwable ignored) { return true; }
    }
    /** #59/#52: 65s connection-attempt timeout (what=4) never deletes live holders from HolderTable. */
    public static void connectionTimedOut(Object service,String address,int ppType) {
        try {
            synchronized (DanpungPendingSwitch.class) {
                if(timeoutOwner!=null&&timeoutOwner.get()==service
                        &&(timeoutAddr==null||address==null||timeoutAddr.equalsIgnoreCase(address))) {
                    timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1;
                }
                cancelCpDefersLocked(service,address,"");
            }
        } catch(Throwable ignored) { }
        cancelSppRetryIdentity(service,address,"");
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&t.target.identity(address,""))cancel(t,7,null);
        } catch(Throwable ignored) { }
        try {
            long now=rt().now();int[] attach=null;
            synchronized (DanpungPendingSwitch.class) {
                if(watch!=null&&watch.target.identity(address,"")) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.REMOVED,0,now);watch=null; }
            }
            attachLine(attach);
        } catch(Throwable ignored) { }
        observe(service,12);
    }
    /** #61: consume the +1s reservation only at confirmed PPManager.connectPP delegation for the matching attempt. */
    public static void connectDelegated(Object service,int ppType,String address,String serial,int transferType) {
        try {
            if(service==null)return;
            Ticket t=snapshot(service);
            int curUser=-1;
            try { curUser=rt().user(service); } catch(Throwable ignored) { curUser=-1; }
            long now=-1L;
            try { now=rt().now(); } catch(Throwable ignored) { now=-1L; }
            if(t!=null&&t.target!=null&&t.target.type==ppType&&t.target.transfer==transferType
                    &&(curUser<0||t.target.user==curUser)&&t.target.identity(address,serial)) {
                Object token=null;
                synchronized (DanpungPendingSwitch.class) {
                    if(!same(t))return;
                    if(sppMatches(service,t.target))token=clearSppLocked();
                }
                remove(t,token);
                if(t.queued||t.notReadyHold||t.endFirst||t.originalPending) {
                    if(cancel(t,12,null)&&(t.endFirst||t.notReadyHold)) {
                        int[] attach=null;
                        synchronized (DanpungPendingSwitch.class) {
                            if(watch!=null&&watch.target==t.target&&watch.dispatched(now))attach=watch.line(AttachWatch.GO,0,0,now);
                        }
                        attachLine(attach);
                    }
                }
            }
        } catch(Throwable ignored) { }
        if(transferType==1&&(ppType==1||ppType==2))observe(service,7+ppType);
    }
    /** Tie the OEM AP slot to the original selection before querying the user (may re-enter). */
    public static void apWaitSet(Object service,String address,boolean fromBt,boolean popup) {
        if(service==null)return;
        int epoch,revision;
        synchronized (DanpungPendingSwitch.class) {
            if(retired(service))return;
            if(address==null||address.length()==0) {
                if(apWaitOwner!=null&&apWaitOwner.get()==service) {
                    apWaitRevision++;apWaitValid=false;apWaitAddr=null;apWaitUser=-1;
                }
                return;
            }
            epoch=selectionEpoch;
            revision=++apWaitRevision;
            apWaitOwner=new WeakReference<Object>(service);
            apWaitAddr=address;apWaitSelEpoch=epoch;apWaitValid=false;
            if(powerStopped)return;
        }
        int user;
        try { user=rt().user(service); } catch(Throwable unavailable) { return; }
        synchronized (DanpungPendingSwitch.class) {
            if(revision==apWaitRevision&&epoch==selectionEpoch&&!retired(service)) {
                apWaitUser=user;apWaitValid=user>=0;
            }
        }
    }
    /** Only the owner thread performs an OEM call. SPP is already connected.
     * A missing policy library keeps the stock branch for this existing wait. */
    public static boolean apReadyConnect(int status, boolean occupied) {
        int result = WirelessPolicy.decide(35, status, occupied ? 1 : 0, 0, 0, 0L, 0L);
        return result < 0 ? !occupied && status != 2 && status != 3 : result == 1;
    }

    public static synchronized boolean apWaitConsume(Object service,String addr,int curUser) {
        if(service==null||addr==null||addr.length()==0||retired(service))return false;
        if(apWaitOwner==null)return true; // stock callback predating this adapter
        if(apWaitOwner.get()!=service||apWaitAddr==null||!apWaitAddr.equalsIgnoreCase(addr))return false;
        boolean sameWait=apWaitValid&&apWaitUser==curUser&&apWaitSelEpoch==selectionEpoch&&curUser>=0;
        int resume=WirelessPolicy.decide(44,apWaitValid?1:0,apWaitUser==curUser?1:0,
                apWaitSelEpoch==selectionEpoch?1:0,curUser>=0?1:0,0,0);
        boolean valid=resume==1||(resume<0&&sameWait); // matching stock AP-ready continuation
        apWaitRevision++;apWaitValid=false;apWaitAddr=null;apWaitUser=-1;
        return valid;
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
                        &&address!=null&&apWaitAddr.equalsIgnoreCase(address)) { apWaitRevision++;apWaitValid=false; }
                if(timeoutOwner!=null&&timeoutOwner.get()==service&&timeoutAddr!=null
                        &&address!=null&&timeoutAddr.equalsIgnoreCase(address)) {
                    timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1;
                }
            }
            if(dropped)tableLine(2,-1,-1,-1,-1,-1,-1,0,1);
        } catch(Throwable ignored) { }
        cancelSppRetryIdentity(service,address,serial);
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&(t.target.identity(address,serial)||t.previous.identity(address,serial)))cancel(t,7,null);
        } catch(Throwable ignored) { }

        try {
            long now=rt().now();int[] attach=null;
            synchronized (DanpungPendingSwitch.class) {
                if(watch!=null&&watch.target.identity(address,serial)) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.REMOVED,0,now);watch=null; }
            }
            attachLine(attach);
        } catch(Throwable ignored) { }
        observe(service,11);
    }
    public static void reset(Object service) {
        try {
            Ticket t=snapshot(service);
            // That end is the one this tap asked for, or stock is waiting on the target's SPP: the target is still wanted.

            if(t!=null&&(t.dual&&(t.otherAsked||t.endFirst)||t.notReadyHold||t.sppWait))return;
            synchronized (DanpungPendingSwitch.class) { cancelCpDefersLocked(service,null,null); }
            cancel(t,5,null,3,-1);
        } catch(Throwable ignored) { }
        finally { observe(service,10); }
    }
    public static void resetAll(Object service) {
        try {
            synchronized (DanpungPendingSwitch.class) {
                nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(timeoutOwner!=null&&timeoutOwner.get()==service) { timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1; }
                if(apWaitOwner!=null&&apWaitOwner.get()==service) { apWaitRevision++;apWaitValid=false; }
                HolderTable h=tableFor(service,false);if(h!=null)h.clear();
                if(owns(service))core.forget();
            }
        } catch(Throwable ignored) { }
        cancelSppRetry(service);
        try { cancel(snapshot(service),5,null,4,-1); } catch(Throwable ignored) { }
        attachClose(AttachWatch.GONE);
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
                if(t.alive(now)&&!t.sppWait&&t.target.user==userType&&t.target.identity(address,"")) {
                    Object token=null;int[] record=null;boolean entered=false;
                    synchronized (DanpungPendingSwitch.class) {
                        if(epoch==selectionEpoch&&same(t)&&!core.sppWait) {
                            token=core.queuedObject;
                            if(!core.change(SwitchCore.SPP,true))return;
                            core.sppWaitAt=now;record=traceState(2,-1,1);entered=true;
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
            SwitchCore.Peer target=null;int gen=0;Object oldToken=null;
            synchronized (DanpungPendingSwitch.class) {
                if(sppSelfCall!=0||selectionEpoch!=epoch||retired(service))return;
                if(sppArmedTarget!=null&&sppArmedTarget.user==userType&&sppOwner!=null&&sppOwner.get()==service&&sppArmedTarget.identity(address,"")
                        &&WirelessPolicy.decide(56,0,0,0,0,now-sppArmedAt,0)==1) {
                    target=sppArmedTarget;gen=sppGeneration;sppArmedTarget=null;
                } else if(owns(service)&&core.target!=null&&core.target.type==2&&core.target.wirelessPhone()
                        &&core.target.user==userType&&core.target.identity(address,"")&&core.alive(now)) {
                    target=core.target;gen=core.generation;
                }
                if(target==null) {
                    // #51: foreign phone SPP request must not cancel an active ticket's SPP retry.
                    return;
                }
                if(gen<=0)return;
                int nextGen=gen;
                // #37: once armed or exhausted for this (service, ticketGen, target), do not restart counters.
                if(sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget!=null
                        &&sppRetryTarget.identity(address,"")&&sppGeneration==nextGen) {
                    return;
                }
                oldToken=sppQueuedObject;
                sppOwner=new WeakReference<Object>(service);
                sppRetryTarget=target;sppStartedAt=now;sppRetries=0;sppDeferrals=0;sppHfpGrace=0;sppRetryExhausted=false;
                sppGeneration=nextGen;
                sppQueuedObject=new String(target.messageText());
                gen=nextGen;
            }
            if(oldToken!=null)try { r.remove(service,oldToken); } catch(Throwable ignored) { }
            enqueueSppRetry(service,r,gen,target);
        } catch(Throwable ignored) { }
    }
    private static void enqueueSppRetry(Object service,Runtime r,int gen,SwitchCore.Peer target) {
        Object tokenObj;
        synchronized (DanpungPendingSwitch.class) {
            if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget!=target||sppGeneration!=gen)return;
            tokenObj=sppQueuedObject;
        }
        if(tokenObj==null)return;
        Message msg=Message.obtain();msg.what=0;msg.arg1=SPP_RETRY_MARKER;msg.arg2=gen;msg.obj=tokenObj;
        int plan=WirelessPolicy.decide(50,0,0,0,0,0,0);
        if(plan<0) { cancelSppRetryIfSame(service,target,gen);return; }
        submitSppRetry(service,r,target,gen,msg,plan>>>8);
    }

    private static void submitSppRetry(Object service,Runtime r,SwitchCore.Peer target,int gen,Message msg,long delay) {
        Object token=msg.obj;
        boolean sent=false,current;
        try { sent=r.enqueue(service,msg,delay); } catch(Throwable ignored) { }
        synchronized (DanpungPendingSwitch.class) {
            current=sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget==target
                    &&sppGeneration==gen&&sppQueuedObject==token;
        }
        if(!current) {
            try { r.remove(service,token); } catch(Throwable ignored) { }
        } else if(!sent)cancelSppRetryIfSame(service,target,gen);
    }
    private static void deferSppRetry(Object service,Runtime r,SwitchCore.Peer target,int gen,int deferrals,long started,boolean markHfpGrace) {
        int plan=WirelessPolicy.decide(50,2,deferrals,0,0,r.now()-started,0);
        if(plan<0) {
            synchronized (DanpungPendingSwitch.class) {
                if(sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget==target&&sppGeneration==gen) {
                    sppRetryExhausted=true;sppQueuedObject=null;
                }
            }
            return;
        }
        Object nextToken=new String(target.messageText());
        synchronized (DanpungPendingSwitch.class) {
            if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget!=target||sppGeneration!=gen)return;
            if(markHfpGrace)sppHfpGrace=1;
            sppDeferrals=plan&255;sppQueuedObject=nextToken;
        }
        Message defer=Message.obtain();defer.what=0;defer.arg1=SPP_RETRY_MARKER;defer.arg2=gen;defer.obj=nextToken;
        submitSppRetry(service,r,target,gen,defer,plan>>>8);
    }
    private static void handleSppRetry(Object handler,Message message) {
        try {
            Runtime r=rt();Object service=r.handlerOwner(handler);long now=r.now();
            SwitchCore.Peer target;int gen,retries,deferrals;long started;
            synchronized (DanpungPendingSwitch.class) {
                if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget==null||sppRetryExhausted
                        ||sppGeneration!=message.arg2||sppQueuedObject!=message.obj)return;
                target=sppRetryTarget;gen=sppGeneration;retries=sppRetries;deferrals=sppDeferrals;started=sppStartedAt;
                sppQueuedObject=null;
            }
            if(WirelessPolicy.decide(57,0,0,0,0,now-started,0)!=1) {
                synchronized (DanpungPendingSwitch.class) {
                    if(sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget==target&&sppGeneration==gen)sppRetryExhausted=true;
                }
                return;
            }
            // #7: separate transient query failures (defer +1s within 12s / 4-defer budget) from definite aborts.
            int curUser;
            try { curUser=r.user(service); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            if(curUser!=target.user) { cancelSppRetryIfSame(service,target,gen);return; }
            SwitchCore.Peer found;
            try { found=r.lookup(service,target); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            if(!target.same(found)) { cancelSppRetryIfSame(service,target,gen);return; }
            boolean isPaired;
            try { isPaired=r.paired(service,target); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            if(!isPaired) { cancelSppRetryIfSame(service,target,gen);return; }
            int[] rec;
            try { rec=r.oemRecord(service,target); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            boolean row=rec!=null&&(rec.length<2||rec[1]==1||rec[0]==2||rec[0]==3);
            // #53 + obs A: check mask < 0 BEFORE bitwise (mask & 3); unknown defers +1s, never aborts.
            int mask=-1;
            try { mask=probe().holders(service); } catch(Throwable ignored) { mask=-1; }
            if(mask<0) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            int action=-1;
            try { action=probe().btcmSppAction(service,target.address); } catch(Throwable ignored) { action=-1; }
            if(action<0) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            boolean connected=action==2||row&&(mask&target.type)!=0&&corroborate(r,service,target,3,false);
            int ownership=WirelessPolicy.decide(59,row?1:0,connected?1:0,(mask&3)!=0?1:0,0,0,0);
            if(ownership==2) { deferSppRetry(service,r,target,gen,deferrals,started,false);return; }
            if(ownership!=1) { cancelSppRetryIfSame(service,target,gen);return; }
            int grace;
            synchronized (DanpungPendingSwitch.class) {
                if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget!=target||sppGeneration!=gen)return;
                grace=sppHfpGrace;
            }
            int decision=WirelessPolicy.decide(6,action,grace,deferrals,retries,r.now()-started,0);
            if(decision==2) {
                deferSppRetry(service,r,target,gen,deferrals,started,action==3);
                return;
            }
            if(decision!=1) { cancelSppRetryIfSame(service,target,gen);return; }
            int plan=WirelessPolicy.decide(50,1,retries,0,0,r.now()-started,0);
            if(plan<0) { cancelSppRetryIfSame(service,target,gen);return; }
            int nextRetries=plan&255;
            Object nextToken=(plan>>>8)>0?new String(target.messageText()):null;
            synchronized (DanpungPendingSwitch.class) {
                if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget!=target||sppGeneration!=gen)return;
                sppHfpGrace=0;sppRetries=nextRetries;sppQueuedObject=nextToken;sppSelfCall=1;
            }
            boolean requestOk=false;
            try {
                r.requestSpp(service,target);
                requestOk=true;
            } catch(Throwable ignored) {
                // Unknown receipt on handoff exception (#7): do not auto-repeat.
                requestOk=false;
            } finally {
                synchronized (DanpungPendingSwitch.class) {
                    sppSelfCall=0;
                    if(sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget==target&&sppGeneration==gen) {
                        if(!requestOk||nextToken==null) {
                            sppQueuedObject=null;
                            sppRetryExhausted=true;
                        }
                    }
                }
            }
            if(requestOk&&nextToken!=null) {
                Message next=Message.obtain();next.what=0;next.arg1=SPP_RETRY_MARKER;next.arg2=gen;next.obj=nextToken;
                boolean keep;
                synchronized (DanpungPendingSwitch.class) {
                    keep=sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget==target&&sppGeneration==gen&&sppQueuedObject==nextToken;
                }
                if(keep)submitSppRetry(service,r,target,gen,next,plan>>>8);
            }
        } catch(Throwable ignored) { }
    }
    private static Object clearSppLocked() {
        Object token=sppQueuedObject;
        sppArmedTarget=null;sppRetryTarget=null;sppQueuedObject=null;sppRetries=0;sppDeferrals=0;sppHfpGrace=0;sppRetryExhausted=false;
        if(sppOwner!=null) { sppOwner.clear();sppOwner=null; }
        return token;
    }
    private static void cancelSppRetryIfSame(Object service,SwitchCore.Peer target,int gen) {
        Object token;
        synchronized (DanpungPendingSwitch.class) {
            if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget!=target||sppGeneration!=gen)return;
            token=clearSppLocked();
        }
        if(token!=null)try { rt().remove(service,token); } catch(Throwable ignored) { }
    }
    private static void cancelSppRetry(Object service) {
        Object token;
        synchronized (DanpungPendingSwitch.class) {
            if(service!=null&&(sppOwner==null||sppOwner.get()!=service))return;
            token=clearSppLocked();
        }
        if(token!=null&&service!=null)try { rt().remove(service,token); } catch(Throwable ignored) { }
    }
    private static void cancelSppRetryIdentity(Object service,String address,String serial) {
        Object token;
        synchronized (DanpungPendingSwitch.class) {
            if(sppOwner==null||sppOwner.get()!=service
                    ||!(sppRetryTarget!=null&&sppRetryTarget.identity(address,serial)
                    ||sppArmedTarget!=null&&sppArmedTarget.identity(address,serial)))return;
            token=clearSppLocked();
        }
        if(token!=null)try { rt().remove(service,token); } catch(Throwable ignored) { }
    }
    public static void destroyed(Object service) {
        stopState(service);
        cancelSppRetry(service);
        try {
            Runtime r=rt();Ticket t=null;Object token=null;int[] record;boolean wasOwner;
            synchronized (DanpungPendingSwitch.class) {
                if(service==null)return;
                boolean currentOwner=owns(service);
                wasOwner=currentOwner||tableOwner!=null&&tableOwner.get()==service;
                if(wasOwner)nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(timeoutOwner!=null&&timeoutOwner.get()==service) { timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1; }
                if(apWaitOwner!=null&&apWaitOwner.get()==service) { apWaitRevision++;apWaitValid=false; }
                if(currentOwner)cpStopDefers=0;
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
    }
    private static void failed(Ticket t) { try { cancel(t,11,null); } catch(Throwable ignored) { } }
    /** External/IPC-capable queries are always outside the helper monitor. */
    private static int invalid(Ticket t) throws Exception {
        Runtime r=t.runtime;
        long now=r.now();
        if(!t.alive(now))return 6;
        if(t.dual&&t.otherAsked&&!t.otherEnded&&WirelessPolicy.decide(55,0,0,0,0,now-t.otherAskedAt,0)!=1)return 13;
        if(t.dual&&t.otherEnded) {
            boolean again;
            synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(t.service,false);again=h!=null&&h.get(t.other.type)!=null; }
            if(again)return 7;
        }
        // Ending both sessions (or stock :cond_237 do() after Not-Ready end) clears lQ. f() takes its own arguments.
        if(t.dual)return r.user(t.service)!=t.target.user||!t.target.same(r.lookup(t.service,t.target))||!r.paired(t.service,t.target)?7:0;
        if(r.user(t.service)!=t.target.user||(!t.notReadyHold&&!t.target.same(r.requested(t.service)))
                ||!t.target.same(r.lookup(t.service,t.target))||!r.paired(t.service,t.target))return 7;
        int status=r.currentStatus(t.service);
        if(status==2||status==3)return t.target.same(r.current(t.service))?8:7;
        return 0;
    }
    private static void queue(Ticket t) throws Exception { queue(t,SwitchCore.delay(0,0,0)); }
    private static void queue(Ticket t,long delay) throws Exception {
        if(delay<0||t.target==null||!t.confirmed||t.queued||t.originalPending||t.sppWait)return;
        int invalid=invalid(t);if(invalid!=0) { cancel(t,invalid,null);return; }
        Message message=Message.obtain();message.what=0;message.arg1=MARKER;message.arg2=t.generation;
        message.obj=new String(t.target.messageText());long now=t.runtime.now();
        Ticket queued;
        synchronized (DanpungPendingSwitch.class) {
            if(!same(t)||!core.confirmed||!core.markQueued(message.obj,now))return;
            queued=new Ticket(t.service,t.runtime,core);
        }
        boolean sent=false;
        try { sent=t.runtime.enqueue(t.service,message,delay); }
        finally {
            boolean current;
            synchronized (DanpungPendingSwitch.class) { current=sameQueued(queued,message.obj); }
            if(!current)remove(queued,message.obj);
            else if(!sent)cancel(queued,10,message.obj);
        }
        if(sent) {
            int[] record=null;
            synchronized (DanpungPendingSwitch.class) { if(sameQueued(queued,message.obj))record=traceState(4,-1,3); }
            if(record!=null)emit(record);
        }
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
            sequence=sequence<1||sequence>=99999999?1:sequence+1;
            return new int[]{sequence,event,core==null?0:core.generation,core==null?0:core.targetType(),core==null?0:core.phase(),
                    status>=0&&status<=4?status:-1,core==null?0:core.attempts,core!=null&&core.confirmed?1:0,core!=null&&core.queued?1:0,result};
        }
    }
    private static void trace(int event,int status,int result) { try { emit(traceState(event,status,result)); } catch(Throwable ignored) { } }
    private static void emit(int[] v) { if(v==null)return;try { emitRecord(v); } catch(Throwable ignored) { } }
    private static void emitRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"switchdiag v=1 seq="+v[0]+" event="+v[1]+" gen="+v[2]+" target="+v[3]+" phase="+v[4]
                +" status="+v[5]+" attempt="+v[6]+" confirmed="+v[7]+" queued="+v[8]+" result="+v[9]);
    }
    private static Probe probe() {
        synchronized (DanpungPendingSwitch.class) { if(probe==null)probe=new ReflectProbe();return probe; }
    }
    private static synchronized int nextProbe() { probeSequence=probeSequence<1||probeSequence>=99999999?1:probeSequence+1;return probeSequence; }
    private static int bound(int value,int low,int high) { return value<low?low:value>high?high:value; }
    private static int type(SwitchCore.Peer peer) { return peer==null?-1:bound(peer.type,-1,255); }
    private static int transfer(SwitchCore.Peer peer) { return peer==null?-1:bound(peer.transfer,-1,255); }
     
    /** C4: who reported which peer. */
    private static int connStatus(SwitchCore.Peer peer,int status) {
        try {
            Runtime r=rt();if(!r.logEnabled())return 0;
            int caller=0;
            try { caller=bound(probe().caller(),0,5); } catch(Throwable ignored) { }
            int seq=nextProbe();
            emitStatus(new int[]{seq,bound(status,-1,15),type(peer),transfer(peer),caller});
            emitDevice(new int[]{seq,2,deviceNumber(peer),0});
            return seq;
        } catch(Throwable ignored) { return 0; }
    }
     
    /** Uptime in ms for a line: -1 none, capped. */
    private static int up(long value) { return value<0?-1:value>99999999L?99999999:(int)value; }
    private static void connEnd(Object service,int seq,SwitchCore.Peer peer,int status) {
        try {
            Runtime r=rt();
            if(seq<=0||peer==null||status!=0&&status!=1&&status!=4||!peer.wirelessPhone()||!r.logEnabled())return;
            long now=r.now(),asked;HolderTable.Entry entry;int eu=-1;
            try { eu=bound(probe().reason(service),-1,9); } catch(Throwable ignored) { }
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(service,false);entry=h==null?null:h.get(peer.type);asked=h==null?-1L:h.askedAt(peer.type);
            }
            int held=entry==null?-1:entry.peer.same(peer)?1:0;
            long ask=asked<0||now<asked?-1L:now-asked;
            int by=(held==1&&ask>=0&&ask<=SwitchCore.OTHER_END_MS?1:0)|(eu==1||eu==2?2:0);
            emitEnd(new int[]{seq,type(peer),bound(status,0,4),held,eu,up(ask),by,up(held==1&&now>=entry.since?now-entry.since:-1L)});
        } catch(Throwable ignored) { }
    }
    private static void emitEnd(int[] v) { if(v==null)return;try { endRecord(v); } catch(Throwable ignored) { } }
    private static void endRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connend v=1 seq="+v[0]+" type="+v[1]+" status="+v[2]+" held="+v[3]+" eu="+v[4]+" ask="+v[5]+" by="+v[6]+" age="+v[7]);
    }
     
    private static void attachStatus(SwitchCore.Peer peer,int status,long now) {
        int[] line=null;
        try {
            synchronized (DanpungPendingSwitch.class) {
                if(watch==null||peer==null)return;
                int result=0;
                if(watch.old(now))result=AttachWatch.OLD;
                else if(watch.target.same(peer))result=watch.targetStatus(status,now);
                else if(watch.goAt>=0&&peer.type==1&&peer.wirelessPhone()&&(status==2||status==3))result=AttachWatch.CP_BACK;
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
            int seq=nextProbe(),gen=bound(v[0],0,99999999);
            emitAttach(new int[]{seq,gen,v[1],v[2],bound(v[3],0,15),v[4],v[5],v[6],v[7],v[8]});
            if(v.length==14)emitBt(new int[]{seq,gen,v[9],v[10],v[11],v[12],v[13]});
        } catch(Throwable ignored) { }
    }
    private static void emitBt(int[] v) { if(v==null)return;try { btRecord(v); } catch(Throwable ignored) { } }
    /** connbt v=1: ms from the tap to each Bluetooth step of the target phone, -1 not seen, at most 9999999. */
    private static void btRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connbt v=1 seq="+v[0]+" gen="+v[1]+" acl="+v[2]+" uuid="+v[3]+" hfp1="+v[4]+" hfp2="+v[5]+" rf="+v[6]);
    }
    private static void emitAttach(int[] v) { if(v==null)return;try { attachRecord(v); } catch(Throwable ignored) { } }
    private static void attachRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connattach v=1 seq="+v[0]+" gen="+v[1]+" op="+v[2]+" result="+v[3]+" why="+v[4]+" ms="+v[5]+" end="+v[6]+" go="+v[7]+" spp="+v[8]+" s2="+v[9]);
    }
    /** C5: why a selection was or was not tracked, joined to its switchdiag record. */
    private static int connSelect(int[] record,int reason,SwitchCore.Peer target,SwitchCore.Peer previous,int status) {
        try {
            if(!rt().logEnabled())return 0;
            int seq=nextProbe();
            emitSelect(new int[]{seq,record==null?0:record[0],reason,type(target),transfer(target),
                    type(previous),transfer(previous),bound(status,-1,15)});
            emitDevice(new int[]{seq,1,deviceNumber(target),deviceNumber(previous)});
            return seq;
        } catch(Throwable ignored) { return 0; }
    }
    /** C5: the source behind a switchdiag result=5 record. */
    private static void connCancel(int[] record,int cause,int value) {
        try {
            if(!rt().logEnabled())return;
            emitCancel(new int[]{nextProbe(),record==null?0:record[0],cause,bound(value,-1,255)});
        } catch(Throwable ignored) { }
    }
    // Same shape as emit/emitRecord: only ints reach a formatter, so no identity can reach a log line.
    private static void emitStatus(int[] v) { if(v==null)return;try { statusRecord(v); } catch(Throwable ignored) { } }
    private static void statusRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connstatus v=1 seq="+v[0]+" status="+v[1]+" type="+v[2]+" transfer="+v[3]+" caller="+v[4]);
    }
    private static void emitSelect(int[] v) { if(v==null)return;try { selectRecord(v); } catch(Throwable ignored) { } }
    private static void selectRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connselect v=1 seq="+v[0]+" sw="+v[1]+" reason="+v[2]+" ttype="+v[3]+" ttransfer="+v[4]
                +" ptype="+v[5]+" ptransfer="+v[6]+" status="+v[7]);
    }
     
    static int deviceNumber(String address) {
        String key=deviceKey(address);if(key==null)return 0;
        synchronized (DEVICE_LOCK) {
            for(int i=0;i<deviceCount;i++)if(key.equals(deviceKeys[i]))return i+1;
            if(deviceCount>=deviceKeys.length)return 9;
            deviceKeys[deviceCount]=key;deviceCount++;return deviceCount;
        }
    }
    /** Six hex pairs joined by ':' or '-', upper case with ':'; null for anything else. */
    private static String deviceKey(String address) {
        if(address==null)return null;
        String a=address.trim();if(a.length()!=17)return null;
        char[] c=new char[17];
        for(int i=0;i<17;i++) {
            char ch=a.charAt(i);
            if(i%3==2) { if(ch!=':'&&ch!='-')return null;c[i]=':';continue; }
            if(ch>='a'&&ch<='f')ch=(char)(ch-'a'+'A');
            if(!(ch>='0'&&ch<='9'||ch>='A'&&ch<='F'))return null;
            c[i]=ch;
        }
        return new String(c);
    }
    private static int deviceNumber(SwitchCore.Peer peer) {
        try { return peer==null?0:deviceNumber(peer.address); } catch(Throwable ignored) { return 0; }
    }
    private static final Object SWITCH_PROP_LOCK = new Object();
    private static int switchPropSeq;
    private static int switchPickSeq, switchPickType;
    private static long switchPickUp;
    private static int switchPropInit;
    private static SwitchPropWorker switchPropThread;
    static final String PROP_SWITCH = "sys.danpung.ppswitch";

    // This Android property describes the latest complete choice, not a queue
    // of connection commands. Never block an OEM callback on property I/O.
    private static final class SwitchPropWorker extends Thread {
        final java.util.concurrent.ArrayBlockingQueue<String> pending =
                new java.util.concurrent.ArrayBlockingQueue<String>(1);
        private Method read, write;
        SwitchPropWorker() { super("danpung-ppswitch"); }

        private boolean publish(String next) {
            try {
                if (read == null || write == null) {
                    Class<?> props = Class.forName("android.os.SystemProperties");
                    read = props.getMethod("get", String.class, String.class);
                    write = props.getMethod("set", String.class, String.class);
                }
                write.invoke(null, PROP_SWITCH, next);
                return next.equals(read.invoke(null, PROP_SWITCH, ""));
            } catch (Throwable unavailable) { return false; }
        }

        @Override public void run() {
            try {
                for (;;) {
                    String next = pending.take();
                    int failures = 0;
                    while (!publish(next) && failures < 2) {
                        // A fresh selection supersedes a retry even during the backoff.
                        String newer = pending.poll(failures == 0 ? 25L : 75L,
                                java.util.concurrent.TimeUnit.MILLISECONDS);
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

    private static void clearSwitchActivity() {
        try {
            synchronized (SWITCH_PROP_LOCK) {
                switchPickSeq = switchPickType = 0;
                switchPickUp = 0L;
                switchPropInit = 1;
                // Keep the local sequence monotonic for the next real activity.
                enqueueSwitchLocked("v2;0;0;0;0;0");
            }
        } catch (Throwable ignored) { }
    }

    /** Non-identifying sequence + uptime when PhoneProjection itself initiates or tears down a switch (T1b health guard). */
    static void noteSwitchActivity(long nowMs, boolean initOnly) {
        noteSwitchActivity(nowMs, initOnly, 0);
    }
    private static void noteSwitchActivity(long nowMs, boolean initOnly, int selectedType) {
        try {
            synchronized (SWITCH_PROP_LOCK) {
                if (powerStopped) return;
                if (initOnly) {
                    if (switchPropSeq != 0 || switchPropInit != 0) return;
                    switchPropInit = 1;
                } else {
                    switchPropInit = 1;
                    if (switchPropSeq >= 99999999) switchPropSeq = 0;
                    switchPropSeq++;
                    if ((selectedType == 1 || selectedType == 2) && nowMs >= 0L) {
                        switchPickSeq = switchPropSeq;
                        switchPickUp = nowMs;
                        switchPickType = selectedType;
                    }
                }
                // Retries and teardown events advance activity but retain the originating selection.
                enqueueSwitchLocked("v2;" + switchPropSeq + ";" + Math.max(0L, nowMs) + ";"
                        + switchPickSeq + ";" + switchPickUp + ";" + switchPickType);
            }
        } catch (Throwable ignored) { }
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
        boolean needAsk,needSteps,needMap;
        try {
            synchronized(DanpungPendingSwitch.class) { if(retired(owner))return; }
            synchronized (DEVICE_LOCK) {
                if(deviceHandler==null) {
                    android.os.HandlerThread thread=new android.os.HandlerThread("DanpungPPDev");
                    thread.start();deviceHandler=new Handler(thread.getLooper());
                }
                handler=deviceHandler;
                previous=deviceReceiverOwner==null?null:deviceReceiverOwner.get();
                if(previous!=owner) {
                    oldAsk=deviceReceiver;oldSteps=btReceiver;oldMap=mapRelay;
                    deviceReceiver=btReceiver=mapRelay=null;
                    deviceReceiverOwner=new WeakReference<Object>(owner);
                    registering=false;
                }
                token=deviceReceiverOwner;
                needAsk=deviceReceiver==null;
                needSteps=btReceiver==null;
                needMap=mapRelay==null;
                if(registering||(!needAsk&&!needSteps&&!needMap))return;
                registering=true;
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
        if(needAsk)try {
            DeviceAsk next=new DeviceAsk();
            ((Context)owner).registerReceiver(next,new android.content.IntentFilter(DEVICE_ASK),DEVICE_ASK_PERMISSION,handler);
            ask=next;
        } catch(Throwable ignored) { }
        BtSteps steps=needSteps?registerBtSteps((Context)owner):null;
        MapRelay relay=null;
        if(needMap)try {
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
        if(relay!=null)try {
            Intent ready=new Intent("kr.danpung.action.MAP_THEME_READY");
            ready.setPackage("com.mnsoft.navi");
            ready.addFlags(0x40000000);
            ((Context)owner).sendBroadcast(ready);
        } catch(Throwable ignored) { }
        if(previous==null)noteSwitchActivity(0L,true);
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
        @Override public void onReceive(Context owner,Intent msg) {
            try {
                if(msg==null||!ACTION.equals(msg.getAction()))return;
                synchronized(DEVICE_LOCK) { if(mapRelay!=this)return; }
                int gen=field(msg,"gen"),seq=field(msg,"seq"),mode=field(msg,"mode");
                int dim=field(msg,"dim"),light=field(msg,"illum"),ui=field(msg,"ui");
                long ms=((long)field(msg,"hi")<<32)|(field(msg,"lo")&0xffffffffL);
                long now=SystemClock.elapsedRealtime();
                if(field(msg,"reg")!=1||gen<0||seq<0||dim< -1||dim>3||light< -1||light>1
                        ||(ui!=0&&ui!=16&&ui!=32)||ms<0||ms>now)return;
                if(seq==0) {
                    if(mode!=-1||ms!=0||dim!=-1||light!=-1||ui!=0)return;
                } else if(ms==0||mode<0||mode>1)return;
                Class<?> props=Class.forName("android.os.SystemProperties");
                Method get=props.getMethod("get",String.class,String.class);
                if(!verifiedPowerSource(get))return;
                if(!"0".equals(get.invoke(null,"sys.danpung.accstop","0"))
                        ||!Integer.toString(gen).equals(get.invoke(null,"sys.danpung.accgen","0")))return;
                String row="v1;"+gen+";1;"+seq+";"+mode+";"+ms+";"+dim+";"+light+";"+ui;
                int firstOnly=msg.getIntExtra("firstOnly",0);
                if(firstOnly!=0&&(firstOnly!=1||seq!=1))return;
                if(seq==1) {
                    synchronized(DEVICE_LOCK) { if(mapRelay!=this)return; }
                    try {
                        String first=(String)get.invoke(null,FIRST,"");
                        if(!first.startsWith("v1;"+gen+";1;1;"))
                            props.getMethod("set",String.class,String.class).invoke(null,FIRST,row);
                    } catch(Throwable denied) { /* keep the ordinary live report independent */ }
                    if(firstOnly==1)return;
                    if(!"0".equals(get.invoke(null,"sys.danpung.accstop","0"))
                            ||!Integer.toString(gen).equals(get.invoke(null,"sys.danpung.accgen","0")))return;
                }
                String old=(String)get.invoke(null,KEY,"");
                if(row.equals(old))return;
                if(seq>0&&old.startsWith("v1;"+gen+";1;")) {
                    String[] parts=old.split(";",-1);
                    if(parts.length==9&&Long.parseLong(parts[5])>ms)return;
                }
                synchronized(DEVICE_LOCK) { if(mapRelay!=this)return; }
                int rc=7;
                try {
                    props.getMethod("set",String.class,String.class).invoke(null,KEY,row);
                    if(row.equals(get.invoke(null,KEY,"")))rc=0;
                } catch(Throwable denied) { }
                Log.i("DanpungTheme","maptheme v=1 ev=relay side=3 gen="+gen+" seq="+seq
                        +" mode="+mode+" age="+(seq==0?-1:now-ms)+" rc="+rc);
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
            if(state==BOND_BONDED&&previous==BOND_BONDING) {
                freshBondAddr=address;freshBondAt=now;
                // Its status 3 came first: the later of the two arrivals runs the same one-shot verdict.
                if(SwitchCore.freshLateBond(earlyCp,earlyCpAt,address,now)) {
                    late=earlyCp;lateService=earlyCpService==null?null:earlyCpService.get();
                    clearEarlyCpLocked();
                }
            } else if(state==BOND_NONE) {
                if(freshBondAddr!=null&&freshBondAddr.equalsIgnoreCase(address)) { freshBondAddr=null;freshBondAt=-1L; }
                if(earlyCp!=null&&earlyCp.address.equalsIgnoreCase(address))clearEarlyCpLocked();
            }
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
            long now=r.now();
            Ticket t=snapshot(service);
            boolean switching=t!=null&&t.target!=null&&t.alive(now);
            int user=r.user(service);
            Live aa=live(service,r,2,user);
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
                if(epoch!=selectionEpoch||addr!=freshBondAddr||retired(service)||t!=null&&!same(t))return;
                HolderTable h=tableFor(service,false);
                if(h==null||aa.entry==null||h.get(2)!=aa.entry||!h.mayAsk(2,aa.entry.epoch,now))return;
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
        if(ACTION_ACL_CONNECTED.equals(action))return AttachWatch.BT_ACL;
        if(ACTION_UUID.equals(action))return AttachWatch.BT_UUID;
        if(ACTION_HFP_STATE.equals(action))return hfpState==1?AttachWatch.BT_HFP1:hfpState==2?AttachWatch.BT_HFP2:-1;
        if(ACTION_BTCM_STATE.equals(action))return AttachWatch.BT_RF;
        return -1;
    }
    /** Stamps a step on the live watch when the broadcast names its target (RFCOMM: when BTCM reports the target's SPP). */
    static void btSeen(int step,String address) {
        try {
            if(step<0||step>=AttachWatch.BT_STEPS)return;
            long now=rt().now();String target;AttachWatch expected;
            synchronized (DanpungPendingSwitch.class) {
                if(watch==null||watch.btAt[step]>=0)return;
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
        if(state==255||state==7)return 1; // OFF, PRESYSTEMOFF
        if(state==0)return 0;             // ACCON
        return -1;                       // leave an existing decision alone in transitional states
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
            apWaitRevision++;apWaitValid=false;
            cancelCpDefersLocked(null,null,null);
            cpStopDefers=supersededCp=supersededLive=0;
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
    private static boolean verifiedPowerSource(Method get) throws Exception {
        String product=(String)get.invoke(null,"ro.build.product","");
        int dot=product.indexOf('.');
        if(dot<=0)return false;
        String build=product.substring(dot);
        boolean v039=".KOR.0000.V039.001.260902".equals(build)||".KOR.S5W_M.V039.001.260902".equals(build);
        if(!v039&&!".KOR.0000.V040.001.261103".equals(build)&&!".KOR.S5W_M.V040.001.261103".equals(build))
            return false;
        String active="";
        for(String key:new String[]{"ro.mobis.targetdir","ro.mobis.onebindir"}) {
            String dir=(String)get.invoke(null,key,"");
            if(dir.isEmpty())continue;
            if(dir.startsWith("/system/onebin/")) {
                int end=dir.length()-(dir.endsWith("/")?1:0);
                if(end<="/system/onebin/".length())return false;
                dir=dir.substring("/system/onebin/".length(),end);
            }
            if(!active.isEmpty()&&!active.equals(dir))return false;
            active=dir;
        }
        String family=product.substring(0,dot);
        // Both the reported EV6 product and the common update image require
        // an explicit model. Do not infer EV6 from the common Kia family.
        if("CVEV".equals(family)||"ECOKMC".equals(family))
            return !v039&&"cvev_kr".equals(active);
        if("NEEV".equals(family))return active.isEmpty()||"neev_kr".equals(active);
        if("AX1".equals(family))return active.isEmpty()||"ax1_kr".equals(active);
        if("NX4".equals(family))return active.isEmpty()||"nx4_kr".equals(active);
        if("CEEV".equals(family))return "ceev_kr".equals(active)||(v039&&active.isEmpty());
        if("ECOHMC".equals(family))return "neev_kr".equals(active);
        if("HYUNDAI".equals(family))return "ax1_kr".equals(active)||"nx4_kr".equals(active);
        return "ECOHMCSE".equals(family)&&"ceev_kr".equals(active);
    }
    private static final class BtSteps extends android.content.BroadcastReceiver implements Runnable {
        BtSteps() { }
        @Override public void run() {
            try {
                synchronized(DEVICE_LOCK) { if(btReceiver!=this)return; }
                StateFeed feed=stateFeed;
                Class<?> props=Class.forName("android.os.SystemProperties");
                Method get=props.getMethod("get",String.class,String.class);
                if(!verifiedPowerSource(get))return;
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
                Method set=props.getMethod("set",String.class,String.class);
                if(stop>=0) {
                    String key="sys.danpung.accstop",value=Integer.toString(stop);
                    if(!value.equals(get.invoke(null,key,""))) {
                        set.invoke(null,key,value);
                        if(stop==1)try {
                            String cycle="sys.danpung.accgen";
                            int last=Integer.parseInt((String)get.invoke(null,cycle,"0"));
                            int next=SwitchCore.nextEpoch(last);
                            if(next>0) {
                                set.invoke(null,cycle,Integer.toString(next));
                                // The generation is the validity fence even if a property cannot be cleared.
                                int rc=0;
                                for(String slot:new String[]{"sys.danpung.maptheme","sys.danpung.mtfirst","sys.danpung.mtaa","sys.danpung.mtcp"}) {
                                    try {
                                        if(!"".equals(get.invoke(null,slot,"")))set.invoke(null,slot,"");
                                        if(!"".equals(get.invoke(null,slot,"")))rc=7;
                                    } catch(Throwable denied) { rc=7; }
                                }
                                Log.i("DanpungTheme","maptheme v=1 ev=clear side=3 gen="+next
                                        +" seq=0 mode=-1 age=-1 rc="+rc);
                            }
                        } catch(Throwable unavailable) { /* ACC stop still applies. */ }
                    }
                    WirelessPolicy.publish(8,SystemClock.elapsedRealtime(),stop);
                    if(stop==1&&!"".equals(get.invoke(null,"sys.danpung.lighttest","")))
                        set.invoke(null,"sys.danpung.lighttest","");
                }
                if(state>=0&&state<=255)
                    set.invoke(null,"sys.danpung.accobs","1;"+state+";"+android.os.SystemClock.elapsedRealtime());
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
     
    private static void emitDevice(int[] v) { if(v==null)return;try { deviceRecord(v); } catch(Throwable ignored) { } }
    private static void deviceRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"ppdev v=1 seq="+v[0]+" line="+v[1]+" no="+v[2]+" cur="+v[3]);
    }
    private static void emitCancel(int[] v) { if(v==null)return;try { cancelRecord(v); } catch(Throwable ignored) { } }
    private static void cancelRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"conncancel v=1 seq="+v[0]+" sw="+v[1]+" cause="+v[2]+" value="+v[3]);
    }
     
    private static void tableLine(int op,int type,int status,int live,int mask,int oem,int gpm,int why,int match) {
        try {
            if(!rt().logEnabled())return;
            emitTable(new int[]{nextProbe(),op,bound(type,-1,2),bound(status,-1,15),bound(live,-1,1),bound(mask,-1,15),
                    bound(oem,-1,15),bound(gpm,-1,255),bound(why,0,16),bound(match,-1,1)});
        } catch(Throwable ignored) { }
    }
    private static void emitTable(int[] v) { if(v==null)return;try { tableRecord(v); } catch(Throwable ignored) { } }
    private static void tableRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"conntable v=1 seq="+v[0]+" op="+v[1]+" type="+v[2]+" status="+v[3]+" live="+v[4]+" mask="+v[5]
                +" oem="+v[6]+" gpm="+v[7]+" why="+v[8]+" match="+v[9]);
    }
     
    private static void otherLine(int[] record,int op,SwitchCore.Peer other,int mask,int why) {
        try {
            if(!rt().logEnabled())return;
            emitOther(new int[]{nextProbe(),record==null?0:record[0],op,bound(type(other),-1,2),bound(mask,-1,15),bound(why,0,15)});
        } catch(Throwable ignored) { }
    }
    private static void emitOther(int[] v) { if(v==null)return;try { otherRecord(v); } catch(Throwable ignored) { } }
    private static void otherRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"switchother v=1 seq="+v[0]+" sw="+v[1]+" op="+v[2]+" type="+v[3]+" mask="+v[4]+" why="+v[5]);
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
            if (selected == PP_NATIVE) return ppMatches(loader, 8) ? 5 : 0;
            if (selected == PP_V039) {
                if (!ppMatches(loader, 2)) return 3;
                if (ppMatches(loader, 7)) return 2;
            }
            if (selected != PP_V040 && ppMatches(loader, 3)) return 2;
            if (selected != PP_AX1_NX4_V040 && ppMatches(loader, 5)) return 2;
            if (selected != PP_CEEV_V039 && ppMatches(loader, 6)) return 2;
            return 1;
        } catch (Throwable unavailable) {
            return 0;
        }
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

    static int ppLayoutOf(ClassLoader loader) throws ClassNotFoundException {
        int bound = 0;
        for (String[] row : PP_V040_MEMBERS) if (boundReader(row)) bound++;
        if (bound != 0) {
            if (bound != PP_V040_MEMBERS.length || !ppMatches(loader, 8))
                throw new ClassNotFoundException("invalid PhoneProjection role table");
            return PP_NATIVE;
        }
        Class<?> service = Class.forName(PP_SERVICE, false, loader);
        try {
            Method resume = service.getDeclaredMethod("dg");
            if (resume.getReturnType() == Void.TYPE && java.lang.reflect.Modifier.isPublic(resume.getModifiers())
                    && !java.lang.reflect.Modifier.isStatic(resume.getModifiers())) {
                // CVEV keeps the V039 service but uses V040 BTCM, handler and status members.
                // Keep the legacy choice on incomplete or ambiguous declarations.
                if (ppMatches(loader, 7) && !ppMatches(loader, 2)) return PP_CVEV_V040;
                return PP_V039;
            }
        } catch (NoSuchMethodException v040) {
            // No legacy resume member.
        }
        if (ppMatches(loader, 3)) return PP_V040;
        if (ppMatches(loader, 5)) return PP_AX1_NX4_V040;
        if (ppMatches(loader, 6)) return PP_CEEV_V039;
        return PP_V039;
    }

    /** The firmware layout of the PhoneProjection that loaded context; V039 whenever it cannot be told. */
    static int ppLayout(Object context) {
        int layout = ppLayout;
        if (layout != 0) return layout;
        try {
            ClassLoader loader = context == null ? null : context.getClass().getClassLoader();
            if (loader == null) return PP_V039;
            layout = ppLayoutOf(loader);
            ppReport(layout, ppEvidence(loader, layout));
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
        int proof = ppObservation >>> 8;
        if (proof != 1 && proof != 5) throw new IllegalStateException();
        for (String[] row : PP_V040_MEMBERS) if (row[2].equals(v039)) {
            if (boundReader(row) != (layout == PP_NATIVE)) throw new IllegalStateException();
            return ppMember(row, column(layout));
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
        return layout == PP_NATIVE ? 8 : layout == PP_V039 ? 2 : layout == PP_V040 ? 3
                : layout == PP_AX1_NX4_V040 ? 5 : layout == PP_CVEV_V040 ? 7 : 6;
    }

    private static Field[] bindFields(Object context) throws Exception {
        int layout = ppLayout(context);
        int proof = ppObservation >>> 8;
        if (proof != 1 && proof != 5) throw new NoSuchMethodException("unverified PhoneProjection");
        ClassLoader loader = context.getClass().getClassLoader();
        Field[] fields = new Field[PP_V040_MEMBERS.length];
        for (int i = BTCM; i < fields.length; i++) {
            String[] row = PP_V040_MEMBERS[i];
            Class<?> owner = Class.forName(row[1], false, loader);
            String name = i < TRANSFER ? ppMember(row, column(layout)) : STATUS_FIELDS[i - TRANSFER];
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
        /** #53: Distinguish active(1), inactive(0), and Binder/service failure(-1) via DiPOManager/IDiPOManager.getDiPOConnectStatus() (with getCurrentDiPOStat host fallback). */
        private int cpStatus(Object service) throws Exception {
            ClassLoader loader=service.getClass().getClassLoader();
            if(service instanceof Context) {
                try {
                    Object dm=((Context)service).getSystemService("dipo");
                    if(dm!=null) {
                        Method m;
                        try { m=dm.getClass().getMethod("getDiPOConnectStatus"); }
                        catch(NoSuchMethodException fallback) { m=dm.getClass().getMethod("getCurrentDiPOStat"); }
                        int st=((Integer)m.invoke(dm)).intValue();
                        if(st<0)return -1;
                        return st==4?1:0;
                    }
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
                Method m;
                try { m=iface.getMethod("getDiPOConnectStatus"); }
                catch(NoSuchMethodException fallback) { m=iface.getMethod("getCurrentDiPOStat"); }
                int st=((Integer)m.invoke(dm)).intValue();
                if(st<0)return -1;
                return st==4?1:0;
            } catch(ClassNotFoundException hostFallback) {
                return held(service,"dQ")?1:0;
            } catch(NoSuchMethodException hostFallback) {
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
            if(Binder.getCallingPid()==android.os.Process.myPid())return 1;
            int uid=Binder.getCallingUid();
            return uid==0?2:uid==1000?3:uid<10000?4:5;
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
            if(st==1||st==3||st==4)return 1;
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
            return type==1&&transfer==1&&(status==2||status==3);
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
        private volatile Method readLogProperty;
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
            if (!((Boolean) stat(value, "com.daudio.app.phoneprojection.d", "dV", new Class<?>[0])).booleanValue()) return false;
            if (peer.type == 2 && peer.transfer == 1) {
                int[] rec = oemRecord(value, peer);
                if (rec == null || (rec[0] != 2 && rec[0] != 3)) return false;
                int curSt = currentStatus(value);
                if (curSt == 2 || curSt == 3) {
                    SwitchCore.Peer cur = current(value);
                    if (cur != null && cur.type == 2 && !cur.same(peer)) return false;
                }
                int mask = -1;
                try { mask = probe().holders(value); } catch (Throwable ignored) { mask = -1; }
                if (mask < 0 || (mask & 2) == 0) return false;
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
        public int switchKeep() throws Exception {
            Class<?> properties = Class.forName("android.os.SystemProperties");
            Method get = properties.getDeclaredMethod("getInt", String.class, Integer.TYPE);
            return ((Integer) get.invoke(null, "persist.danpung.switch.keep", Integer.valueOf(1))).intValue();
        }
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
            if(!immediate&&off!=0&&now>=off&&now-off<250000000L)return false;
            boolean enabled=false;
            try {
                Method get = readLogProperty;
                if(get==null) {
                    get=Class.forName("android.os.SystemProperties").getDeclaredMethod("getInt", String.class, Integer.TYPE);
                    readLogProperty=get;
                }
                int value = ((Integer) get.invoke(null, "persist.danpung.log", Integer.valueOf(-1))).intValue();
                if (value < 0) value = ((Integer) get.invoke(null, "persist.danpung.lane.log", Integer.valueOf(0))).intValue();
                enabled=value==1;
            } catch (Throwable ignored) { }
            lastDisabled=enabled?0:now;
            stateLogging=enabled;
            return enabled;
        }
        public boolean cpStopping() {
            try {
                Class<?> properties = Class.forName("android.os.SystemProperties");
                Method get = properties.getDeclaredMethod("getInt", String.class, Integer.TYPE);
                return ((Integer) get.invoke(null, "sys.danpung.cp.stopping", Integer.valueOf(0))).intValue() == 1;
            } catch (Throwable ignored) { return false; }
        }
    }
}
