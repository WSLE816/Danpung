package kr.danpung.usbexisting;

import android.app.ActivityManager;
import android.bluetooth.BluetoothAdapter;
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
    static final long CP_STOPPING_DEFER_MS = 250L;
    static final int CP_STOPPING_MAX_DEFERS = 3;
    static final String WIRED_CP_SERIAL = "danpung-wired-cp";
    private static final String TAG = "DanpungPPSwitch";
    private static int cpStopDefers;
    private static WeakReference<Object> owner;
    private static SwitchCore core;
    private static Runtime runtime;
    private static int sequence;
    private static ArrayList<WeakReference<Object>> retired;
    private static Probe probe;
    private static int probeSequence;
     
    private static HolderTable table;
    private static WeakReference<Object> tableOwner;
     
    private static Btcm btcm;
     
    private static int sppTokens, sppToken;
    private static String sppTokenAddress;
    private static long sppTokenAt;
     
    private static int[] sppPending;
    private static String sppPendingAddress;
    static final long SPP_TOKEN_MS = 2000L;
     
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
    private static String timeoutAddr;
    private static int timeoutUser = -1;
    private static int timeoutSelEpoch;

    private static WeakReference<Object> apWaitOwner;
    private static String apWaitAddr;
    private static boolean apWaitFromBt, apWaitPopup, apWaitValid;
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

    /** Numeric BTCM client getters only; never anything that changes BTCM state. Every field is -1 when unread:
     * {vendor, count, slot, hfp, prof, hfpk, acl, a2dp, stream, busy, ready, state, spp, sppst}. */
    interface Btcm {
        int[] read(Object manager, String address) throws Exception;
    }

    /** Numeric observation only. Kept apart from Runtime: nothing here reaches a switch decision. */
    interface Probe {
        int holders(Object service) throws Exception;
        int gpmStatus(Object service) throws Exception;
        int gpmMode(Object service) throws Exception;
        int caller() throws Exception;
         
        int[] front(Object service) throws Exception;
         
        int hfp(Object service, String cp, String aa) throws Exception;
         
        int reason(Object service) throws Exception;
         
        int timers(Object service) throws Exception;
         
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
    /** Every real status callback, before and independent of any tap. */
    private static void holder(Object service,SwitchCore.Peer peer,int status,long now) {
        try {
            int op;
            synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(service,true);op=h==null?HolderTable.NONE:h.report(peer,status,now); }
            if(op!=HolderTable.NONE)tableLine(op,type(peer),status,-1,-1,-1,-1,0,op==HolderTable.MISMATCH?0:1);
        } catch(Throwable ignored) { }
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
        selectionEpoch = selectionEpoch < 1 || selectionEpoch >= SwitchCore.MAX_GENERATION ? 1 : selectionEpoch + 1;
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
            if(!same(t))return;token=core.queuedObject;core.advance();core.queued=false;core.queuedObject=null;
            core.originalPending=true;core.originalObject=originalObject;
        }
        remove(t,token);
    }
    /** New selection, including an invalid replacement, supersedes our old work first. */
    public static void selectionStart(Object service) {
        try {
            Runtime r=rt();Ticket old=null;int[] record,attach=null;long now=-1L;
            try { now=r.now(); } catch(Throwable ignored) { now=-1L; }
            synchronized (DanpungPendingSwitch.class) {
                if(retired(service))return;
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
                record=traceState(6,-1,4);
            }
            cancelSppRetry(service);
            noteSwitchActivity(now,false);
            if(old!=null)remove(old,old.object);emit(record);
            if(old!=null&&old.target!=null&&old.dual&&old.otherAsked&&!old.otherEnded)otherLine(record,4,old.other,-1,4);
            attachLine(attach);
        } catch(Throwable ignored) { }
    }
     
    public static boolean selected(Object service,Object device,String address) {
        Ticket t=null;boolean skip=false,committed=false;
        connMask(service,1,device,null,null);
        try {
            t=snapshot(service);if(t==null)return false;
            Runtime r=t.runtime;SwitchCore.Peer target=r.device(device),previous=r.current(service);
            int user=r.user(service),status=r.currentStatus(service);long now=r.now();boolean tracked=false;int[] record;
            String selAddr=address!=null&&address.length()!=0?address:(target!=null&&target.address.length()!=0?target.address:null);
            synchronized (DanpungPendingSwitch.class) {
                if(timeoutOwner!=null&&timeoutOwner.get()==service
                        &&timeoutAddr!=null&&selAddr!=null&&timeoutAddr.equalsIgnoreCase(selAddr)
                        &&(timeoutUser<0||timeoutUser==user)) {
                    timeoutSelEpoch=selectionEpoch;
                }
            }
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
                    int soleWhy=sole.why!=0?sole.why:sole.entry==null||!sole.entry.peer.same(target)?12:sole.entry.status!=3||sole.oem!=3?6:sole.gpm!=6?7:sole.mask!=2?13:flight?14:lq!=0?(lq==1?8:11):address==null||"".equals(address)?15:0;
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

                self=live(service,r,target.type,user);boolean superseded;int lq=-1;
                synchronized (DanpungPendingSwitch.class) {
                    HolderTable h=tableFor(service,false);
                    if(target.type==1) {
                        superseded=supersededCp!=0&&supersededCp==t.generation;
                    } else {
                        superseded=supersededLive!=0&&supersededLive==t.generation||h==null||!h.mayAsk(2,now);
                    }
                }
                // Stock lQ (the phone stock connects after the next END) must be empty or this phone: an earlier tap, tracked
                // or not, may have asked stock for another phone and ended this session already.
                try { SwitchCore.Peer q=r.requested(service);lq=q==null?-1:"".equals(q.address)&&"".equals(q.serial)||q.same(target)?0:1; } catch(Throwable ignored) { lq=-1; }
                if(target.type==1) {
                    selfWhy=selfWhy(self,target,superseded,lq,address);
                } else {
                    selfWhy=self.why!=0?self.why:self.entry==null||!self.entry.peer.same(target)?12:self.entry.status!=3||self.oem!=3?6:self.gpm!=6?7:self.mask!=2?13:superseded?14:lq!=0?(lq==1?8:11):address==null||"".equals(address)?15:0;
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
                    if(reason==18||reason==20) {
                        tracked=empty=core.selectEmpty(target,previous,other.entry.peer,other.entry.epoch,now);
                        if(tracked&&(reason==20||(reason==18&&other!=null&&other.mask==2&&other.gpm==6))) {
                            core.endFirst=true;watch=new AttachWatch(target,core.generation,now);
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
            connHold(service,connSelect(record,reason,target,previous,status),1);emit(record);
            
            // right after stock g() returns (same thread), and the busy pass of stock f() ends the CarPlay holder.
            if(empty) { Ticket q=snapshot(service);if(q!=null&&q.generation==t.generation&&q.target==target)queue(q,q.endFirst||reason==24?0L:SwitchCore.RETRY_DELAY_MS); }
            if(committed)finishLive(service,r,target,mate,reason,now);
        } catch(Throwable ignored) {
            noteSwitchActivity(-1L,false);
            if(!committed) { skip=false;connSelect(null,16,null,null,-1);if(t!=null)failed(t); }
        }
        return skip;
    }
     
    static int dualWhy(Live own,Live mate,SwitchCore.Peer target,SwitchCore.Peer slot,boolean flight,int lq,String address) {
        if(own==null||mate==null||target==null||slot==null)return 11;
        if(own.why!=0)return own.why;
        if(own.entry==null||!own.entry.peer.same(target))return 12;
        if(own.entry.status!=3||own.oem!=3)return 6;
        if(target.type==2&&own.gpm!=6)return 7;
        if(mate.why!=0||mate.entry==null||mate.entry.status!=3||mate.oem!=3||mate.entry.peer.type==2&&mate.gpm!=6
                ||mate.entry.peer.type==own.entry.peer.type)return 9;
        if(own.mask!=3||mate.mask!=3)return 13;
        if(!slot.same(own.entry.peer)&&!slot.same(mate.entry.peer))return 16;
        if(flight)return 14;
        if(lq!=0)return lq==1?8:11;
        return address==null||"".equals(address)?15:0;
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
        if(self==null)return 11;
        if(self.why!=0)return self.why;
        if(self.entry==null||!self.entry.peer.same(target))return 12;
        if(self.entry.status!=3||self.oem!=3)return 6;
        if(self.mask!=1)return 13;
        if(superseded)return 14;
        if(lq!=0)return lq==1?8:11;
        return address==null||"".equals(address)?15:0;
    }
    /** Only the two original terminal-callback scheduling sites call this hook. */
    public static void endScheduled(Object callback,Object device,int status,Message message) {
        Ticket t=null;
        try {
            Runtime r=rt();Object service=r.callbackOwner(callback);t=snapshot(service);
            if(t==null||message==null||message.what!=0||status!=4||t.target==null) { trace(2,status,2);return; }
            SwitchCore.Peer ended=r.device(device),requested=r.requested(service);int user=r.user(service);long now=r.now();
            boolean matched=message.obj instanceof String&&messageMatches(t.target,(String)message.obj)&&user==t.target.user;
            int[] record;
            boolean confirmedSwitch;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;boolean confirmed=matched&&core.confirmScheduled(ended,status,requested,now);
                confirmedSwitch=confirmed;
                if(confirmed){
                    core.originalPending=true;core.originalObject=message.obj;
                    if(core.previous!=null&&core.previous.type==1&&core.target.type==2)core.grantHandover(now,SwitchCore.AA_AFTER_CP_END_MS);
                }
                record=traceState(2,status,confirmed?1:2);
            }
            if(confirmedSwitch)noteSwitchActivity(now,false);
            emit(record);
        } catch(Throwable ignored) { if(t!=null)failed(t); }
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
            if(user!=t.target.user||!t.target.same(r.lookup(service,t.target))||!r.paired(service,t.target))return false;
            Message message=Message.obtain();message.what=0;message.arg1=MARKER;message.arg2=t.generation;
            message.obj=new String(t.target.messageText());
            Ticket queued=null;int[] record=null;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t)||!core.confirmScheduled(ended,status,requested,now)||!core.markQueued(message.obj,now))return false;
                core.notReadyHold=true;
                core.grantHandover(now,SwitchCore.AA_AFTER_CP_END_MS);
                if(watch==null||watch.target!=core.target)watch=new AttachWatch(core.target,core.generation,core.selectedAt);
                watch.ended(now);
                queued=new Ticket(service,r,core);
                record=traceState(2,status,1);
            }
            boolean sent=false;
            try { sent=r.enqueue(service,message,SwitchCore.AA_AFTER_CP_END_MS); }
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
    }
     
    public static void ready(Object callback,Object device,int readyStatus) {
        try {
            if(readyStatus!=1||callback==null||device==null)return;
            Runtime r=rt();Object service=r.callbackOwner(callback);SwitchCore.Peer peer=r.device(device);
            if(peer!=null)cancelSppRetryPeer(service,peer);
        } catch(Throwable ignored) { }
    }
    public static void status(Object callback,Object device,int status) {
        Ticket t=null;
        int line=connStatus(device,status);
        try {
            Runtime r=rt();Object service=r.callbackOwner(callback);
            connFront(service,line,4);
            connHold(service,line,4);
            SwitchCore.Peer peer=null;Throwable unread=null;
            try { peer=r.device(device); } catch(Throwable error) { unread=error; }
            if(unread==null) {
                connEnd(service,line,peer,status); // before the table forgets the entry this END names
                holder(service,peer,status,r.now());
                freshTakeover(service,r,peer,status);
                attachStatus(peer,status,r.now());
                if(status==3&&peer!=null&&peer.address.length()!=0) {
                    synchronized (DanpungPendingSwitch.class) {
                        if(timeoutOwner!=null&&timeoutOwner.get()==service
                                &&timeoutAddr!=null&&timeoutAddr.equalsIgnoreCase(peer.address)) {
                            timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1;
                        }
                    }
                }
            }
            if(status==2||status==3)cancelSppRetry(service);
            t=snapshot(service);
            if(t==null||t.target==null) { trace(7,status,2);return; }
            if(unread!=null) { failed(t);return; }
            int user=r.user(service);long now=r.now();
            if(!t.alive(now)||user!=t.target.user) { cancel(t,6,null);return; }
            int reason=0;Object token=null,stale=null;int[] record,attach=null;boolean otherEnd=false,retime=false,wiredReactivated=false;
            synchronized (DanpungPendingSwitch.class) {
                if(!same(t))return;

                // may have been held back by the per-protocol window of an earlier tap).
                if((status==0||status==1||status==4)&&core.dual&&(core.otherAsked||core.endFirst)&&!core.otherEnded
                        &&isSameOther(core,peer)) {
                    core.otherEnd(now);core.attempts=0;otherEnd=true;
                    if(core.endFirst) {
                        core.grantHandover(now,core.target.type==1?SwitchCore.CP_AFTER_AA_END_MS:SwitchCore.AA_AFTER_CP_END_MS);
                        // The connect is timed from this END: whatever marked message is pending is withdrawn first.
                        stale=core.queued?core.queuedObject:null;core.queued=false;core.queuedObject=null;retime=true;
                        if(watch!=null&&watch.target==core.target)watch.ended(now);
                    }
                }
                if(status==2||status==3) {
                    // Same CarPlay reactivated during endFirst settling (#45): revive wait & withdraw stale end reservation
                    // so AA handover is counted 1,000 ms fresh from the final actual CarPlay END.
                    if(core.dual&&core.endFirst&&core.otherEnded&&isSameOther(core,peer)) {
                        stale=core.queued?core.queuedObject:null;
                        core.queued=false;core.queuedObject=null;
                        core.reactivateOther();
                        wiredReactivated=core.wiredCp;
                        if(watch!=null&&watch.target==core.target)watch.endAt=-1L;
                        reason=0;
                    } else if(core.dual&&core.otherEnded&&isSameOther(core,peer))reason=7;
                    else if(core.dual&&(!core.hadSchedule||!core.target.same(peer)))reason=0;
                    else if(core.target.same(peer))reason=8;
                    else if(core.hadSchedule||!core.previous.same(peer))reason=7;
                    if(reason!=0){token=core.queuedObject;core.cancel();}
                    else if(!core.dual)core.advance(); // Obsolete an in-flight earlier end observation, without extending the lease.

                    // target's own status (8) is attachStatus()'s to judge.
                    if(reason==7&&watch!=null&&watch.target==t.target&&watch.goAt<0) { attach=watch.line(AttachWatch.CLOSED,AttachWatch.NO_DISPATCH,reason,now);watch=null; }
                }
                record=traceState(reason==0?7:6,status,reason==0?1:reason);
            }
            if(reason!=0)remove(t,token);if(stale!=null)remove(t,stale);emit(record);attachLine(attach);
            if(otherEnd) {
                otherLine(record,3,t.other,-1,0);

                Ticket q=snapshot(service);
                if(q!=null&&q.generation==t.generation&&q.target==t.target)queue(q,retime?(t.target.type==1?SwitchCore.CP_AFTER_AA_END_MS:SwitchCore.AA_AFTER_CP_END_MS):SwitchCore.RETRY_DELAY_MS);
            } else if(wiredReactivated) {
                Ticket q=snapshot(service);
                if(q!=null&&q.generation==t.generation&&q.target==t.target)queue(q,SwitchCore.RETRY_DELAY_MS);
            }
        } catch(Throwable ignored) { if(t!=null)failed(t); }
    }
    public static void busy(Object service,String address,String serial) {
        Ticket t=null;
        connMask(service,2,null,address,serial);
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
            long delay=SwitchCore.RETRY_DELAY_MS;
            if(q.otherAsked&&!q.otherEnded&&!q.wiredCp) {
                delay=q.otherAskedAt+SwitchCore.OTHER_END_MS+SwitchCore.END_SLACK_MS-q.runtime.now();
                if(delay<0)delay=0;
            }
            queue(q,delay);
        } catch(Throwable ignored) { if(t!=null)failed(t); }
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
                core.otherAsked=true;core.otherAskedAt=now;h.asked(t.other.type,askEpoch,now);

                long lease=now+SwitchCore.OTHER_END_MS+SwitchCore.RETRY_WINDOW_MS;
                if(core.deadline<lease)core.deadline=lease;
                core.attempts=0;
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
                        core.otherAsked=false;core.otherAskedAt=0;core.deadline=prevDeadline;core.otherWhy=-1;
                    }
                }
            }
            otherLine(record,2,t.other,-1,12);
        }
    }
    public static void idleDispatch(Object service,String address,String serial) {
        connMask(service,3,null,address,serial);
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&t.target.identity(address,serial)) {
                long now=-1L;
                try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
                if(t.target.type==2&&t.target.wirelessPhone()) {
                    synchronized (DanpungPendingSwitch.class) {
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
    /** Only marked retries (or bounded CP teardown barrier defers) may be refused. Normal unmarked OEM messages continue when idle. */
    public static boolean beforeMessage(Object handler,Message message) {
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
                if(r.cpStopping()) {
                    boolean defer=false;
                    int curSelEpoch=0,curTicketGen=0,deferId=0;
                    SwitchCore.Peer curTarget=null;
                    boolean stampArg2=message.arg1==0&&message.arg2==0;
                    synchronized (DanpungPendingSwitch.class) {
                        if(cpStopDefers<CP_STOPPING_MAX_DEFERS) {
                            cpStopDefers++;defer=true;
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
                        try { enqueued=r.enqueue(service,copy,CP_STOPPING_DEFER_MS); } catch(Throwable ignored) { enqueued=false; }
                        if(enqueued)return false;
                        synchronized (DanpungPendingSwitch.class) { CP_DEFERS.remove(rec);cpStopDefers=0; }
                    }
                } else {
                    synchronized (DanpungPendingSwitch.class) { cpStopDefers=0; }
                }
                synchronized (DanpungPendingSwitch.class) {
                    if(owns(service)&&core.originalPending&&core.originalObject==message.obj){core.originalPending=false;core.originalObject=null;}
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
                    if(sameQueued(t,message.obj)&&cpStopDefers<CP_STOPPING_MAX_DEFERS) {
                        cpStopDefers++;defer=true;curSelEpoch=selectionEpoch;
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
                    try { enqueued=r.enqueue(service,copy,CP_STOPPING_DEFER_MS); } catch(Throwable ignored) { enqueued=false; }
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
    }

    private static void hold(Ticket t,Object object) throws Exception {
        int[] record;boolean wiredEnded=false;long now=-1L;
        if(t.wiredCp)try { now=t.runtime.now(); } catch(Throwable ignored) { now=-1L; }
        synchronized (DanpungPendingSwitch.class) {
            if(!sameQueued(t,object))return;
            core.queued=false;core.queuedObject=null;core.held=true;
            if(core.wiredCp&&!core.otherEnded&&now>=0) {
                core.otherEnd(now);core.attempts=0;wiredEnded=true;
                core.grantHandover(now,SwitchCore.AA_AFTER_CP_END_MS);
                if(watch!=null&&watch.target==core.target)watch.ended(now);
            }
            record=traceState(4,-1,2);
        }
        emit(record);
        if(wiredEnded)otherLine(record,3,t.other,0,0);
        Ticket q=snapshot(t.service);
        if(q!=null&&q.target==t.target)queue(q,t.target.type==1?SwitchCore.CP_AFTER_AA_END_MS:SwitchCore.AA_AFTER_CP_END_MS);
    }
    public static void queued(Object service,Message message) {
        try {
            if(message==null)return;
            if(message.what==4) {
                int u=-1;
                try { u=rt().user(service); } catch(Throwable ignored) { u=-1; }
                synchronized (DanpungPendingSwitch.class) {
                    timeoutOwner=service==null?null:new WeakReference<Object>(service);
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
    }
    /** #52: protect live what=4 connection timeout and popup of another phone/user/selection from a late final status. */
    public static boolean allowFinalTimeoutCancel(Object service,String address,int ppType) {
        try {
            if(service==null)return true;
            int curUser=-1;
            try { curUser=rt().user(service); } catch(Throwable ignored) { curUser=-1; }
            synchronized (DanpungPendingSwitch.class) {
                if(timeoutOwner==null||timeoutOwner.get()!=service||timeoutAddr==null)return true;
                boolean addrMatch=address!=null&&timeoutAddr.equalsIgnoreCase(address);
                boolean userMatch=timeoutUser<0||curUser<0||timeoutUser==curUser;
                boolean epochMatch=timeoutSelEpoch==selectionEpoch;
                if(addrMatch&&userMatch&&epochMatch) {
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
    }
    /** #61: consume the +1s reservation only at confirmed PPManager.connectPP delegation for the matching attempt. */
    public static void connectDelegated(Object service,int ppType,String address,String serial,int transferType) {
        try {
            if(service==null)return;
            int curUser=-1;
            try { curUser=rt().user(service); } catch(Throwable ignored) { curUser=-1; }
            long now=-1L;
            try { now=rt().now(); } catch(Throwable ignored) { now=-1L; }
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&t.target.type==ppType&&t.target.transfer==transferType
                    &&(curUser<0||t.target.user==curUser)&&t.target.identity(address,serial)) {
                cancelSppRetryIdentity(service,address,serial);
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
    }
    /** #54: record AP-ready waiting peer/options before stock dg() wipes them via b(null, false, false). */
    public static void apWaitSet(Object service,String address,boolean fromBt,boolean popup) {
        try {
            if(service==null)return;
            if(address==null||address.length()==0) {
                synchronized (DanpungPendingSwitch.class) {
                    if(apWaitOwner!=null&&apWaitOwner.get()==service) {
                        apWaitValid=false;apWaitAddr=null;apWaitFromBt=false;apWaitPopup=false;apWaitUser=-1;
                    }
                }
                return;
            }
            int u=-1;
            try { u=rt().user(service); } catch(Throwable ignored) { u=-1; }
            synchronized (DanpungPendingSwitch.class) {
                apWaitOwner=new WeakReference<Object>(service);
                apWaitAddr=address;apWaitFromBt=fromBt;apWaitPopup=popup;
                apWaitUser=u;apWaitSelEpoch=selectionEpoch;apWaitValid=true;
            }
        } catch(Throwable ignored) { }
    }
    /** #54: validate and consume AP-ready wait before stock dg() clears lF/dj()/dk(). */
    public static boolean apWaitConsume(Object service,String addr,int curUser) {
        if(service==null||addr==null||addr.length()==0)return false;
        synchronized (DanpungPendingSwitch.class) {
            if(apWaitOwner!=null&&apWaitOwner.get()==service
                    &&apWaitAddr!=null&&apWaitAddr.equalsIgnoreCase(addr)) {
                boolean valid=apWaitValid&&(apWaitUser<0||apWaitUser==curUser)&&apWaitSelEpoch==selectionEpoch;
                apWaitValid=false;apWaitAddr=null;apWaitFromBt=false;apWaitPopup=false;apWaitUser=-1;
                return valid;
            }
        }
        return true;
    }
    public static void disconnected(Object service,int reason) {
        try {
            if(reason==1)noteSwitchActivity(rt().now(),false);
            else { cancelSppRetry(service);cancel(snapshot(service),5,null,2,reason); }
        } catch(Throwable ignored) { }
    }
    public static void targetRemoved(Object service,String address,String serial) {
        try {
            boolean dropped;
            synchronized (DanpungPendingSwitch.class) {
                HolderTable h=tableFor(service,false);dropped=h!=null&&h.removed(address,serial);
                cancelCpDefersLocked(service,address,serial);
                if(apWaitOwner!=null&&apWaitOwner.get()==service&&apWaitAddr!=null
                        &&address!=null&&apWaitAddr.equalsIgnoreCase(address))apWaitValid=false;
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
    }
    public static void reset(Object service) {
        try {
            Ticket t=snapshot(service);
            // That end is the one this tap asked for, or stock is waiting on the target's SPP: the target is still wanted.

            if(t!=null&&(t.dual&&(t.otherAsked||t.endFirst)||t.notReadyHold||t.sppWait))return;
            synchronized (DanpungPendingSwitch.class) { cancelCpDefersLocked(service,null,null); }
            cancel(t,5,null,3,-1);
        } catch(Throwable ignored) { }
    }
    public static void resetAll(Object service) {
        try {
            synchronized (DanpungPendingSwitch.class) {
                nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(timeoutOwner!=null&&timeoutOwner.get()==service) { timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1; }
                if(apWaitOwner!=null&&apWaitOwner.get()==service) { apWaitValid=false; }
                HolderTable h=tableFor(service,false);if(h!=null)h.clear();
            }
        } catch(Throwable ignored) { }
        cancelSppRetry(service);
        try { cancel(snapshot(service),5,null,4,-1); } catch(Throwable ignored) { }
        attachClose(AttachWatch.GONE);
    }

    public static void sppRequest(Object service,String address,int userType) {
        try {
            long at=rt().now();
            synchronized (DanpungPendingSwitch.class) {
                sppTokens=sppTokens<1||sppTokens>=99999999?1:sppTokens+1;sppToken=sppTokens;sppTokenAddress=address;sppTokenAt=at;
            }
        } catch(Throwable ignored) { }
        try {
            if(address!=null) {
                long at=rt().now();
                synchronized (DanpungPendingSwitch.class) { if(watch!=null&&watch.target.identity(address,""))watch.sppRequested(at); }
            }
        } catch(Throwable ignored) { }
        try {
            Ticket t=snapshot(service);
            if(t!=null&&t.target!=null&&address!=null) {
                long now=t.runtime.now();
                if(t.alive(now)&&!t.sppWait&&t.target.identity(address,"")) {
                    Object token=null;int[] record=null;boolean entered=false;
                    synchronized (DanpungPendingSwitch.class) {
                        if(same(t)&&!core.sppWait) {
                            token=core.queued?core.queuedObject:null;core.queued=false;core.queuedObject=null;
                            core.sppWait=true;core.sppWaitAt=now;record=traceState(2,-1,1);entered=true;
                        }
                    }
                    if(entered) { remove(t,token);emit(record); }
                }
            }
        } catch(Throwable ignored) { }
        armSppRetry(service,address);
    }
    private static void armSppRetry(Object service,String address) {
        try {
            if(service==null||address==null)return;
            Runtime r=rt();long now=r.now();
            SwitchCore.Peer target=null;int gen=0;Object oldToken=null;
            synchronized (DanpungPendingSwitch.class) {
                if(sppSelfCall!=0)return;
                if(sppArmedTarget!=null&&sppOwner!=null&&sppOwner.get()==service&&sppArmedTarget.identity(address,"")
                        &&now>=sppArmedAt&&now-sppArmedAt<=SwitchCore.AA_AFTER_CP_END_MS) {
                    target=sppArmedTarget;gen=sppGeneration;sppArmedTarget=null;
                } else if(owns(service)&&core.target!=null&&core.target.type==2&&core.target.wirelessPhone()
                        &&core.target.identity(address,"")&&core.alive(now)) {
                    target=core.target;gen=core.generation;
                }
                if(target==null) {
                    // #51: foreign phone SPP request must not cancel an active ticket's SPP retry.
                    return;
                }
                int nextGen=gen==0?1:gen;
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
        boolean sent=false;
        try { sent=r.enqueue(service,msg,SwitchCore.SPP_RETRY_DELAY_MS); } catch(Throwable ignored) { sent=false; }
        if(!sent)cancelSppRetryIfSame(service,target,gen);
    }
    private static void deferSppRetry(Object service,Runtime r,SwitchCore.Peer target,int gen,int deferrals,long started,long now,boolean markHfpGrace) {
        if(deferrals>=SwitchCore.MAX_SPP_DEFERRALS||now<started||now+SwitchCore.SPP_DEFER_MS-started>SwitchCore.SPP_RETRY_WINDOW_MS) {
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
            sppDeferrals=deferrals+1;sppQueuedObject=nextToken;
        }
        Message defer=Message.obtain();defer.what=0;defer.arg1=SPP_RETRY_MARKER;defer.arg2=gen;defer.obj=nextToken;
        boolean enq=false;
        try { enq=r.enqueue(service,defer,SwitchCore.SPP_DEFER_MS); } catch(Throwable ignored) { enq=false; }
        if(!enq)cancelSppRetryIfSame(service,target,gen);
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
            if(now<started||now-started>SwitchCore.SPP_RETRY_WINDOW_MS) {
                synchronized (DanpungPendingSwitch.class) {
                    if(sppOwner!=null&&sppOwner.get()==service&&sppRetryTarget==target&&sppGeneration==gen)sppRetryExhausted=true;
                }
                return;
            }
            // #7: separate transient query failures (defer +1s within 12s / 4-defer budget) from definite aborts.
            int curUser;
            try { curUser=r.user(service); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,now,false);return; }
            if(curUser!=target.user) { cancelSppRetryIfSame(service,target,gen);return; }
            SwitchCore.Peer found;
            try { found=r.lookup(service,target); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,now,false);return; }
            if(!target.same(found)) { cancelSppRetryIfSame(service,target,gen);return; }
            boolean isPaired;
            try { isPaired=r.paired(service,target); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,now,false);return; }
            if(!isPaired) { cancelSppRetryIfSame(service,target,gen);return; }
            int[] rec;
            try { rec=r.oemRecord(service,target); }
            catch(Throwable ignored) { deferSppRetry(service,r,target,gen,deferrals,started,now,false);return; }
            if(rec!=null&&(rec[1]==1||rec[0]==2||rec[0]==3)) { cancelSppRetryIfSame(service,target,gen);return; }
            // #53 + obs A: check mask < 0 BEFORE bitwise (mask & 3); unknown defers +1s, never aborts.
            int mask=-1;
            try { mask=probe().holders(service); } catch(Throwable ignored) { mask=-1; }
            if(mask<0) { deferSppRetry(service,r,target,gen,deferrals,started,now,false);return; }
            if((mask&3)!=0) { cancelSppRetryIfSame(service,target,gen);return; }
            int action=-1;
            try { action=probe().btcmSppAction(service,target.address); } catch(Throwable ignored) { action=-1; }
            if(action<0) { deferSppRetry(service,r,target,gen,deferrals,started,now,false);return; }
            int grace;
            synchronized (DanpungPendingSwitch.class) { grace=sppHfpGrace; }
            boolean deferNow=action==1||action==2||(action==3&&grace==0);
            if(deferNow) {
                deferSppRetry(service,r,target,gen,deferrals,started,now,action==3);
                return;
            }
            int nextRetries=retries+1;
            Object nextToken=nextRetries<SwitchCore.MAX_SPP_RETRIES?new String(target.messageText()):null;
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
                if(keep&&!r.enqueue(service,next,SwitchCore.SPP_RETRY_DELAY_MS))cancelSppRetryIfSame(service,target,gen);
            }
        } catch(Throwable ignored) { }
    }
    private static void cancelSppRetryIfSame(Object service,SwitchCore.Peer target,int gen) {
        Object token=null;Runtime r=null;
        synchronized (DanpungPendingSwitch.class) {
            if(sppOwner==null||sppOwner.get()!=service||sppRetryTarget!=target||sppGeneration!=gen)return;
            r=runtime;token=sppQueuedObject;
            sppArmedTarget=null;sppRetryTarget=null;sppQueuedObject=null;sppRetries=0;sppDeferrals=0;sppHfpGrace=0;sppRetryExhausted=false;
            if(sppOwner!=null) { sppOwner.clear();sppOwner=null; }
        }
        if(token!=null&&service!=null&&r!=null)try { r.remove(service,token); } catch(Throwable ignored) { }
    }
    private static void cancelSppRetry(Object service) {
        Object token=null;Runtime r=null;
        synchronized (DanpungPendingSwitch.class) {
            if(service!=null&&(sppOwner==null||sppOwner.get()!=service))return;
            r=runtime;token=sppQueuedObject;
            sppArmedTarget=null;sppRetryTarget=null;sppQueuedObject=null;sppRetries=0;sppDeferrals=0;sppHfpGrace=0;sppRetryExhausted=false;
            if(sppOwner!=null) { sppOwner.clear();sppOwner=null; }
        }
        if(token!=null&&service!=null&&r!=null)try { r.remove(service,token); } catch(Throwable ignored) { }
    }
    private static void cancelSppRetryPeer(Object service,SwitchCore.Peer peer) {
        boolean match;
        synchronized (DanpungPendingSwitch.class) {
            match=sppOwner!=null&&sppOwner.get()==service
                    &&(sppRetryTarget!=null&&sppRetryTarget.same(peer)||sppArmedTarget!=null&&sppArmedTarget.same(peer));
        }
        if(match)cancelSppRetry(service);
    }
    private static void cancelSppRetryIdentity(Object service,String address,String serial) {
        boolean match;
        synchronized (DanpungPendingSwitch.class) {
            match=sppOwner!=null&&sppOwner.get()==service
                    &&(sppRetryTarget!=null&&sppRetryTarget.identity(address,serial)
                    ||sppArmedTarget!=null&&sppArmedTarget.identity(address,serial));
        }
        if(match)cancelSppRetry(service);
    }
    public static void destroyed(Object service) {
        cancelSppRetry(service);
        try {
            Runtime r=rt();Ticket t=null;Object token=null;int[] record;
            synchronized (DanpungPendingSwitch.class) {
                if(service==null)return;
                nextSelectionEpochLocked();
                cancelCpDefersLocked(service,null,null);
                if(timeoutOwner!=null&&timeoutOwner.get()==service) { timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1; }
                if(apWaitOwner!=null&&apWaitOwner.get()==service) { apWaitValid=false; }
                cpStopDefers=0;
                if(retired==null)retired=new ArrayList<WeakReference<Object>>();
                if(!retired(service))retired.add(new WeakReference<Object>(service));
                if(owns(service)){t=new Ticket(service,r,core);token=core.queuedObject;core.cancel();owner.clear();owner=null;core=null;}
                if(tableOwner!=null&&tableOwner.get()==service){tableOwner.clear();tableOwner=null;table=null;}
                record=traceState(6,-1,5);
            }
            remove(t,token);emit(record);
        } catch(Throwable ignored) { }
        attachClose(AttachWatch.GONE);
    }
    private static void failed(Ticket t) { try { cancel(t,11,null); } catch(Throwable ignored) { } }
    /** External/IPC-capable queries are always outside the helper monitor. */
    private static int invalid(Ticket t) throws Exception {
        Runtime r=t.runtime;
        long now=r.now();
        if(!t.alive(now))return 6;
        if(t.dual&&t.otherAsked&&!t.otherEnded&&(now<t.otherAskedAt||now-t.otherAskedAt>SwitchCore.OTHER_END_MS))return 13;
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
    private static void queue(Ticket t) throws Exception { queue(t,SwitchCore.RETRY_DELAY_MS); }
    private static void queue(Ticket t,long delay) throws Exception {
        if(t.target==null||!t.confirmed||t.queued||t.originalPending||t.sppWait)return;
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
     
    private static void connMask(Object service,int site,Object device,String address,String serial) {
        try {
            Runtime r=rt();if(!r.logEnabled())return;
            Probe p=probe();int mask=-1,gpm=-1,mode=-1,current=-1;SwitchCore.Peer target=null;
            try { mask=bound(p.holders(service),-1,15); } catch(Throwable ignored) { }
            try { gpm=bound(p.gpmStatus(service),-1,255); } catch(Throwable ignored) { }
            try { mode=bound(p.gpmMode(service),-1,255); } catch(Throwable ignored) { }
            try { current=bound(r.currentStatus(service),-1,15); } catch(Throwable ignored) { }
            try {
                target=device!=null?r.device(device):r.lookup(service,new SwitchCore.Peer(address,serial,0,0,r.user(service)));
            } catch(Throwable ignored) { }
            int same=-1;SwitchCore.Peer slot=null;
            try { slot=r.current(service);same=samePeer(slot,target,address,serial); } catch(Throwable ignored) { }
            int seq=nextProbe();
            emitMask(new int[]{seq,site,mask,gpm,mode,type(target),transfer(target),current,same});
            emitDevice(new int[]{seq,3,target!=null?deviceNumber(target):deviceNumber(address),deviceNumber(slot)});
            connFront(service,seq,site);
        } catch(Throwable ignored) { }
    }
    /** 1 target is the lP peer, 0 it is another phone, -1 nothing comparable. A missing database row still has f()'s arguments. */
    private static int samePeer(SwitchCore.Peer current,SwitchCore.Peer target,String address,String serial) {
        if(current==null)return -1;
        String a=SwitchCore.Peer.clean(target!=null?target.address:address),s=SwitchCore.Peer.clean(target!=null?target.serial:serial);
        return !current.comparable(a,s)?-1:current.identity(a,s)?1:0;
    }
    /** C4: who reported which peer. */
    private static int connStatus(Object device,int status) {
        try {
            Runtime r=rt();if(!r.logEnabled())return 0;
            SwitchCore.Peer peer=null;int caller=0;
            try { peer=r.device(device); } catch(Throwable ignored) { }
            try { caller=bound(probe().caller(),0,5); } catch(Throwable ignored) { }
            int seq=nextProbe();
            emitStatus(new int[]{seq,bound(status,-1,15),type(peer),transfer(peer),caller});
            emitDevice(new int[]{seq,2,deviceNumber(peer),0});
            return seq;
        } catch(Throwable ignored) { return 0; }
    }
     
    private static void connFront(Object service,int seq,int site) {
        try {
            Runtime r=rt();if(seq<=0||!r.logEnabled())return;
            Probe p=probe();int top=-1,under=-1,hfp=-1,slot=-1,keep=-1;HolderTable.Entry cp,aa;
            try { int[] f=p.front(service);if(f!=null&&f.length==2) { top=bound(f[0],-1,3);under=bound(f[1],-1,3); } } catch(Throwable ignored) { }
            synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(service,false);cp=h==null?null:h.get(1);aa=h==null?null:h.get(2); }
            try { hfp=bound(p.hfp(service,cp==null?null:cp.peer.address,aa==null?null:aa.peer.address),-1,3); } catch(Throwable ignored) { }
            try { slot=bound(type(r.current(service)),-1,4); } catch(Throwable ignored) { }
            try { int k=r.switchKeep();keep=k==0||k==1?k:-1; } catch(Throwable ignored) { }
            emitFront(new int[]{seq,site,top,under,hfp,slot,keep,cp==null?0:bound(cp.status,0,15),aa==null?0:bound(aa.status,0,15)});
        } catch(Throwable ignored) { }
    }
    private static void emitFront(int[] v) { if(v==null)return;try { frontRecord(v); } catch(Throwable ignored) { } }
    private static void frontRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connfront v=1 seq="+v[0]+" site="+v[1]+" top="+v[2]+" under="+v[3]+" hfp="+v[4]+" slot="+v[5]
                +" keep="+v[6]+" cp="+v[7]+" aa="+v[8]);
    }
     
    private static void connHold(Object service,int seq,int site) {
        try {
            Runtime r=rt();if(seq<=0||!r.logEnabled())return;
            Probe p=probe();int lq=-1,eu=-1,t4=-1;HolderTable.Entry cp,aa;
            try { SwitchCore.Peer q=r.requested(service);lq=q==null?-1:bound(q.type,0,2); } catch(Throwable ignored) { }
            try { eu=bound(p.reason(service),-1,9); } catch(Throwable ignored) { }
            try { t4=p.timers(service)==0?0:1; } catch(Throwable ignored) { }
            synchronized (DanpungPendingSwitch.class) { HolderTable h=tableFor(service,false);cp=h==null?null:h.get(1);aa=h==null?null:h.get(2); }
            emitHold(new int[]{seq,site,lq,eu,t4,up(cp==null?-1L:cp.since),up(cp==null?-1L:cp.seen),up(aa==null?-1L:aa.since),up(aa==null?-1L:aa.seen)});
        } catch(Throwable ignored) { }
    }
    /** Uptime in ms for a line: -1 none, capped. */
    private static int up(long value) { return value<0?-1:value>99999999L?99999999:(int)value; }
    private static void emitHold(int[] v) { if(v==null)return;try { holdRecord(v); } catch(Throwable ignored) { } }
    private static void holdRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connhold v=1 seq="+v[0]+" site="+v[1]+" lq="+v[2]+" eu="+v[3]+" t4="+v[4]+" cps="+v[5]+" cpl="+v[6]+" aas="+v[7]+" aal="+v[8]);
    }
     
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
    private static void emitMask(int[] v) { if(v==null)return;try { maskRecord(v); } catch(Throwable ignored) { } }
    private static void maskRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"connmask v=1 seq="+v[0]+" site="+v[1]+" mask="+v[2]+" gpm="+v[3]+" mode="+v[4]
                +" type="+v[5]+" transfer="+v[6]+" cur="+v[7]+" same="+v[8]);
    }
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
    /** Host tests only. */
    static void resetDevices() { synchronized (DEVICE_LOCK) { for(int i=0;i<deviceKeys.length;i++)deviceKeys[i]=null;deviceCount=0; } }
     
    private static final Object SWITCH_PROP_LOCK = new Object();
    private static int switchPropSeq;
    private static int switchPickSeq, switchPickType;
    private static long switchPickUp;
    private static int switchPropInit;
    private static java.util.concurrent.LinkedBlockingQueue<String> switchPropQueue;
    private static Thread switchPropThread;
    static final String PROP_SWITCH = "sys.danpung.ppswitch";
    private static final class SwitchPropWorker extends Thread {
        private final java.util.concurrent.LinkedBlockingQueue<String> queue;
        SwitchPropWorker(java.util.concurrent.LinkedBlockingQueue<String> queue) {
            super("danpung-ppswitch");
            this.queue = queue;
        }
        @Override public void run() {
            while (true) {
                try {
                    String next = queue.take();
                    Class.forName("android.os.SystemProperties").getMethod("set", String.class, String.class)
                            .invoke(null, PROP_SWITCH, next);
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable ignored) { }
            }
        }
    }
    /** Non-identifying sequence + uptime when PhoneProjection itself initiates or tears down a switch (T1b health guard). */
    static void noteSwitchActivity(long nowMs, boolean initOnly) {
        noteSwitchActivity(nowMs, initOnly, 0);
    }
    private static void noteSwitchActivity(long nowMs, boolean initOnly, int selectedType) {
        try {
            final String value;
            synchronized (SWITCH_PROP_LOCK) {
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
                value = "v2;" + switchPropSeq + ";" + Math.max(0L, nowMs) + ";"
                        + switchPickSeq + ";" + switchPickUp + ";" + switchPickType;
                if (switchPropQueue == null) switchPropQueue = new java.util.concurrent.LinkedBlockingQueue<String>(32);
                if (switchPropThread == null || !switchPropThread.isAlive()) {
                    Thread writer = new SwitchPropWorker(switchPropQueue);
                    writer.setDaemon(true);
                    writer.start();
                    switchPropThread = writer;
                }
                while (!switchPropQueue.offer(value)) switchPropQueue.poll();
            }
        } catch (Throwable ignored) { }
    }
    static final String DEVICE_ASK = "kr.danpung.ppdev.NUMBER";
    static final String DEVICE_ASK_PERMISSION = "android.permission.INTERACT_ACROSS_USERS_FULL";
    static final int DEVICE_ANSWER_BASE = 100;
    private static Object deviceReceiver;
    private static WeakReference<Object> deviceReceiverOwner;
    /** The receiver runs on this own thread, never on PP's main thread: an ordered broadcast that a busy main thread holds
     * past the broadcast timeout would make the Activity Manager report PP as not responding. One for the process. */
    private static Handler deviceHandler;
    public static void attachDevices(Object owner) {
        try {
            if(!(owner instanceof Context))return;
            Handler handler;
            synchronized (DEVICE_LOCK) {
                if(deviceReceiver!=null)return;
                if(deviceHandler==null) {
                    android.os.HandlerThread thread=new android.os.HandlerThread("DanpungPPDev");
                    thread.start();deviceHandler=new Handler(thread.getLooper());
                }
                handler=deviceHandler;
            }
            DeviceAsk receiver=new DeviceAsk();
            ((Context)owner).registerReceiver(receiver,new android.content.IntentFilter(DEVICE_ASK),DEVICE_ASK_PERMISSION,handler);
            synchronized (DEVICE_LOCK) { deviceReceiver=receiver;deviceReceiverOwner=new WeakReference<Object>(owner); }
            attachBtSteps(owner,handler);
            noteSwitchActivity(0L,true);
        } catch(Throwable ignored) { }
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
            String addr;long at;
            synchronized (DanpungPendingSwitch.class) {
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
                if(addr!=freshBondAddr)return;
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
    private static void attachBtSteps(Object owner,Handler handler) {
        try {
            synchronized (DEVICE_LOCK) { if(btReceiver!=null)return; }
            android.content.IntentFilter filter=new android.content.IntentFilter(ACTION_ACL_CONNECTED);
            filter.addAction(ACTION_UUID);
            filter.addAction(ACTION_HFP_STATE);
            filter.addAction(ACTION_BTCM_STATE);
            filter.addAction(ACTION_BOND_STATE);
            filter.addAction(ACTION_ACC);
            filter.addAction("android.intent.action.SCREEN_ON");
            BtSteps receiver=new BtSteps();
            ((Context)owner).registerReceiver(receiver,filter,null,handler);
            synchronized (DEVICE_LOCK) { btReceiver=receiver; }
            handler.post(receiver);
        } catch(Throwable ignored) { }
    }
    private static void detachBtSteps(Object owner) {
        try {
            Object receiver;
            synchronized (DEVICE_LOCK) { receiver=btReceiver;btReceiver=null; }
            if(receiver!=null)((Context)owner).unregisterReceiver((android.content.BroadcastReceiver)receiver);
        } catch(Throwable ignored) { }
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
            long now=rt().now();String target;
            synchronized (DanpungPendingSwitch.class) {
                if(watch==null||watch.btAt[step]>=0)return;
                if(step!=AttachWatch.BT_RF) {
                    if(address!=null&&watch.target.identity(address,""))watch.bt(step,now);
                    return;
                }
                target=watch.target.address;
            }
            Object owner;
            synchronized (DEVICE_LOCK) { owner=deviceReceiverOwner==null?null:deviceReceiverOwner.get(); }
            if(owner==null||target==null||target.length()==0||probe().btcmSppAction(owner,target)!=2)return;
            synchronized (DanpungPendingSwitch.class) { if(watch!=null&&watch.target.identity(target,""))watch.bt(AttachWatch.BT_RF,now); }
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
    // PhoneProjection is built independently of the AA/CP helpers. Only sample
    // registered builds with the same MicomPowerService state table. A shared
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
        if("NEEV".equals(family))return active.isEmpty()||"neev_kr".equals(active);
        if("AX1".equals(family))return active.isEmpty()||"ax1_kr".equals(active);
        if("NX4".equals(family))return active.isEmpty()||"nx4_kr".equals(active);
        if("CEEV".equals(family))return v039&&(active.isEmpty()||"ceev_kr".equals(active));
        if("ECOHMC".equals(family))return "neev_kr".equals(active);
        if("HYUNDAI".equals(family))return "ax1_kr".equals(active)||"nx4_kr".equals(active);
        return v039&&"ECOHMCSE".equals(family)&&"ceev_kr".equals(active);
    }
    private static final class BtSteps extends android.content.BroadcastReceiver implements Runnable {
        BtSteps() { }
        @Override public void run() {
            try {
                synchronized(DEVICE_LOCK) { if(btReceiver!=this)return; }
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
                Method set=props.getMethod("set",String.class,String.class);
                if(stop>=0) {
                    String key="sys.danpung.accstop",value=Integer.toString(stop);
                    if(!value.equals(get.invoke(null,key,"")))set.invoke(null,key,value);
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
        try {
            Object receiver;
            synchronized (DEVICE_LOCK) {
                if(owner==null||deviceReceiver==null||deviceReceiverOwner==null||deviceReceiverOwner.get()!=owner)return;
                receiver=deviceReceiver;deviceReceiver=null;deviceReceiverOwner=null;
            }
            ((Context)owner).unregisterReceiver((android.content.BroadcastReceiver)receiver);
        } catch(Throwable ignored) { }
        detachBtSteps(owner);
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
     
    public static void sppBefore(Object manager,String address) {
        try {
            if(manager==null||address==null||!rt().logEnabled())return;
            long now=rt().now();int[] in;
            try { in=btcm().read(manager,address); } catch(Throwable ignored) { in=null; }
            if(in==null||in.length!=14) { in=new int[14];for(int i=0;i<14;i++)in[i]=-1; }
            int[] model=SppPreconditionModel.predict(in[1],in[2],in[3],in[5],in[0]<0?-1:in[0]==76?1:0,in[9]);
            int seq=nextProbe(),tok=0,phase;
            synchronized (DanpungPendingSwitch.class) {
                if(sppToken!=0&&address.equalsIgnoreCase(sppTokenAddress)&&now>=sppTokenAt&&now-sppTokenAt<=SPP_TOKEN_MS)tok=sppToken;
                sppToken=0;sppTokenAddress=null;
                phase=core==null?0:core.phase();
                sppPending=new int[]{seq,model[0],model[1],model[2],model[3]};sppPendingAddress=address;
            }
            emitSppIn(new int[]{seq,tok,phase,bound(in[0],-1,65535),bound(in[1],-1,2),bound(in[2],-1,2),bound(in[3],-1,2),bound(in[4],-1,7),bound(in[5],-1,3)});
            emitSppState(new int[]{seq,bound(in[6],-1,1),bound(in[7],-1,3),bound(in[8],-1,2),bound(in[9],-1,1),bound(in[10],-1,1),
                    bound(in[11],-1,255),bound(in[12],-1,1),bound(in[13],-1,255)});
            int no=0;try { no=deviceNumber(address); } catch(Throwable ignored) { }
            emitDevice(new int[]{seq,4,no,0});
        } catch(Throwable ignored) { }
    }
     
    public static void sppAfter(String address,boolean ret) {
        try {
            if(!rt().logEnabled())return;
            int[] pending;
            synchronized (DanpungPendingSwitch.class) {
                pending=address!=null&&address.equals(sppPendingAddress)?sppPending:null;sppPending=null;sppPendingAddress=null;
            }
            int r=ret?1:0;
            if(pending==null)pending=new int[]{nextProbe(),0,0,-1,-1};
            emitSppCheck(new int[]{pending[0],pending[1],pending[2],pending[3],pending[4],r,pending[4]<0?-1:pending[4]==r?0:1});
        } catch(Throwable ignored) { }
    }
    private static Btcm btcm() {
        synchronized (DanpungPendingSwitch.class) { if(btcm==null)btcm=new ReflectBtcm();return btcm; }
    }
    static void useBtcm(Btcm value) { synchronized (DanpungPendingSwitch.class) { btcm=value;sppToken=0;sppTokenAddress=null;sppPending=null;sppPendingAddress=null; } }
    private static void emitSppIn(int[] v) { if(v==null)return;try { sppInRecord(v); } catch(Throwable ignored) { } }
    private static void sppInRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"sppin v=1 seq="+v[0]+" tok="+v[1]+" tphase="+v[2]+" vendor="+v[3]+" count="+v[4]+" slot="+v[5]+" hfp="+v[6]+" prof="+v[7]+" hfpk="+v[8]);
    }
    private static void emitSppState(int[] v) { if(v==null)return;try { sppStateRecord(v); } catch(Throwable ignored) { } }
    private static void sppStateRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"sppstate v=1 seq="+v[0]+" acl="+v[1]+" a2dp="+v[2]+" stream="+v[3]+" busy="+v[4]+" ready="+v[5]+" state="+v[6]+" spp="+v[7]+" sppst="+v[8]);
    }
    private static void emitSppCheck(int[] v) { if(v==null)return;try { sppCheckRecord(v); } catch(Throwable ignored) { } }
    private static void sppCheckRecord(int[] v) {
        if(!rt().logEnabled())return;
        Log.i(TAG,"sppcheck v=1 seq="+v[0]+" path="+v[1]+" branch="+v[2]+" pre="+v[3]+" pret="+v[4]+" ret="+v[5]+" mismatch="+v[6]);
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
    static void useProbe(Probe value) { synchronized (DanpungPendingSwitch.class) { probe=value;probeSequence=0; } }
    static void useRuntime(Runtime value) {
        Ticket old=null;Object oldSppSvc=null,oldSppTok=null;Runtime oldRt=null;
        synchronized (DanpungPendingSwitch.class) {
            if(owner!=null&&owner.get()!=null&&core!=null)old=new Ticket(owner.get(),runtime,core);
            if(sppOwner!=null&&sppOwner.get()!=null&&sppQueuedObject!=null){oldSppSvc=sppOwner.get();oldSppTok=sppQueuedObject;oldRt=runtime;}
            if(core!=null)core.cancel();owner=null;core=null;runtime=value;sequence=0;retired=null;table=null;tableOwner=null;supersededCp=0;supersededLive=0;watch=null;cpStopDefers=0;
            sppOwner=null;sppArmedTarget=null;sppRetryTarget=null;sppQueuedObject=null;sppRetries=0;sppDeferrals=0;sppHfpGrace=0;sppSelfCall=0;sppRetryExhausted=false;
            selectionEpoch=0;cpDeferSeq=0;CP_DEFERS.clear();
            timeoutOwner=null;timeoutObj=null;timeoutAddr=null;timeoutUser=-1;timeoutSelEpoch=0;
            apWaitOwner=null;apWaitAddr=null;apWaitFromBt=false;apWaitPopup=false;apWaitValid=false;apWaitUser=-1;apWaitSelEpoch=0;
            freshBondAddr=null;freshBondAt=-1L;clearEarlyCpLocked();
        }
        if(old!=null)remove(old,old.object);
        if(oldSppSvc!=null&&oldSppTok!=null&&oldRt!=null)try { oldRt.remove(oldSppSvc,oldSppTok); } catch(Throwable ignored) { }
    }

    static final String PP = "com.daudio.app.phoneprojection.";
    static final String PP_SERVICE = PP + "wireless.service.WirelessPhoneProjectionService";
    static final String PP_STATUS = PP + "wireless.info.WPPDeviceStatusInfo";
    static final String PP_HANDLER = PP + "wireless.service.l";
    static final String PP_BTCM = PP + "c.b";
    static final int PP_V039 = 39, PP_V040 = 40, PP_AX1_NX4_V040 = 140, PP_CEEV_V039 = 139;
    /**
     * PhoneProjection V039 -> V040 for every stock member read by name: {kind (F field, M method), declaring class,
     * V039 name, NEEV V040 name, declared/return type, AX1/NX4 V040 name, CEEV V039 name}. The names collide across firmwares (V039 lN is V040 lL while
     * V040 lN is V039 lP; V039 jN is V040 jP while V040 jP is V039 jN; V040 also has an unrelated jO()V), so a layout is
     * decided once and only that firmware's exact name is used, never one name and then the other.
     */
    static final String[][] PP_V040_MEMBERS = {
        {"M", PP_SERVICE, "dg", "dd", "void", "dd", "dd"},
        {"F", PP_BTCM, "xy", "xz", "com.broadcom.bt.hfdevice.hfbtcm.HfDeviceBTCMManager", "xx", "xw"},
        {"F", PP_HANDLER, "Gv", "Gw", PP_SERVICE, "Gw", "Gv"},
        {"F", PP_SERVICE, "lN", "lL", "java.util.List", "lL", "lL"},
        {"F", PP_SERVICE, "lO", "lM", PP_HANDLER, "lM", "lM"},
        {"F", PP_SERVICE, "lP", "lN", PP_STATUS, "lN", "lN"},
        {"F", PP_SERVICE, "lQ", "lO", PP_STATUS, "lO", "lO"},
        {"M", PP_STATUS, "iU", "iW", "int", "iW", "iU"},
        {"M", PP_STATUS, "jN", "jP", "int", "jP", "jN"},
        {"M", PP_STATUS, "jO", "jQ", "int", "jQ", "jO"},
        {"M", PP_STATUS, "jP", "jR", "int", "jR", "jP"},
    };
    /** Selected from the complete table for this PhoneProjection process. */
    private static volatile int ppLayout;

    private static boolean ppMatches(ClassLoader loader, int column) {
        try {
            for (String[] row : PP_V040_MEMBERS) {
                Class<?> owner = Class.forName(row[1], false, loader);
                Class<?> type;
                int modifiers;
                if ("M".equals(row[0])) {
                    Method method = owner.getDeclaredMethod(row[column]);
                    modifiers = method.getModifiers();
                    if (!java.lang.reflect.Modifier.isPublic(modifiers)) return false;
                    type = method.getReturnType();
                } else {
                    Field field = owner.getDeclaredField(row[column]);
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
        Class<?> service = Class.forName(PP_SERVICE, false, loader);
        try {
            Method resume = service.getDeclaredMethod("dg");
            if (resume.getReturnType() == Void.TYPE && java.lang.reflect.Modifier.isPublic(resume.getModifiers())
                    && !java.lang.reflect.Modifier.isStatic(resume.getModifiers())) return PP_V039;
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
        } catch (Throwable notPhoneProjection) {
            return PP_V039;
        }
        ppLayout = layout;
        return layout;
    }

    /** A stock member's name on this PhoneProjection: the V039 name as written, or its V040 replacement. */
    static String ppName(Object context, String v039) {
        int layout = ppLayout(context);
        if (layout == PP_V039) return v039;
        int column = layout == PP_V040 ? 3 : layout == PP_AX1_NX4_V040 ? 5 : 6;
        for (String[] row : PP_V040_MEMBERS) if (row[2].equals(v039)) return row[column];
        return v039;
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
        private static final String CP_SCREEN = "com.daudio.app.dipo.ui.DipoActivity";
        private static final String AA_SCREEN = "com.google.android.projection.sink.ui.MainActivity";
        private static final String POPUP = "com.daudio.app.phoneprojection.wireless.popup.WirelessAlertDialogActivity";
        /** The same task list stock PP reads for its own top-activity checks (a/b.C). */
        public int[] front(Object service) throws Exception {
            ActivityManager manager=(ActivityManager)((Context)service).getSystemService("activity");
            List<ActivityManager.RunningTaskInfo> tasks=manager.getRunningTasks(2);
            int[] v=new int[2];
            if(tasks==null)throw new IllegalArgumentException();
            for(int i=0;i<2&&i<tasks.size();i++) {
                ActivityManager.RunningTaskInfo task=tasks.get(i);
                String name=task==null||task.topActivity==null?null:task.topActivity.getClassName();
                v[i]=CP_SCREEN.equals(name)?1:AA_SCREEN.equals(name)?2:POPUP.equals(name)?3:0;
            }
            return v;
        }
         
        public int hfp(Object service,String cp,String aa) throws Exception {
            Class<?> helper=Class.forName("com.daudio.app.phoneprojection.c.b",false,service.getClass().getClassLoader());
            Object holder=helper.getMethod("gu").invoke(null);
            if(holder==null)throw new IllegalArgumentException();
            Field field=helper.getDeclaredField(ppName(service,"xy"));field.setAccessible(true);
            Object manager=field.get(holder);
            if(manager==null)throw new IllegalArgumentException();
            Object device=manager.getClass().getMethod("IbtcmGetHfpConnectedDevice").invoke(manager);
            if(!(device instanceof BluetoothDevice))return 0;
            String address=((BluetoothDevice)device).getAddress();
            if(address==null)return 0;
            return cp!=null&&address.equalsIgnoreCase(cp)?1:aa!=null&&address.equalsIgnoreCase(aa)?2:3;
        }
        /** Stock wireless/a/f.eu(), the public static getter the stock status callback itself reads. */
        public int reason(Object service) throws Exception {
            Method method=Class.forName("com.daudio.app.phoneprojection.wireless.a.f",false,service.getClass().getClassLoader()).getMethod("eu");
            return ((Integer)method.invoke(null)).intValue();
        }
        /** The service handler lO, asked whether the tracked what=4 (or any what=4) is pending. */
        public int timers(Object service) throws Exception {
            Field field=service.getClass().getDeclaredField(ppName(service,"lO"));field.setAccessible(true);
            Object handler=field.get(service);
            if(!(handler instanceof Handler))throw new IllegalArgumentException();
            Object obj=null;
            synchronized (DanpungPendingSwitch.class) {
                if(timeoutOwner!=null&&timeoutOwner.get()==service)obj=timeoutObj;
            }
            Handler h=(Handler)handler;
            if(obj!=null) {
                try { return h.hasMessages(4,obj)?1:0; } catch(NoSuchMethodError ignored) { }
            }
            return h.hasMessages(4)?1:0;
        }
        public int btcmSppAction(Object service,String address) throws Exception {
            if(address==null||"".equals(address))return 0;
            Class<?> helper=Class.forName("com.daudio.app.phoneprojection.c.b",false,service.getClass().getClassLoader());
            Object holder=helper.getMethod("gu").invoke(null);
            if(holder==null)throw new IllegalArgumentException();
            Field field=helper.getDeclaredField(ppName(service,"xy"));field.setAccessible(true);
            Object manager=field.get(holder);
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
            Class<?> ic=info.getClass();
            int type=((Integer)ic.getMethod(ppName(info,"jN")).invoke(info)).intValue();
            int transfer=((Integer)ic.getMethod(ppName(info,"iU")).invoke(info)).intValue();
            int status=((Integer)ic.getMethod(ppName(info,"jO")).invoke(info)).intValue();
            return type==1&&transfer==1&&(status==2||status==3);
        }
        public int wiredCp(Object service) throws Exception {
            int cp=cpStatus(service);
            if(cp<=0)return cp;
            Field lpField=service.getClass().getDeclaredField(ppName(service,"lP"));lpField.setAccessible(true);
            if(wirelessCpActive(lpField.get(service)))return 0;
            Field lnField=service.getClass().getDeclaredField(ppName(service,"lN"));lnField.setAccessible(true);
            Object raw=lnField.get(service);
            if(raw instanceof List) {
                List<?> list=(List<?>)raw;
                synchronized (list) {
                    for(int i=0;i<list.size();i++)if(wirelessCpActive(list.get(i)))return 0;
                }
            }
            return 1;
        }
    }

    private static final class ReflectBtcm implements Btcm {
        ReflectBtcm() { }

        private static Object get(Object manager,String name) throws Exception { return manager.getClass().getMethod(name).invoke(manager); }
        private static String address(Object device) { return device instanceof BluetoothDevice?((BluetoothDevice)device).getAddress():null; }
        private static int who(Object device,String target) {
            String a=address(device);return a==null?0:a.equalsIgnoreCase(target)?1:2;
        }
        private static int number(Object value) {
            return value instanceof Integer?((Integer)value).intValue():value instanceof Boolean?(((Boolean)value).booleanValue()?1:0):-1;
        }
        public int[] read(Object manager,String target) {
            int[] v=new int[14];for(int i=0;i<14;i++)v[i]=-1;
            BluetoothDevice device=null;
            try { BluetoothAdapter adapter=BluetoothAdapter.getDefaultAdapter();if(adapter!=null)device=adapter.getRemoteDevice(target); } catch(Throwable ignored) { }
            if(device!=null) {
                try { v[0]=number(device.getClass().getMethod("getVendor").invoke(device)); } catch(Throwable ignored) { }
                try { v[6]=number(device.getClass().getMethod("getAclState").invoke(device)); } catch(Throwable ignored) { }
            }
            try { v[1]=number(get(manager,"IbtcmGetCountConnectedDevices")); } catch(Throwable ignored) { }
            try {
                int one=who(get(manager,"IbtcmGetConnectedDevice1"),target),two=who(get(manager,"IbtcmGetConnectedDevice2"),target);
                v[2]=one==1?1:two==1?2:0;
            } catch(Throwable ignored) { }
            try { v[3]=who(get(manager,"IbtcmGetHfpConnectedDevice"),target); } catch(Throwable ignored) { }
            if(device!=null)try {
                Object profiles=manager.getClass().getMethod("IbtcmGetConnectedProfilesAll",BluetoothDevice.class).invoke(manager,device);
                if(profiles instanceof boolean[]) {
                    boolean[] p=(boolean[])profiles;int bits=0;for(int i=0;i<p.length&&i<3;i++)if(p[i])bits|=1<<i;v[4]=bits;
                    v[5]=(bits&1)!=0?2:who(get(manager,"IbtcmGetConnectingDevice"),target)==1?1:who(get(manager,"IbtcmGetDisconnectingDevice"),target)==1?3:0;
                }
            } catch(Throwable ignored) { v[5]=-1; }
            try {
                int one=who(get(manager,"IbtcmGetA2dpConnectedDevice1"),target),two=who(get(manager,"IbtcmGetA2dpConnectedDevice2"),target);
                v[7]=(one==1?1:0)|(two==1?2:0);
            } catch(Throwable ignored) { }
            try { v[8]=who(get(manager,"IbtcmGetStreamDevice"),target); } catch(Throwable ignored) { }
            try { v[9]=number(get(manager,"IbtcmIsBusy")); } catch(Throwable ignored) { }
            try { v[10]=number(get(manager,"IbtcmIsReady")); } catch(Throwable ignored) { }
            try { v[11]=number(get(manager,"IbtcmGetCurrentState")); } catch(Throwable ignored) { }
            try { v[12]=number(manager.getClass().getMethod("IbtcmIsSppConnectedDevice",String.class).invoke(manager,target)); } catch(Throwable ignored) { }
            try { v[13]=number(manager.getClass().getMethod("IbtcmGetSppConnectStatus",String.class).invoke(manager,target)); } catch(Throwable ignored) { }
            return v;
        }
    }

    private static final class ReflectRuntime implements Runtime {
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
        private int integer(Object value, String name) throws Exception { return ((Integer) call(value, name, new Class<?>[0])).intValue(); }
        private String string(Object value, String name) throws Exception { return (String) call(value, name, new Class<?>[0]); }
        public int user(Object value) throws Exception {
            service(value); return ((Integer) stat(value, "com.daudio.app.phoneprojection.d", "ea", new Class<?>[0])).intValue();
        }
        private SwitchCore.Peer statusPeer(Object value, int user) throws Exception {
            if (value == null || !STATUS.equals(value.getClass().getName())) throw new IllegalArgumentException();
            return new SwitchCore.Peer(string(value, "hp"), string(value, "hq"), integer(value, ppName(value, "jN")),
                    integer(value, ppName(value, "iU")), user);
        }
        public SwitchCore.Peer current(Object value) throws Exception { service(value); return statusPeer(field(value, ppName(value, "lP")), user(value)); }
        public int currentStatus(Object value) throws Exception {
            service(value); return integer(field(value, ppName(value, "lP")), ppName(value, "jO"));
        }
        public SwitchCore.Peer requested(Object value) throws Exception { service(value); return statusPeer(field(value, ppName(value, "lQ")), user(value)); }
        public SwitchCore.Peer device(Object value) throws Exception {
            if (value == null || !DEVICE.equals(value.getClass().getName())) throw new IllegalArgumentException();
            return new SwitchCore.Peer(string(value, "getWLDevBtAddr"), string(value, "getWLDevSerialNum"), integer(value, "getWLDType"),
                    integer(value, "getWLTransferType"), integer(value, "getWLDevUserType"));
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
        public Object handlerOwner(Object value) throws Exception { Object result = field(value, ppName(value, "Gv")); service(result); return result; }
        private Handler handler(Object value) throws Exception { service(value); return (Handler) field(value, ppName(value, "lO")); }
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
            return new int[] { integer(record, ppName(record, "jO")), integer(record, ppName(record, "jP")) };
        }
        public boolean logEnabled() {
            try {
                Class<?> properties = Class.forName("android.os.SystemProperties");
                Method get = properties.getDeclaredMethod("getInt", String.class, Integer.TYPE);
                int value = ((Integer) get.invoke(null, "persist.danpung.log", Integer.valueOf(-1))).intValue();
                if (value < 0) value = ((Integer) get.invoke(null, "persist.danpung.lane.log", Integer.valueOf(0))).intValue();
                return value == 1;
            } catch (Throwable ignored) { return false; }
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
